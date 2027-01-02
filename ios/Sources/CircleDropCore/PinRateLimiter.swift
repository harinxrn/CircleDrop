import Foundation

/// Per-IP PIN brute-force rate limiter matching Windows `src/transfer.rs` and Android `LocalSendServer.kt`:
/// 5 consecutive invalid PIN attempts lock out the source IP for 5 minutes (429 Too Many Requests).
public final class PinRateLimiter: @unchecked Sendable {
    public static let maxFailures = 5
    public static let lockoutDuration: TimeInterval = 300

    private struct Entry {
        var failures: Int = 0
        var lockedUntil: Date?
    }

    private let lock = NSLock()
    private var entries: [String: Entry] = [:]

    public init() {}

    public func isLocked(ip: String, now: Date = Date()) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let entry = entries[ip], let until = entry.lockedUntil else { return false }
        if now < until {
            return true
        }
        entries.removeValue(forKey: ip)
        return false
    }

    /// Records a failed PIN attempt; returns true if the IP is now locked out.
    @discardableResult
    public func recordFailure(ip: String, now: Date = Date()) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        var entry = entries[ip] ?? Entry()
        if let until = entry.lockedUntil, now >= until {
            entry = Entry()
        }
        entry.failures += 1
        if entry.failures >= Self.maxFailures {
            entry.lockedUntil = now.addingTimeInterval(Self.lockoutDuration)
            entries[ip] = entry
            return true
        }
        entries[ip] = entry
        return false
    }

    public func recordSuccess(ip: String) {
        lock.lock()
        defer { lock.unlock() }
        entries.removeValue(forKey: ip)
    }
}
