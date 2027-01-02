import CircleDropCore
import SwiftUI

/// Matches OpenPencil M8 (Settings) & M8b (PIN visible).
public struct SettingsView: View {
    @Bindable public var controller: CircleDropController
    @State private var showPin = false
    @State private var editingName = false
    @State private var draftName = ""
    @State private var confirmForgetSender: TrustedSender?

    public init(controller: CircleDropController) {
        self.controller = controller
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text("Settings")
                    .font(CDType.displayTitle)
                    .tracking(-0.64)
                    .foregroundStyle(CDColor.textPrimary)
                    .padding(.top, 20)

                // THIS PHONE
                SectionLabel("This phone")
                    .padding(.top, 26)
                    .padding(.bottom, 10)

                GroupedCard {
                    // Device name row
                    Button {
                        draftName = controller.deviceName
                        editingName = true
                    } label: {
                        HStack {
                            Text("Device name")
                                .font(CDType.body)
                                .foregroundStyle(CDColor.textPrimary)
                            Spacer()
                            Text(controller.deviceName)
                                .font(CDType.body)
                                .foregroundStyle(CDColor.textSecondary)
                            Image(systemName: "chevron.right")
                                .font(.system(size: 13, weight: .medium))
                                .foregroundStyle(CDColor.textTertiary)
                        }
                        .padding(.horizontal, 16)
                        .frame(minHeight: 54)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)

                    HairlineDivider()

                    // Pairing PIN block (M8 / M8b)
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Text("Pairing PIN")
                                .font(CDType.body)
                                .foregroundStyle(CDColor.textPrimary)
                            Spacer()
                            if showPin {
                                Text(PairingCrypto.formatCompareCode(controller.pairingPin))
                                    .font(CDType.monoDetail)
                                    .foregroundStyle(CDColor.textPrimary)
                                    .contentTransition(.numericText())
                                    .transition(.opacity.combined(with: .scale(scale: 0.94)))
                                    .padding(.trailing, 10)
                                Button {
                                    withAnimation(.spring(response: 0.26, dampingFraction: 0.84)) { showPin = false }
                                } label: {
                                    Text("Hide")
                                        .font(CDType.secondary)
                                        .foregroundStyle(CDColor.textPrimary)
                                        .frame(minWidth: CDSpacing.minTouchTarget, minHeight: CDSpacing.minTouchTarget)
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                            } else {
                                Button {
                                    withAnimation(.spring(response: 0.26, dampingFraction: 0.84)) { showPin = true }
                                } label: {
                                    Text("Show")
                                        .font(CDType.secondary)
                                        .foregroundStyle(CDColor.textPrimary)
                                        .padding(.horizontal, 14)
                                        .frame(minHeight: 34)
                                        .background(
                                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                                .fill(CDColor.surface2)
                                                .overlay(
                                                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                                                        .stroke(CDColor.border, lineWidth: 1)
                                                )
                                        )
                                        .frame(minHeight: CDSpacing.minTouchTarget)
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                            }
                        }

                        Text("Change the PIN after forgetting a device.")
                            .font(CDType.secondary)
                            .foregroundStyle(CDColor.textSecondary)

                        Button {
                            controller.regeneratePin()
                        } label: {
                            Text("Regenerate")
                                .font(CDType.body.weight(.medium))
                                .foregroundStyle(CDColor.textPrimary)
                                .frame(minHeight: CDSpacing.minTouchTarget, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 12)

                    HairlineDivider()

                    // Fingerprint row
                    HStack {
                        Text("Fingerprint")
                            .font(CDType.body)
                            .foregroundStyle(CDColor.textPrimary)
                        Spacer()
                        Text(controller.ownFingerprintShort)
                            .font(CDType.monoDetail)
                            .foregroundStyle(CDColor.textSecondary)
                    }
                    .padding(.horizontal, 16)
                    .frame(minHeight: 54)
                }

                // TRUSTED SENDERS
                SectionLabel("Trusted senders")
                    .padding(.top, 26)
                    .padding(.bottom, 10)

                GroupedCard {
                    if controller.trustedSenders.isEmpty {
                        Text("No trusted senders yet.")
                            .font(CDType.secondary)
                            .foregroundStyle(CDColor.textSecondary)
                            .padding(.horizontal, 16)
                            .frame(maxWidth: .infinity, minHeight: 56, alignment: .leading)
                    } else {
                        ForEach(Array(controller.trustedSenders.enumerated()), id: \.element.id) { idx, sender in
                            if idx > 0 {
                                HairlineDivider()
                            }
                            HStack(spacing: 14) {
                                IconBadge(systemName: CDIcon.symbolName(for: sender.kind))
                                Text(sender.alias)
                                    .font(CDType.deviceName)
                                    .foregroundStyle(CDColor.textPrimary)
                                    .lineLimit(1)
                                Spacer()
                                Button {
                                    confirmForgetSender = sender
                                } label: {
                                    Text("Forget")
                                        .font(CDType.secondary.weight(.medium))
                                        .foregroundStyle(CDColor.destructive)
                                        .frame(minWidth: CDSpacing.minTouchTarget, minHeight: CDSpacing.minTouchTarget)
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                            }
                            .padding(.horizontal, 16)
                            .padding(.vertical, 10)
                            .frame(minHeight: 62)
                        }
                    }
                }

                // ABOUT
                SectionLabel("About")
                    .padding(.top, 26)
                    .padding(.bottom, 10)

                GroupedCard {
                    HStack {
                        Text("CircleDrop")
                            .font(CDType.body)
                            .foregroundStyle(CDColor.textPrimary)
                        Spacer()
                        Text("v1.0.0")
                            .font(CDType.body)
                            .foregroundStyle(CDColor.textSecondary)
                    }
                    .padding(.horizontal, 16)
                    .frame(minHeight: 54)

                    HairlineDivider()

                    HStack {
                        Text("Protocol")
                            .font(CDType.body)
                            .foregroundStyle(CDColor.textPrimary)
                        Spacer()
                        Text("LocalSend v2")
                            .font(CDType.body)
                            .foregroundStyle(CDColor.textSecondary)
                    }
                    .padding(.horizontal, 16)
                    .frame(minHeight: 54)
                }
            }
            .padding(.horizontal, CDSpacing.screenHorizontal)
            .padding(.bottom, 20)
        }
        .scrollIndicators(.hidden)
        .alert("Device name", isPresented: $editingName) {
            TextField("Device name", text: $draftName)
            Button("Cancel", role: .cancel) {}
            Button("Save") {
                controller.updateDeviceName(draftName)
            }
        }
        .alert(
            "Forget \(confirmForgetSender?.alias ?? "device")?",
            isPresented: Binding(
                get: { confirmForgetSender != nil },
                set: { if !$0 { confirmForgetSender = nil } }
            )
        ) {
            Button("Cancel", role: .cancel) { confirmForgetSender = nil }
            Button("Forget", role: .destructive) {
                if let sender = confirmForgetSender {
                    controller.forgetTrustedSender(sender)
                }
                confirmForgetSender = nil
            }
        } message: {
            Text("This device will be blocked and your pairing PIN will regenerate.")
        }
    }
}
