import CircleDropCore
import SwiftUI

public struct GroupedCard<Content: View>: View {
    private let surface: Color
    private let content: Content

    public init(surface: Color = CDColor.surface1, @ViewBuilder content: () -> Content) {
        self.surface = surface
        self.content = content()
    }

    public var body: some View {
        VStack(spacing: 0) {
            content
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(surface)
        .clipShape(RoundedRectangle(cornerRadius: CDSpacing.cardRadius, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: CDSpacing.cardRadius, style: .continuous)
                .stroke(CDColor.border, lineWidth: 1)
        )
    }
}

public struct HairlineDivider: View {
    public var insetStart: CGFloat = 0

    public init(insetStart: CGFloat = 0) {
        self.insetStart = insetStart
    }

    public var body: some View {
        Rectangle()
            .fill(CDColor.border)
            .frame(height: 1)
            .padding(.leading, insetStart)
    }
}

public struct SectionLabel: View {
    public let text: String
    public var trailing: String? = nil

    public init(_ text: String, trailing: String? = nil) {
        self.text = text
        self.trailing = trailing
    }

    public var body: some View {
        HStack {
            Text(text.uppercased())
                .font(CDType.sectionLabel)
                .tracking(1.2)
                .foregroundStyle(CDColor.textTertiary)
            Spacer()
            if let trailing, !trailing.isEmpty {
                Text(trailing)
                    .font(CDType.secondary)
                    .foregroundStyle(CDColor.textSecondary)
            }
        }
    }
}

public struct IconBadge: View {
    public let systemName: String
    public var selected: Bool = false
    public var size: CGFloat = CDSpacing.iconBoxSize

    public init(systemName: String, selected: Bool = false, size: CGFloat = CDSpacing.iconBoxSize) {
        self.systemName = systemName
        self.selected = selected
        self.size = size
    }

    public var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: CDSpacing.iconBoxRadius, style: .continuous)
                .fill(selected ? CDColor.surface3 : CDColor.surface2)
                .overlay(
                    RoundedRectangle(cornerRadius: CDSpacing.iconBoxRadius, style: .continuous)
                        .stroke(selected ? CDColor.textPrimary.opacity(0.7) : CDColor.border, lineWidth: 1)
                )
            Image(systemName: systemName)
                .font(.system(size: 17, weight: .regular))
                .foregroundStyle(CDColor.textPrimary)
        }
        .frame(width: size, height: size)
    }
}

public struct OnlineStatusDot: View {
    public let online: Bool
    @State private var pulsing = false

    public init(online: Bool) {
        self.online = online
    }

    public var body: some View {
        ZStack {
            if online {
                Circle()
                    .fill(CDColor.online.opacity(pulsing ? 0.0 : 0.32))
                    .frame(width: 7, height: 7)
                    .scaleEffect(pulsing ? 2.1 : 1.0)
                    .animation(.easeOut(duration: 2.0).repeatForever(autoreverses: false), value: pulsing)
            }
            Circle()
                .fill(online ? CDColor.online : CDColor.offlineDot)
                .frame(width: 7, height: 7)
        }
        .frame(width: 10, height: 10)
        .onAppear { pulsing = online }
        .onChange(of: online) { _, newValue in pulsing = newValue }
    }
}

public struct DeviceRow: View {
    public let alias: String
    public let statusText: String
    public let online: Bool
    public let kind: DeviceKind
    public var selected: Bool = false
    public let onSelect: () -> Void
    public var onDetails: (() -> Void)? = nil

    public init(
        alias: String,
        statusText: String,
        online: Bool,
        kind: DeviceKind,
        selected: Bool = false,
        onSelect: @escaping () -> Void,
        onDetails: (() -> Void)? = nil
    ) {
        self.alias = alias
        self.statusText = statusText
        self.online = online
        self.kind = kind
        self.selected = selected
        self.onSelect = onSelect
        self.onDetails = onDetails
    }

    public var body: some View {
        HStack(spacing: 0) {
            Button(action: onSelect) {
                HStack(spacing: 14) {
                    IconBadge(systemName: CDIcon.symbolName(for: kind), selected: selected)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(alias)
                            .font(CDType.deviceName)
                            .foregroundStyle(CDColor.textPrimary)
                            .lineLimit(1)
                        HStack(spacing: 5) {
                            OnlineStatusDot(online: online)
                            Text(statusText)
                                .font(CDType.secondary)
                                .foregroundStyle(CDColor.textSecondary)
                                .lineLimit(1)
                        }
                    }
                    Spacer(minLength: 8)
                    if selected {
                        ZStack {
                            Circle()
                                .fill(CDColor.textPrimary)
                                .frame(width: 22, height: 22)
                            Image(systemName: "checkmark")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundStyle(CDColor.canvas)
                        }
                        .transition(.scale(scale: 0.4).combined(with: .opacity))
                    }
                }
                .padding(.leading, 16)
                .padding(.vertical, 14)
                .frame(maxWidth: .infinity, minHeight: CDSpacing.deviceRowMinHeight, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(CDPressStyle(pressedScale: 0.99))

            if let onDetails {
                Button(action: onDetails) {
                    Image(systemName: "chevron.right")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(CDColor.textTertiary)
                        .frame(width: CDSpacing.minTouchTarget, height: CDSpacing.deviceRowMinHeight)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("\(alias) details")
            } else {
                Image(systemName: "chevron.right")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(CDColor.textTertiary)
                    .padding(.trailing, 16)
            }
        }
        .background(selected ? CDColor.surface2 : Color.clear)
        .animation(.spring(response: 0.28, dampingFraction: 0.8), value: selected)
    }
}

public struct CDPressStyle: ButtonStyle {
    public var pressedScale: CGFloat = 0.97

    public init(pressedScale: CGFloat = 0.97) {
        self.pressedScale = pressedScale
    }

    public func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? pressedScale : 1.0)
            .opacity(configuration.isPressed ? 0.88 : 1.0)
            .animation(.spring(response: 0.22, dampingFraction: 0.78), value: configuration.isPressed)
    }
}

public struct PrimaryPillButton: View {
    public let title: String
    public var enabled: Bool = true
    public var destructive: Bool = false
    public let action: () -> Void

    public init(_ title: String, enabled: Bool = true, destructive: Bool = false, action: @escaping () -> Void) {
        self.title = title
        self.enabled = enabled
        self.destructive = destructive
        self.action = action
    }

    public var body: some View {
        Button(action: action) {
            Text(title)
                .font(CDType.button)
                .foregroundStyle(
                    !enabled ? CDColor.textTertiary :
                    destructive ? CDColor.canvas : CDColor.primaryText
                )
                .lineLimit(1)
                .frame(maxWidth: .infinity, minHeight: CDSpacing.primaryButtonHeight)
                .padding(.horizontal, 20)
                .background(
                    Capsule()
                        .fill(
                            !enabled ? CDColor.surface3 :
                            destructive ? CDColor.destructive : CDColor.primaryBg
                        )
                )
        }
        .buttonStyle(CDPressStyle())
        .disabled(!enabled)
    }
}

public struct SecondaryPillButton: View {
    public let title: String
    public var enabled: Bool = true
    public var destructive: Bool = false
    public let action: () -> Void

    public init(_ title: String, enabled: Bool = true, destructive: Bool = false, action: @escaping () -> Void) {
        self.title = title
        self.enabled = enabled
        self.destructive = destructive
        self.action = action
    }

    public var body: some View {
        Button(action: action) {
            Text(title)
                .font(CDType.secondaryButton)
                .foregroundStyle(
                    !enabled ? CDColor.textTertiary :
                    destructive ? CDColor.destructive : CDColor.textPrimary
                )
                .lineLimit(1)
                .frame(maxWidth: .infinity, minHeight: CDSpacing.secondaryButtonHeight)
                .padding(.horizontal, 20)
                .background(Capsule().fill(Color.clear))
                .overlay(
                    Capsule()
                        .stroke(
                            destructive ? CDColor.destructive.opacity(0.55) : CDColor.border,
                            lineWidth: 1
                        )
                )
        }
        .buttonStyle(CDPressStyle())
        .disabled(!enabled)
    }
}

/// Custom Linear-style emerald toggle matching M1 / M1b (emerald track + dark thumb when ON).
public struct CircleDropToggle: View {
    @Binding public var isOn: Bool

    public init(isOn: Binding<Bool>) {
        self._isOn = isOn
    }

    public var body: some View {
        Button {
            withAnimation(.spring(response: 0.28, dampingFraction: 0.78)) {
                isOn.toggle()
            }
        } label: {
            ZStack(alignment: isOn ? .trailing : .leading) {
                Capsule()
                    .fill(isOn ? CDColor.online : CDColor.surface3)
                    .overlay(
                        Capsule()
                            .stroke(isOn ? Color.clear : CDColor.border, lineWidth: 1)
                    )
                    .frame(width: 52, height: 30)
                Circle()
                    .fill(isOn ? CDColor.canvas : CDColor.textSecondary)
                    .frame(width: 24, height: 24)
                    .padding(3)
            }
            .frame(minWidth: CDSpacing.minTouchTarget, minHeight: CDSpacing.minTouchTarget)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .sensoryFeedback(.selection, trigger: isOn)
        .accessibilityAddTraits(.isToggle)
        .accessibilityValue(isOn ? "On" : "Off")
    }
}

public struct FloatingTabBar: View {
    @Binding public var activeTab: AppTab

    public init(activeTab: Binding<AppTab>) {
        self._activeTab = activeTab
    }

    private var activeIndex: Int {
        AppTab.allCases.firstIndex(of: activeTab) ?? 0
    }

    public var body: some View {
        let tabs = AppTab.allCases
        GeometryReader { geo in
            let inset: CGFloat = 6
            let spacing: CGFloat = 4
            let innerWidth = max(0, geo.size.width - inset * 2)
            let tabWidth = (innerWidth - spacing * CGFloat(tabs.count - 1)) / CGFloat(tabs.count)
            let pillOffset = CGFloat(activeIndex) * (tabWidth + spacing)

            ZStack(alignment: .leading) {
                // Smooth geometry-driven sliding capsule (reliable inside safeAreaInset)
                Capsule()
                    .fill(CDColor.surface3)
                    .frame(width: tabWidth, height: geo.size.height - inset * 2)
                    .offset(x: pillOffset)
                    .animation(.interactiveSpring(response: 0.34, dampingFraction: 0.76), value: activeIndex)

                HStack(spacing: spacing) {
                    ForEach(tabs, id: \.self) { tab in
                        let isActive = tab == activeTab
                        Button {
                            activeTab = tab
                        } label: {
                            HStack(spacing: 6) {
                                Image(systemName: iconName(for: tab))
                                    .font(.system(size: 16, weight: isActive ? .medium : .regular))
                                    .scaleEffect(isActive ? 1.04 : 0.92)
                                    .symbolEffect(.bounce, value: isActive)
                                Text(tab.rawValue)
                                    .font(.system(size: 13, weight: isActive ? .medium : .regular))
                                    .lineLimit(1)
                            }
                            .foregroundStyle(isActive ? CDColor.textPrimary : CDColor.textTertiary)
                            .frame(width: tabWidth, height: geo.size.height - inset * 2)
                            .contentShape(Capsule())
                        }
                        .buttonStyle(.plain)
                        .animation(.spring(response: 0.28, dampingFraction: 0.8), value: isActive)
                        .accessibilityAddTraits(isActive ? [.isSelected] : [])
                    }
                }
            }
            .padding(inset)
        }
        .frame(height: CDSpacing.tabBarHeight)
        .background(
            Capsule()
                .fill(CDColor.tabBarBg)
                .overlay(Capsule().stroke(CDColor.border, lineWidth: 1))
        )
        .padding(.horizontal, 16)
        .padding(.top, 6)
        .padding(.bottom, 10)
        .sensoryFeedback(.selection, trigger: activeTab)
    }

    private func iconName(for tab: AppTab) -> String {
        switch tab {
        case .home: return "house"
        case .history: return "clock"
        case .settings: return "gearshape"
        }
    }
}

public struct TopBackHeader: View {
    public let title: String
    public let onBack: () -> Void

    public init(title: String, onBack: @escaping () -> Void) {
        self.title = title
        self.onBack = onBack
    }

    public var body: some View {
        HStack(spacing: 6) {
            Button(action: onBack) {
                Image(systemName: "arrow.left")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundStyle(CDColor.textPrimary)
                    .frame(width: CDSpacing.minTouchTarget, height: CDSpacing.minTouchTarget)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Back")

            Text(title)
                .font(CDType.screenTitle)
                .foregroundStyle(CDColor.textPrimary)
                .lineLimit(1)

            Spacer()
        }
        .padding(.horizontal, 8)
        .padding(.top, 4)
    }
}

public struct PinBoxesView: View {
    @Binding public var pin: String
    @FocusState private var isFocused: Bool

    public init(pin: Binding<String>) {
        self._pin = pin
    }

    public var body: some View {
        ZStack {
            TextField("", text: $pin)
                #if os(iOS)
                .keyboardType(.numberPad)
                #endif
                .textContentType(.oneTimeCode)
                .focused($isFocused)
                .opacity(0.01)
                .frame(height: 1)
                .onChange(of: pin) { _, newValue in
                    let digits = String(newValue.filter(\.isNumber).prefix(6))
                    if digits != newValue { pin = digits }
                }

            HStack(spacing: 8) {
                ForEach(0..<6, id: \.self) { idx in
                    let chars = Array(pin)
                    let ch = idx < chars.count ? String(chars[idx]) : ""
                    let active = idx == chars.count || (idx == 5 && chars.count == 6)
                    ZStack {
                        RoundedRectangle(cornerRadius: 12, style: .continuous)
                            .fill(CDColor.surface1)
                            .overlay(
                                RoundedRectangle(cornerRadius: 12, style: .continuous)
                                    .stroke(active ? CDColor.textPrimary : CDColor.border, lineWidth: active ? 1.5 : 1)
                            )
                        if !ch.isEmpty {
                            Text(ch)
                                .font(CDType.monoPinDigit)
                                .foregroundStyle(CDColor.textPrimary)
                                .transition(.scale(scale: 0.6).combined(with: .opacity))
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .frame(height: 54)
                    .scaleEffect(active ? 1.02 : 1.0)
                    .animation(.spring(response: 0.24, dampingFraction: 0.78), value: pin)
                }
            }
            .contentShape(Rectangle())
            .onTapGesture { isFocused = true }
        }
        .onAppear { isFocused = true }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("6-digit PIN entry, \(pin.count) of 6 digits entered")
    }
}
