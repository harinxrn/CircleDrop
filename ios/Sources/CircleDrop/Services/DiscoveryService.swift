import CircleDropCore
import Foundation
import Network

/// LocalSend v2 UDP multicast discovery (`224.0.0.167:53317`).
public final class DiscoveryService: @unchecked Sendable {
    private let queue = DispatchQueue(label: "com.circledrop.ios.discovery")
    private let ownFingerprint: String
    private let aliasProvider: @Sendable () -> String
    private let port: UInt16
    private let onPeerDiscovered: @Sendable (DiscoveredPeer) -> Void

    private var group: NWConnectionGroup?
    private var running = false

    public init(
        ownFingerprint: String,
        port: UInt16 = CircleDropProtocol.defaultPort,
        aliasProvider: @escaping @Sendable () -> String,
        onPeerDiscovered: @escaping @Sendable (DiscoveredPeer) -> Void
    ) {
        self.ownFingerprint = ownFingerprint.uppercased()
        self.port = port
        self.aliasProvider = aliasProvider
        self.onPeerDiscovered = onPeerDiscovered
    }

    public func start() {
        queue.async { [weak self] in
            guard let self, !self.running else { return }
            self.running = true
            self.startMulticastGroup()
        }
    }

    public func stop() {
        queue.async { [weak self] in
            guard let self else { return }
            self.running = false
            self.group?.cancel()
            self.group = nil
        }
    }

    public func announce() {
        queue.async { [weak self] in
            guard let self else { return }
            if !self.running || self.group == nil {
                self.running = true
                self.startMulticastGroup()
            } else {
                self.sendAnnouncement(announceFlag: true)
            }
        }
    }

    private func startMulticastGroup() {
        guard let multicastPort = NWEndpoint.Port(rawValue: port) else { return }
        let descriptor: NWMulticastGroup
        do {
            descriptor = try NWMulticastGroup(for: [.hostPort(host: .init(CircleDropProtocol.multicastGroup), port: multicastPort)])
        } catch {
            self.running = false
            return
        }

        let params = NWParameters.udp
        params.allowLocalEndpointReuse = true
        let connectionGroup = NWConnectionGroup(with: descriptor, using: params)
        connectionGroup.setReceiveHandler(maximumMessageSize: 8192, rejectOversizedMessages: true) { [weak self] message, content, _ in
            guard let self, let data = content else { return }
            self.handleDatagram(data, remoteEndpoint: message.remoteEndpoint)
        }
        connectionGroup.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                self.sendAnnouncement(announceFlag: true)
            case .failed, .cancelled:
                self.running = false
                self.group = nil
            default:
                break
            }
        }
        connectionGroup.start(queue: queue)
        self.group = connectionGroup
    }

    private func sendAnnouncement(announceFlag: Bool) {
        guard let group else { return }
        let msg = MulticastAnnouncement(
            alias: aliasProvider(),
            fingerprint: ownFingerprint,
            port: port,
            announce: announceFlag,
            cdPair: nil,
            cdClipboard: nil
        )
        guard let payload = try? JSONEncoder().encode(msg) else { return }
        group.send(content: payload) { _ in }
    }

    private func handleDatagram(_ data: Data, remoteEndpoint: NWEndpoint?) {
        guard let msg = try? JSONDecoder().decode(MulticastAnnouncement.self, from: data) else { return }
        let fp = msg.fingerprint.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        guard !fp.isEmpty, !HexCodec.secretEquals(fp, ownFingerprint) else { return }
        guard let ip = Self.extractIP(from: remoteEndpoint) else { return }

        let peer = DiscoveredPeer(
            fingerprint: fp,
            alias: PairingCrypto.normalizeAlias(msg.alias),
            ip: ip,
            port: msg.port,
            kind: DeviceKind.infer(alias: msg.alias, deviceType: msg.deviceType, deviceModel: msg.deviceModel),
            supportsAcceptPair: (msg.cdPair ?? 0) >= CircleDropProtocol.pairCapV1,
            supportsClipboard: (msg.cdClipboard ?? 0) >= CircleDropProtocol.clipboardCapV1,
            lastSeen: Date()
        )
        onPeerDiscovered(peer)

        if msg.announce {
            sendAnnouncement(announceFlag: false)
        }
    }

    private static func extractIP(from endpoint: NWEndpoint?) -> String? {
        guard case .hostPort(let host, _) = endpoint else { return nil }
        switch host {
        case .ipv4(let v4):
            return "\(v4)".split(separator: "%").first.map(String.init)
        case .ipv6(let v6):
            return "\(v6)".split(separator: "%").first.map(String.init)
        case .name(let name, _):
            return name
        @unknown default:
            return nil
        }
    }
}
