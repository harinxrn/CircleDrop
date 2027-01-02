import CircleDropCore
import Foundation
import Network
import Security

public enum TransferClientError: Error, LocalizedError {
    case unreachable
    case fingerprintMismatch
    case invalidPin
    case blockedByReceiver
    case busy
    case rateLimited
    case rejected(String)
    case cancelled
    case failed(String)

    public var errorDescription: String? {
        switch self {
        case .unreachable:
            return "Could not reach that device on Wi-Fi. Make sure CircleDrop is open on both devices."
        case .fingerprintMismatch:
            return "Security warning: this device's certificate fingerprint changed. Forget and pair again."
        case .invalidPin:
            return "The PIN was rejected by the device. Re-enter the PIN to pair again."
        case .blockedByReceiver:
            return "That device removed this phone. Pair again to send."
        case .busy:
            return "The device is busy with another transfer. Try again in a moment."
        case .rateLimited:
            return "Too many tries. Wait a moment and try again."
        case .rejected(let m):
            return m
        case .cancelled:
            return "Transfer cancelled."
        case .failed(let m):
            return m
        }
    }
}

public struct OutgoingPairHandle: Sendable {
    public let ip: String
    public let port: UInt16
    public let receiverFingerprint: String
    public let receiverAlias: String
    public let pairId: String
    public let compareCode: String
    public let expiresAt: Date
}

/// Pinned TLS / mTLS client for LocalSend v2 and CircleDrop v1 endpoints.
public final class TransferClient: @unchecked Sendable {
    private let identity: DeviceIdentity
    private let queue = DispatchQueue(label: "com.circledrop.ios.client", attributes: .concurrent)

    public init(identity: DeviceIdentity) {
        self.identity = identity
    }

    public func probeOnline(ip: String, port: UInt16, expectedFingerprint: String, timeout: TimeInterval = 1.5) async -> Bool {
        do {
            let req = HttpRequest(method: "GET", path: CircleDropProtocol.pathInfo)
            let resp = try await sendRequest(req, ip: ip, port: port, pinnedFingerprint: expectedFingerprint, timeout: timeout)
            return resp.status == 200
        } catch {
            return false
        }
    }

    /// Registers this iOS device directly via HTTPS `/api/localsend/v2/register` so peers discover us
    /// even when iOS free-certificate sideloading strips the UDP multicast entitlement.
    public func registerWithPeer(ip: String, port: UInt16, expectedFingerprint: String, alias: String) async {
        let payload = RegisterRequest(alias: alias, fingerprint: identity.fingerprint)
        guard let body = try? JSONEncoder().encode(payload) else { return }
        let req = HttpRequest(
            method: "POST",
            path: CircleDropProtocol.pathRegister,
            headers: ["Content-Type": "application/json"],
            body: body
        )
        _ = try? await sendRequest(req, ip: ip, port: port, pinnedFingerprint: expectedFingerprint, timeout: 3.0)
    }

    public func probePeerInfo(ip: String, port: UInt16) async throws -> DiscoveredPeer {
        let req = HttpRequest(method: "GET", path: CircleDropProtocol.pathInfo)
        let (resp, observedFP) = try await sendRequestCapturingFingerprint(req, ip: ip, port: port, timeout: 4.0)
        guard resp.status == 200, let info = try? JSONDecoder().decode(InfoResponse.self, from: resp.body) else {
            throw TransferClientError.unreachable
        }
        let fp = (observedFP ?? info.fingerprint).uppercased()
        return DiscoveredPeer(
            fingerprint: fp,
            alias: PairingCrypto.normalizeAlias(info.alias),
            ip: ip,
            port: port,
            kind: DeviceKind.infer(alias: info.alias, deviceType: info.deviceType, deviceModel: info.deviceModel),
            supportsAcceptPair: (info.cdPair ?? 0) >= CircleDropProtocol.pairCapV1,
            supportsClipboard: (info.cdClipboard ?? 0) >= CircleDropProtocol.clipboardCapV1
        )
    }

    public func startCommitRevealPair(
        ip: String,
        port: UInt16,
        receiverFingerprint: String,
        senderAlias: String
    ) async throws -> OutgoingPairHandle {
        let senderNonceBytes = Data((0..<32).map { _ in UInt8.random(in: 0...255) })
        let senderNonceHex = HexCodec.encodeUpper(senderNonceBytes)
        let commitHex = PairingCrypto.makeCommitment(senderNonceBytes: senderNonceBytes)

        let startBody = try JSONEncoder().encode(PairStartRequest(senderAlias: senderAlias, senderCommit: commitHex))
        let startReq = HttpRequest(
            method: "POST",
            path: CircleDropProtocol.pathPairStart,
            headers: ["Content-Type": "application/json"],
            body: startBody
        )
        let startResp = try await sendRequest(startReq, ip: ip, port: port, pinnedFingerprint: receiverFingerprint)
        guard startResp.status == 200,
              let started = try? JSONDecoder().decode(PairStartResponse.self, from: startResp.body) else {
            throw mapStatusError(startResp)
        }

        let revealBody = try JSONEncoder().encode(PairRevealRequest(pairId: started.pairId, senderNonce: senderNonceHex))
        let revealReq = HttpRequest(
            method: "POST",
            path: CircleDropProtocol.pathPairReveal,
            headers: ["Content-Type": "application/json"],
            body: revealBody
        )
        let revealResp = try await sendRequest(revealReq, ip: ip, port: port, pinnedFingerprint: receiverFingerprint)
        guard revealResp.status == 200 else {
            throw mapStatusError(revealResp)
        }

        let code = PairingCrypto.deriveCompareCode(
            senderFingerprint: identity.fingerprint,
            receiverFingerprint: receiverFingerprint,
            senderNonceHex: senderNonceHex,
            receiverNonceHex: started.receiverNonce,
            senderAlias: PairingCrypto.normalizeAlias(senderAlias),
            receiverAlias: started.receiverAlias
        )

        return OutgoingPairHandle(
            ip: ip,
            port: port,
            receiverFingerprint: receiverFingerprint.uppercased(),
            receiverAlias: started.receiverAlias,
            pairId: started.pairId,
            compareCode: code,
            expiresAt: Date().addingTimeInterval(PairingCrypto.pairTimeoutSec)
        )
    }

    public func confirmPair(_ handle: OutgoingPairHandle, accept: Bool) async throws -> String {
        let body = try JSONEncoder().encode(PairConfirmRequest(pairId: handle.pairId, action: accept ? "confirm" : "cancel"))
        let req = HttpRequest(
            method: "POST",
            path: CircleDropProtocol.pathPairConfirm,
            headers: ["Content-Type": "application/json"],
            body: body
        )
        let resp = try await sendRequest(req, ip: handle.ip, port: handle.port, pinnedFingerprint: handle.receiverFingerprint)
        guard resp.status == 200, let st = try? JSONDecoder().decode(PairStatusResponse.self, from: resp.body) else {
            throw mapStatusError(resp)
        }
        return st.status
    }

    public func pollPairStatus(_ handle: OutgoingPairHandle) async throws -> PairStatusResponse {
        let req = HttpRequest(
            method: "GET",
            path: CircleDropProtocol.pathPairStatus,
            query: ["pairId": handle.pairId]
        )
        let resp = try await sendRequest(req, ip: handle.ip, port: handle.port, pinnedFingerprint: handle.receiverFingerprint)
        guard resp.status == 200, let st = try? JSONDecoder().decode(PairStatusResponse.self, from: resp.body) else {
            throw mapStatusError(resp)
        }
        return st
    }

    public func sendClipboard(text: String, to device: PairedDevice) async throws {
        let req = HttpRequest(
            method: "POST",
            path: CircleDropProtocol.pathClipboard,
            headers: ["Content-Type": "text/plain; charset=utf-8"],
            body: Data(text.utf8)
        )
        let resp = try await sendRequest(req, ip: device.lastIP, port: device.port, pinnedFingerprint: device.fingerprint)
        guard resp.status == 200 else {
            throw mapStatusError(resp)
        }
    }

    public func prepareAndUploadFiles(
        items: [FileTransferItem],
        to device: PairedDevice,
        senderAlias: String,
        onItemUpdate: @escaping @Sendable (String, FileTransferItemState, UInt64) -> Void
    ) async throws -> [String: FileTransferItemState] {
        var metaMap: [String: FileMetadataPayload] = [:]
        for item in items {
            metaMap[item.id] = FileMetadataPayload(
                id: item.id,
                fileName: item.fileName,
                size: item.size,
                fileType: "application/octet-stream"
            )
        }
        let prepReqPayload = PrepareUploadRequest(
            info: SenderInfoPayload(alias: senderAlias, fingerprint: identity.fingerprint),
            files: metaMap
        )
        var query: [String: String] = [:]
        if let pin = device.pinFallback, !pin.isEmpty {
            query["pin"] = pin
        }
        let prepReq = HttpRequest(
            method: "POST",
            path: CircleDropProtocol.pathPrepareUpload,
            query: query,
            headers: ["Content-Type": "application/json"],
            body: try JSONEncoder().encode(prepReqPayload)
        )
        let prepResp = try await sendRequest(prepReq, ip: device.lastIP, port: device.port, pinnedFingerprint: device.fingerprint)
        guard prepResp.status == 200,
              let prepared = try? JSONDecoder().decode(PrepareUploadResponse.self, from: prepResp.body) else {
            throw mapStatusError(prepResp)
        }

        var finalStates: [String: FileTransferItemState] = [:]
        for item in items {
            if Task.isCancelled {
                let cancelReq = HttpRequest(method: "POST", path: CircleDropProtocol.pathCancel, query: ["sessionId": prepared.sessionId])
                _ = try? await sendRequest(cancelReq, ip: device.lastIP, port: device.port, pinnedFingerprint: device.fingerprint, timeout: 2)
                throw TransferClientError.cancelled
            }
            guard let token = prepared.files[item.id], let url = item.fileURL else {
                let st = FileTransferItemState.failed(message: "Skipped")
                finalStates[item.id] = st
                onItemUpdate(item.id, st, 0)
                continue
            }
            onItemUpdate(item.id, .active(percent: 0), 0)
            do {
                let accessed = url.startAccessingSecurityScopedResource()
                defer { if accessed { url.stopAccessingSecurityScopedResource() } }
                let attrs = try FileManager.default.attributesOfItem(atPath: url.path)
                let fileSize = (attrs[.size] as? NSNumber)?.uint64Value ?? item.size
                let upResp = try await streamUploadFile(
                    fileURL: url,
                    fileSize: fileSize,
                    sessionId: prepared.sessionId,
                    fileId: item.id,
                    token: token,
                    ip: device.lastIP,
                    port: device.port,
                    pinnedFingerprint: device.fingerprint,
                    onChunkSent: { sentBytes in
                        let pct = fileSize > 0 ? min(99.9, (Double(sentBytes) / Double(fileSize)) * 100.0) : 100.0
                        onItemUpdate(item.id, .active(percent: pct), sentBytes)
                    }
                )
                if upResp.status == 200 {
                    finalStates[item.id] = .done
                    onItemUpdate(item.id, .done, fileSize)
                } else {
                    let st = FileTransferItemState.failed(message: "Failed (\(upResp.status))")
                    finalStates[item.id] = st
                    onItemUpdate(item.id, st, 0)
                }
            } catch TransferClientError.cancelled {
                let cancelReq = HttpRequest(method: "POST", path: CircleDropProtocol.pathCancel, query: ["sessionId": prepared.sessionId])
                _ = try? await sendRequest(cancelReq, ip: device.lastIP, port: device.port, pinnedFingerprint: device.fingerprint, timeout: 2)
                throw TransferClientError.cancelled
            } catch TransferClientError.fingerprintMismatch {
                throw TransferClientError.fingerprintMismatch
            } catch {
                let st = FileTransferItemState.failed(message: "Failed")
                finalStates[item.id] = st
                onItemUpdate(item.id, st, 0)
            }
        }
        return finalStates
    }

    // MARK: - Low-level pinned TLS/mTLS HTTP exchange

    private func sendRequest(
        _ request: HttpRequest,
        ip: String,
        port: UInt16,
        pinnedFingerprint: String,
        timeout: TimeInterval = 10
    ) async throws -> HttpResponse {
        let (resp, observed) = try await sendRequestCapturingFingerprint(
            request,
            ip: ip,
            port: port,
            expectedFingerprint: pinnedFingerprint,
            timeout: timeout
        )
        if let observed, !HexCodec.secretEquals(observed, pinnedFingerprint.uppercased()) {
            throw TransferClientError.fingerprintMismatch
        }
        return resp
    }

    private static func formatHostHeader(ip: String, port: UInt16) -> String {
        ip.contains(":") ? "[\(ip)]:\(port)" : "\(ip):\(port)"
    }

    private func sendRequestCapturingFingerprint(
        _ request: HttpRequest,
        ip: String,
        port: UInt16,
        expectedFingerprint: String? = nil,
        timeout: TimeInterval
    ) async throws -> (HttpResponse, String?) {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw TransferClientError.unreachable
        }
        let tlsOptions = NWProtocolTLS.Options()
        if let secId = sec_identity_create(identity.secIdentity) {
            sec_protocol_options_set_local_identity(tlsOptions.securityProtocolOptions, secId)
            sec_protocol_options_set_challenge_block(tlsOptions.securityProtocolOptions, { _, completion in
                completion(secId)
            }, queue)
        }
        sec_protocol_options_set_min_tls_protocol_version(tlsOptions.securityProtocolOptions, .TLSv12)

        final class CertCapture: @unchecked Sendable {
            var fingerprint: String?
            var mismatch = false
        }
        let capture = CertCapture()
        let expectedUpper = expectedFingerprint?.uppercased()

        sec_protocol_options_set_verify_block(tlsOptions.securityProtocolOptions, { _, trust, completion in
            let secTrust = sec_trust_copy_ref(trust).takeRetainedValue()
            if let chain = SecTrustCopyCertificateChain(secTrust) as? [SecCertificate], let leaf = chain.first {
                let fp = DeviceIdentityStore.sha256Fingerprint(of: leaf)
                capture.fingerprint = fp
                if let expectedUpper {
                    let ok = HexCodec.secretEquals(fp, expectedUpper)
                    capture.mismatch = !ok
                    completion(ok)
                    return
                }
            }
            completion(expectedUpper == nil)
        }, queue)

        let params = NWParameters(tls: tlsOptions, tcp: NWProtocolTCP.Options())
        let connection = NWConnection(host: NWEndpoint.Host(ip), port: nwPort, using: params)
        let serialized = request.serialize(host: Self.formatHostHeader(ip: ip, port: port))

        final class CancelBox: @unchecked Sendable {
            private let lock = NSLock()
            private var cancelled = false
            private var onCancel: (@Sendable () -> Void)?
            func setHandler(_ block: @escaping @Sendable () -> Void) {
                lock.lock()
                let already = cancelled
                onCancel = block
                lock.unlock()
                if already { block() }
            }
            func cancel() {
                lock.lock()
                cancelled = true
                let cb = onCancel
                onCancel = nil
                lock.unlock()
                cb?()
            }
        }
        let cancelBox = CancelBox()

        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                final class Once: @unchecked Sendable {
                    private let lock = NSLock()
                    private var done = false
                    func run(_ block: () -> Void) {
                        lock.lock()
                        defer { lock.unlock() }
                        guard !done else { return }
                        done = true
                        block()
                    }
                }
                let once = Once()

                cancelBox.setHandler {
                    once.run {
                        connection.cancel()
                        continuation.resume(throwing: TransferClientError.cancelled)
                    }
                }

                queue.asyncAfter(deadline: .now() + timeout) {
                    once.run {
                        connection.cancel()
                        continuation.resume(throwing: TransferClientError.unreachable)
                    }
                }

                @Sendable func readAll(accumulated: Data) {
                    connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, isComplete, error in
                        var next = accumulated
                        if let data { next.append(data) }
                        if HttpResponse.isCompleteMessage(next) || isComplete || error != nil {
                            once.run {
                                connection.cancel()
                                if capture.mismatch {
                                    continuation.resume(throwing: TransferClientError.fingerprintMismatch)
                                } else if let parsed = HttpResponse.parse(next) {
                                    continuation.resume(returning: (parsed, capture.fingerprint))
                                } else {
                                    continuation.resume(throwing: TransferClientError.unreachable)
                                }
                            }
                        } else {
                            readAll(accumulated: next)
                        }
                    }
                }

                connection.stateUpdateHandler = { state in
                    switch state {
                    case .ready:
                        connection.send(content: serialized, completion: .contentProcessed { err in
                            if err != nil {
                                once.run {
                                    connection.cancel()
                                    continuation.resume(throwing: TransferClientError.unreachable)
                                }
                            } else {
                                readAll(accumulated: Data())
                            }
                        })
                    case .failed:
                        once.run {
                            connection.cancel()
                            continuation.resume(throwing: capture.mismatch ? TransferClientError.fingerprintMismatch : TransferClientError.unreachable)
                        }
                    default:
                        break
                    }
                }
                connection.start(queue: queue)
            }
        } onCancel: {
            cancelBox.cancel()
        }
    }

    private func streamUploadFile(
        fileURL: URL,
        fileSize: UInt64,
        sessionId: String,
        fileId: String,
        token: String,
        ip: String,
        port: UInt16,
        pinnedFingerprint: String,
        onChunkSent: @escaping @Sendable (UInt64) -> Void
    ) async throws -> HttpResponse {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw TransferClientError.unreachable
        }
        let tlsOptions = NWProtocolTLS.Options()
        if let secId = sec_identity_create(identity.secIdentity) {
            sec_protocol_options_set_local_identity(tlsOptions.securityProtocolOptions, secId)
            sec_protocol_options_set_challenge_block(tlsOptions.securityProtocolOptions, { _, completion in
                completion(secId)
            }, queue)
        }
        sec_protocol_options_set_min_tls_protocol_version(tlsOptions.securityProtocolOptions, .TLSv12)

        final class CertCapture: @unchecked Sendable {
            var mismatch = false
        }
        let capture = CertCapture()
        let expectedUpper = pinnedFingerprint.uppercased()

        sec_protocol_options_set_verify_block(tlsOptions.securityProtocolOptions, { _, trust, completion in
            let secTrust = sec_trust_copy_ref(trust).takeRetainedValue()
            if let chain = SecTrustCopyCertificateChain(secTrust) as? [SecCertificate], let leaf = chain.first {
                let fp = DeviceIdentityStore.sha256Fingerprint(of: leaf)
                let ok = HexCodec.secretEquals(fp, expectedUpper)
                capture.mismatch = !ok
                completion(ok)
                return
            }
            capture.mismatch = true
            completion(false)
        }, queue)

        let params = NWParameters(tls: tlsOptions, tcp: NWProtocolTCP.Options())
        let connection = NWConnection(host: NWEndpoint.Host(ip), port: nwPort, using: params)

        let encSid = HttpRequest.encodeQueryComponent(sessionId)
        let encFid = HttpRequest.encodeQueryComponent(fileId)
        let encTok = HttpRequest.encodeQueryComponent(token)
        let hostHeader = Self.formatHostHeader(ip: ip, port: port)
        let header = "POST \(CircleDropProtocol.pathUpload)?fileId=\(encFid)&sessionId=\(encSid)&token=\(encTok) HTTP/1.1\r\nHost: \(hostHeader)\r\nContent-Type: application/octet-stream\r\nContent-Length: \(fileSize)\r\nConnection: close\r\n\r\n"
        let headerData = Data(header.utf8)
        let handle = try FileHandle(forReadingFrom: fileURL)

        final class CancelBox: @unchecked Sendable {
            private let lock = NSLock()
            private var cancelled = false
            private var onCancel: (@Sendable () -> Void)?

            var isCancelled: Bool {
                lock.lock()
                defer { lock.unlock() }
                return cancelled
            }

            func setHandler(_ block: @escaping @Sendable () -> Void) {
                lock.lock()
                let already = cancelled
                onCancel = block
                lock.unlock()
                if already { block() }
            }

            func cancel() {
                lock.lock()
                cancelled = true
                let cb = onCancel
                onCancel = nil
                lock.unlock()
                cb?()
            }
        }
        let cancelBox = CancelBox()

        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                final class Once: @unchecked Sendable {
                    private let lock = NSLock()
                    private var done = false
                    func run(_ block: () -> Void) {
                        lock.lock()
                        defer { lock.unlock() }
                        guard !done else { return }
                        done = true
                        block()
                    }
                }
                let once = Once()

                final class Watchdog: @unchecked Sendable {
                    private let lock = NSLock()
                    private var workItem: DispatchWorkItem?
                    func arm(on queue: DispatchQueue, seconds: TimeInterval, onTimeout: @escaping @Sendable () -> Void) {
                        lock.lock()
                        workItem?.cancel()
                        let item = DispatchWorkItem(block: onTimeout)
                        workItem = item
                        lock.unlock()
                        queue.asyncAfter(deadline: .now() + seconds, execute: item)
                    }
                    func cancel() {
                        lock.lock()
                        workItem?.cancel()
                        workItem = nil
                        lock.unlock()
                    }
                }
                let watchdog = Watchdog()

                @Sendable func finish(_ result: Result<HttpResponse, Error>) {
                    once.run {
                        watchdog.cancel()
                        try? handle.close()
                        connection.cancel()
                        continuation.resume(with: result)
                    }
                }

                cancelBox.setHandler {
                    finish(.failure(TransferClientError.cancelled))
                }

                watchdog.arm(on: queue, seconds: 30) {
                    finish(.failure(TransferClientError.unreachable))
                }

                @Sendable func readResponse(accumulated: Data) {
                    connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, isComplete, error in
                        var next = accumulated
                        if let data { next.append(data) }
                        if HttpResponse.isCompleteMessage(next) || isComplete || error != nil {
                            if capture.mismatch {
                                finish(.failure(TransferClientError.fingerprintMismatch))
                            } else if let parsed = HttpResponse.parse(next) {
                                finish(.success(parsed))
                            } else {
                                finish(.failure(TransferClientError.unreachable))
                            }
                        } else {
                            readResponse(accumulated: next)
                        }
                    }
                }

                @Sendable func sendNextChunk(sentSoFar: UInt64) {
                    if cancelBox.isCancelled {
                        finish(.failure(TransferClientError.cancelled))
                        return
                    }
                    let chunk = (try? handle.read(upToCount: 65536)) ?? Data()
                    if chunk.isEmpty {
                        watchdog.arm(on: queue, seconds: 30) {
                            finish(.failure(TransferClientError.unreachable))
                        }
                        readResponse(accumulated: Data())
                        return
                    }
                    let nextSent = sentSoFar + UInt64(chunk.count)
                    connection.send(content: chunk, completion: .contentProcessed { err in
                        if cancelBox.isCancelled {
                            finish(.failure(TransferClientError.cancelled))
                        } else if err != nil {
                            finish(.failure(TransferClientError.unreachable))
                        } else {
                            watchdog.arm(on: self.queue, seconds: 30) {
                                finish(.failure(TransferClientError.unreachable))
                            }
                            onChunkSent(nextSent)
                            sendNextChunk(sentSoFar: nextSent)
                        }
                    })
                }

                connection.stateUpdateHandler = { state in
                    switch state {
                    case .ready:
                        connection.send(content: headerData, completion: .contentProcessed { err in
                            if cancelBox.isCancelled {
                                finish(.failure(TransferClientError.cancelled))
                            } else if err != nil {
                                finish(.failure(TransferClientError.unreachable))
                            } else {
                                sendNextChunk(sentSoFar: 0)
                            }
                        })
                    case .failed:
                        finish(.failure(capture.mismatch ? TransferClientError.fingerprintMismatch : TransferClientError.unreachable))
                    default:
                        break
                    }
                }
                connection.start(queue: queue)
            }
        } onCancel: {
            cancelBox.cancel()
        }
    }

    private func mapStatusError(_ resp: HttpResponse) -> TransferClientError {
        let msg = String(data: resp.body, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        switch resp.status {
        case 401: return .invalidPin
        case 403: return .blockedByReceiver
        case 409: return .busy
        case 429: return .rateLimited
        default: return .rejected(msg.isEmpty ? "Request failed (\(resp.status))." : msg)
        }
    }
}
