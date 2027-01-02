import CircleDropCore
import Foundation
import Network
import Security

/// LocalSend v2 + CircleDrop v1 HTTPS server running on port 53317.
/// Streams incoming `/upload` bodies directly to disk via FileHandle to avoid RAM spikes on large videos.
public final class LocalSendServer: @unchecked Sendable {
    private struct ActiveReceiveSession {
        let sessionId: String
        let senderAlias: String
        var expectedFiles: [String: (meta: FileMetadataPayload, token: String)]
    }

    private final class UploadStreamState: @unchecked Sendable {
        let sessionId: String
        let fileId: String
        let token: String
        let fileName: String
        let senderAlias: String
        let expectedBytes: Int?
        let chunkedDecoder: ChunkedBodyDecoder?
        let partURL: URL
        let finalURL: URL
        let handle: FileHandle
        var writtenBytes: Int = 0

        init(
            sessionId: String,
            fileId: String,
            token: String,
            fileName: String,
            senderAlias: String,
            expectedBytes: Int?,
            chunked: Bool,
            partURL: URL,
            finalURL: URL,
            handle: FileHandle
        ) {
            self.sessionId = sessionId
            self.fileId = fileId
            self.token = token
            self.fileName = fileName
            self.senderAlias = senderAlias
            self.expectedBytes = expectedBytes
            self.chunkedDecoder = chunked ? ChunkedBodyDecoder() : nil
            self.partURL = partURL
            self.finalURL = finalURL
            self.handle = handle
        }
    }

    private let queue = DispatchQueue(label: "com.circledrop.ios.server")
    private let identity: DeviceIdentity
    private let store: AppStore
    private let pairing: PairingSessionManager
    private let clipboardPolicy = ClipboardPolicy()
    private let port: UInt16
    private let onClipboardReceived: @Sendable (String, String) -> Void
    private let onFileReceived: @Sendable (HistoryEntry) -> Void
    private let onPeerRegistered: @Sendable (DiscoveredPeer) -> Void

    private var listener: NWListener?
    private let sessionLock = NSLock()
    private var activeSession: ActiveReceiveSession?

    public init(
        identity: DeviceIdentity,
        store: AppStore,
        pairing: PairingSessionManager,
        port: UInt16 = CircleDropProtocol.defaultPort,
        onClipboardReceived: @escaping @Sendable (String, String) -> Void,
        onFileReceived: @escaping @Sendable (HistoryEntry) -> Void,
        onPeerRegistered: @escaping @Sendable (DiscoveredPeer) -> Void
    ) {
        self.identity = identity
        self.store = store
        self.pairing = pairing
        self.port = port
        self.onClipboardReceived = onClipboardReceived
        self.onFileReceived = onFileReceived
        self.onPeerRegistered = onPeerRegistered
    }

    public var isRunning: Bool {
        listener != nil
    }

    public func start() throws {
        guard listener == nil else { return }
        guard let nwPort = NWEndpoint.Port(rawValue: port) else { return }

        let tlsOptions = NWProtocolTLS.Options()
        if let secId = sec_identity_create(identity.secIdentity) {
            sec_protocol_options_set_local_identity(tlsOptions.securityProtocolOptions, secId)
        }
        sec_protocol_options_set_min_tls_protocol_version(tlsOptions.securityProtocolOptions, .TLSv12)
        // shortcut: NWProtocolTLS lacks a public optional-client-cert API; keep false so Windows/Android
        // probes (/info, online check) and PIN transfers succeed without TLSV13_ALERT_CERTIFICATE_REQUIRED.
        sec_protocol_options_set_peer_authentication_required(tlsOptions.securityProtocolOptions, false)
        sec_protocol_options_set_verify_block(tlsOptions.securityProtocolOptions, { _, _, completion in
            completion(true)
        }, queue)

        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.enableKeepalive = true

        let params = NWParameters(tls: tlsOptions, tcp: tcpOptions)
        params.allowLocalEndpointReuse = true

        let nwListener = try NWListener(using: params, on: nwPort)
        nwListener.stateUpdateHandler = { [weak self] state in
            if case .failed = state {
                self?.listener = nil
            } else if case .cancelled = state {
                self?.listener = nil
            }
        }
        nwListener.newConnectionHandler = { [weak self] connection in
            self?.handleConnection(connection)
        }
        nwListener.start(queue: queue)
        self.listener = nwListener
    }

    public func stop() {
        listener?.cancel()
        listener = nil
    }

    private func handleConnection(_ connection: NWConnection) {
        connection.start(queue: queue)
        receiveHeaders(on: connection, buffer: Data())
    }

    private func receiveHeaders(on connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] chunk, _, isComplete, error in
            guard let self else { return }
            var acc = buffer
            if let chunk { acc.append(chunk) }

            let sep = Data("\r\n\r\n".utf8)
            if let headerRange = acc.range(of: sep) {
                let headerData = Data(acc[..<headerRange.upperBound])
                let initialBody = Data(acc[headerRange.upperBound...])
                guard let headReq = HttpRequest.parse(headerData) else {
                    self.sendReply(.text(400, "Bad Request", "Malformed HTTP request"), on: connection)
                    return
                }
                let isChunked = headReq.headers["transfer-encoding"]?.lowercased().contains("chunked") == true
                let expectedBodyLen = headReq.headers["content-length"].flatMap(Int.init)

                // Stream /upload directly to disk so large videos never blow up iOS memory.
                if headReq.method == "POST" && headReq.path == CircleDropProtocol.pathUpload {
                    self.beginStreamingUpload(headReq, expectedBytes: expectedBodyLen, chunked: isChunked, initialBody: initialBody, isComplete: isComplete, on: connection)
                    return
                }

                // Small JSON/text endpoints: read bounded body up to 256 KB.
                if let expectedBodyLen, expectedBodyLen > 256 * 1024 {
                    self.sendReply(.text(413, "Payload Too Large", "Payload too large"), on: connection)
                    return
                }
                if isChunked {
                    if let decoded = ChunkedBodyDecoder.decodeComplete(initialBody) {
                        let fullReq = HttpRequest(
                            method: headReq.method,
                            path: headReq.path,
                            query: headReq.query,
                            headers: headReq.headers,
                            body: decoded
                        )
                        self.dispatchSmallRequest(fullReq, on: connection)
                    } else {
                        self.receiveSmallBody(headReq, expectedBytes: nil, chunked: true, accumulated: initialBody, on: connection)
                    }
                } else {
                    let targetLen = expectedBodyLen ?? 0
                    if initialBody.count >= targetLen || isComplete {
                        let fullReq = HttpRequest(
                            method: headReq.method,
                            path: headReq.path,
                            query: headReq.query,
                            headers: headReq.headers,
                            body: initialBody
                        )
                        self.dispatchSmallRequest(fullReq, on: connection)
                    } else {
                        self.receiveSmallBody(headReq, expectedBytes: targetLen, chunked: false, accumulated: initialBody, on: connection)
                    }
                }
                return
            }

            if acc.count > 16 * 1024 {
                self.sendReply(.text(431, "Request Header Fields Too Large", "Headers too large"), on: connection)
                return
            }
            if isComplete || error != nil {
                connection.cancel()
                return
            }
            self.receiveHeaders(on: connection, buffer: acc)
        }
    }

    private func receiveSmallBody(_ head: HttpRequest, expectedBytes: Int?, chunked: Bool, accumulated: Data, on connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] chunk, _, isComplete, error in
            guard let self else { return }
            var body = accumulated
            if let chunk { body.append(chunk) }
            if body.count > 256 * 1024 {
                self.sendReply(.text(413, "Payload Too Large", "Payload too large"), on: connection)
                return
            }
            if chunked {
                if let decoded = ChunkedBodyDecoder.decodeComplete(body) {
                    let fullReq = HttpRequest(method: head.method, path: head.path, query: head.query, headers: head.headers, body: decoded)
                    self.dispatchSmallRequest(fullReq, on: connection)
                } else if isComplete || error != nil {
                    self.sendReply(.text(400, "Bad Request", "Incomplete chunked body"), on: connection)
                } else {
                    self.receiveSmallBody(head, expectedBytes: nil, chunked: true, accumulated: body, on: connection)
                }
            } else if body.count >= (expectedBytes ?? 0) || isComplete || error != nil {
                let fullReq = HttpRequest(
                    method: head.method,
                    path: head.path,
                    query: head.query,
                    headers: head.headers,
                    body: body
                )
                self.dispatchSmallRequest(fullReq, on: connection)
            } else {
                self.receiveSmallBody(head, expectedBytes: expectedBytes, chunked: false, accumulated: body, on: connection)
            }
        }
    }

    private func beginStreamingUpload(_ req: HttpRequest, expectedBytes: Int?, chunked: Bool, initialBody: Data, isComplete: Bool, on connection: NWConnection) {
        guard let sid = req.query["sessionId"],
              let fileId = req.query["fileId"],
              let token = req.query["token"] else {
            sendReply(.text(400, "Bad Request", "Missing upload parameters"), on: connection)
            return
        }

        sessionLock.lock()
        guard let session = activeSession,
              HexCodec.secretEquals(session.sessionId, sid),
              let entry = session.expectedFiles[fileId],
              HexCodec.secretEquals(entry.token, token) else {
            sessionLock.unlock()
            sendReply(.text(403, "Forbidden", "Invalid upload session or token"), on: connection)
            return
        }
        let senderAlias = session.senderAlias
        let fileName = entry.meta.fileName
        sessionLock.unlock()

        let fm = FileManager.default
        try? fm.createDirectory(at: store.receiveDirectory, withIntermediateDirectories: true)
        let finalURL = FileSanitizer.uniqueDestinationURL(in: store.receiveDirectory, fileName: fileName)
        let partURL = store.receiveDirectory.appendingPathComponent(".\(UUID().uuidString).circledrop-part")
        fm.createFile(atPath: partURL.path, contents: nil)

        guard let handle = try? FileHandle(forWritingTo: partURL) else {
            try? fm.removeItem(at: partURL)
            sendReply(.text(500, "Internal Server Error", "Could not open destination file"), on: connection)
            return
        }

        let state = UploadStreamState(
            sessionId: sid,
            fileId: fileId,
            token: token,
            fileName: finalURL.lastPathComponent,
            senderAlias: senderAlias,
            expectedBytes: expectedBytes,
            chunked: chunked,
            partURL: partURL,
            finalURL: finalURL,
            handle: handle
        )

        if !initialBody.isEmpty {
            do {
                try writeUploadBytes(initialBody, state: state)
            } catch {
                abortStreamingUpload(state, reply: .text(500, "Internal Server Error", "Write error"), on: connection)
                return
            }
            if state.chunkedDecoder?.isFailed == true {
                abortStreamingUpload(state, reply: .text(400, "Bad Request", "Malformed chunked upload"), on: connection)
                return
            }
        }

        if isUploadComplete(state, streamEnded: isComplete) {
            finishStreamingUpload(state, on: connection)
        } else {
            continueStreamingUpload(state, on: connection)
        }
    }

    private func writeUploadBytes(_ data: Data, state: UploadStreamState) throws {
        if let decoder = state.chunkedDecoder {
            try decoder.feed(data) { decoded in
                try state.handle.write(contentsOf: decoded)
                state.writtenBytes += decoded.count
            }
        } else {
            try state.handle.write(contentsOf: data)
            state.writtenBytes += data.count
        }
    }

    private func isUploadComplete(_ state: UploadStreamState, streamEnded: Bool) -> Bool {
        if let decoder = state.chunkedDecoder {
            return decoder.isFinished
        }
        if let expected = state.expectedBytes {
            return state.writtenBytes >= expected || streamEnded
        }
        return streamEnded
    }

    private func continueStreamingUpload(_ state: UploadStreamState, on connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] chunk, _, isComplete, error in
            guard let self else { return }
            if let chunk, !chunk.isEmpty {
                do {
                    try self.writeUploadBytes(chunk, state: state)
                } catch {
                    self.abortStreamingUpload(state, reply: .text(500, "Internal Server Error", "Write error"), on: connection)
                    return
                }
                if state.chunkedDecoder?.isFailed == true {
                    self.abortStreamingUpload(state, reply: .text(400, "Bad Request", "Malformed chunked upload"), on: connection)
                    return
                }
            }
            if self.isUploadComplete(state, streamEnded: isComplete) {
                self.finishStreamingUpload(state, on: connection)
            } else if isComplete || error != nil {
                self.abortStreamingUpload(state, reply: .text(400, "Bad Request", "Upload interrupted"), on: connection)
            } else {
                self.continueStreamingUpload(state, on: connection)
            }
        }
    }

    private func finishStreamingUpload(_ state: UploadStreamState, on connection: NWConnection) {
        try? state.handle.close()
        let fm = FileManager.default
        do {
            try fm.moveItem(at: state.partURL, to: state.finalURL)
        } catch {
            try? fm.removeItem(at: state.partURL)
            sendReply(.text(500, "Internal Server Error", "Could not finalize file"), on: connection)
            return
        }

        sessionLock.lock()
        if var session = activeSession, HexCodec.secretEquals(session.sessionId, state.sessionId) {
            session.expectedFiles.removeValue(forKey: state.fileId)
            activeSession = session.expectedFiles.isEmpty ? nil : session
        }
        sessionLock.unlock()

        let history = HistoryEntry(
            direction: .received,
            fileName: state.fileName,
            peerAlias: state.senderAlias,
            byteCount: UInt64(state.writtenBytes),
            localRelativePath: state.finalURL.lastPathComponent
        )
        store.appendHistory(history)
        onFileReceived(history)
        sendReply(.text(200, "OK", "Uploaded"), on: connection)
    }

    private func abortStreamingUpload(_ state: UploadStreamState, reply: HttpResponse, on connection: NWConnection) {
        try? state.handle.close()
        try? FileManager.default.removeItem(at: state.partURL)
        sendReply(reply, on: connection)
    }

    private func dispatchSmallRequest(_ req: HttpRequest, on connection: NWConnection) {
        let clientFP = Self.extractClientFingerprint(from: connection)
        let sourceIP = Self.extractRemoteIP(from: connection) ?? "0.0.0.0"
        let reply = route(req, sourceIP: sourceIP, clientFingerprint: clientFP)
        sendReply(reply, on: connection)
    }

    private func sendReply(_ reply: HttpResponse, on connection: NWConnection) {
        connection.send(content: reply.serialize(), completion: .contentProcessed { _ in
            connection.cancel()
        })
    }

    private func route(_ req: HttpRequest, sourceIP: String, clientFingerprint: String?) -> HttpResponse {
        let snap = store.snapshot()
        switch (req.method, req.path) {
        case ("GET", CircleDropProtocol.pathInfo):
            return .json(200, "OK", InfoResponse(alias: snap.deviceName, fingerprint: identity.fingerprint, cdPair: nil, cdClipboard: nil))

        case ("POST", CircleDropProtocol.pathRegister):
            if let reg = try? JSONDecoder().decode(RegisterRequest.self, from: req.body),
               !reg.fingerprint.isEmpty,
               !HexCodec.secretEquals(reg.fingerprint, identity.fingerprint) {
                let peer = DiscoveredPeer(
                    fingerprint: reg.fingerprint,
                    alias: PairingCrypto.normalizeAlias(reg.alias),
                    ip: sourceIP,
                    port: reg.port,
                    kind: DeviceKind.infer(alias: reg.alias, deviceType: reg.deviceType, deviceModel: reg.deviceModel),
                    supportsAcceptPair: (reg.cdPair ?? 0) >= CircleDropProtocol.pairCapV1,
                    supportsClipboard: (reg.cdClipboard ?? 0) >= CircleDropProtocol.clipboardCapV1
                )
                onPeerRegistered(peer)
            }
            return .json(200, "OK", InfoResponse(alias: snap.deviceName, fingerprint: identity.fingerprint, cdPair: nil, cdClipboard: nil))

        case ("POST", CircleDropProtocol.pathPairStart):
            return pairing.handleStart(sourceIP: sourceIP, clientFingerprint: clientFingerprint, body: req.body)

        case ("POST", CircleDropProtocol.pathPairReveal):
            return pairing.handleReveal(sourceIP: sourceIP, clientFingerprint: clientFingerprint, body: req.body)

        case ("POST", CircleDropProtocol.pathPairConfirm):
            return pairing.handleConfirm(sourceIP: sourceIP, clientFingerprint: clientFingerprint, body: req.body)

        case ("GET", CircleDropProtocol.pathPairStatus):
            return pairing.handleStatus(sourceIP: sourceIP, clientFingerprint: clientFingerprint, pairId: req.query["pairId"])

        case ("POST", CircleDropProtocol.pathClipboard):
            guard snap.receiveEnabled else {
                return .text(403, "Forbidden", "Receiving is paused.")
            }
            let auth = clipboardPolicy.authorizeAndParse(
                sourceIP: sourceIP,
                clientFingerprint: clientFingerprint,
                body: req.body,
                isBlocked: { store.isBlockedSender($0) },
                trustedAlias: { store.trustedSenderAlias(for: $0) }
            )
            switch auth {
            case .success(let (alias, text)):
                onClipboardReceived(alias, text)
                return .text(200, "OK", "Clipboard updated")
            case .failure(let err):
                return err
            }

        case ("POST", CircleDropProtocol.pathPrepareUpload):
            return handlePrepareUpload(req, clientFingerprint: clientFingerprint)

        case ("POST", CircleDropProtocol.pathCancel):
            if let sid = req.query["sessionId"] {
                sessionLock.lock()
                if activeSession?.sessionId == sid { activeSession = nil }
                sessionLock.unlock()
            }
            return .text(200, "OK", "Cancelled")

        default:
            return .text(404, "Not Found", "Not Found")
        }
    }

    private func handlePrepareUpload(_ req: HttpRequest, clientFingerprint: String?) -> HttpResponse {
        let snap = store.snapshot()
        guard snap.receiveEnabled else {
            return .text(403, "Forbidden", "Receiving is paused.")
        }

        if let fp = clientFingerprint, store.isBlockedSender(fp) {
            return .text(403, "Forbidden", "Blocked device")
        }

        let isTrustedMTLS = clientFingerprint.flatMap { store.trustedSenderAlias(for: $0) } != nil
        if !isTrustedMTLS {
            guard let pin = req.query["pin"], HexCodec.secretEquals(pin, store.pin()) else {
                return .text(401, "Unauthorized", "Invalid PIN")
            }
        }

        guard let prep = try? JSONDecoder().decode(PrepareUploadRequest.self, from: req.body), !prep.files.isEmpty else {
            return .text(400, "Bad Request", "Invalid prepare-upload payload")
        }

        let sessionId = PairingCrypto.randomHexUpper(byteCount: 16).lowercased()
        var tokens: [String: String] = [:]
        var expected: [String: (FileMetadataPayload, String)] = [:]
        for (fileId, meta) in prep.files {
            let token = PairingCrypto.randomHexUpper(byteCount: 16).lowercased()
            tokens[fileId] = token
            expected[fileId] = (meta, token)
        }

        sessionLock.lock()
        activeSession = ActiveReceiveSession(
            sessionId: sessionId,
            senderAlias: PairingCrypto.normalizeAlias(prep.info.alias),
            expectedFiles: expected
        )
        sessionLock.unlock()

        return .json(200, "OK", PrepareUploadResponse(sessionId: sessionId, files: tokens))
    }

    private static func extractClientFingerprint(from connection: NWConnection) -> String? {
        guard let meta = connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata else {
            return nil
        }
        var fingerprint: String?
        sec_protocol_metadata_access_peer_certificate_chain(meta.securityProtocolMetadata) { secCert in
            if fingerprint == nil {
                let cert = sec_certificate_copy_ref(secCert).takeRetainedValue()
                fingerprint = DeviceIdentityStore.sha256Fingerprint(of: cert)
            }
        }
        return fingerprint
    }

    private static func extractRemoteIP(from connection: NWConnection) -> String? {
        guard case .hostPort(let host, _) = connection.endpoint else { return nil }
        switch host {
        case .ipv4(let v4): return "\(v4)".split(separator: "%").first.map(String.init)
        case .ipv6(let v6): return "\(v6)".split(separator: "%").first.map(String.init)
        case .name(let n, _): return n
        @unknown default: return nil
        }
    }
}
