import CircleDropCore
import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

/// Matches OpenPencil M3 (Discover devices) & M3b (Pair by IP).
public struct PairDiscoveryView: View {
    @Bindable public var controller: CircleDropController
    @State private var showIPFields = false
    @State private var ipAddress = ""
    @State private var portText = "\(CircleDropProtocol.defaultPort)"

    public init(controller: CircleDropController) {
        self.controller = controller
    }

    public var body: some View {
        VStack(spacing: 0) {
            TopBackHeader(title: "Pair device") {
                controller.route = .tabs
            }

            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    SectionLabel(
                        "Nearby devices",
                        trailing: controller.isScanning ? "Searching" : nil
                    )
                    .padding(.top, 24)
                    .padding(.bottom, 10)

                    if controller.discoveredPeers.isEmpty {
                        GroupedCard {
                            HStack(spacing: 12) {
                                if controller.isScanning {
                                    ProgressView()
                                        .tint(CDColor.textSecondary)
                                } else {
                                    Image(systemName: "wifi")
                                        .foregroundStyle(CDColor.textTertiary)
                                }
                                Text(controller.isScanning ? "Searching local Wi-Fi..." : "No devices found yet.")
                                    .font(CDType.body)
                                    .foregroundStyle(CDColor.textSecondary)
                            }
                            .padding(.horizontal, 16)
                            .frame(maxWidth: .infinity, minHeight: CDSpacing.deviceRowMinHeight, alignment: .leading)
                        }
                    } else {
                        GroupedCard {
                            ForEach(Array(controller.discoveredPeers.enumerated()), id: \.element.id) { idx, peer in
                                if idx > 0 {
                                    HairlineDivider()
                                }
                                DeviceRow(
                                    alias: peer.alias,
                                    statusText: "Ready to pair",
                                    online: true,
                                    kind: peer.kind,
                                    selected: false,
                                    onSelect: {
                                        controller.beginPair(with: peer)
                                    }
                                )
                            }
                        }
                    }

                    SecondaryPillButton(controller.isScanning ? "Searching..." : "Scan again", enabled: !controller.isScanning) {
                        controller.startScan()
                    }
                    .padding(.top, 16)

                    Button {
                        withAnimation(.spring(response: 0.3, dampingFraction: 0.84)) {
                            showIPFields.toggle()
                        }
                    } label: {
                        Text(showIPFields ? "Hide IP fields" : "Pair by IP")
                            .font(CDType.body)
                            .foregroundStyle(CDColor.textSecondary)
                            .frame(maxWidth: .infinity, minHeight: CDSpacing.minTouchTarget)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(.top, 8)

                    if showIPFields {
                        VStack(spacing: 0) {
                            HStack(spacing: 12) {
                                VStack(alignment: .leading, spacing: 6) {
                                    Text("IP address")
                                        .font(CDType.secondary)
                                        .foregroundStyle(CDColor.textSecondary)
                                    TextField("192.168.1.42", text: $ipAddress)
                                        .font(CDType.monoDetail)
                                        .foregroundStyle(CDColor.textPrimary)
                                        #if os(iOS)
                                        .keyboardType(.decimalPad)
                                        #endif
                                        .autocorrectionDisabled()
                                        .padding(.horizontal, 14)
                                        .frame(height: 50)
                                        .background(CDColor.surface1)
                                        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                                .stroke(CDColor.border, lineWidth: 1)
                                        )
                                }
                                .frame(maxWidth: .infinity)

                                VStack(alignment: .leading, spacing: 6) {
                                    Text("Port")
                                        .font(CDType.secondary)
                                        .foregroundStyle(CDColor.textSecondary)
                                    TextField("53317", text: $portText)
                                        .font(CDType.monoDetail)
                                        .foregroundStyle(CDColor.textPrimary)
                                        #if os(iOS)
                                        .keyboardType(.numberPad)
                                        #endif
                                        .padding(.horizontal, 14)
                                        .frame(height: 50)
                                        .background(CDColor.surface1)
                                        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                                .stroke(CDColor.border, lineWidth: 1)
                                        )
                                }
                                .frame(width: 108)
                            }
                            .padding(.top, 16)

                            PrimaryPillButton("Connect") {
                                controller.connectByIP(ip: ipAddress, portText: portText)
                            }
                            .padding(.top, 18)
                        }
                        .transition(.opacity.combined(with: .move(edge: .top)))
                    }

                    if let err = controller.pairError {
                        Text(err)
                            .font(CDType.secondary)
                            .foregroundStyle(CDColor.destructive)
                            .padding(.top, 14)
                    }
                }
                .padding(.horizontal, CDSpacing.screenHorizontal)
                .padding(.bottom, 32)
            }
            .scrollIndicators(.hidden)
            .scrollDismissesKeyboard(.interactively)
            .toolbar {
                ToolbarItemGroup(placement: .keyboard) {
                    Spacer()
                    Button("Done") {
                        #if canImport(UIKit)
                        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
                        #endif
                    }
                }
            }
        }
    }
}

/// Matches OpenPencil M4 (Compare codes) & M4b (Awaiting acceptance).
public struct PairCompareView: View {
    @Bindable public var controller: CircleDropController

    public init(controller: CircleDropController) {
        self.controller = controller
    }

    public var body: some View {
        let targetName = controller.activePairTarget?.alias ?? "Device"
        let formattedCode = controller.activeOutgoingPair.map { PairingCrypto.formatCompareCode($0.compareCode) } ?? "---  ---"

        VStack(spacing: 0) {
            TopBackHeader(title: "Pair with \(targetName)") {
                controller.cancelOutgoingPair()
            }

            GroupedCard {
                VStack(spacing: 0) {
                    Image(systemName: "lock")
                        .font(.system(size: 20, weight: .regular))
                        .foregroundStyle(CDColor.textSecondary)
                        .padding(.top, 30)

                    Text(formattedCode)
                        .font(CDType.monoCode)
                        .tracking(2)
                        .foregroundStyle(CDColor.textPrimary)
                        .padding(.top, 20)

                    Text(
                        controller.awaitingRemoteAccept
                            ? "Waiting for \(targetName) to accept..."
                            : "If the codes match, accept on both devices."
                    )
                    .font(CDType.secondary)
                    .foregroundStyle(CDColor.textSecondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 20)
                    .padding(.top, 16)

                    HairlineDivider()
                        .padding(.horizontal, 20)
                        .padding(.top, 28)

                    HStack(spacing: 6) {
                        Image(systemName: "clock")
                            .font(.system(size: 13))
                        Text("\(controller.pairRemainingSeconds)s")
                            .font(CDType.secondary)
                            .contentTransition(.numericText(countsDown: true))
                            .animation(.easeInOut(duration: 0.2), value: controller.pairRemainingSeconds)
                    }
                    .foregroundStyle(CDColor.textSecondary)
                    .padding(.vertical, 18)
                }
                .frame(maxWidth: .infinity)
            }
            .padding(.horizontal, CDSpacing.screenHorizontal)
            .padding(.top, 36)

            if let err = controller.pairError {
                Text(err)
                    .font(CDType.secondary)
                    .foregroundStyle(CDColor.destructive)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, CDSpacing.screenHorizontal)
                    .padding(.top, 14)
            }

            Spacer()

            VStack(spacing: 12) {
                if controller.pairError != nil, let target = controller.activePairTarget {
                    PrimaryPillButton("Try again") {
                        controller.beginPair(with: target)
                    }
                } else if !controller.awaitingRemoteAccept {
                    PrimaryPillButton("Accept", enabled: controller.activeOutgoingPair != nil) {
                        controller.acceptOutgoingPair()
                    }
                }

                SecondaryPillButton("Cancel") {
                    controller.cancelOutgoingPair()
                }

                Button {
                    controller.route = .pairPin
                } label: {
                    Text("Use PIN instead")
                        .font(CDType.body)
                        .foregroundStyle(CDColor.textSecondary)
                        .frame(maxWidth: .infinity, minHeight: CDSpacing.minTouchTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, CDSpacing.screenHorizontal)
            .padding(.bottom, 20)
        }
    }
}

/// Matches OpenPencil M5 (Enter a PIN).
public struct PairPinView: View {
    @Bindable public var controller: CircleDropController
    @State private var pin = ""

    public init(controller: CircleDropController) {
        self.controller = controller
    }

    public var body: some View {
        let targetName = controller.activePairTarget?.alias ?? "Device"

        VStack(alignment: .leading, spacing: 0) {
            TopBackHeader(title: "Pair with \(targetName)") {
                if controller.activePairTarget?.supportsAcceptPair == true {
                    controller.route = .pairCompare
                } else {
                    controller.route = .pairDiscovery
                }
            }

            VStack(alignment: .leading, spacing: 0) {
                SectionLabel("Enter 6-digit PIN")
                    .padding(.top, 32)

                Text("Find the PIN in Settings on \(targetName).")
                    .font(CDType.secondary)
                    .foregroundStyle(CDColor.textSecondary)
                    .padding(.top, 8)

                PinBoxesView(pin: $pin)
                    .padding(.top, 20)

                if let err = controller.pairError {
                    Text(err)
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.destructive)
                        .padding(.top, 12)
                }

                PrimaryPillButton("Pair", enabled: pin.count == 6) {
                    controller.pairWithPin(pin)
                }
                .padding(.top, 28)

                SecondaryPillButton("Change device") {
                    controller.route = .pairDiscovery
                }
                .padding(.top, 12)
            }
            .padding(.horizontal, CDSpacing.screenHorizontal)

            Spacer()
        }
    }
}

/// Incoming commit-reveal pair request modal overlay (receiver side).
public struct IncomingPairOverlay: View {
    public let request: PendingPairRequest
    public let onAccept: () -> Void
    public let onReject: () -> Void

    public init(request: PendingPairRequest, onAccept: @escaping () -> Void, onReject: @escaping () -> Void) {
        self.request = request
        self.onAccept = onAccept
        self.onReject = onReject
    }

    public var body: some View {
        ZStack {
            CDColor.canvas.opacity(0.78).ignoresSafeArea()
            GroupedCard {
                VStack(spacing: 16) {
                    Text("Pair request from \(request.senderAlias)")
                        .font(CDType.deviceName)
                        .foregroundStyle(CDColor.textPrimary)
                        .multilineTextAlignment(.center)

                    Text("Fingerprint: \(HexCodec.shortFingerprint(request.senderFingerprint))")
                        .font(CDType.monoDetail)
                        .foregroundStyle(CDColor.textSecondary)

                    Text(PairingCrypto.formatCompareCode(request.compareCode))
                        .font(CDType.monoCode)
                        .tracking(2)
                        .foregroundStyle(CDColor.textPrimary)
                        .padding(.vertical, 8)

                    Text("Confirm this code matches on \(request.senderAlias).")
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.textSecondary)
                        .multilineTextAlignment(.center)

                    HStack(spacing: 12) {
                        SecondaryPillButton("Reject", destructive: true, action: onReject)
                        PrimaryPillButton("Accept", action: onAccept)
                    }
                    .padding(.top, 4)
                }
                .padding(20)
            }
            .padding(.horizontal, 20)
        }
    }
}
