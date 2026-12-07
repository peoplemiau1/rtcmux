import SwiftUI

struct GearIconView: View {
    let active: Bool
    let onTap: () -> Void

    @State private var isPressed = false

    var body: some View {
        Canvas { ctx, size in
            let w = size.width
            let h = size.height
            let cx = w / 2.0
            let cy = h / 2.0

            let fillColor = active ? Theme.white : Theme.surface
            let strokeColor = active ? Theme.white : Theme.borderHi
            let iconColor = active ? Theme.bg : Theme.white

            let inset: CGFloat = 0.75
            let bgRect = CGRect(x: inset, y: inset, width: w - inset * 2.0, height: h - inset * 2.0)
            ctx.fill(Path(ellipseIn: bgRect), with: .color(fillColor))
            ctx.stroke(Path(ellipseIn: bgRect), with: .color(strokeColor), lineWidth: 1.0)

            let rBody: CGFloat = 5.3
            let rToothStart: CGFloat = 4.5
            let rToothEnd: CGFloat = 6.7
            let rHole: CGFloat = 2.5

            for i in 0..<8 {
                let rad = Double(i) * 45.0 * .pi / 180.0
                let c = CGFloat(cos(rad))
                let s = CGFloat(sin(rad))
                var tooth = Path()
                tooth.move(to: CGPoint(x: cx + c * rToothStart, y: cy + s * rToothStart))
                tooth.addLine(to: CGPoint(x: cx + c * rToothEnd, y: cy + s * rToothEnd))
                ctx.stroke(
                    tooth,
                    with: .color(iconColor),
                    style: StrokeStyle(lineWidth: 2.3, lineCap: .round)
                )
            }

            let bodyRect = CGRect(x: cx - rBody, y: cy - rBody, width: rBody * 2.0, height: rBody * 2.0)
            ctx.fill(Path(ellipseIn: bodyRect), with: .color(iconColor))

            let holeRect = CGRect(x: cx - rHole, y: cy - rHole, width: rHole * 2.0, height: rHole * 2.0)
            ctx.fill(Path(ellipseIn: holeRect), with: .color(fillColor))
        }
        .frame(width: 34, height: 34)
        .rotationEffect(.degrees(active ? 60 : 0))
        .scaleEffect(isPressed ? 0.90 : 1.0)
        .animation(.easeInOut(duration: 0.22), value: active)
        .animation(.easeOut(duration: isPressed ? 0.08 : 0.13), value: isPressed)
        .contentShape(Circle())
        .gesture(
            DragGesture(minimumDistance: 0)
                .onChanged { _ in
                    if !isPressed { isPressed = true }
                }
                .onEnded { value in
                    isPressed = false
                    if abs(value.translation.width) < 30 && abs(value.translation.height) < 30 {
                        Theme.hapticLight()
                        onTap()
                    }
                }
        )
    }
}
