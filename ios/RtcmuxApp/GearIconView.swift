import SwiftUI

struct GearIconView: View {
    let active: Bool
    let onTap: () -> Void

    var body: some View {
        Button {
            Theme.hapticLight()
            onTap()
        } label: {
            Image(systemName: "gearshape.fill")
                .font(.system(size: 19, weight: .semibold))
                .foregroundColor(active ? Theme.bg : Theme.onSurface)
                .rotationEffect(.degrees(active ? 60 : 0))
                .frame(width: 42, height: 42)
                .background(
                    Circle()
                        .fill(active ? Theme.white : Color(red: 29.0 / 255.0, green: 29.0 / 255.0, blue: 29.0 / 255.0))
                )
                .overlay(
                    Circle()
                        .stroke(active ? Theme.white : Color(red: 51.0 / 255.0, green: 51.0 / 255.0, blue: 51.0 / 255.0), lineWidth: 1)
                )
                .animation(.spring(response: 0.30, dampingFraction: 0.72), value: active)
        }
        .buttonStyle(M3PressStyle(scale: 0.91))
        .accessibilityLabel("Settings")
    }
}
