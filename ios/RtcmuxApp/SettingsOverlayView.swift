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
        var parts = [store.lanBind ? "LAN" : "Local"]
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
                .opacity(presented ? 0.68 : 0.0)
                .ignoresSafeArea()
                .onTapGesture {
                    if portFocused {
                        portFocused = false
                    } else {
                        commitAndClose()
                    }
                }

            sheetCard
                .padding(.horizontal, 12)
                .padding(.bottom, 10)
                .offset(y: presented ? max(0, dragOffset) : 420)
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
                .font(.system(size: 13, weight: .semibold))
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
                .fill(Color.white.opacity(0.18))
                .frame(width: 34, height: 3.5)
                .padding(.top, 10)
                .padding(.bottom, 12)

            HStack {
                Text("SETTINGS")
                    .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
                    .tracking(2.6)
                    .foregroundColor(Theme.muted)

                Spacer()

                Button {
                    Theme.hapticLight()
                    commitAndClose()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundColor(Theme.muted)
                        .frame(width: 28, height: 28)
                        .background(Circle().fill(Color.white.opacity(0.06)))
                }
                .buttonStyle(.plain)
            }
            .padding(.bottom, 12)

            toggleRow(title: "Background", isOn: store.backgroundKeepAlive, height: 48, primary: true) {
                store.backgroundKeepAlive.toggle()
                store.saveSettings()
            }

            divider

            row(title: "Lanes") {
                HStack(spacing: 4) {
                    ForEach(laneOptions, id: \.self) { val in
                        let active = store.laneCount == val
                        Button {
                            guard store.laneCount != val else { return }
                            Theme.hapticLight()
                            store.laneCount = val
                            store.saveSettings()
                            dirty = true
                        } label: {
                            Text("\(val)")
                                .font(.system(size: 12, weight: active ? .bold : .regular, design: .monospaced))
                                .foregroundColor(active ? Theme.bg : Theme.muted)
                                .frame(width: 30, height: 26)
                                .background(
                                    Capsule(style: .continuous)
                                        .fill(active ? Theme.white : Color.clear)
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            divider

            row(title: "Port") {
                TextField("10808", text: $portText)
                    .focused($portFocused)
                    .keyboardType(.numberPad)
                    .multilineTextAlignment(.trailing)
                    .font(.system(size: 13.5, weight: .medium, design: .monospaced))
                    .foregroundColor(Theme.white)
                    .frame(width: 80)
                    .padding(.vertical, 4)
                    .overlay(
                        Rectangle()
                            .fill(portFocused ? Theme.white : Color.white.opacity(0.14))
                            .frame(height: portFocused ? 1 : 0.5),
                        alignment: .bottom
                    )
            }
            .contentShape(Rectangle())
            .onTapGesture {
                portFocused = true
            }

            divider

            Button {
                Theme.hapticLight()
                portFocused = false
                withAnimation(.easeInOut(duration: 0.2)) {
                    showAdvanced.toggle()
                }
            } label: {
                HStack(spacing: 8) {
                    Text("Advanced")
                        .font(.system(size: 13, weight: .regular))
                        .foregroundColor(showAdvanced ? Theme.white : Theme.muted)

                    Spacer()

                    if !showAdvanced {
                        Text(advancedSummary)
                            .font(.system(size: 11, weight: .regular, design: .monospaced))
                            .foregroundColor(Theme.dim)
                            .lineLimit(1)
                    }

                    Image(systemName: "chevron.right")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundColor(Theme.dim)
                        .rotationEffect(.degrees(showAdvanced ? 90 : 0))
                }
                .frame(height: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if showAdvanced {
                VStack(spacing: 0) {
                    toggleRow(title: "LAN access", isOn: store.lanBind, height: 40, primary: false) {
                        store.lanBind.toggle()
                        store.saveSettings()
                        dirty = true
                    }

                    toggleRow(title: "IPv6", isOn: store.ipv6Enabled, height: 40, primary: false) {
                        store.ipv6Enabled.toggle()
                        store.saveSettings()
                        dirty = true
                    }

                    toggleRow(title: "QUIC", isOn: store.quicEnabled, height: 40, primary: false) {
                        store.quicEnabled.toggle()
                        store.saveSettings()
                        dirty = true
                    }
                }
                .padding(.bottom, 4)
                .transition(.opacity.combined(with: .move(edge: .top)))
            }

            HStack {
                Text("v\(store.appVersion)")
                    .font(.system(size: 10.5, weight: .regular, design: .monospaced))
                    .foregroundColor(Theme.dim)

                Spacer()

                Button {
                    Theme.hapticLight()
                    portFocused = false
                    store.resetSettings()
                    portText = String(store.socksPort)
                    dirty = true
                } label: {
                    Text("Reset")
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundColor(hasCustomSettings ? Theme.muted : Theme.dim)
                        .padding(.vertical, 6)
                        .padding(.leading, 12)
                }
                .buttonStyle(.plain)
                .disabled(!hasCustomSettings)
            }
            .padding(.top, 10)
            .padding(.bottom, 12)
        }
        .padding(.horizontal, 20)
        .background(
            RoundedRectangle(cornerRadius: 26, style: .continuous)
                .fill(Color(red: 12.0 / 255.0, green: 12.0 / 255.0, blue: 12.0 / 255.0))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 26, style: .continuous)
                .stroke(Color.white.opacity(0.09), lineWidth: 1)
        )
    }

    private var divider: some View {
        Rectangle()
            .fill(Color.white.opacity(0.07))
            .frame(height: 0.5)
    }

    private func row<Control: View>(
        title: String,
        @ViewBuilder control: () -> Control
    ) -> some View {
        HStack(spacing: 12) {
            Text(title)
                .font(.system(size: 14, weight: .regular))
                .foregroundColor(Theme.white)
            Spacer(minLength: 8)
            control()
        }
        .frame(height: 48)
    }

    private func toggleRow(
        title: String,
        isOn: Bool,
        height: CGFloat,
        primary: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button {
            Theme.hapticLight()
            portFocused = false
            action()
        } label: {
            HStack(spacing: 12) {
                Text(title)
                    .font(.system(size: primary ? 14 : 13, weight: .regular))
                    .foregroundColor(primary ? Theme.white : Theme.muted)
                Spacer(minLength: 8)
                MinimalToggleView(isOn: isOn)
            }
            .frame(height: height)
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

private struct MinimalToggleView: View {
    let isOn: Bool

    var body: some View {
        ZStack(alignment: isOn ? .trailing : .leading) {
            Capsule(style: .continuous)
                .fill(isOn ? Theme.white : Color.white.opacity(0.10))
                .frame(width: 40, height: 22)
                .overlay(
                    Capsule(style: .continuous)
                        .stroke(isOn ? Color.clear : Color.white.opacity(0.14), lineWidth: 0.8)
                )

            Circle()
                .fill(isOn ? Theme.bg : Theme.muted)
                .frame(width: 16, height: 16)
                .padding(.horizontal, 3)
        }
        .animation(.spring(response: 0.22, dampingFraction: 0.84), value: isOn)
    }
}
