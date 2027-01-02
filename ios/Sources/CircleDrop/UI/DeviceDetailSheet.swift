import CircleDropCore
import SwiftUI

/// Matches OpenPencil M9 (Device details) & M9b (Confirm removal).
public struct DeviceDetailOverlay: View {
    public let device: PairedDevice
    public let onDismiss: () -> Void
    public let onForget: () -> Void

    @State private var confirmingRemoval = false
    @State private var dragOffset: CGFloat = 0

    public init(device: PairedDevice, onDismiss: @escaping () -> Void, onForget: @escaping () -> Void) {
        self.device = device
        self.onDismiss = onDismiss
        self.onForget = onForget
    }

    public var body: some View {
        ZStack(alignment: .bottom) {
            CDColor.canvas.opacity(max(0, 0.68 - Double(dragOffset / 400.0)))
                .ignoresSafeArea()
                .transition(.opacity)
                .onTapGesture(perform: onDismiss)

            VStack(alignment: .leading, spacing: 0) {
                // Drag handle
                Capsule()
                    .fill(CDColor.strongBorder)
                    .frame(width: 40, height: 4)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 10)
                    .padding(.bottom, 18)

                // Device header row
                HStack(spacing: 14) {
                    IconBadge(systemName: CDIcon.symbolName(for: device.kind))
                    VStack(alignment: .leading, spacing: 3) {
                        Text(device.alias)
                            .font(CDType.screenTitle)
                            .foregroundStyle(CDColor.textPrimary)
                            .lineLimit(1)
                        HStack(spacing: 6) {
                            Circle()
                                .fill(CDColor.online)
                                .frame(width: 7, height: 7)
                            Text(device.trustMode == .mutualTLS ? "Paired · Mutual TLS" : "Paired · PIN")
                                .font(CDType.secondary)
                                .foregroundStyle(CDColor.textSecondary)
                        }
                    }
                    Spacer()
                    Button(action: onDismiss) {
                        Image(systemName: "xmark")
                            .font(.system(size: 16, weight: .medium))
                            .foregroundStyle(CDColor.textSecondary)
                            .frame(width: CDSpacing.minTouchTarget, height: CDSpacing.minTouchTarget)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Close details")
                }
                .padding(.horizontal, CDSpacing.screenHorizontal)

                HairlineDivider()
                    .padding(.horizontal, CDSpacing.screenHorizontal)
                    .padding(.top, 20)

                SectionLabel("Fingerprint")
                    .padding(.horizontal, CDSpacing.screenHorizontal)
                    .padding(.top, 20)

                Text(HexCodec.shortFingerprint(device.fingerprint))
                    .font(CDType.monoCode)
                    .tracking(2.5)
                    .foregroundStyle(CDColor.textPrimary)
                    .padding(.horizontal, CDSpacing.screenHorizontal)
                    .padding(.top, 10)

                HairlineDivider()
                    .padding(.horizontal, CDSpacing.screenHorizontal)
                    .padding(.top, 22)

                if confirmingRemoval {
                    Text("You'll need to pair again.")
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.textSecondary)
                        .padding(.horizontal, CDSpacing.screenHorizontal)
                        .padding(.top, 18)

                    HStack(spacing: 12) {
                        SecondaryPillButton("Cancel") {
                            withAnimation(.easeInOut(duration: 0.14)) {
                                confirmingRemoval = false
                            }
                        }
                        PrimaryPillButton("Forget", destructive: true) {
                            onForget()
                        }
                    }
                    .padding(.horizontal, CDSpacing.screenHorizontal)
                    .padding(.top, 16)
                    .padding(.bottom, 28)
                } else {
                    Button {
                        withAnimation(.easeInOut(duration: 0.14)) {
                            confirmingRemoval = true
                        }
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: "trash")
                                .font(.system(size: 16))
                            Text("Forget device")
                                .font(CDType.body.weight(.medium))
                        }
                        .foregroundStyle(CDColor.destructive)
                        .frame(maxWidth: .infinity, minHeight: 56, alignment: .leading)
                        .padding(.horizontal, CDSpacing.screenHorizontal)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(.top, 8)
                    .padding(.bottom, 22)
                }
            }
            .frame(maxWidth: .infinity)
            .background(
                UnevenRoundedRectangle(
                    topLeadingRadius: 20,
                    bottomLeadingRadius: 0,
                    bottomTrailingRadius: 0,
                    topTrailingRadius: 20,
                    style: .continuous
                )
                .fill(CDColor.surface1)
                .overlay(
                    UnevenRoundedRectangle(
                        topLeadingRadius: 20,
                        bottomLeadingRadius: 0,
                        bottomTrailingRadius: 0,
                        topTrailingRadius: 20,
                        style: .continuous
                    )
                    .stroke(CDColor.border, lineWidth: 1)
                )
            )
            .offset(y: max(0, dragOffset))
            .gesture(
                DragGesture()
                    .onChanged { value in
                        dragOffset = max(0, value.translation.height)
                    }
                    .onEnded { value in
                        if value.translation.height > 90 || value.predictedEndTranslation.height > 180 {
                            onDismiss()
                        } else {
                            withAnimation(.spring(response: 0.3, dampingFraction: 0.82)) {
                                dragOffset = 0
                            }
                        }
                    }
            )
            .transition(.move(edge: .bottom))
            .animation(.spring(response: 0.28, dampingFraction: 0.84), value: confirmingRemoval)
        }
    }
}
