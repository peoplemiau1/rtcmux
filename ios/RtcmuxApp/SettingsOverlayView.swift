import SwiftUI
import UIKit

struct SettingsOverlayView: View {
    @ObservedObject var store: RtcmuxStore
    let onClose: (_ dirty: Bool) -> Void

    @State private var portText: String = ""
    @State private var dirty: Bool = false
    @State private var showAdvanced: Bool = false
    @State private var presented: Bool = false
    @State private var closing: Bool = false
    @State private var dragOffset: CGFloat = 0
    @FocusState private var portFocused: Bool

    private let laneOptions = [2, 4, 6, 8]

    private var advancedSummary: String {
        var parts = [":\(store.socksPort)", store.lanBind ? "LAN" : "Local"]
        if store.ipv6Enabled {
            parts.append("IPv6")
        }
        if store.quicEnabled {
            parts.append("QUIC")
        }
        return parts.joined(separator: " · ")
    }

    private var hasCustomSettings: Bool {
        store.laneCount != 6
            || store.quicEnabled
            || !store.ipv6Enabled
            || store.socksPort != 10808
            || store.lanBind
            || !store.backgroundKeepAlive
            || portText.trimmingCharacters(in: .whitespacesAndNewlines) != "10808"
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black
                .opacity(presented ? 0.72 : 0.0)
                .ignoresSafeArea()
                .onTapGesture {
                    if portFocused {
                        portFocused = false
                    } else {
                        commitAndClose()
                    }
                }

            sheetCard
                .padding(.horizontal, 10)
                .padding(.bottom, 10)
                .offset(y: presented ? max(0, dragOffset) : 460)
                .opacity(presented ? 1 : 0)
                .gesture(
                    DragGesture(minimumDistance: 12)
                        .onChanged { value in
                            if value.translation.height > 0 {
                                dragOffset = value.translation.height
                            }
                        }
                        .onEnded { value in
                            if value.translation.height > 64 || value.predictedEndTranslation.height > 140 {
                                commitAndClose()
                            } else {
                                withAnimation(.spring(response: 0.26, dampingFraction: 0.86)) {
                                    dragOffset = 0
                                }
                            }
                        }
                )
        }
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("Done") {
                    portFocused = false
                }
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(Theme.white)
            }
        }
        .onAppear {
            portText = String(store.socksPort)
            dirty = false
            closing = false
            dragOffset = 0
            withAnimation(.spring(response: 0.30, dampingFraction: 0.88)) {
                presented = true
            }
        }
    }

    private var sheetCard: some View {
        VStack(spacing: 0) {
            Capsule(style: .continuous)
                .fill(Color.white.opacity(0.30))
                .frame(width: 36, height: 4)
                .padding(.top, 10)
                .padding(.bottom, 14)

            HStack {
                Text("Settings")
                    .font(.system(size: 21, weight: .semibold))
                    .foregroundColor(Theme.onSurface)
                    .padding(.leading, 4)

                Spacer()

                M3SheetCloseButton {
                    commitAndClose()
                }
            }
            .padding(.bottom, 14)

            ScrollView(showsIndicators: false) {
                VStack(spacing: 10) {
                    primaryCard
                    advancedCard
                    footerRow
                        .padding(.top, 4)
                        .padding(.bottom, 2)
                }
            }
            .frame(maxHeight: UIScreen.main.bounds.height * 0.68)
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 16)
        .pillBox(fill: Theme.sheet, stroke: Theme.sheetStroke, radius: 28)
    }

    private var primaryCard: some View {
        VStack(spacing: 0) {
            toggleRow(
                icon: "waveform",
                title: "Background",
                subtitle: "Keep tunnel alive when minimized",
                isOn: store.backgroundKeepAlive,
                height: 64
            ) {
                store.backgroundKeepAlive.toggle()
                store.saveSettings()
            }

            Rectangle()
                .fill(Theme.divider)
                .frame(height: 1)
                .padding(.leading, 64)
                .padding(.trailing, 14)

            VStack(spacing: 12) {
                HStack(spacing: 12) {
                    M3IconBadge(systemName: "point.3.connected.trianglepath.dotted")

                    VStack(alignment: .leading, spacing: 2) {
                        Text("Lanes")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundColor(Theme.onSurface)
                        Text("Parallel tunnel paths")
                            .font(.system(size: 12.5, weight: .regular))
                            .foregroundColor(Theme.muted)
                    }

                    Spacer()

                    Text("\(store.laneCount)")
                        .font(.system(size: 12.5, weight: .semibold).monospacedDigit())
                        .foregroundColor(Theme.onSurface)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .pillBox(fill: Theme.badge, stroke: Color(red: 53.0 / 255.0, green: 53.0 / 255.0, blue: 53.0 / 255.0), radius: 12)
                }

                lanesSegmentedBar
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 13)
        }
        .pillBox(fill: Theme.card, stroke: Theme.sheetStroke, radius: 22)
    }

    private var lanesSegmentedBar: some View {
        let activeIdx = laneOptions.firstIndex(of: store.laneCount) ?? -1
        return HStack(spacing: 0) {
            ForEach(Array(laneOptions.enumerated()), id: \.element) { idx, val in
                let active = (val == store.laneCount)
                if idx > 0 {
                    Rectangle()
                        .fill(Color(red: 61.0 / 255.0, green: 61.0 / 255.0, blue: 61.0 / 255.0))
                        .frame(width: 1, height: 16)
                        .opacity(idx == activeIdx || idx - 1 == activeIdx ? 0 : 1)
                }
                Button {
                    guard store.laneCount != val else { return }
                    Theme.hapticLight()
                    withAnimation(.spring(response: 0.24, dampingFraction: 0.84)) {
                        store.laneCount = val
                    }
                    store.saveSettings()
                    dirty = true
                } label: {
                    Text("\(val)")
                        .font(.system(size: 14, weight: active ? .bold : .medium).monospacedDigit())
                        .foregroundColor(active ? Theme.bg : Color(red: 207.0 / 255.0, green: 207.0 / 255.0, blue: 207.0 / 255.0))
                        .frame(maxWidth: .infinity)
                        .frame(height: 38)
                        .background(
                            Capsule(style: .continuous)
                                .fill(active ? Theme.white : Color.clear)
                        )
                }
                .buttonStyle(M3PressStyle(scale: 0.96))
            }
        }
        .padding(3)
        .frame(height: 44)
        .pillBox(fill: Color(red: 37.0 / 255.0, green: 37.0 / 255.0, blue: 37.0 / 255.0), stroke: Theme.btnStroke, radius: 22)
    }

    private var advancedCard: some View {
        VStack(spacing: 0) {
            Button {
                Theme.hapticLight()
                portFocused = false
                withAnimation(.easeInOut(duration: 0.22)) {
                    showAdvanced.toggle()
                }
            } label: {
                HStack(spacing: 12) {
                    M3IconBadge(systemName: "slider.horizontal.3")

                    VStack(alignment: .leading, spacing: 2) {
                        Text("Advanced")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundColor(Theme.onSurface)
                        if !showAdvanced {
                            Text(advancedSummary)
                                .font(.system(size: 12.5, weight: .regular).monospacedDigit())
                                .foregroundColor(Theme.muted)
                                .lineLimit(1)
                        }
                    }

                    Spacer(minLength: 8)

                    Image(systemName: "chevron.right")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundColor(Theme.muted)
                        .rotationEffect(.degrees(showAdvanced ? 90 : 0))
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 11)
                .frame(minHeight: 62)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if showAdvanced {
                VStack(spacing: 0) {
                    cardDivider

                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("SOCKS port")
                                .font(.system(size: 14.5, weight: .medium))
                                .foregroundColor(Theme.onSurface)
                            Text("Local proxy port")
                                .font(.system(size: 12, weight: .regular))
                                .foregroundColor(Theme.muted)
                        }
                        Spacer(minLength: 8)
                        TextField("10808", text: $portText)
                            .focused($portFocused)
                            .keyboardType(.numberPad)
                            .multilineTextAlignment(.center)
                            .font(.system(size: 14.5, weight: .semibold).monospacedDigit())
                            .foregroundColor(Theme.onSurface)
                            .frame(width: 96, height: 44)
                            .pillBox(
                                fill: Theme.field,
                                stroke: portFocused ? Theme.white : Theme.outline,
                                radius: 14,
                                lineWidth: portFocused ? 1.8 : 1.1
                            )
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .frame(minHeight: 60)
                    .contentShape(Rectangle())
                    .onTapGesture {
                        portFocused = true
                    }

                    cardDivider

                    toggleRow(
                        icon: nil,
                        title: "LAN access",
                        subtitle: "Bind proxy to 0.0.0.0",
                        isOn: store.lanBind,
                        height: 60
                    ) {
                        store.lanBind.toggle()
                        store.saveSettings()
                        dirty = true
                    }

                    cardDivider

                    toggleRow(
                        icon: nil,
                        title: "IPv6",
                        subtitle: "Dual-stack routing",
                        isOn: store.ipv6Enabled,
                        height: 60
                    ) {
                        store.ipv6Enabled.toggle()
                        store.saveSettings()
                        dirty = true
                    }

                    cardDivider

                    toggleRow(
                        icon: nil,
                        title: "QUIC",
                        subtitle: "Allow UDP transport",
                        isOn: store.quicEnabled,
                        height: 60
                    ) {
                        store.quicEnabled.toggle()
                        store.saveSettings()
                        dirty = true
                    }
                }
                .transition(.opacity.combined(with: .move(edge: .top)))
            }
        }
        .pillBox(fill: Theme.card, stroke: Theme.sheetStroke, radius: 22)
    }

    private var footerRow: some View {
        HStack {
            Text("Version \(store.appVersion)")
                .font(.system(size: 12.5, weight: .medium).monospacedDigit())
                .foregroundColor(Theme.dim)
                .padding(.leading, 4)

            Spacer()

            Button {
                Theme.hapticLight()
                portFocused = false
                store.resetSettings()
                portText = String(store.socksPort)
                dirty = true
            } label: {
                HStack(spacing: 7) {
                    Image(systemName: "arrow.counterclockwise")
                        .font(.system(size: 12, weight: .bold))
                    Text("Reset")
                        .font(.system(size: 13, weight: .semibold))
                }
                .foregroundColor(hasCustomSettings ? Theme.onSurface : Theme.dim)
                .padding(.horizontal, 15)
                .frame(height: 38)
                .pillBox(
                    fill: hasCustomSettings ? Theme.cardHi : Color(red: 23.0 / 255.0, green: 23.0 / 255.0, blue: 23.0 / 255.0),
                    stroke: hasCustomSettings ? Color(red: 56.0 / 255.0, green: 56.0 / 255.0, blue: 56.0 / 255.0) : Color(red: 36.0 / 255.0, green: 36.0 / 255.0, blue: 36.0 / 255.0),
                    radius: 19
                )
            }
            .buttonStyle(M3PressStyle(scale: 0.95))
            .disabled(!hasCustomSettings)
        }
    }

    private var cardDivider: some View {
        Rectangle()
            .fill(Theme.divider)
            .frame(height: 1)
            .padding(.horizontal, 14)
    }

    private func toggleRow(
        icon: String?,
        title: String,
        subtitle: String,
        isOn: Bool,
        height: CGFloat,
        action: @escaping () -> Void
    ) -> some View {
        Button {
            Theme.hapticLight()
            portFocused = false
            action()
        } label: {
            HStack(spacing: 12) {
                if let iconName = icon {
                    M3IconBadge(systemName: iconName)
                }

                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.system(size: icon != nil ? 15 : 14.5, weight: .medium))
                        .foregroundColor(Theme.onSurface)
                    Text(subtitle)
                        .font(.system(size: 12, weight: .regular))
                        .foregroundColor(Theme.muted)
                        .lineLimit(1)
                }

                Spacer(minLength: 8)
                M3SwitchView(isOn: isOn)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 9)
            .frame(minHeight: height)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityValue(isOn ? "On" : "Off")
    }

    private func commitAndClose() {
        guard !closing else { return }
        let trimmed = portText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty {
            guard let port = Int(trimmed), port >= 1024 && port <= 65535 else {
                store.showToast("Port 1024-65535")
                withAnimation(.spring(response: 0.26, dampingFraction: 0.86)) {
                    dragOffset = 0
                }
                return
            }
            if port != store.socksPort {
                store.socksPort = port
                store.saveSettings()
                dirty = true
            }
        } else {
            portText = String(store.socksPort)
        }

        closing = true
        portFocused = false
        dismissKeyboard()

        let shouldApply = dirty
        withAnimation(.easeIn(duration: 0.16)) {
            presented = false
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.17) {
            onClose(shouldApply)
        }
    }

    private func dismissKeyboard() {
        UIApplication.shared.sendAction(
            #selector(UIResponder.resignFirstResponder),
            to: nil,
            from: nil,
            for: nil
        )
    }
}
