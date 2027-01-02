import Foundation
#if canImport(CryptoKit)
import CryptoKit

/// Pure-Swift ASN.1 DER builder for self-signed ECDSA P-256 X.509 v3 certificates.
/// Mirrors `android/core/.../X509DerBuilder.kt` so zero third-party crypto dependencies are needed.
public enum X509DerBuilder {
    private static let oidEcdsaWithSha256: [UInt8] = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02]
    private static let oidEcPublicKey: [UInt8] = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01]
    private static let oidPrime256v1: [UInt8] = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07]
    private static let oidCommonName: [UInt8] = [0x55, 0x04, 0x03]
    private static let oidBasicConstraints: [UInt8] = [0x55, 0x1D, 0x13]
    private static let oidKeyUsage: [UInt8] = [0x55, 0x1D, 0x0F]
    private static let oidExtKeyUsage: [UInt8] = [0x55, 0x1D, 0x25]
    private static let oidServerAuth: [UInt8] = [0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01]
    private static let oidClientAuth: [UInt8] = [0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02]

    public static func buildSelfSignedCertificateDER(
        commonName: String,
        privateKey: P256.Signing.PrivateKey,
        notBefore: Date = Date().addingTimeInterval(-86_400),
        notAfter: Date = Date().addingTimeInterval(3650 * 86_400)
    ) throws -> Data {
        var serial = Data((0..<16).map { _ in UInt8.random(in: 0...255) })
        serial[0] &= 0x7F
        if serial.allSatisfy({ $0 == 0 }) {
            serial[15] = 1
        }

        let sigAlgId = seq([oid(oidEcdsaWithSha256)])
        let name = rdnCommonName(commonName)
        let validity = seq([derTime(notBefore), derTime(notAfter)])
        let version = tlv(0xA0, derInteger(Data([0x02])))
        let spki = subjectPublicKeyInfo(publicKey: privateKey.publicKey)

        let extensions = tlv(0xA3, seq([
            seq([oid(oidBasicConstraints), derBoolean(true), octetString(seq([]))]),
            seq([oid(oidKeyUsage), derBoolean(true), octetString(tlv(0x03, Data([0x07, 0x80])))]),
            seq([oid(oidExtKeyUsage), octetString(seq([oid(oidServerAuth), oid(oidClientAuth)]))]),
        ]))

        let tbs = seq([
            version,
            derInteger(serial),
            sigAlgId,
            name,
            validity,
            name,
            spki,
            extensions,
        ])

        let signature = try privateKey.signature(for: tbs)
        return seq([tbs, sigAlgId, bitString(signature.derRepresentation)])
    }

    public static func sha256FingerprintUpper(_ certDER: Data) -> String {
        let digest = SHA256.hash(data: certDER)
        return HexCodec.encodeUpper(Data(digest))
    }

    private static func subjectPublicKeyInfo(publicKey: P256.Signing.PublicKey) -> Data {
        let alg = seq([oid(oidEcPublicKey), oid(oidPrime256v1)])
        var uncompressed = Data([0x04])
        uncompressed.append(publicKey.rawRepresentation)
        return seq([alg, bitString(uncompressed)])
    }

    private static func rdnCommonName(_ cn: String) -> Data {
        seq([tlv(0x31, seq([oid(oidCommonName), tlv(0x0C, Data(cn.utf8))]))])
    }

    private static func derTime(_ date: Date) -> Data {
        let cal = Calendar(identifier: .gregorian)
        let utc = TimeZone(secondsFromGMT: 0)!
        let year = cal.dateComponents(in: utc, from: date).year ?? 2026
        let fmt = DateFormatter()
        fmt.calendar = cal
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.timeZone = utc
        if (1950...2049).contains(year) {
            fmt.dateFormat = "yyMMddHHmmss'Z'"
            return tlv(0x17, Data(fmt.string(from: date).utf8))
        } else {
            fmt.dateFormat = "yyyyMMddHHmmss'Z'"
            return tlv(0x18, Data(fmt.string(from: date).utf8))
        }
    }

    private static func derBoolean(_ value: Bool) -> Data {
        tlv(0x01, Data([value ? 0xFF : 0x00]))
    }

    private static func derInteger(_ positiveBytes: Data) -> Data {
        var bytes = positiveBytes
        while bytes.count > 1 && bytes.first == 0x00 {
            bytes.removeFirst()
        }
        if let first = bytes.first, (first & 0x80) != 0 {
            bytes.insert(0x00, at: 0)
        }
        return tlv(0x02, bytes)
    }

    private static func oid(_ bytes: [UInt8]) -> Data {
        tlv(0x06, Data(bytes))
    }

    private static func octetString(_ data: Data) -> Data {
        tlv(0x04, data)
    }

    private static func bitString(_ data: Data) -> Data {
        var payload = Data([0x00])
        payload.append(data)
        return tlv(0x03, payload)
    }

    private static func seq(_ items: [Data]) -> Data {
        var body = Data()
        for item in items {
            body.append(item)
        }
        return tlv(0x30, body)
    }

    private static func tlv(_ tag: UInt8, _ content: Data) -> Data {
        var out = Data([tag])
        let len = content.count
        if len < 0x80 {
            out.append(UInt8(len))
        } else {
            var tmp = len
            var lenBytes = [UInt8]()
            while tmp > 0 {
                lenBytes.append(UInt8(tmp & 0xFF))
                tmp >>= 8
            }
            out.append(0x80 | UInt8(lenBytes.count))
            for b in lenBytes.reversed() {
                out.append(b)
            }
        }
        out.append(content)
        return out
    }
}
#endif
