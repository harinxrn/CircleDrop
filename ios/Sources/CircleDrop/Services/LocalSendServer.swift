import CircleDropCore
import Foundation
import Network
import Security

/// LocalSend v2 + CircleDrop v1 HTTPS/mTLS server running on port 53317.
public final class LocalSendServer: @unchecked Sendable {
    private struct ActiveReceiveSession {
        let sessionId: String
        let senderAlias: String
        var expectedFiles: [String: (meta: FileMetadataPayload, token: String)]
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
        receiveFullRequest(on: connection, buffer: Data())
    }

    private func receiveFullRequest(on connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] chunk, _, isComplete, error in
            guard let self else { return }
            var acc = buffer
            if let chunk { acc.append(chunk) }

            let sep = Data("\r\n\r\n".utf8)
            if let headerRange = acc.range(of: sep),
               let headerStr = String(data: acc[..<headerRange.lowerBound], encoding: .utf8) {
                let expectedBodyLen = Self.parseContentLength(from: headerStr)
                let currentBodyLen = acc.count - headerRange.upperBound
                if currentBodyLen >= expectedBodyLen || isComplete {
                    self.processRawRequest(acc, on: connection)
                    return
                }
            }

            if isComplete || error != nil {
                if !acc.isEmpty {
                    self.processRawRequest(acc, on: connection)
                } else {
                    connection.cancel()
                }
                return
            }

            self.receiveFullRequest(on: connection, buffer: acc)
        }
    }

    private func processRawRequest(_ raw: Data, on connection: NWConnection) {
        let clientFP = Self.extractClientFingerprint(from: connection)
        let sourceIP = Self.extractRemoteIP(from: connection) ?? "0.0.0.0"

        let reply: HttpResponse
        if let req = HttpRequest.parse(raw) {
            reply = route(req, sourceIP: sourceIP, clientFingerprint: clientFP)
        } else {
            reply = .text(400, "Bad Request", "Malformed HTTP request")
        }

        let payload = reply.serialize()
        connection.send(content: payload, completion: .contentProcessed { _ in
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

        case ("POST", CircleDropProtocol.pathUpload):
            return handleUpload(req)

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

    private func handleUpload(_ req: HttpRequest) -> HttpResponse {
        guard let sid = req.query["sessionId"],
              let fileId = req.query["fileId"],
              let token = req.query["token"] else {
            return .text(400, "Bad Request", "Missing upload parameters")
        }

        sessionLock.lock()
        guard var session = activeSession,
              HexCodec.secretEquals(session.sessionId, sid),
              let entry = session.expectedFiles[fileId],
              HexCodec.secretEquals(entry.token, token) else {
            sessionLock.unlock()
            return .text(403, "Forbidden", "Invalid upload session or token")
        }
        session.expectedFiles.removeValue(forKey: fileId)
        let senderAlias = session.senderAlias
        if session.expectedFiles.isEmpty {
            activeSession = nil
        } else {
            activeSession = session
        }
        sessionLock.unlock()

        let destURL = FileSanitizer.uniqueDestinationURL(in: store.receiveDirectory, fileName: entry.meta.fileName)
        do {
            try req.body.write(to: destURL, options: .atomic)
            let history = HistoryEntry(
                direction: .received,
                fileName: destURL.lastPathComponent,
                peerAlias: senderAlias,
                byteCount: UInt64(req.body.count),
                localRelativePath: destURL.lastPathComponent
            )
            store.appendHistory(history)
            onFileReceived(history)
            return .text(200, "OK", "Uploaded")
        } catch {
            return .text(500, "Internal Server Error", "Could not save file")
        }
    }

    private static func parseContentLength(from headers: String) -> Int {
        for line in headers.components(separatedBy: "\r\n") {
            if line.lowercased().hasPrefix("content-length:") {
                let val = line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)
                return Int(val) ?? 0
            }
        }
        return 0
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
