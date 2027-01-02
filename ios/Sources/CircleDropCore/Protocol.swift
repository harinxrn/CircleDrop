import Foundation

public enum CircleDropProtocol {
    public static let defaultPort: UInt16 = 53317
    public static let multicastGroup = "224.0.0.167"
    public static let protocolVersion = "2.0"
    public static let pairCapV1: UInt8 = 1
    public static let clipboardCapV1: UInt8 = 1
    public static let deviceModel = "iPhone"
    public static let deviceType = "mobile"
    public static let protocolName = "https"
    public static let downloadEnabled = false

    public static let pathRegister = "/api/localsend/v2/register"
    public static let pathInfo = "/api/localsend/v2/info"
    public static let pathPrepareUpload = "/api/localsend/v2/prepare-upload"
    public static let pathUpload = "/api/localsend/v2/upload"
    public static let pathCancel = "/api/localsend/v2/cancel"

    public static let pathPairStart = "/api/circledrop/v1/pair/start"
    public static let pathPairReveal = "/api/circledrop/v1/pair/reveal"
    public static let pathPairConfirm = "/api/circledrop/v1/pair/confirm"
    public static let pathPairStatus = "/api/circledrop/v1/pair/status"
    public static let pathClipboard = "/api/circledrop/v1/clipboard"
}

public struct MulticastAnnouncement: Codable, Sendable, Equatable {
    public let alias: String
    public let version: String
    public let deviceModel: String?
    public let deviceType: String?
    public let fingerprint: String
    public let port: UInt16
    public let `protocol`: String
    public let download: Bool
    public let announce: Bool
    public let cdPair: UInt8?
    public let cdClipboard: UInt8?

    public init(
        alias: String,
        version: String = CircleDropProtocol.protocolVersion,
        deviceModel: String? = CircleDropProtocol.deviceModel,
        deviceType: String? = CircleDropProtocol.deviceType,
        fingerprint: String,
        port: UInt16 = CircleDropProtocol.defaultPort,
        protocolName: String = CircleDropProtocol.protocolName,
        download: Bool = CircleDropProtocol.downloadEnabled,
        announce: Bool,
        cdPair: UInt8? = CircleDropProtocol.pairCapV1,
        cdClipboard: UInt8? = CircleDropProtocol.clipboardCapV1
    ) {
        self.alias = alias
        self.version = version
        self.deviceModel = deviceModel
        self.deviceType = deviceType
        self.fingerprint = fingerprint
        self.port = port
        self.protocol = protocolName
        self.download = download
        self.announce = announce
        self.cdPair = cdPair
        self.cdClipboard = cdClipboard
    }
}

public struct RegisterRequest: Codable, Sendable, Equatable {
    public let alias: String
    public let version: String
    public let deviceModel: String?
    public let deviceType: String?
    public let fingerprint: String
    public let port: UInt16
    public let `protocol`: String
    public let download: Bool
    public let cdPair: UInt8?
    public let cdClipboard: UInt8?

    public init(
        alias: String,
        fingerprint: String,
        port: UInt16 = CircleDropProtocol.defaultPort,
        deviceModel: String? = CircleDropProtocol.deviceModel,
        deviceType: String? = CircleDropProtocol.deviceType,
        cdPair: UInt8? = nil,
        cdClipboard: UInt8? = nil
    ) {
        self.alias = alias
        self.version = CircleDropProtocol.protocolVersion
        self.deviceModel = deviceModel
        self.deviceType = deviceType
        self.fingerprint = fingerprint
        self.port = port
        self.protocol = CircleDropProtocol.protocolName
        self.download = CircleDropProtocol.downloadEnabled
        self.cdPair = cdPair
        self.cdClipboard = cdClipboard
    }
}

public struct InfoResponse: Codable, Sendable, Equatable {
    public let alias: String
    public let version: String
    public let deviceModel: String?
    public let deviceType: String?
    public let fingerprint: String
    public let download: Bool
    public let cdPair: UInt8?
    public let cdClipboard: UInt8?

    public init(
        alias: String,
        fingerprint: String,
        deviceModel: String? = CircleDropProtocol.deviceModel,
        deviceType: String? = CircleDropProtocol.deviceType,
        download: Bool = CircleDropProtocol.downloadEnabled,
        cdPair: UInt8? = CircleDropProtocol.pairCapV1,
        cdClipboard: UInt8? = CircleDropProtocol.clipboardCapV1
    ) {
        self.alias = alias
        self.version = CircleDropProtocol.protocolVersion
        self.deviceModel = deviceModel
        self.deviceType = deviceType
        self.fingerprint = fingerprint
        self.download = download
        self.cdPair = cdPair
        self.cdClipboard = cdClipboard
    }
}

public struct SenderInfoPayload: Codable, Sendable, Equatable {
    public let alias: String
    public let version: String
    public let deviceModel: String?
    public let deviceType: String?
    public let fingerprint: String?
    public let port: UInt16?
    public let `protocol`: String?
    public let download: Bool?

    public init(
        alias: String,
        fingerprint: String,
        port: UInt16 = CircleDropProtocol.defaultPort,
        deviceModel: String = CircleDropProtocol.deviceModel,
        deviceType: String = CircleDropProtocol.deviceType
    ) {
        self.alias = alias
        self.version = CircleDropProtocol.protocolVersion
        self.deviceModel = deviceModel
        self.deviceType = deviceType
        self.fingerprint = fingerprint
        self.port = port
        self.protocol = CircleDropProtocol.protocolName
        self.download = CircleDropProtocol.downloadEnabled
    }
}

public struct FileMetadataPayload: Codable, Sendable, Equatable {
    public let id: String
    public let fileName: String
    public let size: UInt64
    public let fileType: String
    public let sha256: String?

    public init(id: String, fileName: String, size: UInt64, fileType: String, sha256: String? = nil) {
        self.id = id
        self.fileName = fileName
        self.size = size
        self.fileType = fileType
        self.sha256 = sha256
    }
}

public struct PrepareUploadRequest: Codable, Sendable, Equatable {
    public let info: SenderInfoPayload
    public let files: [String: FileMetadataPayload]

    public init(info: SenderInfoPayload, files: [String: FileMetadataPayload]) {
        self.info = info
        self.files = files
    }
}

public struct PrepareUploadResponse: Codable, Sendable, Equatable {
    public let sessionId: String
    public let files: [String: String]

    public init(sessionId: String, files: [String: String]) {
        self.sessionId = sessionId
        self.files = files
    }
}

// MARK: - Hex & Constant-Time Utilities

public enum HexCodec {
    private static let upperAlphabet = Array("0123456789ABCDEF".utf8)
    private static let lowerAlphabet = Array("0123456789abcdef".utf8)

    public static func encodeUpper(_ data: Data) -> String {
        encode(data, alphabet: upperAlphabet)
    }

    public static func encodeLower(_ data: Data) -> String {
        encode(data, alphabet: lowerAlphabet)
    }

    private static func encode(_ data: Data, alphabet: [UInt8]) -> String {
        var out = [UInt8]()
        out.reserveCapacity(data.count * 2)
        for byte in data {
            out.append(alphabet[Int(byte >> 4)])
            out.append(alphabet[Int(byte & 0x0F)])
        }
        return String(decoding: out, as: UTF8.self)
    }

    /// Parses a 64-character hex SHA-256 string (case-insensitive, no separators).
    public static func parseSha256(_ hex: String) -> Data? {
        let bytes = Array(hex.trimmingCharacters(in: .whitespacesAndNewlines).utf8)
        guard bytes.count == 64 else { return nil }
        var out = Data(capacity: 32)
        for i in 0..<32 {
            guard let hi = hexVal(bytes[i * 2]), let lo = hexVal(bytes[i * 2 + 1]) else {
                return nil
            }
            out.append((hi << 4) | lo)
        }
        return out
    }

    public static func shortFingerprint(_ fullHex: String) -> String {
        let clean = fullHex.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        return String(clean.prefix(8))
    }

    public static func secretEquals(_ a: String, _ b: String) -> Bool {
        let ab = Array(a.utf8)
        let bb = Array(b.utf8)
        var diff = ab.count ^ bb.count
        let maxLen = max(ab.count, bb.count)
        for i in 0..<maxLen {
            let x: UInt8 = i < ab.count ? ab[i] : 0
            let y: UInt8 = i < bb.count ? bb[i] : 0
            diff |= Int(x ^ y)
        }
        return diff == 0
    }

    public static func digestEquals(_ a: Data, _ b: Data) -> Bool {
        guard a.count == b.count else { return false }
        var diff: UInt8 = 0
        for (x, y) in zip(a, b) {
            diff |= x ^ y
        }
        return diff == 0
    }

    private static func hexVal(_ byte: UInt8) -> UInt8? {
        switch byte {
        case UInt8(ascii: "0")...UInt8(ascii: "9"): return byte - UInt8(ascii: "0")
        case UInt8(ascii: "a")...UInt8(ascii: "f"): return byte - UInt8(ascii: "a") + 10
        case UInt8(ascii: "A")...UInt8(ascii: "F"): return byte - UInt8(ascii: "A") + 10
        default: return nil
        }
    }
}
