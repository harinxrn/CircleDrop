import CircleDropCore
import Foundation
import Observation
#if canImport(UIKit)
import UIKit
#endif

public enum AppTab: String, CaseIterable, Sendable {
    case home = "Home"
    case history = "History"
    case settings = "Settings"
}

public enum ActiveRoute: Equatable, Sendable {
    case tabs
    case pairDiscovery
    case pairCompare
    case pairPin
    case transfer
}

@MainActor
@Observable
public final class CircleDropController {
    // Navigation & overlays
    public var activeTab: AppTab = .home
    public var route: ActiveRoute = .tabs
    public var detailDevice: PairedDevice?
    public var incomingPairRequest: PendingPairRequest?
    public var noticeBanner: String?

    // Persisted state mirrors
    public var deviceName: String = "iPhone"
    public var receiveEnabled: Bool = true
    public var pairedDevices: [PairedDevice] = []
    public var trustedSenders: [TrustedSender] = []
    public var history: [HistoryEntry] = []
    public var selectedDeviceId: String?
    public var onlineDeviceIds: Set<String> = []
    public var ownFingerprintShort: String = "--------"
    public var pairingPin: String = "000000"

    // Pairing flow state
    public var discoveredPeers: [DiscoveredPeer] = []
    public var isScanning: Bool = false
    public var activePairTarget: DiscoveredPeer?
    public var activeOutgoingPair: OutgoingPairHandle?
    public var awaitingRemoteAccept: Bool = false
    public var pairRemainingSeconds: Int = 60
    public var pairError: String?

    // Transfer flow state
    public var activeTransfer: ActiveTransferState?
    private var isReceivingActive: Bool = false

    private func updateIdleTimer() {
        let isSending: Bool = {
            if case .sending = activeTransfer?.phase { return true }
            return false
        }()
        #if canImport(UIKit)
        UIApplication.shared.isIdleTimerDisabled = isSending || isReceivingActive
        #endif
    }

    // Core services
    private let store = AppStore()
    private var identity: DeviceIdentity?
    private var pairingManager: PairingSessionManager?
    private var discovery: DiscoveryService?
    private var server: LocalSendServer?
    private var client: TransferClient?

    private var onlineLoopTask: Task<Void, Never>?
    private var pairPollTask: Task<Void, Never>?
    private var transferTask: Task<Void, Never>?

    public var selectedDevice: PairedDevice? {
        if let id = selectedDeviceId, let found = pairedDevices.first(where: { $0.id == id }) {
            return found
        }
        return pairedDevices.first
    }

    public var onlineCount: Int {
        pairedDevices.filter { onlineDeviceIds.contains($0.id) }.count
    }

    public init() {
        syncFromStore()
        bootstrapServices()
    }

    private func syncFromStore() {
        let snap = store.snapshot()
        deviceName = snap.deviceName
        receiveEnabled = snap.receiveEnabled
        pairedDevices = snap.pairedDevices
        trustedSenders = snap.trustedSenders
        history = snap.history
        pairingPin = store.pin()
        if selectedDeviceId == nil || !pairedDevices.contains(where: { $0.id == selectedDeviceId }) {
            selectedDeviceId = pairedDevices.first?.id
        }
    }

    private func bootstrapServices() {
        do {
            let id = try DeviceIdentityStore.loadOrCreate(commonName: deviceName)
            self.identity = id
            self.ownFingerprintShort = HexCodec.shortFingerprint(id.fingerprint)
            self.client = TransferClient(identity: id)

            let storeRef = self.store
            let pm = PairingSessionManager(
                receiverFingerprint: id.fingerprint,
                aliasProvider: { storeRef.snapshot().deviceName },
                onTrustRecorded: { [weak self] fp, alias in
                    storeRef.trustSender(fingerprint: fp, alias: alias)
                    Task { @MainActor in self?.syncFromStore() }
                },
                onPendingChanged: { [weak self] pending in
                    Task { @MainActor in self?.incomingPairRequest = pending }
                }
            )
            self.pairingManager = pm

            let srv = LocalSendServer(
                identity: id,
                store: storeRef,
                pairing: pm,
                onClipboardReceived: { [weak self] alias, text in
                    Task { @MainActor in
                        #if canImport(UIKit)
                        UIPasteboard.general.string = text
                        #endif
                        self?.showNotice("Clipboard received from \(alias)")
                    }
                },
                onFileReceived: { [weak self] entry in
                    Task { @MainActor in
                        self?.syncFromStore()
                        self?.showNotice("Received \(entry.fileName) from \(entry.peerAlias)")
                    }
                },
                onPeerRegistered: { [weak self] peer in
                    Task { @MainActor in self?.upsertDiscoveredPeer(peer) }
                },
                onReceiveActivityChanged: { [weak self] active in
                    Task { @MainActor in
                        self?.isReceivingActive = active
                        self?.updateIdleTimer()
                    }
                }
            )
            try srv.start()
            self.server = srv

            let disc = DiscoveryService(
                ownFingerprint: id.fingerprint,
                aliasProvider: { storeRef.snapshot().deviceName },
                onPeerDiscovered: { [weak self] peer in
                    Task { @MainActor in self?.upsertDiscoveredPeer(peer) }
                }
            )
            disc.start()
            self.discovery = disc

            startOnlinePollingLoop()
        } catch {
            showNotice("Network setup error: \(error.localizedDescription)")
        }
    }

    // MARK: - Discovery & Online Polling

    public func handleBecameActive() {
        if let server, !server.isRunning {
            try? server.start()
        }
        discovery?.announce()
        startOnlinePollingLoop()
        guard let client else { return }
        let devices = pairedDevices
        let alias = deviceName
        Task {
            for dev in devices {
                let online = await client.probeOnline(ip: dev.lastIP, port: dev.port, expectedFingerprint: dev.fingerprint)
                if online {
                    onlineDeviceIds.insert(dev.id)
                    await client.registerWithPeer(ip: dev.lastIP, port: dev.port, expectedFingerprint: dev.fingerprint, alias: alias)
                } else {
                    onlineDeviceIds.remove(dev.id)
                }
            }
        }
    }

    public func handleEnteredBackground() {
        onlineLoopTask?.cancel()
        onlineLoopTask = nil
    }

    public func startScan() {
        isScanning = true
        pairError = nil
        let cutoff = Date().addingTimeInterval(-60)
        discoveredPeers.removeAll { $0.lastSeen < cutoff }
        discovery?.announce()
        Task {
            try? await Task.sleep(for: .seconds(2.5))
            isScanning = false
        }
    }

    private func upsertDiscoveredPeer(_ peer: DiscoveredPeer) {
        if let idx = discoveredPeers.firstIndex(where: { $0.fingerprint == peer.fingerprint }) {
            discoveredPeers[idx] = peer
        } else {
            discoveredPeers.append(peer)
        }
        // Refresh paired device IP if already paired
        if var existing = pairedDevices.first(where: { $0.fingerprint == peer.fingerprint }) {
            if existing.lastIP != peer.ip || existing.port != peer.port || existing.alias != peer.alias {
                existing.lastIP = peer.ip
                existing.port = peer.port
                existing.alias = peer.alias
                store.upsertPairedDevice(existing)
                syncFromStore()
            }
            onlineDeviceIds.insert(peer.fingerprint)
        }
    }

    private func startOnlinePollingLoop() {
        onlineLoopTask?.cancel()
        onlineLoopTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self, let client = self.client else { break }
                let devices = self.pairedDevices
                for dev in devices {
                    let online = await client.probeOnline(ip: dev.lastIP, port: dev.port, expectedFingerprint: dev.fingerprint)
                    if online {
                        let wasOffline = !self.onlineDeviceIds.contains(dev.id)
                        self.onlineDeviceIds.insert(dev.id)
                        if wasOffline {
                            await client.registerWithPeer(
                                ip: dev.lastIP,
                                port: dev.port,
                                expectedFingerprint: dev.fingerprint,
                                alias: self.deviceName
                            )
                        }
                    } else {
                        self.onlineDeviceIds.remove(dev.id)
                    }
                }
                try? await Task.sleep(for: .seconds(6))
            }
        }
    }

    // MARK: - Pairing Flows (M3 -> M4 -> M4b / M5)

    public func openPairDiscovery() {
        pairError = nil
        route = .pairDiscovery
        startScan()
    }

    public func connectByIP(ip: String, portText: String) {
        let trimmedIP = ip.trimmingCharacters(in: .whitespacesAndNewlines)
        let port = UInt16(portText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? CircleDropProtocol.defaultPort
        guard !trimmedIP.isEmpty else {
            pairError = "Enter an IP address."
            return
        }
        pairError = nil
        Task {
            guard let client else { return }
            do {
                let peer = try await client.probePeerInfo(ip: trimmedIP, port: port)
                upsertDiscoveredPeer(peer)
                beginPair(with: peer)
            } catch {
                pairError = error.localizedDescription
            }
        }
    }

    public func beginPair(with peer: DiscoveredPeer) {
        activePairTarget = peer
        pairError = nil
        awaitingRemoteAccept = false
        guard peer.supportsAcceptPair, let client else {
            route = .pairPin
            return
        }
        route = .pairCompare
        pairRemainingSeconds = Int(PairingCrypto.pairTimeoutSec)
        Task {
            do {
                let handle = try await client.startCommitRevealPair(
                    ip: peer.ip,
                    port: peer.port,
                    receiverFingerprint: peer.fingerprint,
                    senderAlias: deviceName
                )
                activeOutgoingPair = handle
                startPairStatusPolling(handle: handle, peer: peer)
            } catch {
                pairError = error.localizedDescription
            }
        }
    }

    public func acceptOutgoingPair() {
        guard let handle = activeOutgoingPair, let peer = activePairTarget, let client else { return }
        awaitingRemoteAccept = true
        Task {
            do {
                let status = try await client.confirmPair(handle, accept: true)
                if status == "accepted" {
                    completePairedPeer(peer, trustMode: .mutualTLS, pin: nil)
                }
            } catch {
                awaitingRemoteAccept = false
                pairError = error.localizedDescription
            }
        }
    }

    public func cancelOutgoingPair() {
        pairPollTask?.cancel()
        if let handle = activeOutgoingPair, let client {
            Task { _ = try? await client.confirmPair(handle, accept: false) }
        }
        activeOutgoingPair = nil
        awaitingRemoteAccept = false
        route = .pairDiscovery
    }

    public func pairWithPin(_ pin: String) {
        guard let peer = activePairTarget else { return }
        guard pin.count == 6 else {
            pairError = "Enter all 6 digits."
            return
        }
        completePairedPeer(peer, trustMode: .pin, pin: pin)
    }

    private func startPairStatusPolling(handle: OutgoingPairHandle, peer: DiscoveredPeer) {
        pairPollTask?.cancel()
        pairPollTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self, let client = self.client else { break }
                let rem = max(0, Int(handle.expiresAt.timeIntervalSinceNow.rounded(.up)))
                self.pairRemainingSeconds = rem
                if rem == 0 {
                    self.pairError = "Pairing timed out."
                    self.awaitingRemoteAccept = false
                    break
                }
                if let st = try? await client.pollPairStatus(handle) {
                    switch st.status {
                    case "accepted":
                        self.completePairedPeer(peer, trustMode: .mutualTLS, pin: nil)
                        return
                    case "rejected":
                        self.pairError = "\(peer.alias) declined the pairing request."
                        self.awaitingRemoteAccept = false
                        return
                    case "cancelled", "expired":
                        self.pairError = "Pairing ended."
                        self.awaitingRemoteAccept = false
                        return
                    default:
                        break
                    }
                }
                try? await Task.sleep(for: .seconds(1))
            }
        }
    }

    private func completePairedPeer(_ peer: DiscoveredPeer, trustMode: PairedDevice.TrustMode, pin: String?) {
        pairPollTask?.cancel()
        let paired = PairedDevice(
            fingerprint: peer.fingerprint,
            alias: peer.alias,
            lastIP: peer.ip,
            port: peer.port,
            kind: peer.kind,
            supportsClipboard: peer.supportsClipboard,
            trustMode: trustMode,
            pinFallback: pin
        )
        store.upsertPairedDevice(paired)
        syncFromStore()
        selectedDeviceId = paired.id
        onlineDeviceIds.insert(paired.id)
        activeOutgoingPair = nil
        awaitingRemoteAccept = false
        route = .tabs
        activeTab = .home
        if let client {
            let alias = deviceName
            Task {
                await client.registerWithPeer(
                    ip: paired.lastIP,
                    port: paired.port,
                    expectedFingerprint: paired.fingerprint,
                    alias: alias
                )
            }
        }
    }

    public func acceptIncomingPair() {
        guard let req = incomingPairRequest else { return }
        pairingManager?.acceptPending(pairId: req.pairId)
        incomingPairRequest = nil
    }

    public func rejectIncomingPair() {
        guard let req = incomingPairRequest else { return }
        pairingManager?.rejectPending(pairId: req.pairId)
        incomingPairRequest = nil
    }

    // MARK: - Sending Files & Clipboard (M6 / M6b / M6c)

    public func sendFiles(_ urls: [URL]) {
        guard let target = selectedDevice, !urls.isEmpty, let client else { return }
        var items: [FileTransferItem] = []
        var totalBytes: UInt64 = 0
        var skippedFolders = 0
        for (idx, url) in urls.enumerated() {
            let accessed = url.startAccessingSecurityScopedResource()
            let vals = try? url.resourceValues(forKeys: [.fileSizeKey, .isDirectoryKey])
            if accessed { url.stopAccessingSecurityScopedResource() }
            if vals?.isDirectory == true {
                skippedFolders += 1
                continue
            }
            let size = vals?.fileSize.map(UInt64.init) ?? 0
            totalBytes += size
            items.append(FileTransferItem(
                id: "f\(idx + 1)",
                fileName: url.lastPathComponent,
                size: size,
                fileURL: url,
                state: .waiting
            ))
        }
        guard !items.isEmpty else {
            showNotice(skippedFolders > 0 ? "Folders cannot be sent directly. Select files instead." : "No readable files selected.")
            return
        }
        if skippedFolders > 0 {
            showNotice("Skipped \(skippedFolders) \(skippedFolders == 1 ? "folder" : "folders").")
        }

        activeTransfer = ActiveTransferState(
            targetDeviceId: target.id,
            targetAlias: target.alias,
            kind: .files,
            phase: .sending,
            items: items,
            bytesSent: 0,
            bytesTotal: totalBytes,
            bytesPerSec: 0
        )
        route = .transfer
        updateIdleTimer()

        let startTime = Date()
        transferTask?.cancel()
        transferTask = Task { [weak self] in
            guard let self else { return }
            do {
                let finalStates = try await client.prepareAndUploadFiles(
                    items: items,
                    to: target,
                    senderAlias: self.deviceName,
                    onItemUpdate: { [weak self] itemId, state, itemBytes in
                        Task { @MainActor in
                            guard let self, var tx = self.activeTransfer, case .sending = tx.phase else { return }
                            if let i = tx.items.firstIndex(where: { $0.id == itemId }) {
                                tx.items[i].state = state
                            }
                            let completedBytes = tx.items.reduce(UInt64(0)) { acc, it in
                                if case .done = it.state { return acc + it.size }
                                return acc
                            }
                            let inFlightBytes: UInt64 = {
                                if case .active = state { return itemBytes }
                                return 0
                            }()
                            tx.bytesSent = min(tx.bytesTotal, completedBytes + inFlightBytes)
                            let elapsed = max(0.1, Date().timeIntervalSince(startTime))
                            tx.bytesPerSec = Double(tx.bytesSent) / elapsed
                            self.activeTransfer = tx
                        }
                    }
                )
                if var tx = self.activeTransfer {
                    // Apply authoritative final item states so we never race with queued progress Tasks.
                    for i in tx.items.indices {
                        if let st = finalStates[tx.items[i].id] {
                            tx.items[i].state = st
                        }
                    }
                    let failedCount = tx.items.filter {
                        if case .failed = $0.state { return true }
                        return false
                    }.count
                    let succeededItems = tx.items.filter { $0.state == .done }
                    for item in succeededItems {
                        self.store.appendHistory(HistoryEntry(
                            direction: .sent,
                            fileName: item.fileName,
                            peerAlias: target.alias,
                            byteCount: item.size
                        ))
                    }
                    if failedCount == 0 {
                        tx.phase = .completed
                        tx.bytesSent = tx.bytesTotal
                    } else if succeededItems.isEmpty {
                        tx.phase = .failed("Could not send files to \(target.alias).")
                    } else {
                        tx.phase = .failed("\(failedCount) \(failedCount == 1 ? "file" : "files") failed. Tap Retry to resend.")
                    }
                    self.activeTransfer = tx
                    self.updateIdleTimer()
                    self.syncFromStore()
                    if failedCount == 0 {
                        self.cleanupStagedTempFiles(urls)
                    }
                }
            } catch TransferClientError.cancelled {
                self.cleanupStagedTempFiles(urls)
                self.activeTransfer = nil
                self.updateIdleTimer()
                self.route = .tabs
            } catch {
                if var tx = self.activeTransfer {
                    tx.phase = .failed(error.localizedDescription)
                    self.activeTransfer = tx
                }
                self.updateIdleTimer()
            }
        }
    }

    private func cleanupStagedTempFiles(_ urls: [URL]) {
        let stagingDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("CircleDropSend", isDirectory: true)
            .standardizedFileURL
        for url in urls {
            let std = url.standardizedFileURL
            if std.path.hasPrefix(stagingDir.path) {
                try? FileManager.default.removeItem(at: std)
            }
        }
    }

    public func retryFailedItems() {
        guard let tx = activeTransfer else { return }
        let failedURLs = tx.items.compactMap { item -> URL? in
            if case .failed = item.state { return item.fileURL }
            return nil
        }
        guard !failedURLs.isEmpty else { return }
        sendFiles(failedURLs)
    }

    public func retryFailedItem(_ item: FileTransferItem) {
        guard let url = item.fileURL else { return }
        sendFiles([url])
    }

    public func dismissTransfer() {
        if let tx = activeTransfer {
            cleanupStagedTempFiles(tx.items.compactMap(\.fileURL))
        }
        activeTransfer = nil
        updateIdleTimer()
        route = .tabs
    }

    public func cancelTransfer() {
        transferTask?.cancel()
        if let tx = activeTransfer {
            cleanupStagedTempFiles(tx.items.compactMap(\.fileURL))
        }
        activeTransfer = nil
        updateIdleTimer()
        route = .tabs
    }

    public func sendClipboardToSelected() {
        guard let target = selectedDevice, let client else { return }
        guard target.supportsClipboard else {
            showNotice("\(target.alias) does not support clipboard send.")
            return
        }
        #if canImport(UIKit)
        let text = UIPasteboard.general.string ?? ""
        #else
        let text = ""
        #endif
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            showNotice("Nothing copied.")
            return
        }
        guard Data(text.utf8).count <= ClipboardPolicy.maxBytes else {
            showNotice("Clipboard text is too large (max 64 KB).")
            return
        }

        Task {
            do {
                try await client.sendClipboard(text: text, to: target)
                let preview = String(trimmed.prefix(80))
                activeTransfer = ActiveTransferState(
                    targetDeviceId: target.id,
                    targetAlias: target.alias,
                    kind: .clipboard(preview: preview),
                    phase: .completed,
                    bytesSent: UInt64(Data(text.utf8).count),
                    bytesTotal: UInt64(Data(text.utf8).count)
                )
                route = .transfer
            } catch {
                showNotice(error.localizedDescription)
            }
        }
    }

    // MARK: - Settings & Device Management

    public func toggleReceive(_ enabled: Bool) {
        store.setReceiveEnabled(enabled)
        syncFromStore()
    }

    public func updateDeviceName(_ name: String) {
        store.setDeviceName(name)
        syncFromStore()
        discovery?.announce()
        guard let client else { return }
        let devices = pairedDevices
        let alias = deviceName
        Task {
            for dev in devices where onlineDeviceIds.contains(dev.id) {
                await client.registerWithPeer(ip: dev.lastIP, port: dev.port, expectedFingerprint: dev.fingerprint, alias: alias)
            }
        }
    }

    public func regeneratePin() {
        pairingPin = store.regeneratePin()
        showNotice("Pairing PIN regenerated.")
    }

    public func forgetPairedDevice(_ device: PairedDevice) {
        store.forgetPairedDevice(fingerprint: device.fingerprint)
        onlineDeviceIds.remove(device.id)
        detailDevice = nil
        syncFromStore()
    }

    public func forgetTrustedSender(_ sender: TrustedSender) {
        store.forgetTrustedSender(fingerprint: sender.fingerprint)
        onlineDeviceIds.remove(sender.fingerprint)
        syncFromStore()
        showNotice("Removed \(sender.alias) and regenerated PIN.")
    }

    public func historyFileURL(for entry: HistoryEntry) -> URL? {
        guard let rel = entry.localRelativePath else { return nil }
        let url = store.receiveDirectory.appendingPathComponent(rel)
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    public func showNotice(_ message: String) {
        noticeBanner = message
        Task {
            try? await Task.sleep(for: .seconds(3.5))
            if noticeBanner == message {
                noticeBanner = nil
            }
        }
    }
}
