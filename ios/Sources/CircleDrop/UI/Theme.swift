import SwiftUI

public enum CDColor {
    public static let canvas = Color(hex: 0x08090A)
    public static let surface1 = Color(hex: 0x101112)
    public static let surface2 = Color(hex: 0x16181A)
    public static let surface3 = Color(hex: 0x1E2023)
    public static let border = Color(hex: 0x23262B)
    public static let strongBorder = Color(hex: 0x34383F)
    public static let textPrimary = Color(hex: 0xF4F5F5)
    public static let textSecondary = Color(hex: 0x9BA1A6)
    public static let textTertiary = Color(hex: 0x80868D)
    public static let primaryBg = Color(hex: 0xF4F5F5)
    public static let primaryText = Color(hex: 0x08090A)
    public static let online = Color(hex: 0x3ECF8E)
    public static let offlineDot = Color(hex: 0x5C6068)
    public static let warning = Color(hex: 0xE8B34B)
    public static let destructive = Color(hex: 0xE5534B)
    public static let tabBarBg = Color(hex: 0x101112).opacity(0.92)
}

public enum CDSpacing {
    public static let screenHorizontal: CGFloat = 20
    public static let section: CGFloat = 24
    public static let cardRadius: CGFloat = 16
    public static let iconBoxSize: CGFloat = 40
    public static let iconBoxRadius: CGFloat = 10
    public static let primaryButtonHeight: CGFloat = 56
    public static let secondaryButtonHeight: CGFloat = 52
    public static let minTouchTarget: CGFloat = 44
    public static let deviceRowMinHeight: CGFloat = 72
    public static let tabBarHeight: CGFloat = 64
}

public enum CDType {
    public static let displayTitle = Font.system(size: 32, weight: .semibold)
    public static let screenTitle = Font.system(size: 24, weight: .semibold)
    /// Minimum 12pt per OpenPencil accessibility audit.
    public static let sectionLabel = Font.system(size: 12, weight: .semibold)
    public static let deviceName = Font.system(size: 17, weight: .medium)
    public static let body = Font.system(size: 15, weight: .regular)
    public static let secondary = Font.system(size: 13, weight: .regular)
    public static let caption = Font.system(size: 12, weight: .regular)
    public static let button = Font.system(size: 16, weight: .semibold)
    public static let secondaryButton = Font.system(size: 15, weight: .semibold)
    public static let percentage = Font.system(size: 56, weight: .light)
    public static let monoCode = Font.system(size: 28, weight: .medium, design: .monospaced)
    public static let monoPinDigit = Font.system(size: 22, weight: .medium, design: .monospaced)
    public static let monoDetail = Font.system(size: 14, weight: .regular, design: .monospaced)
}

extension Color {
    init(hex: UInt32) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b)
    }
}
