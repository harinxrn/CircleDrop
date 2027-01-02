import CircleDropCore
import SwiftUI

/// Matches OpenPencil M6 (Sending), M6b (Transfer complete), and M6c (Clipboard sent).
public struct TransferFocusView: View {
    @Bindable public var controller: CircleDropController
    public let onSendMore: () -> Void

    public init(controller: CircleDropController, onSendMore: @escaping () -> Void) {
        self.controller = controller
        self.onSendMore = onSendMore
    }

    public var body: some View {
        if let tx = controller.activeTransfer {
            let isDone: Bool = {
                if case .completed = tx.phase { return true }
                return false
            }()
            let isFailed: Bool = {
                if case .failed = tx.phase { return true }
                return false
            }()
            let hasFailedItems = tx.items.contains {
                if case .failed = $0.state { return true }
                return false
            }

            VStack(alignment: .leading, spacing: 0) {
                Text(
                    isDone ? "Sent to \(tx.targetAlias)" :
                    isFailed ? "Transfer failed" :
                    "Sending to \(tx.targetAlias)"
                )
                    .font(CDType.screenTitle)
                    .foregroundStyle(CDColor.textPrimary)
                    .padding(.top, 20)

                Text("\(tx.overallPercent)%")
                    .font(CDType.percentage)
                    .tracking(-1.68)
                    .foregroundStyle(CDColor.textPrimary)
                    .contentTransition(.numericText())
                    .animation(.spring(response: 0.35, dampingFraction: 0.85), value: tx.overallPercent)
                    .padding(.top, 28)

                // Thin 3pt emerald (or red on failure) progress bar
                GeometryReader { geo in
                    ZStack(alignment: .leading) {
                        Capsule()
                            .fill(CDColor.border)
                            .frame(height: 3)
                        Capsule()
                            .fill(isFailed ? CDColor.destructive : CDColor.online)
                            .frame(width: max(0, geo.size.width * CGFloat(tx.overallPercent) / 100.0), height: 3)
                            .animation(.spring(response: 0.35, dampingFraction: 0.88), value: tx.overallPercent)
                    }
                }
                .frame(height: 3)
                .padding(.top, 16)

                // Meta line below progress bar
                switch tx.kind {
                case .files:
                    HStack {
                        if isDone {
                            Text("\(tx.items.count) \(tx.items.count == 1 ? "file" : "files") · \(FileSanitizer.formatBytes(tx.bytesTotal))")
                                .font(CDType.secondary)
                                .foregroundStyle(CDColor.textSecondary)
                            Spacer()
                            Image(systemName: "checkmark")
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundStyle(CDColor.online)
                        } else {
                            let etaPart = tx.etaSeconds.map { " · \(FileSanitizer.formatEta(seconds: $0))" } ?? ""
                            Text("\(FileSanitizer.formatSpeed(tx.bytesPerSec))\(etaPart)")
                                .font(CDType.secondary)
                                .foregroundStyle(CDColor.textSecondary)
                            Spacer()
                            Text(FileSanitizer.formatBytes(tx.bytesSent))
                                .font(CDType.secondary)
                                .foregroundStyle(CDColor.textSecondary)
                        }
                    }
                    .padding(.top, 14)

                    SectionLabel("Files")
                        .padding(.top, 32)
                        .padding(.bottom, 10)

                    ScrollView {
                        GroupedCard {
                            ForEach(Array(tx.items.enumerated()), id: \.element.id) { idx, item in
                                if idx > 0 {
                                    HairlineDivider()
                                }
                                fileRow(item)
                            }
                        }
                    }
                    .scrollIndicators(.hidden)

                case .clipboard(let preview):
                    SectionLabel("Clipboard")
                        .padding(.top, 36)
                        .padding(.bottom, 10)

                    GroupedCard {
                        HStack(spacing: 12) {
                            Image(systemName: "doc.on.clipboard")
                                .font(.system(size: 17))
                                .foregroundStyle(CDColor.textSecondary)
                            Text(preview)
                                .font(CDType.body)
                                .foregroundStyle(CDColor.textPrimary)
                                .lineLimit(2)
                            Spacer()
                            Image(systemName: "checkmark")
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundStyle(CDColor.online)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 18)
                    }

                    Spacer()
                }

                if case .failed(let msg) = tx.phase {
                    Text(msg)
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.destructive)
                        .padding(.top, 12)
                }

                Spacer(minLength: 16)

                if isDone {
                    VStack(spacing: 12) {
                        PrimaryPillButton("Done") {
                            controller.dismissTransfer()
                        }
                        SecondaryPillButton("Send more") {
                            controller.dismissTransfer()
                            onSendMore()
                        }
                    }
                } else if isFailed {
                    VStack(spacing: 12) {
                        if hasFailedItems {
                            PrimaryPillButton("Retry failed") {
                                controller.retryFailedItems()
                            }
                            SecondaryPillButton("Done") {
                                controller.dismissTransfer()
                            }
                        } else {
                            PrimaryPillButton("Done") {
                                controller.dismissTransfer()
                            }
                        }
                    }
                } else {
                    SecondaryPillButton("Cancel") {
                        controller.cancelTransfer()
                    }
                }
            }
            .padding(.horizontal, CDSpacing.screenHorizontal)
            .padding(.bottom, 20)
        } else {
            EmptyView()
        }
    }

    private func fileRow(_ item: FileTransferItem) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "doc.text")
                .font(.system(size: 17))
                .foregroundStyle(CDColor.textSecondary)
                .frame(width: 24)

            VStack(alignment: .leading, spacing: 3) {
                Text(FileSanitizer.middleEllipsize(item.fileName, maxChars: 28))
                    .font(CDType.body)
                    .foregroundStyle(CDColor.textPrimary)
                    .lineLimit(1)

                if case .failed = item.state {
                    Text("\(FileSanitizer.formatBytes(item.size)) · Failed")
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.textSecondary)
                } else {
                    Text(FileSanitizer.formatBytes(item.size))
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.textSecondary)
                }
            }

            Spacer(minLength: 8)

            switch item.state {
            case .done:
                Image(systemName: "checkmark")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(CDColor.online)
            case .active(let pct):
                Text(String(format: "%.1f%%", pct))
                    .font(CDType.secondary)
                    .foregroundStyle(CDColor.textPrimary)
            case .waiting:
                Image(systemName: "clock")
                    .font(.system(size: 15))
                    .foregroundStyle(CDColor.textTertiary)
            case .failed:
                Button {
                    controller.retryFailedItem(item)
                } label: {
                    HStack(spacing: 6) {
                        Image(systemName: "exclamationmark.triangle")
                            .font(.system(size: 15))
                            .foregroundStyle(CDColor.destructive)
                        Text("Retry")
                            .font(CDType.secondary)
                            .foregroundStyle(CDColor.textPrimary)
                    }
                    .frame(minWidth: CDSpacing.minTouchTarget, minHeight: CDSpacing.minTouchTarget)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(minHeight: 64)
    }
}
