import CircleDropCore
import SwiftUI

/// Matches OpenPencil M1 (Paired & Ready), M1b (Receiving paused), M1c/M1t (Selection states), and M2 (First run).
public struct HomeView: View {
    @Bindable public var controller: CircleDropController
    public let onPickFiles: () -> Void

    public init(controller: CircleDropController, onPickFiles: @escaping () -> Void) {
        self.controller = controller
        self.onPickFiles = onPickFiles
    }

    public var body: some View {
        GeometryReader { geo in
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    // Brand row
                    HStack(spacing: 9) {
                        CircleDropBrandMark(size: 24)
                        Text("CircleDrop")
                            .font(.system(size: 17, weight: .semibold))
                            .foregroundStyle(CDColor.textPrimary)
                    }
                    .padding(.top, 12)

                    // Screen display title
                    Text("Send files")
                        .font(CDType.displayTitle)
                        .tracking(-0.64)
                        .foregroundStyle(CDColor.textPrimary)
                        .padding(.top, 26)

                    if controller.pairedDevices.isEmpty {
                        Spacer(minLength: 24)
                        firstRunEmptyState
                        Spacer(minLength: 32)
                    } else {
                        pairedContent
                    }
                }
                .padding(.horizontal, CDSpacing.screenHorizontal)
                .padding(.bottom, 20)
                .frame(minHeight: geo.size.height, alignment: .top)
            }
            .scrollIndicators(.hidden)
        }
    }

    private var firstRunEmptyState: some View {
        VStack(spacing: 14) {
            ZStack {
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(CDColor.surface1)
                    .overlay(
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .stroke(CDColor.border, lineWidth: 1)
                    )
                CircleDropBrandMark(size: 26, color: CDColor.textPrimary)
            }
            .frame(width: 56, height: 56)

            Text("No paired devices")
                .font(CDType.screenTitle)
                .foregroundStyle(CDColor.textPrimary)
                .padding(.top, 6)

            Text("Connect both devices to the same Wi-Fi.")
                .font(CDType.secondary)
                .foregroundStyle(CDColor.textSecondary)
                .multilineTextAlignment(.center)

            PrimaryPillButton("Pair a device") {
                controller.openPairDiscovery()
            }
            .padding(.top, 16)
        }
        .frame(maxWidth: .infinity)
    }

    private var pairedContent: some View {
        VStack(alignment: .leading, spacing: 0) {
            SectionLabel(
                "My devices",
                trailing: "\(controller.onlineCount) online"
            )
            .padding(.top, 32)
            .padding(.bottom, 10)

            GroupedCard {
                ForEach(Array(controller.pairedDevices.enumerated()), id: \.element.id) { idx, device in
                    if idx > 0 {
                        HairlineDivider()
                    }
                    let isOnline = controller.onlineDeviceIds.contains(device.id)
                    let isSelected = controller.selectedDevice?.id == device.id
                    DeviceRow(
                        alias: device.alias,
                        statusText: isOnline ? "Ready" : "Offline",
                        online: isOnline,
                        kind: device.kind,
                        selected: isSelected,
                        onSelect: {
                            controller.selectedDeviceId = device.id
                        },
                        onDetails: {
                            controller.detailDevice = device
                        }
                    )
                }
            }

            SecondaryPillButton("Pair a device") {
                controller.openPairDiscovery()
            }
            .padding(.top, 14)

            // Receive card (M1 / M1b)
            GroupedCard {
                HStack(spacing: 14) {
                    IconBadge(systemName: "arrow.down.to.line")
                    VStack(alignment: .leading, spacing: 3) {
                        Text("Receive files")
                            .font(CDType.deviceName)
                            .foregroundStyle(CDColor.textPrimary)
                        HStack(spacing: 6) {
                            Circle()
                                .fill(controller.receiveEnabled ? CDColor.online : CDColor.offlineDot)
                                .frame(width: 7, height: 7)
                            Text(controller.receiveEnabled ? "Ready" : "Paused")
                                .font(CDType.secondary)
                                .foregroundStyle(CDColor.textSecondary)
                        }
                    }
                    Spacer()
                    CircleDropToggle(
                        isOn: Binding(
                            get: { controller.receiveEnabled },
                            set: { controller.toggleReceive($0) }
                        )
                    )
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 14)
                .frame(minHeight: CDSpacing.deviceRowMinHeight)
            }
            .padding(.top, 32)

            if let target = controller.selectedDevice {
                PrimaryPillButton("Send to \(target.alias)") {
                    onPickFiles()
                }
                .padding(.top, 24)

                SecondaryPillButton("Send clipboard") {
                    controller.sendClipboardToSelected()
                }
                .padding(.top, 10)
            }
        }
    }
}
