import SwiftUI

struct PowerButtonView: View {
    let state: TunnelState
    let activityLevel: Double
    let onTap: () -> Void

    @State private var isPressed = false

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 60.0, paused: state == .offline)) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            let sweepAngle = (t * 348.0).truncatingRemainder(dividingBy: 360.0)
            let pulseSpeed = 144.0 + activityLevel * 300.0
            let pulsePhase = (t * pulseSpeed).truncatingRemainder(dividingBy: 360.0)

            Canvas { ctx, size in
                let w = size.width
                let h = size.height
                let cx = w * 0.5
                let cy = h * 0.5
                let minDim = min(w, h)

                let rBloom = minDim * 0.5
                let rOuter = minDim * 0.455
                let rTrack = minDim * 0.405
                let rDiscBase = minDim * 0.345

                let outerRect = CGRect(x: cx - rOuter, y: cy - rOuter, width: rOuter * 2, height: rOuter * 2)
                let trackRect = CGRect(x: cx - rTrack, y: cy - rTrack, width: rTrack * 2, height: rTrack * 2)

                let offlineGrad = Gradient(stops: [
                    .init(color: Color(red: 43.0 / 255.0, green: 43.0 / 255.0, blue: 43.0 / 255.0), location: 0.0),
                    .init(color: Color(red: 31.0 / 255.0, green: 31.0 / 255.0, blue: 31.0 / 255.0), location: 0.55),
                    .init(color: Color(red: 23.0 / 255.0, green: 23.0 / 255.0, blue: 23.0 / 255.0), location: 1.0)
                ])
                let discShading = GraphicsContext.Shading.radialGradient(
                    offlineGrad,
                    center: CGPoint(x: cx, y: cy - rDiscBase * 0.35),
                    startRadius: 0,
                    endRadius: rDiscBase * 1.45
                )

                let iconColor: Color

                switch state {
                case .connected:
                    let breath = 0.5 + 0.5 * sin(pulsePhase * .pi / 180.0)
                    let bloomOpacity = min(1.0, (135.0 + 65.0 * breath + 55.0 * activityLevel) / 255.0)
                    let bloomGrad = Gradient(stops: [
                        .init(color: Color.white.opacity(0.27 * bloomOpacity), location: 0.55),
                        .init(color: Color.white.opacity(0.095 * bloomOpacity), location: 0.80),
                        .init(color: Color.white.opacity(0.0), location: 1.0)
                    ])
                    let bloomRect = CGRect(x: cx - rBloom, y: cy - rBloom, width: rBloom * 2, height: rBloom * 2)
                    ctx.fill(
                        Path(ellipseIn: bloomRect),
                        with: .radialGradient(bloomGrad, center: CGPoint(x: cx, y: cy), startRadius: 0, endRadius: rBloom)
                    )

                    ctx.fill(Path(ellipseIn: outerRect), with: .color(Color(red: 28.0 / 255.0, green: 28.0 / 255.0, blue: 28.0 / 255.0)))
                    ctx.stroke(Path(ellipseIn: outerRect), with: .color(Color.white.opacity(0.27)), lineWidth: 1.2)

                    ctx.stroke(Path(ellipseIn: trackRect), with: .color(Color.white.opacity(0.19)), lineWidth: 4.0)

                    let rDisc = rDiscBase + (1.8 + 1.6 * activityLevel) * breath
                    let discRect = CGRect(x: cx - rDisc, y: cy - rDisc, width: rDisc * 2, height: rDisc * 2)
                    ctx.fill(Path(ellipseIn: discRect), with: .color(.white))
                    iconColor = .black

                case .connecting:
                    let breath = 0.5 + 0.5 * sin(sweepAngle * 1.5 * .pi / 180.0)
                    ctx.fill(Path(ellipseIn: outerRect), with: .color(Color(red: 20.0 / 255.0, green: 20.0 / 255.0, blue: 20.0 / 255.0)))
                    ctx.stroke(Path(ellipseIn: outerRect), with: .color(Color(red: 45.0 / 255.0, green: 45.0 / 255.0, blue: 45.0 / 255.0)), lineWidth: 1.2)

                    ctx.stroke(Path(ellipseIn: trackRect), with: .color(Color(red: 42.0 / 255.0, green: 42.0 / 255.0, blue: 42.0 / 255.0)), lineWidth: 5.8)

                    var arcPath = Path()
                    arcPath.addArc(
                        center: CGPoint(x: cx, y: cy),
                        radius: rTrack,
                        startAngle: .degrees(sweepAngle - 90.0),
                        endAngle: .degrees(sweepAngle - 90.0 + 88.0 + 34.0 * breath),
                        clockwise: false
                    )
                    ctx.stroke(arcPath, with: .color(.white), style: StrokeStyle(lineWidth: 5.8, lineCap: .round))

                    let rDisc = rDiscBase - 2.0 * (1.0 - breath)
                    let discRect = CGRect(x: cx - rDisc, y: cy - rDisc, width: rDisc * 2, height: rDisc * 2)
                    ctx.fill(Path(ellipseIn: discRect), with: discShading)
                    ctx.stroke(Path(ellipseIn: discRect), with: .color(Color(red: 62.0 / 255.0, green: 62.0 / 255.0, blue: 62.0 / 255.0)), lineWidth: 1.4)
                    iconColor = Theme.onSurface

                case .offline:
                    ctx.fill(Path(ellipseIn: outerRect), with: .color(Color(red: 19.0 / 255.0, green: 19.0 / 255.0, blue: 19.0 / 255.0)))
                    ctx.stroke(Path(ellipseIn: outerRect), with: .color(Color(red: 44.0 / 255.0, green: 44.0 / 255.0, blue: 44.0 / 255.0)), lineWidth: 1.2)

                    ctx.stroke(Path(ellipseIn: trackRect), with: .color(Color(red: 32.0 / 255.0, green: 32.0 / 255.0, blue: 32.0 / 255.0)), lineWidth: 4.5)

                    let discRect = CGRect(x: cx - rDiscBase, y: cy - rDiscBase, width: rDiscBase * 2, height: rDiscBase * 2)
                    ctx.fill(Path(ellipseIn: discRect), with: discShading)
                    ctx.stroke(Path(ellipseIn: discRect), with: .color(Color(red: 66.0 / 255.0, green: 66.0 / 255.0, blue: 66.0 / 255.0)), lineWidth: 1.4)
                    iconColor = Color(red: 245.0 / 255.0, green: 245.0 / 255.0, blue: 245.0 / 255.0)
                }

                let ir = rDiscBase * 0.30
                let cyIcon = cy + 1.5
                var glyphArc = Path()
                glyphArc.addArc(
                    center: CGPoint(x: cx, y: cyIcon),
                    radius: ir,
                    startAngle: .degrees(-50.0),
                    endAngle: .degrees(230.0),
                    clockwise: false
                )
                ctx.stroke(
                    glyphArc,
                    with: .color(iconColor),
                    style: StrokeStyle(lineWidth: 5.4, lineCap: .round)
                )

                var glyphStem = Path()
                glyphStem.move(to: CGPoint(x: cx, y: cyIcon - ir * 1.18))
                glyphStem.addLine(to: CGPoint(x: cx, y: cyIcon - ir * 0.08))
                ctx.stroke(
                    glyphStem,
                    with: .color(iconColor),
                    style: StrokeStyle(lineWidth: 5.4, lineCap: .round)
                )
            }
        }
        .frame(width: 212, height: 212)
        .scaleEffect(isPressed ? 0.92 : 1.0)
        .animation(.spring(response: isPressed ? 0.14 : 0.28, dampingFraction: isPressed ? 0.9 : 0.58), value: isPressed)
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
                    let dist = hypot(value.location.x - 106, value.location.y - 106)
                    if dist <= 112 {
                        Theme.hapticLight()
                        onTap()
                    }
                }
        )
        .accessibilityLabel("Toggle connection")
    }
}
