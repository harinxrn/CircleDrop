import Foundation

public enum DeviceKind: String, Codable, Sendable {
    case laptop
    case tv
    case phone

    public static func infer(alias: String, deviceType: String? = nil, deviceModel: String? = nil) -> DeviceKind {
        let lower = "\(alias) \(deviceType ?? "") \(deviceModel ?? "")".lowercased()
        if lower.contains("tv") || lower.contains("television") || lower.contains("living room") {
            return .tv
        }
        if lower.contains("phone") || lower.contains("mobile") || lower.contains("iphone") || lower.contains("android") || lower.contains("pixel") || lower.contains("galaxy") {
            return .phone
        }
        return .laptop
    }
}

public struct PairedDevice: Codable, Sendable, Identifiable, Equatable {
    public var id: String { fingerprint }
    public let fingerprint: String
    public var alias: String
    public var lastIP: String
    public var port: UInt16
    public var kind: DeviceKind
    public var supportsClipboard: Bool
    public var trustMode: TrustMode
    public var pinFallback: String?

    public enum TrustMode: String, Codable, Sendable {
        case mutualTLS
        case pin
    }

    public init(
        fingerprint: String,
        alias: String,
        lastIP: String,
        port: UInt16 = CircleDropProtocol.defaultPort,
        kind: DeviceKind? = nil,
        supportsClipboard: Bool = true,
        trustMode: TrustMode = .mutualTLS,
        pinFallback: String? = nil
    ) {
        self.fingerprint = fingerprint.uppercased()
        self.alias = alias
        self.lastIP = lastIP
        self.port = port
        self.kind = kind ?? DeviceKind.infer(alias: alias)
        self.supportsClipboard = supportsClipboard
        self.trustMode = trustMode
        self.pinFallback = pinFallback
    }
}

public struct TrustedSender: Codable, Sendable, Identifiable, Equatable {
    public var id: String { fingerprint }
    public let fingerprint: String
    public var alias: String
    public var kind: DeviceKind

    public init(fingerprint: String, alias: String, kind: DeviceKind? = nil) {
        self.fingerprint = fingerprint.uppercased()
        self.alias = alias
        self.kind = kind ?? DeviceKind.infer(alias: alias)
    }
}

public struct DiscoveredPeer: Sendable, Identifiable, Equatable {
    public var id: String { fingerprint }
    public let fingerprint: String
    public let alias: String
    public let ip: String
    public let port: UInt16
    public let kind: DeviceKind
    public let supportsAcceptPair: Bool
    public let supportsClipboard: Bool
    public let lastSeen: Date

    public init(
        fingerprint: String,
        alias: String,
        ip: String,
        port: UInt16,
        kind: DeviceKind,
        supportsAcceptPair: Bool,
        supportsClipboard: Bool,
        lastSeen: Date = Date()
    ) {
        self.fingerprint = fingerprint.uppercased()
        self.alias = alias
        self.ip = ip
        self.port = port
        self.kind = kind
        self.supportsAcceptPair = supportsAcceptPair
        self.supportsClipboard = supportsClipboard
        self.lastSeen = lastSeen
    }
}

public enum TransferDirection: String, Codable, Sendable {
    case sent
    case received
}

public struct HistoryEntry: Codable, Sendable, Identifiable, Equatable {
    public let id: UUID
    public let direction: TransferDirection
    public let fileName: String
    public let peerAlias: String
    public let byteCount: UInt64
    public let timestamp: Date
    public let localRelativePath: String?

    public init(
        id: UUID = UUID(),
        direction: TransferDirection,
        fileName: String,
        peerAlias: String,
        byteCount: UInt64,
        timestamp: Date = Date(),
        localRelativePath: String? = nil
    ) {
        self.id = id
        self.direction = direction
        self.fileName = fileName
        self.peerAlias = peerAlias
        self.byteCount = byteCount
        self.timestamp = timestamp
        self.localRelativePath = localRelativePath
    }
}

public enum FileTransferItemState: Sendable, Equatable {
    case waiting
    case active(percent: Double)
    case done
    case failed(message: String)
}

public struct FileTransferItem: Sendable, Identifiable, Equatable {
    public let id: String
    public let fileName: String
    public let size: UInt64
    public let fileURL: URL?
    public var state: FileTransferItemState

    public init(id: String, fileName: String, size: UInt64, fileURL: URL? = nil, state: FileTransferItemState = .waiting) {
        self.id = id
        self.fileName = fileName
        self.size = size
        self.fileURL = fileURL
        self.state = state
    }
}

public struct ActiveTransferState: Sendable, Equatable {
    public enum Kind: Sendable, Equatable {
        case files
        case clipboard(preview: String)
    }

    public enum Phase: Sendable, Equatable {
        case sending
        case completed
        case failed(String)
        case cancelled
    }

    public let targetDeviceId: String
    public let targetAlias: String
    public let kind: Kind
    public var phase: Phase
    public var items: [FileTransferItem]
    public var bytesSent: UInt64
    public var bytesTotal: UInt64
    public var bytesPerSec: Double

    public var overallPercent: Int {
        if case .completed = phase { return 100 }
        guard bytesTotal > 0 else { return 0 }
        return min(100, Int((Double(bytesSent) / Double(bytesTotal)) * 100.0))
    }

    public var etaSeconds: Int? {
        guard case .sending = phase, bytesPerSec > 1, bytesTotal > bytesSent else { return nil }
        return max(1, Int(Double(bytesTotal - bytesSent) / bytesPerSec))
    }

    public init(
        targetDeviceId: String,
        targetAlias: String,
        kind: Kind,
        phase: Phase = .sending,
        items: [FileTransferItem] = [],
        bytesSent: UInt64 = 0,
        bytesTotal: UInt64 = 0,
        bytesPerSec: Double = 0
    ) {
        self.targetDeviceId = targetDeviceId
        self.targetAlias = targetAlias
        self.kind = kind
        self.phase = phase
        self.items = items
        self.bytesSent = bytesSent
        self.bytesTotal = bytesTotal
        self.bytesPerSec = bytesPerSec
    }
}
