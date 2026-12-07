import SwiftUI

struct PowerButtonView: View {
    let state: TunnelState
    let activityLevel: Double
    let onTap: () -> Void

    @State private var isPressed = false

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 60.0, paused: state == .offline)) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            Canvas { ctx, size in
                let w = size.width
                let h = size.height
                let cx = w / 2.0
                let cy = h / 2.0
                let rOuter = min(w, h) / 2.0 - 4.0
                let rTickIn = rOuter - 9.0
                let rDial = rTickIn - 10.0

                let sweepAngle = (t * 390.0).truncatingRemainder(dividingBy: 360.0)
                let pulseSpeed = 132.0 + activityLevel * 300.0
                let pulsePhase = (t * pulseSpeed).truncatingRemainder(dividingBy: 360.0)

                let ticks = 36
                for i in 0..<ticks {
                    let deg = Double(i) * (360.0 / Double(ticks))
                    let rad = (deg - 90.0) * .pi / 180.0
                    let major = (i % 9 == 0)
                    let len: Double = major ? 9.5 : 5.5
                    let r0 = rOuter - len
                    let r1 = rOuter

                    let tickColor: Color
                    switch state {
                    case .connected:
                        let wave = 0.5 + 0.5 * sin((deg - pulsePhase) * .pi / 180.0)
                        let baseAlpha = 95.0 + (major ? 110.0 : 65.0) * (0.55 + 0.45 * wave) + 45.0 * activityLevel
                        let alpha = min(255.0, baseAlpha) / 255.0
                        tickColor = Color.white.opacity(alpha)
                    case .connecting:
                        var diff = (deg - sweepAngle).truncatingRemainder(dividingBy: 360.0)
                        if diff < 0 { diff += 360.0 }
                        if diff < 75.0 {
                            let alpha = max(48.0, 255.0 * (1.0 - diff / 75.0)) / 255.0
                            tickColor = Color.white.opacity(alpha)
                        } else {
                            let v: Double = major ? 58.0 / 255.0 : 32.0 / 255.0
                            tickColor = Color(red: v, green: v, blue: v)
                        }
                    case .offline:
                        let v: Double = major ? 69.0 / 255.0 : 34.0 / 255.0
                        tickColor = Color(red: v, green: v, blue: v)
                    }

                    var tickPath = Path()
                    tickPath.move(to: CGPoint(x: cx + cos(rad) * r0, y: cy + sin(rad) * r0))
                    tickPath.addLine(to: CGPoint(x: cx + cos(rad) * r1, y: cy + sin(rad) * r1))
                    ctx.stroke(
                        tickPath,
                        with: .color(tickColor),
                        style: StrokeStyle(lineWidth: major ? 2.0 : 1.2, lineCap: .round)
                    )
                }

                let dialRect = CGRect(x: cx - rDial, y: cy - rDial, width: rDial * 2.0, height: rDial * 2.0)
                let iconColor: Color

                if state == .connected {
                    ctx.fill(Path(ellipseIn: dialRect), with: .color(.white))
                    iconColor = .black
                } else {
                    let dialFill = Color(red: 11.0 / 255.0, green: 11.0 / 255.0, blue: 11.0 / 255.0)
                    ctx.fill(Path(ellipseIn: dialRect), with: .color(dialFill))

                    let ringColor = state == .connecting
                        ? Color(red: 46.0 / 255.0, green: 46.0 / 255.0, blue: 46.0 / 255.0)
                        : Color.white
                    ctx.stroke(
                        Path(ellipseIn: dialRect),
                        with: .color(ringColor),
                        style: StrokeStyle(lineWidth: 2.6, lineCap: .round)
                    )

                    if state == .connecting {
                        var arcPath = Path()
                        arcPath.addArc(
                            center: CGPoint(x: cx, y: cy),
                            radius: rDial,
                            startAngle: .degrees(sweepAngle - 90.0),
                            endAngle: .degrees(sweepAngle + 10.0),
                            clockwise: false
                        )
                        ctx.stroke(
                            arcPath,
                            with: .color(.white),
                            style: StrokeStyle(lineWidth: 2.6, lineCap: .round)
                        )
                    }
                    iconColor = .white
                }

                let ir = rDial * 0.30
                var glyphArc = Path()
                glyphArc.addArc(
                    center: CGPoint(x: cx, y: cy),
                    radius: ir,
                    startAngle: .degrees(-55.0),
                    endAngle: .degrees(235.0),
                    clockwise: false
                )
                ctx.stroke(
                    glyphArc,
                    with: .color(iconColor),
                    style: StrokeStyle(lineWidth: 3.4, lineCap: .round)
                )

                var glyphStem = Path()
                glyphStem.move(to: CGPoint(x: cx, y: cy - ir * 1.20))
                glyphStem.addLine(to: CGPoint(x: cx, y: cy - ir * 0.12))
                ctx.stroke(
                    glyphStem,
                    with: .color(iconColor),
                    style: StrokeStyle(lineWidth: 3.4, lineCap: .round)
                )
            }
        }
        .frame(width: 214, height: 214)
        .scaleEffect(isPressed ? 0.94 : 1.0)
        .animation(.easeOut(duration: isPressed ? 0.09 : 0.14), value: isPressed)
        .contentShape(Circle())
        .gesture(
            DragGesture(minimumDistance: 0)
                .onChanged { _ in
                    if !isPressed {
                        isPressed = true
                    }
                }
                .onEnded { value in
                    isPressed = false
                    let dist = hypot(value.location.x - 107, value.location.y - 107)
                    if dist <= 112 {
                        Theme.hapticLight()
                        onTap()
                    }
                }
        )
    }
}
