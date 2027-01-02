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

        // Query all Keychain identities without kSecAttrLabel filter (iOS Keychain joins
        // kSecClassKey + kSecClassCertificate by public key hash and often fails when filtered by label).
        let idQuery: [String: Any] = [
            kSecClass as String: kSecClassIdentity,
            kSecMatchLimit as String: kSecMatchLimitAll,
            kSecReturnRef as String: true,
        ]
        var idItems: CFTypeRef?
        let status = SecItemCopyMatching(idQuery as CFDictionary, &idItems)
        if status == errSecSuccess, let identities = idItems as? [SecIdentity] {
            for identity in identities {
                var secCert: SecCertificate?
                if SecIdentityCopyCertificate(identity, &secCert) == errSecSuccess,
                   let secCert,
                   (SecCertificateCopyData(secCert) as Data) == certDER {
                    return DeviceIdentity(
                        certificateDER: certDER,
                        secIdentity: identity,
                        fingerprint: X509DerBuilder.sha256FingerprintUpper(certDER)
                    )
                }
            }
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

        // Clean any stale items before storing fresh key + certificate pair.
        SecItemDelete([kSecClass as String: kSecClassKey, kSecAttrApplicationTag as String: Data(keyTag.utf8)] as CFDictionary)
        SecItemDelete([kSecClass as String: kSecClassKey, kSecAttrLabel as String: certLabel] as CFDictionary)
        SecItemDelete([kSecClass as String: kSecClassCertificate, kSecAttrLabel as String: certLabel] as CFDictionary)

        let addKey: [String: Any] = [
            kSecClass as String: kSecClassKey,
            kSecValueRef as String: secKey,
            kSecAttrLabel as String: certLabel,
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
