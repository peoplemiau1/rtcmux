import SwiftUI
import UIKit

enum Theme {
    static let bg = Color(red: 0, green: 0, blue: 0)
    static let surface = Color(red: 10.0 / 255.0, green: 10.0 / 255.0, blue: 10.0 / 255.0)
    static let term = Color(red: 5.0 / 255.0, green: 5.0 / 255.0, blue: 5.0 / 255.0)
    static let border = Color(red: 30.0 / 255.0, green: 30.0 / 255.0, blue: 30.0 / 255.0)
    static let borderHi = Color(red: 68.0 / 255.0, green: 68.0 / 255.0, blue: 68.0 / 255.0)
    static let hairline = Color(red: 23.0 / 255.0, green: 23.0 / 255.0, blue: 23.0 / 255.0)
    static let white = Color.white
    static let muted = Color(red: 136.0 / 255.0, green: 136.0 / 255.0, blue: 136.0 / 255.0)
    static let dim = Color(red: 74.0 / 255.0, green: 74.0 / 255.0, blue: 74.0 / 255.0)
    static let logInfo = Color(red: 224.0 / 255.0, green: 224.0 / 255.0, blue: 224.0 / 255.0)
    static let logWarn = Color(red: 170.0 / 255.0, green: 170.0 / 255.0, blue: 170.0 / 255.0)
    static let chipDelActive = Color(red: 85.0 / 255.0, green: 85.0 / 255.0, blue: 85.0 / 255.0)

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

    func body(content: Content) -> some View {
        content
            .background(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .fill(fill)
            )
            .overlay(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .stroke(stroke, lineWidth: 1)
            )
    }
}

extension View {
    func pillBox(fill: Color = Theme.surface, stroke: Color = Theme.border, radius: CGFloat = 16) -> some View {
        modifier(PillCardModifier(fill: fill, stroke: stroke, radius: radius))
    }
}
