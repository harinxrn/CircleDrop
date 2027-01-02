import Foundation
#if canImport(CryptoKit)
import CryptoKit
#endif

public enum PairingCrypto {
    public static let domainTag = Data("CircleDrop-Pair-v1".utf8)
    public static let maxAliasLen = 32
    public static let revealTimeoutSec: TimeInterval = 5
    public static let pairTimeoutSec: TimeInterval = 60
    public static let terminalRetentionSec: TimeInterval = 60

    public static func normalizeAlias(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let capped = String(trimmed.prefix(maxAliasLen))
        return capped.isEmpty ? "Device" : capped
    }

    /// Canonical length-prefixed transcript encoding (byte-identical to Rust `src/pairing.rs` and Kotlin `PairingManager.kt`).
    public static func buildCanonicalTranscript(
        senderFingerprint: String,
        receiverFingerprint: String,
        senderNonceHex: String,
        receiverNonceHex: String,
        senderAlias: String,
        receiverAlias: String
    ) -> Data {
        var out = Data()
        out.reserveCapacity(320)
        out.append(domainTag)
        writeLengthPrefixed(&out, senderFingerprint.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())
        writeLengthPrefixed(&out, receiverFingerprint.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())
        writeLengthPrefixed(&out, senderNonceHex.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())
        writeLengthPrefixed(&out, receiverNonceHex.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())
        writeLengthPrefixed(&out, senderAlias)
        writeLengthPrefixed(&out, receiverAlias)
        return out
    }

    #if canImport(CryptoKit)
    public static func sha256HexUpper(_ data: Data) -> String {
        HexCodec.encodeUpper(Data(SHA256.hash(data: data)))
    }

    public static func deriveCompareCode(
        senderFingerprint: String,
        receiverFingerprint: String,
        senderNonceHex: String,
        receiverNonceHex: String,
        senderAlias: String,
        receiverAlias: String
    ) -> String {
        let transcript = buildCanonicalTranscript(
            senderFingerprint: senderFingerprint,
            receiverFingerprint: receiverFingerprint,
            senderNonceHex: senderNonceHex,
            receiverNonceHex: receiverNonceHex,
            senderAlias: senderAlias,
            receiverAlias: receiverAlias
        )
        let digest = Array(SHA256.hash(data: transcript))
        let u32BE = (UInt32(digest[0]) << 24)
            | (UInt32(digest[1]) << 16)
            | (UInt32(digest[2]) << 8)
            | UInt32(digest[3])
        return String(format: "%06u", u32BE % 1_000_000)
    }

    public static func makeCommitment(senderNonceBytes: Data) -> String {
        sha256HexUpper(senderNonceBytes)
    }
    #endif

    public static func formatCompareCode(_ code6: String) -> String {
        guard code6.count == 6 else { return code6 }
        return "\(code6.prefix(3))  \(code6.suffix(3))"
    }

    public static func randomHexUpper(byteCount: Int) -> String {
        let bytes = Data((0..<byteCount).map { _ in UInt8.random(in: 0...255) })
        return HexCodec.encodeUpper(bytes)
    }

    private static func writeLengthPrefixed(_ out: inout Data, _ value: String) {
        let bytes = Data(value.utf8)
        var lenBE = UInt32(bytes.count).bigEndian
        withUnsafeBytes(of: &lenBE) { out.append(contentsOf: $0) }
        out.append(bytes)
    }
}

// MARK: - Pairing Wire Payloads

public struct PairStartRequest: Codable, Sendable {
    public let version: UInt8
    public let senderAlias: String
    public let senderCommit: String

    public init(version: UInt8 = CircleDropProtocol.pairCapV1, senderAlias: String, senderCommit: String) {
        self.version = version
        self.senderAlias = senderAlias
        self.senderCommit = senderCommit
    }
}

public struct PairStartResponse: Codable, Sendable {
    public let pairId: String
    public let receiverNonce: String
    public let receiverAlias: String
    public let expiresInSec: UInt64

    public init(pairId: String, receiverNonce: String, receiverAlias: String, expiresInSec: UInt64) {
        self.pairId = pairId
        self.receiverNonce = receiverNonce
        self.receiverAlias = receiverAlias
        self.expiresInSec = expiresInSec
    }
}

public struct PairRevealRequest: Codable, Sendable {
    public let pairId: String
    public let senderNonce: String

    public init(pairId: String, senderNonce: String) {
        self.pairId = pairId
        self.senderNonce = senderNonce
    }
}

public struct PairConfirmRequest: Codable, Sendable {
    public let pairId: String
    public let action: String

    public init(pairId: String, action: String) {
        self.pairId = pairId
        self.action = action
    }
}

public struct PairStatusResponse: Codable, Sendable {
    public let status: String
    public let expiresInSec: UInt64

    public init(status: String, expiresInSec: UInt64) {
        self.status = status
        self.expiresInSec = expiresInSec
    }
}

public struct PendingPairRequest: Sendable, Equatable, Identifiable {
    public var id: String { pairId }
    public let pairId: String
    public let senderFingerprint: String
    public let senderAlias: String
    public let compareCode: String
    public let expiresAt: Date

    public init(pairId: String, senderFingerprint: String, senderAlias: String, compareCode: String, expiresAt: Date) {
        self.pairId = pairId
        self.senderFingerprint = senderFingerprint
        self.senderAlias = senderAlias
        self.compareCode = compareCode
        self.expiresAt = expiresAt
    }
}

#if canImport(CryptoKit)
/// Thread-safe receiver-side commit-reveal pairing state machine.
public final class PairingSessionManager: @unchecked Sendable {
    private enum SessionState: String {
        case awaitingReveal = "pending"
        case revealed = "revealed"
        case accepted = "accepted"
        case rejected = "rejected"
        case cancelled = "cancelled"
        case expired = "expired"

        var wireLabel: String {
            switch self {
            case .awaitingReveal, .revealed: return "pending"
            case .accepted: return "accepted"
            case .rejected: return "rejected"
            case .cancelled: return "cancelled"
            case .expired: return "expired"
            }
        }
    }

    private struct Session {
        let pairId: String
        let senderFingerprint: String
        let sourceIP: String
        let senderAlias: String
        let receiverAlias: String
        let senderCommit: Data
        let receiverNonceHex: String
        var state: SessionState
        var compareCode: String?
        var senderConfirmed: Bool
        var receiverAccepted: Bool
        var expiresAt: Date
    }

    private let lock = NSLock()
    private let receiverFingerprint: String
    private let aliasProvider: @Sendable () -> String
    private let onTrustRecorded: @Sendable (String, String) -> Void
    private let onPendingChanged: @Sendable (PendingPairRequest?) -> Void

    private var active: Session?
    private var finished: [String: Session] = [:]
    private var perIPStarts: [String: [Date]] = [:]
    private var globalStarts: [Date] = []

    public init(
        receiverFingerprint: String,
        aliasProvider: @escaping @Sendable () -> String,
        onTrustRecorded: @escaping @Sendable (String, String) -> Void,
        onPendingChanged: @escaping @Sendable (PendingPairRequest?) -> Void
    ) {
        self.receiverFingerprint = receiverFingerprint.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        self.aliasProvider = aliasProvider
        self.onTrustRecorded = onTrustRecorded
        self.onPendingChanged = onPendingChanged
    }

    public func handleStart(sourceIP: String, clientFingerprint: String?, body: Data, now: Date = Date()) -> HttpResponse {
        guard let senderFP = normalizeFP(clientFingerprint) else {
            return .text(401, "Unauthorized", "Client certificate required")
        }
        if HexCodec.secretEquals(senderFP, receiverFingerprint) {
            return .text(400, "Bad Request", "Cannot pair with self")
        }
        guard let req = try? JSONDecoder().decode(PairStartRequest.self, from: body) else {
            return .text(400, "Bad Request", "Invalid JSON")
        }
        guard req.version == CircleDropProtocol.pairCapV1 else {
            return .text(400, "Bad Request", "Unsupported pairing version")
        }
        guard let commit = HexCodec.parseSha256(req.senderCommit) else {
            return .text(400, "Bad Request", "Invalid commitment")
        }

        lock.lock()
        let expired = expireActiveLocked(now: now)
        pruneFinishedLocked(now: now)

        if active != nil {
            lock.unlock()
            if expired { onPendingChanged(nil) }
            return .text(409, "Conflict", "Another pairing request is already open.")
        }

        let cutoff = now.addingTimeInterval(-60)
        globalStarts.removeAll { $0 < cutoff }
        var ipBucket = (perIPStarts[sourceIP] ?? []).filter { $0 >= cutoff }
        if ipBucket.count >= 3 || globalStarts.count >= 10 {
            perIPStarts[sourceIP] = ipBucket
            lock.unlock()
            if expired { onPendingChanged(nil) }
            return .text(429, "Too Many Requests", "Too many pairing requests.")
        }
        ipBucket.append(now)
        perIPStarts[sourceIP] = ipBucket
        globalStarts.append(now)

        let pairId = PairingCrypto.randomHexUpper(byteCount: 16)
        let receiverNonce = PairingCrypto.randomHexUpper(byteCount: 32)
        let receiverAlias = PairingCrypto.normalizeAlias(aliasProvider())
        let senderAlias = PairingCrypto.normalizeAlias(req.senderAlias)

        active = Session(
            pairId: pairId,
            senderFingerprint: senderFP,
            sourceIP: sourceIP,
            senderAlias: senderAlias,
            receiverAlias: receiverAlias,
            senderCommit: commit,
            receiverNonceHex: receiverNonce,
            state: .awaitingReveal,
            compareCode: nil,
            senderConfirmed: false,
            receiverAccepted: false,
            expiresAt: now.addingTimeInterval(PairingCrypto.revealTimeoutSec)
        )
        lock.unlock()
        if expired { onPendingChanged(nil) }

        let resp = PairStartResponse(
            pairId: pairId,
            receiverNonce: receiverNonce,
            receiverAlias: receiverAlias,
            expiresInSec: UInt64(PairingCrypto.revealTimeoutSec)
        )
        return .json(200, "OK", resp)
    }

    public func handleReveal(sourceIP: String, clientFingerprint: String?, body: Data, now: Date = Date()) -> HttpResponse {
        guard let senderFP = normalizeFP(clientFingerprint) else {
            return .text(401, "Unauthorized", "Client certificate required")
        }
        guard let req = try? JSONDecoder().decode(PairRevealRequest.self, from: body) else {
            return .text(400, "Bad Request", "Invalid JSON")
        }
        guard let nonceBytes = HexCodec.parseSha256(req.senderNonce) else {
            return .text(400, "Bad Request", "Invalid nonce")
        }

        lock.lock()
        let expired = expireActiveLocked(now: now)
        pruneFinishedLocked(now: now)

        guard var s = active, HexCodec.secretEquals(s.pairId, req.pairId) else {
            let reply = finishedLookupReplyLocked(pairId: req.pairId, senderFP: senderFP, sourceIP: sourceIP)
            lock.unlock()
            if expired { onPendingChanged(nil) }
            return reply
        }
        guard matchesBinding(s, senderFP: senderFP, sourceIP: sourceIP) else {
            lock.unlock()
            return .text(403, "Forbidden", "Pairing session mismatch")
        }
        guard s.state == .awaitingReveal else {
            lock.unlock()
            return .text(409, "Conflict", "Reveal already processed")
        }

        let actualCommit = Data(SHA256.hash(data: nonceBytes))
        guard HexCodec.digestEquals(actualCommit, s.senderCommit) else {
            active = nil
            finishLocked(s, terminal: .rejected, now: now)
            lock.unlock()
            onPendingChanged(nil)
            return .text(400, "Bad Request", "Commitment mismatch")
        }

        let code = PairingCrypto.deriveCompareCode(
            senderFingerprint: s.senderFingerprint,
            receiverFingerprint: receiverFingerprint,
            senderNonceHex: req.senderNonce,
            receiverNonceHex: s.receiverNonceHex,
            senderAlias: s.senderAlias,
            receiverAlias: s.receiverAlias
        )
        s.compareCode = code
        s.state = .revealed
        s.expiresAt = now.addingTimeInterval(PairingCrypto.pairTimeoutSec)
        active = s

        let pending = PendingPairRequest(
            pairId: s.pairId,
            senderFingerprint: s.senderFingerprint,
            senderAlias: s.senderAlias,
            compareCode: code,
            expiresAt: s.expiresAt
        )
        lock.unlock()
        onPendingChanged(pending)

        return .json(200, "OK", PairStatusResponse(status: "pending", expiresInSec: UInt64(PairingCrypto.pairTimeoutSec)))
    }

    public func handleConfirm(sourceIP: String, clientFingerprint: String?, body: Data, now: Date = Date()) -> HttpResponse {
        guard let senderFP = normalizeFP(clientFingerprint) else {
            return .text(401, "Unauthorized", "Client certificate required")
        }
        guard let req = try? JSONDecoder().decode(PairConfirmRequest.self, from: body),
              req.action == "confirm" || req.action == "cancel" else {
            return .text(400, "Bad Request", "Invalid request")
        }

        lock.lock()
        let expired = expireActiveLocked(now: now)
        pruneFinishedLocked(now: now)

        guard var s = active, HexCodec.secretEquals(s.pairId, req.pairId) else {
            let reply = finishedLookupReplyLocked(pairId: req.pairId, senderFP: senderFP, sourceIP: sourceIP)
            lock.unlock()
            if expired { onPendingChanged(nil) }
            return reply
        }
        guard matchesBinding(s, senderFP: senderFP, sourceIP: sourceIP) else {
            lock.unlock()
            return .text(403, "Forbidden", "Pairing session mismatch")
        }

        if req.action == "cancel" {
            active = nil
            finishLocked(s, terminal: .cancelled, now: now)
            lock.unlock()
            onPendingChanged(nil)
            return .json(200, "OK", PairStatusResponse(status: "cancelled", expiresInSec: 0))
        }

        guard s.state == .revealed else {
            lock.unlock()
            return .text(409, "Conflict", "Reveal not yet verified")
        }

        s.senderConfirmed = true
        if s.receiverAccepted {
            active = nil
            finishLocked(s, terminal: .accepted, now: now)
            lock.unlock()
            onTrustRecorded(s.senderFingerprint, s.senderAlias)
            onPendingChanged(nil)
            return .json(200, "OK", PairStatusResponse(status: "accepted", expiresInSec: 0))
        }

        active = s
        let rem = UInt64(max(0, s.expiresAt.timeIntervalSince(now)))
        lock.unlock()
        return .json(200, "OK", PairStatusResponse(status: "pending", expiresInSec: rem))
    }

    public func handleStatus(sourceIP: String, clientFingerprint: String?, pairId: String?, now: Date = Date()) -> HttpResponse {
        guard let senderFP = normalizeFP(clientFingerprint) else {
            return .text(401, "Unauthorized", "Client certificate required")
        }
        guard let pairId, !pairId.isEmpty else {
            return .text(400, "Bad Request", "Missing pairId")
        }

        lock.lock()
        let expired = expireActiveLocked(now: now)
        pruneFinishedLocked(now: now)

        let session: Session?
        if let cur = active, HexCodec.secretEquals(cur.pairId, pairId) {
            session = cur
        } else {
            session = finished[pairId]
        }
        guard let s = session else {
            lock.unlock()
            if expired { onPendingChanged(nil) }
            return .text(404, "Not Found", "Pairing session not found")
        }
        guard matchesBinding(s, senderFP: senderFP, sourceIP: sourceIP) else {
            lock.unlock()
            return .text(403, "Forbidden", "Pairing session mismatch")
        }
        let rem = UInt64(max(0, s.expiresAt.timeIntervalSince(now)))
        let label = s.state.wireLabel
        lock.unlock()
        if expired { onPendingChanged(nil) }
        return .json(200, "OK", PairStatusResponse(status: label, expiresInSec: rem))
    }

    @discardableResult
    public func acceptPending(pairId: String, now: Date = Date()) -> Bool {
        lock.lock()
        _ = expireActiveLocked(now: now)
        guard var s = active, HexCodec.secretEquals(s.pairId, pairId), s.state == .revealed else {
            lock.unlock()
            onPendingChanged(nil)
            return false
        }
        s.receiverAccepted = true
        if s.senderConfirmed {
            active = nil
            finishLocked(s, terminal: .accepted, now: now)
            lock.unlock()
            onTrustRecorded(s.senderFingerprint, s.senderAlias)
            onPendingChanged(nil)
            return true
        }
        active = s
        lock.unlock()
        onPendingChanged(nil)
        return true
    }

    @discardableResult
    public func rejectPending(pairId: String, now: Date = Date()) -> Bool {
        lock.lock()
        _ = expireActiveLocked(now: now)
        guard let s = active, HexCodec.secretEquals(s.pairId, pairId) else {
            lock.unlock()
            onPendingChanged(nil)
            return false
        }
        active = nil
        finishLocked(s, terminal: .rejected, now: now)
        lock.unlock()
        onPendingChanged(nil)
        return true
    }

    private func normalizeFP(_ raw: String?) -> String? {
        guard let raw, HexCodec.parseSha256(raw) != nil else { return nil }
        return raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
    }

    private func matchesBinding(_ s: Session, senderFP: String, sourceIP: String) -> Bool {
        HexCodec.secretEquals(s.senderFingerprint, senderFP) && s.sourceIP == sourceIP
    }

    private func expireActiveLocked(now: Date) -> Bool {
        guard let s = active, now >= s.expiresAt else { return false }
        active = nil
        finishLocked(s, terminal: .expired, now: now)
        return true
    }

    private func finishLocked(_ session: Session, terminal: SessionState, now: Date) {
        var copy = session
        copy.state = terminal
        copy.expiresAt = now.addingTimeInterval(PairingCrypto.terminalRetentionSec)
        finished[copy.pairId] = copy
    }

    private func pruneFinishedLocked(now: Date) {
        finished = finished.filter { now < $0.value.expiresAt }
    }

    private func finishedLookupReplyLocked(pairId: String, senderFP: String, sourceIP: String) -> HttpResponse {
        guard let done = finished[pairId] else {
            return .text(404, "Not Found", "Pairing session not found")
        }
        if !matchesBinding(done, senderFP: senderFP, sourceIP: sourceIP) {
            return .text(403, "Forbidden", "Pairing session mismatch")
        }
        return .text(409, "Conflict", "Pairing session already finished")
    }
}
#endif
