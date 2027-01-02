import Foundation

/// Mirrors `src/clipboard.rs` security invariants:
/// - Mutual TLS trusted fingerprint required (no PIN fallback)
/// - Blocked fingerprints rejected with 403
/// - Rate limited to 10 requests per 60s per source IP
/// - 64 KB UTF-8 limit checked before processing
public final class ClipboardPolicy: @unchecked Sendable {
    public static let maxBytes = 64 * 1024
    public static let rateLimitMax = 10
    public static let rateLimitWindow: TimeInterval = 60

    private let lock = NSLock()
    private var buckets: [String: [Date]] = [:]

    public init() {}

    public func allow(sourceIP: String, now: Date = Date()) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let cutoff = now.addingTimeInterval(-Self.rateLimitWindow)
        var timestamps = (buckets[sourceIP] ?? []).filter { $0 >= cutoff }
        guard timestamps.count < Self.rateLimitMax else {
            buckets[sourceIP] = timestamps
            return false
        }
        timestamps.append(now)
        buckets[sourceIP] = timestamps
        return true
    }

    public static func validateBytes(_ body: Data) -> Result<String, HttpResponse> {
        if body.count > maxBytes {
            return .failure(.text(413, "Payload Too Large", "Clipboard text is too large (max 64 KB)."))
        }
        guard let text = String(data: body, encoding: .utf8) else {
            return .failure(.text(400, "Bad Request", "Clipboard must be valid UTF-8 text."))
        }
        if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return .failure(.text(400, "Bad Request", "Nothing copied."))
        }
        return .success(text)
    }

    public func authorizeAndParse(
        sourceIP: String,
        clientFingerprint: String?,
        body: Data,
        isBlocked: (String) -> Bool,
        trustedAlias: (String) -> String?,
        now: Date = Date()
    ) -> Result<(alias: String, text: String), HttpResponse> {
        guard let fp = clientFingerprint?.trimmingCharacters(in: .whitespacesAndNewlines), !fp.isEmpty else {
            return .failure(.text(401, "Unauthorized", "Pair securely to send clipboard."))
        }
        if isBlocked(fp) {
            return .failure(.text(403, "Forbidden", "Device is blocked. Pair again to send."))
        }
        guard let alias = trustedAlias(fp) else {
            return .failure(.text(403, "Forbidden", "Pair securely to send clipboard."))
        }
        guard allow(sourceIP: sourceIP, now: now) else {
            return .failure(.text(429, "Too Many Requests", "Too many clipboard sends. Wait a minute and try again."))
        }
        switch Self.validateBytes(body) {
        case .success(let text):
            let cleanAlias = alias.trimmingCharacters(in: .whitespacesAndNewlines)
            return .success((cleanAlias.isEmpty ? "Device" : cleanAlias, text))
        case .failure(let err):
            return .failure(err)
        }
    }
}
