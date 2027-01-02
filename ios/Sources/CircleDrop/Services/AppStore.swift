import CircleDropCore
import Foundation
import Security
#if canImport(UIKit)
import UIKit
#endif

public struct PersistedAppState: Codable, Sendable {
    public var deviceName: String
    public var receiveEnabled: Bool
    public var pairedDevices: [PairedDevice]
    public var trustedSenders: [TrustedSender]
    public var blockedFingerprints: [String]
    public var history: [HistoryEntry]

    public static func makeDefault() -> PersistedAppState {
        #if canImport(UIKit)
        let defaultName = MainActor.assumeIsolated { UIDevice.current.name }
        #else
        let defaultName = "iPhone"
        #endif
        return PersistedAppState(
            deviceName: defaultName.isEmpty ? "iPhone" : defaultName,
            receiveEnabled: true,
            pairedDevices: [],
            trustedSenders: [],
            blockedFingerprints: [],
            history: []
        )
    }
}

/// Thread-safe persistence for CircleDrop state (Application Support JSON + Keychain PIN).
public final class AppStore: @unchecked Sendable {
    public static let maxHistoryEntries = 100
    private static let pinService = "com.circledrop.ios.pin"
    private static let pinAccount = "pairing-pin"

    private let lock = NSLock()
    private let stateURL: URL
    public let receiveDirectory: URL
    private var state: PersistedAppState
    private var currentPin: String

    public init() {
        let fm = FileManager.default
        let appSupport = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? fm.temporaryDirectory
        let dir = appSupport.appendingPathComponent("CircleDrop", isDirectory: true)
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        self.stateURL = dir.appendingPathComponent("state.json")

        let docs = fm.urls(for: .documentDirectory, in: .userDomainMask).first
            ?? fm.temporaryDirectory
        let recvDir = docs.appendingPathComponent("CircleDrop", isDirectory: true)
        try? fm.createDirectory(at: recvDir, withIntermediateDirectories: true)
        self.receiveDirectory = recvDir

        // Clean any leftover staged media files from a previous interrupted send.
        let stagingDir = fm.temporaryDirectory.appendingPathComponent("CircleDropSend", isDirectory: true)
        try? fm.removeItem(at: stagingDir)

        if let data = try? Data(contentsOf: stateURL),
           let decoded = try? JSONDecoder().decode(PersistedAppState.self, from: data) {
            self.state = decoded
        } else {
            self.state = PersistedAppState.makeDefault()
        }

        if let storedPin = Self.loadPinFromKeychain(), storedPin.count == 6 {
            self.currentPin = storedPin
        } else {
            let fresh = Self.generateSixDigitPin()
            Self.savePinToKeychain(fresh)
            self.currentPin = fresh
        }
    }

    public func snapshot() -> PersistedAppState {
        lock.lock()
        defer { lock.unlock() }
        return state
    }

    public func pin() -> String {
        lock.lock()
        defer { lock.unlock() }
        return currentPin
    }

    @discardableResult
    public func regeneratePin() -> String {
        lock.lock()
        let fresh = Self.generateSixDigitPin()
        currentPin = fresh
        lock.unlock()
        Self.savePinToKeychain(fresh)
        return fresh
    }

    public func setDeviceName(_ raw: String) {
        let clean = PairingCrypto.normalizeAlias(raw)
        mutate { $0.deviceName = clean }
    }

    public func setReceiveEnabled(_ enabled: Bool) {
        mutate { $0.receiveEnabled = enabled }
    }

    public func upsertPairedDevice(_ device: PairedDevice) {
        mutate { s in
            s.blockedFingerprints.removeAll { $0.caseInsensitiveCompare(device.fingerprint) == .orderedSame }
            if let idx = s.pairedDevices.firstIndex(where: { $0.fingerprint.caseInsensitiveCompare(device.fingerprint) == .orderedSame }) {
                s.pairedDevices[idx] = device
            } else {
                s.pairedDevices.insert(device, at: 0)
            }
            if !s.trustedSenders.contains(where: { $0.fingerprint.caseInsensitiveCompare(device.fingerprint) == .orderedSame }) {
                s.trustedSenders.append(TrustedSender(fingerprint: device.fingerprint, alias: device.alias, kind: device.kind))
            }
        }
    }

    public func trustSender(fingerprint: String, alias: String) {
        let fp = fingerprint.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        let cleanAlias = PairingCrypto.normalizeAlias(alias)
        mutate { s in
            s.blockedFingerprints.removeAll { $0.caseInsensitiveCompare(fp) == .orderedSame }
            if let idx = s.trustedSenders.firstIndex(where: { $0.fingerprint.caseInsensitiveCompare(fp) == .orderedSame }) {
                s.trustedSenders[idx].alias = cleanAlias
            } else {
                s.trustedSenders.append(TrustedSender(fingerprint: fp, alias: cleanAlias))
            }
        }
    }

    public func forgetPairedDevice(fingerprint: String) {
        mutate { s in
            s.pairedDevices.removeAll { $0.fingerprint.caseInsensitiveCompare(fingerprint) == .orderedSame }
        }
    }

    public func forgetTrustedSender(fingerprint: String) {
        let fp = fingerprint.uppercased()
        mutate { s in
            s.trustedSenders.removeAll { $0.fingerprint.caseInsensitiveCompare(fp) == .orderedSame }
            s.pairedDevices.removeAll { $0.fingerprint.caseInsensitiveCompare(fp) == .orderedSame }
            if !s.blockedFingerprints.contains(where: { $0.caseInsensitiveCompare(fp) == .orderedSame }) {
                s.blockedFingerprints.append(fp)
            }
        }
        _ = regeneratePin()
    }

    public func isBlockedSender(_ fingerprint: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return state.blockedFingerprints.contains { $0.caseInsensitiveCompare(fingerprint) == .orderedSame }
    }

    public func trustedSenderAlias(for fingerprint: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return state.trustedSenders.first { $0.fingerprint.caseInsensitiveCompare(fingerprint) == .orderedSame }?.alias
    }

    public func appendHistory(_ entry: HistoryEntry) {
        mutate { s in
            s.history.insert(entry, at: 0)
            if s.history.count > Self.maxHistoryEntries {
                s.history = Array(s.history.prefix(Self.maxHistoryEntries))
            }
        }
    }

    private func mutate(_ block: (inout PersistedAppState) -> Void) {
        lock.lock()
        block(&state)
        let copy = state
        lock.unlock()
        if let data = try? JSONEncoder().encode(copy) {
            try? data.write(to: stateURL, options: .atomic)
        }
    }

    private static func generateSixDigitPin() -> String {
        String(format: "%06d", Int.random(in: 0...999_999))
    }

    private static func loadPinFromKeychain() -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: pinService,
            kSecAttrAccount as String: pinAccount,
            kSecReturnData as String: true,
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data,
              let pin = String(data: data, encoding: .utf8) else {
            return nil
        }
        return pin
    }

    private static func savePinToKeychain(_ pin: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: pinService,
            kSecAttrAccount as String: pinAccount,
        ]
        SecItemDelete(query as CFDictionary)
        var add = query
        add[kSecValueData as String] = Data(pin.utf8)
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(add as CFDictionary, nil)
    }
}
