import SwiftUI
import UIKit

struct SettingsOverlayView: View {
    @ObservedObject var store: RtcmuxStore
    let onClose: (_ dirty: Bool) -> Void

    @State private var portText: String = ""
    @State private var dirty: Bool = false

    private let laneOptions = [2, 4, 6, 8]

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("SETTINGS")
                    .font(.system(size: 15, weight: .bold))
                    .tracking(3.6)
                    .foregroundColor(Theme.white)

                Spacer()

                Button {
                    Theme.hapticLight()
                    commitAndClose()
                } label: {
                    Text("DONE")
                        .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                        .tracking(1.1)
                        .foregroundColor(Theme.bg)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 8)
                        .pillBox(fill: Theme.white, stroke: Theme.white, radius: 18)
                }
                .buttonStyle(.plain)
            }
            .padding(.bottom, 10)

            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 0) {
                    sectionLabel("TUNNEL")
                        .padding(.top, 6)
                        .padding(.bottom, 8)
                        .padding(.leading, 4)

                    VStack(spacing: 0) {
                        settingRow(title: "LANES", subtitle: "Parallel transport legs") {
                            HStack(spacing: 2) {
                                ForEach(laneOptions, id: \.self) { val in
                                    let active = store.laneCount == val
                                    Button {
                                        if store.laneCount != val {
                                            Theme.hapticLight()
                                            store.laneCount = val
                                            store.saveSettings()
                                            dirty = true
                                        }
                                    } label: {
                                        Text("\(val)")
                                            .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                                            .foregroundColor(active ? Theme.bg : Theme.muted)
                                            .padding(.horizontal, 11)
                                            .padding(.vertical, 6)
                                            .background(
                                                RoundedRectangle(cornerRadius: 14, style: .continuous)
                                                    .fill(active ? Theme.white : Color.clear)
                                            )
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(3)
                            .pillBox(fill: Theme.term, stroke: Theme.border, radius: 18)
                        }

                        hairline

                        settingRow(title: "QUIC / HTTP3", subtitle: "UDP 443 transport") {
                            togglePill(isOn: store.quicEnabled) {
                                Theme.hapticLight()
                                store.quicEnabled.toggle()
                                store.saveSettings()
                                dirty = true
                            }
                        }

                        hairline

                        settingRow(title: "IPV6 DUAL-STACK", subtitle: "Allow IPv6 proxy targets") {
                            togglePill(isOn: store.ipv6Enabled) {
                                Theme.hapticLight()
                                store.ipv6Enabled.toggle()
                                store.saveSettings()
                                dirty = true
                            }
                        }
                    }
                    .padding(14)
                    .pillBox(fill: Theme.surface, stroke: Theme.border, radius: 16)

                    sectionLabel("PROXY")
                        .padding(.top, 18)
                        .padding(.bottom, 8)
                        .padding(.leading, 4)

                    VStack(spacing: 0) {
                        settingRow(title: "SOCKS5 PORT", subtitle: "Local listen port") {
                            TextField("10808", text: $portText)
                                .keyboardType(.numberPad)
                                .multilineTextAlignment(.center)
                                .font(.system(size: 12, weight: .bold, design: .monospaced))
                                .foregroundColor(Theme.white)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 7)
                                .frame(width: 78)
                                .pillBox(fill: Theme.term, stroke: Theme.borderHi, radius: 10)
                        }

                        hairline

                        settingRow(title: "BIND ADDRESS", subtitle: "Expose proxy on LAN") {
                            HStack(spacing: 2) {
                                segmentChip("LOCAL", active: !store.lanBind) {
                                    if store.lanBind {
                                        Theme.hapticLight()
                                        store.lanBind = false
                                        store.saveSettings()
                                        dirty = true
                                    }
                                }
                                segmentChip("LAN", active: store.lanBind) {
                                    if !store.lanBind {
                                        Theme.hapticLight()
                                        store.lanBind = true
                                        store.saveSettings()
                                        dirty = true
                                    }
                                }
                            }
                            .padding(3)
                            .pillBox(fill: Theme.term, stroke: Theme.border, radius: 18)
                        }

                        hairline

                        settingRow(title: "KEEP ALIVE", subtitle: "Prevent auto-lock while active") {
                            togglePill(isOn: store.keepAwake) {
                                Theme.hapticLight()
                                store.keepAwake.toggle()
                                store.saveSettings()
                            }
                        }
                    }
                    .padding(14)
                    .pillBox(fill: Theme.surface, stroke: Theme.border, radius: 16)

                    HStack {
                        Button {
                            Theme.hapticLight()
                            dismissKeyboard()
                            store.resetSettings()
                            portText = String(store.socksPort)
                            dirty = true
                        } label: {
                            Text("RESET DEFAULTS")
                                .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                                .tracking(0.8)
                                .foregroundColor(Theme.muted)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 9)
                                .pillBox(fill: Theme.surface, stroke: Theme.border, radius: 16)
                        }
                        .buttonStyle(.plain)

                        Spacer()

                        Text("v\(store.appVersion)")
                            .font(.system(size: 10.5, weight: .regular, design: .monospaced))
                            .foregroundColor(Theme.dim)
                    }
                    .padding(.top, 20)
                    .padding(.bottom, 12)
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 14)
        .background(Theme.bg.ignoresSafeArea())
        .onAppear {
            portText = String(store.socksPort)
            dirty = false
        }
    }

    private var hairline: some View {
        Rectangle()
            .fill(Theme.hairline)
            .frame(height: 1)
            .padding(.vertical, 12)
    }

    private func sectionLabel(_ title: String) -> some View {
        Text(title)
            .font(.system(size: 10, weight: .bold, design: .monospaced))
            .tracking(2.0)
            .foregroundColor(Theme.muted)
    }

    private func settingRow<Control: View>(
        title: String,
        subtitle: String,
        @ViewBuilder control: () -> Control
    ) -> some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.system(size: 11.5, weight: .bold, design: .monospaced))
                    .tracking(0.6)
                    .foregroundColor(Theme.white)
                Text(subtitle)
                    .font(.system(size: 10))
                    .foregroundColor(Theme.dim)
            }
            Spacer(minLength: 8)
            control()
        }
    }

    private func togglePill(isOn: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(isOn ? "ON" : "OFF")
                .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                .tracking(1.0)
                .foregroundColor(isOn ? Theme.bg : Theme.muted)
                .frame(minWidth: 56)
                .padding(.horizontal, 14)
                .padding(.vertical, 7)
                .pillBox(
                    fill: isOn ? Theme.white : Theme.term,
                    stroke: isOn ? Theme.white : Theme.border,
                    radius: 16
                )
        }
        .buttonStyle(.plain)
    }

    private func segmentChip(_ title: String, active: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                .foregroundColor(active ? Theme.bg : Theme.muted)
                .padding(.horizontal, 11)
                .padding(.vertical, 6)
                .background(
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(active ? Theme.white : Color.clear)
                )
        }
        .buttonStyle(.plain)
    }

    private func commitAndClose() {
        let trimmed = portText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let port = Int(trimmed), port >= 1024 && port <= 65535 else {
            store.showToast("Port must be 1024-65535")
            return
        }
        if port != store.socksPort {
            store.socksPort = port
            store.saveSettings()
            dirty = true
        }
        dismissKeyboard()
        onClose(dirty)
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
