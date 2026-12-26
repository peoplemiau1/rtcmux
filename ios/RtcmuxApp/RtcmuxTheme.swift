import SwiftUI
import UIKit

enum Theme {
    static let bg = Color(red: 0, green: 0, blue: 0)
    static let surface = Color(red: 16.0 / 255.0, green: 16.0 / 255.0, blue: 16.0 / 255.0)
    static let term = Color(red: 12.0 / 255.0, green: 12.0 / 255.0, blue: 12.0 / 255.0)
    static let border = Color(red: 30.0 / 255.0, green: 30.0 / 255.0, blue: 30.0 / 255.0)
    static let borderHi = Color(red: 68.0 / 255.0, green: 68.0 / 255.0, blue: 68.0 / 255.0)
    static let hairline = Color(red: 23.0 / 255.0, green: 23.0 / 255.0, blue: 23.0 / 255.0)
    static let white = Color.white
    static let muted = Color(red: 158.0 / 255.0, green: 158.0 / 255.0, blue: 158.0 / 255.0)
    static let dim = Color(red: 107.0 / 255.0, green: 107.0 / 255.0, blue: 107.0 / 255.0)
    static let logInfo = Color(red: 224.0 / 255.0, green: 224.0 / 255.0, blue: 224.0 / 255.0)
    static let logWarn = Color(red: 170.0 / 255.0, green: 170.0 / 255.0, blue: 170.0 / 255.0)
    static let chipDelActive = Color(red: 34.0 / 255.0, green: 34.0 / 255.0, blue: 34.0 / 255.0)

    // Material 3 dark monochrome tonal palette matching Android
    static let sheet = Color(red: 18.0 / 255.0, green: 18.0 / 255.0, blue: 18.0 / 255.0)
    static let sheetStroke = Color(red: 40.0 / 255.0, green: 40.0 / 255.0, blue: 40.0 / 255.0)
    static let card = Color(red: 27.0 / 255.0, green: 27.0 / 255.0, blue: 27.0 / 255.0)
    static let cardStroke = Color(red: 43.0 / 255.0, green: 43.0 / 255.0, blue: 43.0 / 255.0)
    static let cardHi = Color(red: 38.0 / 255.0, green: 38.0 / 255.0, blue: 38.0 / 255.0)
    static let badge = Color(red: 42.0 / 255.0, green: 42.0 / 255.0, blue: 42.0 / 255.0)
    static let field = Color(red: 19.0 / 255.0, green: 19.0 / 255.0, blue: 19.0 / 255.0)
    static let outline = Color(red: 58.0 / 255.0, green: 58.0 / 255.0, blue: 58.0 / 255.0)
    static let divider = Color(red: 41.0 / 255.0, green: 41.0 / 255.0, blue: 41.0 / 255.0)
    static let onSurface = Color(red: 243.0 / 255.0, green: 243.0 / 255.0, blue: 243.0 / 255.0)
    static let btnStroke = Color(red: 52.0 / 255.0, green: 52.0 / 255.0, blue: 52.0 / 255.0)

    static func hapticLight() {
        let gen = UIImpactFeedbackGenerator(style: .light)
        gen.impactOccurred()
    }

    static func fmtCompactRate(_ bps: UInt64) -> String {
        if bps < 1024 {
            return "\(bps)B"
        }
        if bps < 1024 * 1024 {
            return String(format: "%.0fK", Double(bps) / 1024.0)
        }
        return String(format: "%.1fM", Double(bps) / (1024.0 * 1024.0))
    }

    static func fmtDuration(_ ms: Int64) -> String {
        let clamped = max(0, ms)
        let sec = clamped / 1000
        let m = sec / 60
        let s = sec % 60
        if m >= 60 {
            return String(format: "%02d:%02d:%02d", m / 60, m % 60, s)
        }
        return String(format: "%02d:%02d", m, s)
    }
}

struct PillCardModifier: ViewModifier {
    let fill: Color
    let stroke: Color
    let radius: CGFloat
    let lineWidth: CGFloat

    func body(content: Content) -> some View {
        content
            .background(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .fill(fill)
            )
            .overlay(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .stroke(stroke, lineWidth: lineWidth)
            )
    }
}

extension View {
    func pillBox(
        fill: Color = Theme.card,
        stroke: Color = Theme.cardStroke,
        radius: CGFloat = 22,
        lineWidth: CGFloat = 1
    ) -> some View {
        modifier(PillCardModifier(fill: fill, stroke: stroke, radius: radius, lineWidth: lineWidth))
    }
}

struct M3PressStyle: ButtonStyle {
    var scale: CGFloat = 0.96

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? scale : 1.0)
            .opacity(configuration.isPressed ? 0.86 : 1.0)
            .animation(.spring(response: 0.20, dampingFraction: 0.72), value: configuration.isPressed)
    }
}

struct M3IconBadge: View {
    let systemName: String

    var body: some View {
        Image(systemName: systemName)
            .font(.system(size: 16, weight: .semibold))
            .foregroundColor(Theme.onSurface)
            .frame(width: 36, height: 36)
            .pillBox(fill: Theme.badge, stroke: Color(red: 51.0 / 255.0, green: 51.0 / 255.0, blue: 51.0 / 255.0), radius: 12)
    }
}

struct M3SheetCloseButton: View {
    let action: () -> Void

    var body: some View {
        Button {
            Theme.hapticLight()
            action()
        } label: {
            Image(systemName: "xmark")
                .font(.system(size: 13, weight: .bold))
                .foregroundColor(Theme.onSurface)
                .frame(width: 38, height: 38)
                .background(Circle().fill(Theme.cardHi))
                .overlay(Circle().stroke(Theme.btnStroke, lineWidth: 1))
        }
        .buttonStyle(M3PressStyle(scale: 0.91))
    }
}

struct M3SwitchView: View {
    let isOn: Bool

    var body: some View {
        ZStack {
            Capsule(style: .continuous)
                .fill(isOn ? Theme.white : Color(red: 35.0 / 255.0, green: 35.0 / 255.0, blue: 35.0 / 255.0))
                .frame(width: 52, height: 32)
                .overlay(
                    Capsule(style: .continuous)
                        .stroke(
                            isOn ? Color.clear : Color(red: 130.0 / 255.0, green: 130.0 / 255.0, blue: 130.0 / 255.0),
                            lineWidth: 2
                        )
                )

            HStack(spacing: 0) {
                if isOn {
                    Spacer(minLength: 0)
                }
                ZStack {
                    Circle()
                        .fill(isOn ? Theme.bg : Color(red: 174.0 / 255.0, green: 174.0 / 255.0, blue: 174.0 / 255.0))
                        .frame(width: isOn ? 24 : 16, height: isOn ? 24 : 16)

                    if isOn {
                        Image(systemName: "checkmark")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundColor(Theme.white)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                .frame(width: 32, height: 32)
                if !isOn {
                    Spacer(minLength: 0)
                }
            }
            .frame(width: 52, height: 32)
        }
        .animation(.spring(response: 0.26, dampingFraction: 0.78), value: isOn)
    }
}
