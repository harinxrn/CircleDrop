import CircleDropCore
import CryptoKit
import Foundation
import Security

public struct DeviceIdentity: @unchecked Sendable {
    public let certificateDER: Data
    public let secIdentity: SecIdentity
    public let fingerprint: String

    public init(certificateDER: Data, secIdentity: SecIdentity, fingerprint: String) {
        self.certificateDER = certificateDER
        self.secIdentity = secIdentity
        self.fingerprint = fingerprint
    }
}

/// Manages a persistent self-signed ECDSA P-256 device identity in the iOS Keychain.
public enum DeviceIdentityStore {
    private static let keyTag = "com.circledrop.ios.tls.identity.p256.key"
    private static let certLabel = "com.circledrop.ios.tls.identity.p256.cert"
    private static let rawKeyAccount = "com.circledrop.ios.tls.identity.p256.raw"
    private static let service = "com.circledrop.ios"

    public static func loadOrCreate(commonName: String) throws -> DeviceIdentity {
        if let existing = try? loadExisting() {
            return existing
        }
        return try generateAndPersist(commonName: commonName)
    }

    private static func loadExisting() throws -> DeviceIdentity {
        let certQuery: [String: Any] = [
            kSecClass as String: kSecClassCertificate,
            kSecAttrLabel as String: certLabel,
            kSecReturnData as String: true,
        ]
        var certItem: CFTypeRef?
        guard SecItemCopyMatching(certQuery as CFDictionary, &certItem) == errSecSuccess,
              let certDER = certItem as? Data else {
            throw IdentityError.missingCertificate
        }

        let idQuery: [String: Any] = [
            kSecClass as String: kSecClassIdentity,
            kSecAttrLabel as String: certLabel,
            kSecReturnRef as String: true,
        ]
        var idItem: CFTypeRef?
        if SecItemCopyMatching(idQuery as CFDictionary, &idItem) == errSecSuccess,
           let raw = idItem, CFGetTypeID(raw) == SecIdentityGetTypeID() {
            let identity = unsafeBitCast(raw, to: SecIdentity.self)
            return DeviceIdentity(
                certificateDER: certDER,
                secIdentity: identity,
                fingerprint: X509DerBuilder.sha256FingerprintUpper(certDER)
            )
        }
        throw IdentityError.missingIdentity
    }

    private static func generateAndPersist(commonName: String) throws -> DeviceIdentity {
        let p256Key = P256.Signing.PrivateKey()
        let certDER = try X509DerBuilder.buildSelfSignedCertificateDER(
            commonName: commonName,
            privateKey: p256Key
        )

        // Import P-256 private key (X9.63: 0x04 || X || Y || D) into Security framework.
        let secKeyAttrs: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
            kSecAttrKeySizeInBits as String: 256,
        ]
        var cfError: Unmanaged<CFError>?
        guard let secKey = SecKeyCreateWithData(p256Key.x963Representation as CFData, secKeyAttrs as CFDictionary, &cfError) else {
            throw IdentityError.keyImportFailed(cfError?.takeRetainedValue().localizedDescription ?? "unknown")
        }

        guard let secCert = SecCertificateCreateWithData(nil, certDER as CFData) else {
            throw IdentityError.certificateCreationFailed
        }

        // Remove any stale items before inserting fresh identity pair.
        SecItemDelete([kSecClass as String: kSecClassKey, kSecAttrApplicationTag as String: Data(keyTag.utf8)] as CFDictionary)
        SecItemDelete([kSecClass as String: kSecClassCertificate, kSecAttrLabel as String: certLabel] as CFDictionary)

        let addKey: [String: Any] = [
            kSecClass as String: kSecClassKey,
            kSecValueRef as String: secKey,
            kSecAttrApplicationTag as String: Data(keyTag.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let keyStatus = SecItemAdd(addKey as CFDictionary, nil)
        guard keyStatus == errSecSuccess || keyStatus == errSecDuplicateItem else {
            throw IdentityError.keychainError(keyStatus)
        }

        let addCert: [String: Any] = [
            kSecClass as String: kSecClassCertificate,
            kSecValueRef as String: secCert,
            kSecAttrLabel as String: certLabel,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let certStatus = SecItemAdd(addCert as CFDictionary, nil)
        guard certStatus == errSecSuccess || certStatus == errSecDuplicateItem else {
            throw IdentityError.keychainError(certStatus)
        }

        // Persist raw key backup only if needed for diagnostics? No — Keychain holds SecKey directly.
        _ = rawKeyAccount
        _ = service

        return try loadExisting()
    }

    public static func sha256Fingerprint(of certificate: SecCertificate) -> String {
        let der = SecCertificateCopyData(certificate) as Data
        return X509DerBuilder.sha256FingerprintUpper(der)
    }

    public enum IdentityError: Error, LocalizedError {
        case missingCertificate
        case missingIdentity
        case keyImportFailed(String)
        case certificateCreationFailed
        case keychainError(OSStatus)

        public var errorDescription: String? {
            switch self {
            case .missingCertificate: return "Device certificate not found in Keychain."
            case .missingIdentity: return "Device TLS identity not found in Keychain."
            case .keyImportFailed(let m): return "Could not import ECDSA key: \(m)"
            case .certificateCreationFailed: return "Could not parse generated X.509 certificate."
            case .keychainError(let s): return "Keychain error (\(s))."
            }
        }
    }
}
