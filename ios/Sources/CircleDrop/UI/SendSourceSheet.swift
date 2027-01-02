import CircleDropCore
import SwiftUI
import UniformTypeIdentifiers
#if canImport(PhotosUI)
import PhotosUI
#endif

/// Streams a picked photo or video to a temporary file URL without loading large 4K videos into memory.
public struct StagedMediaFile: Transferable, Sendable {
    public let url: URL

    public static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { received in
            try Self.stage(received.file, fallbackExtension: "mov")
        }
        FileRepresentation(importedContentType: .image) { received in
            try Self.stage(received.file, fallbackExtension: "jpg")
        }
        FileRepresentation(importedContentType: .data) { received in
            try Self.stage(received.file, fallbackExtension: "bin")
        }
    }

    private static func stage(_ sourceURL: URL, fallbackExtension: String) throws -> StagedMediaFile {
        let fm = FileManager.default
        let stagingDir = fm.temporaryDirectory.appendingPathComponent("CircleDropSend", isDirectory: true)
        try? fm.createDirectory(at: stagingDir, withIntermediateDirectories: true)
        var name = FileSanitizer.sanitizeFileName(sourceURL.lastPathComponent)
        if (name as NSString).pathExtension.isEmpty {
            name += ".\(fallbackExtension)"
        }
        let dest = FileSanitizer.uniqueDestinationURL(in: stagingDir, fileName: name)
        try fm.copyItem(at: sourceURL, to: dest)
        return StagedMediaFile(url: dest)
    }
}

/// Dark CircleDrop bottom sheet letting the user pick either Photos & Videos or Files.
public struct SendSourceSheet: View {
    public let targetAlias: String
    public let onPickPhotos: () -> Void
    public let onPickFiles: () -> Void
    public let onDismiss: () -> Void

    @State private var dragOffset: CGFloat = 0

    public init(
        targetAlias: String,
        onPickPhotos: @escaping () -> Void,
        onPickFiles: @escaping () -> Void,
        onDismiss: @escaping () -> Void
    ) {
        self.targetAlias = targetAlias
        self.onPickPhotos = onPickPhotos
        self.onPickFiles = onPickFiles
        self.onDismiss = onDismiss
    }

    public var body: some View {
        ZStack(alignment: .bottom) {
            CDColor.canvas.opacity(max(0, 0.68 - Double(dragOffset / 400.0)))
                .ignoresSafeArea()
                .transition(.opacity)
                .onTapGesture(perform: onDismiss)

            VStack(alignment: .leading, spacing: 0) {
                Capsule()
                    .fill(CDColor.strongBorder)
                    .frame(width: 40, height: 4)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 10)
                    .padding(.bottom, 16)

                HStack {
                    Text("Send to \(targetAlias)")
                        .font(CDType.screenTitle)
                        .foregroundStyle(CDColor.textPrimary)
                        .lineLimit(1)
                    Spacer()
                    Button(action: onDismiss) {
                        Image(systemName: "xmark")
                            .font(.system(size: 16, weight: .medium))
                            .foregroundStyle(CDColor.textSecondary)
                            .frame(width: CDSpacing.minTouchTarget, height: CDSpacing.minTouchTarget)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Close")
                }
                .padding(.horizontal, CDSpacing.screenHorizontal)

                GroupedCard(surface: CDColor.surface2) {
                    sourceRow(
                        icon: "photo.on.rectangle.angled",
                        title: "Photos & Videos",
                        subtitle: "Pick from Photos library",
                        action: onPickPhotos
                    )
                    HairlineDivider()
                    sourceRow(
                        icon: "folder",
                        title: "Files",
                        subtitle: "Browse iCloud Drive and device",
                        action: onPickFiles
                    )
                }
                .padding(.horizontal, CDSpacing.screenHorizontal)
                .padding(.top, 18)
                .padding(.bottom, 28)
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
                        if value.translation.height > 80 || value.predictedEndTranslation.height > 160 {
                            onDismiss()
                        } else {
                            withAnimation(.spring(response: 0.3, dampingFraction: 0.82)) {
                                dragOffset = 0
                            }
                        }
                    }
            )
            .transition(.move(edge: .bottom))
        }
    }

    private func sourceRow(icon: String, title: String, subtitle: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 14) {
                IconBadge(systemName: icon)
                VStack(alignment: .leading, spacing: 3) {
                    Text(title)
                        .font(CDType.deviceName)
                        .foregroundStyle(CDColor.textPrimary)
                    Text(subtitle)
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.textSecondary)
                }
                Spacer()
                Image(systemName: "chevron.right")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(CDColor.textTertiary)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
            .frame(maxWidth: .infinity, minHeight: CDSpacing.deviceRowMinHeight, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(CDPressStyle(pressedScale: 0.99))
    }
}
