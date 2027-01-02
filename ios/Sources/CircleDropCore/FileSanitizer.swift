import Foundation

public enum FileSanitizer {
    public static func sanitizeFileName(_ raw: String) -> String {
        let base = raw
            .replacingOccurrences(of: "\\", with: "/")
            .split(separator: "/")
            .last
            .map(String.init) ?? "file"

        let filteredScalars = base.unicodeScalars.filter { scalar in
            scalar.value >= 0x20 && scalar.value != 0x7F &&
            scalar != ":" && scalar != "*" && scalar != "?" &&
            scalar != "\"" && scalar != "<" && scalar != ">" && scalar != "|"
        }
        var cleaned = String(String.UnicodeScalarView(filteredScalars))
            .trimmingCharacters(in: .whitespacesAndNewlines)

        while cleaned.hasPrefix(".") {
            cleaned.removeFirst()
        }
        if cleaned.isEmpty || cleaned == "." || cleaned == ".." {
            return "file"
        }
        if cleaned.count > 180 {
            let ext = (cleaned as NSString).pathExtension
            let stem = (cleaned as NSString).deletingPathExtension
            if !ext.isEmpty && ext.count <= 16 {
                cleaned = String(stem.prefix(160)) + "." + ext
            } else {
                cleaned = String(cleaned.prefix(180))
            }
        }
        return cleaned
    }

    public static func uniqueDestinationURL(in directory: URL, fileName: String) -> URL {
        let safe = sanitizeFileName(fileName)
        let fm = FileManager.default
        var candidate = directory.appendingPathComponent(safe)
        if !fm.fileExists(atPath: candidate.path) {
            return candidate
        }
        let ext = (safe as NSString).pathExtension
        let stem = (safe as NSString).deletingPathExtension
        for idx in 1...9999 {
            let name = ext.isEmpty ? "\(stem) (\(idx))" : "\(stem) (\(idx)).\(ext)"
            candidate = directory.appendingPathComponent(name)
            if !fm.fileExists(atPath: candidate.path) {
                return candidate
            }
        }
        return directory.appendingPathComponent("\(UUID().uuidString)-\(safe)")
    }

    public static func middleEllipsize(_ name: String, maxChars: Int = 28) -> String {
        guard name.count > maxChars, maxChars >= 10 else { return name }
        let keep = (maxChars - 3) / 2
        let tail = maxChars - 3 - keep
        return "\(name.prefix(keep))...\(name.suffix(tail))"
    }

    public static func formatBytes(_ bytes: UInt64) -> String {
        let units = ["B", "KB", "MB", "GB", "TB"]
        var value = Double(bytes)
        var idx = 0
        while value >= 1024.0 && idx < units.count - 1 {
            value /= 1024.0
            idx += 1
        }
        if idx == 0 {
            return "\(bytes) B"
        }
        if value >= 100 {
            return String(format: "%.0f %@", value, units[idx])
        }
        let formatted = String(format: "%.1f", value)
        let trimmed = formatted.hasSuffix(".0") ? String(formatted.dropLast(2)) : formatted
        return "\(trimmed) \(units[idx])"
    }

    public static func formatSpeed(_ bytesPerSec: Double) -> String {
        guard bytesPerSec > 0 else { return "0 B/s" }
        return "\(formatBytes(UInt64(bytesPerSec)))/s"
    }

    public static func formatEta(seconds: Int) -> String {
        if seconds <= 1 { return "1s left" }
        if seconds < 60 { return "\(seconds)s left" }
        let mins = seconds / 60
        let rem = seconds % 60
        return rem == 0 ? "\(mins)m left" : "\(mins)m \(rem)s left"
    }
}
