import CircleDropCore
import SwiftUI
#if canImport(QuickLook)
import QuickLook
#endif

/// Matches OpenPencil M7 (History). Tapping received files opens native QuickLook preview.
public struct HistoryView: View {
    @Bindable public var controller: CircleDropController
    @State private var previewURL: URL?

    public init(controller: CircleDropController) {
        self.controller = controller
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text("History")
                    .font(CDType.displayTitle)
                    .tracking(-0.64)
                    .foregroundStyle(CDColor.textPrimary)
                    .padding(.top, 20)

                if controller.history.isEmpty {
                    VStack(spacing: 10) {
                        Image(systemName: "clock")
                            .font(.system(size: 28))
                            .foregroundStyle(CDColor.textTertiary)
                        Text("No transfers yet")
                            .font(CDType.deviceName)
                            .foregroundStyle(CDColor.textPrimary)
                        Text("Sent and received files appear here.")
                            .font(CDType.secondary)
                            .foregroundStyle(CDColor.textSecondary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 110)
                } else {
                    let sections = groupedSections(controller.history)
                    ForEach(sections, id: \.title) { section in
                        SectionLabel(section.title)
                            .padding(.top, 26)
                            .padding(.bottom, 10)

                        GroupedCard {
                            ForEach(Array(section.entries.enumerated()), id: \.element.id) { idx, entry in
                                if idx > 0 {
                                    HairlineDivider()
                                }
                                historyRow(entry)
                            }
                        }
                    }
                }
            }
            .padding(.horizontal, CDSpacing.screenHorizontal)
            .padding(.bottom, 20)
        }
        .scrollIndicators(.hidden)
        #if canImport(QuickLook)
        .quickLookPreview($previewURL)
        #endif
    }

    private func historyRow(_ entry: HistoryEntry) -> some View {
        Button {
            if let url = controller.historyFileURL(for: entry) {
                previewURL = url
            } else if entry.direction == .received {
                controller.showNotice("File is no longer available on device.")
            }
        } label: {
            HStack(spacing: 14) {
                IconBadge(systemName: entry.direction == .sent ? "arrow.up.right" : "arrow.down.left")

                VStack(alignment: .leading, spacing: 3) {
                    Text(FileSanitizer.middleEllipsize(entry.fileName, maxChars: 26))
                        .font(CDType.deviceName)
                        .foregroundStyle(CDColor.textPrimary)
                        .lineLimit(1)
                    let verb = entry.direction == .sent ? "To" : "From"
                    Text("\(verb) \(entry.peerAlias) · \(FileSanitizer.formatBytes(entry.byteCount))")
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.textSecondary)
                        .lineLimit(1)
                }

                Spacer(minLength: 8)

                Text(Self.timeFormatter.string(from: entry.timestamp))
                    .font(CDType.caption)
                    .foregroundStyle(CDColor.textTertiary)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
            .frame(maxWidth: .infinity, minHeight: 74, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(CDPressStyle(pressedScale: 0.99))
    }

    private struct DaySection {
        let title: String
        let entries: [HistoryEntry]
    }

    private func groupedSections(_ entries: [HistoryEntry]) -> [DaySection] {
        let cal = Calendar.current
        var order: [String] = []
        var map: [String: [HistoryEntry]] = [:]
        for entry in entries {
            let key: String
            if cal.isDateInToday(entry.timestamp) {
                key = "Today"
            } else if cal.isDateInYesterday(entry.timestamp) {
                key = "Yesterday"
            } else {
                key = Self.dayFormatter.string(from: entry.timestamp)
            }
            if map[key] == nil {
                order.append(key)
            }
            map[key, default: []].append(entry)
        }
        return order.map { DaySection(title: $0, entries: map[$0] ?? []) }
    }

    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.timeStyle = .short
        f.dateStyle = .none
        return f
    }()

    private static let dayFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "MMM d"
        return f
    }()
}
