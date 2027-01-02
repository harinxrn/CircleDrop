import CircleDropCore
import SwiftUI

/// CircleDrop circular downward-arrow brand mark (24pt default, 1.5pt stroke).
public struct CircleDropBrandMark: View {
    public var size: CGFloat = 24
    public var color: Color = CDColor.textPrimary

    public init(size: CGFloat = 24, color: Color = CDColor.textPrimary) {
        self.size = size
        self.color = color
    }

    public var body: some View {
        Canvas { ctx, canvasSize in
            let w = canvasSize.width
            let h = canvasSize.height
            let stroke = max(1.5, w * 0.065)

            let circleRect = CGRect(x: stroke, y: stroke, width: w - stroke * 2, height: h - stroke * 2)
            ctx.stroke(Path(ellipseIn: circleRect), with: .color(color), lineWidth: stroke)

            var arrow = Path()
            arrow.move(to: CGPoint(x: w * 0.5, y: h * 0.29))
            arrow.addLine(to: CGPoint(x: w * 0.5, y: h * 0.71))
            arrow.move(to: CGPoint(x: w * 0.32, y: h * 0.525))
            arrow.addLine(to: CGPoint(x: w * 0.5, y: h * 0.71))
            arrow.addLine(to: CGPoint(x: w * 0.68, y: h * 0.525))

            ctx.stroke(
                arrow,
                with: .color(color),
                style: StrokeStyle(lineWidth: stroke, lineCap: .round, lineJoin: .round)
            )
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

public enum CDIcon {
    public static func symbolName(for kind: DeviceKind) -> String {
        switch kind {
        case .laptop: return "laptopcomputer"
        case .tv: return "tv"
        case .phone: return "iphone"
        }
    }
}
