import SwiftUI
import UIKit

struct ContentView: View {
    @StateObject private var store = RtcmuxStore()

    @State private var logsVisible = false
    @State private var settingsVisible = false
    @State private var importModalVisible = false
    @State private var importDraft = ""

    var body: some View {
        ZStack {
            Theme.bg.ignoresSafeArea()

            mainScreen

            if settingsVisible {
                SettingsOverlayView(store: store) { dirty in
                    withAnimation(.easeOut(duration: 0.14)) {
                        settingsVisible = false
                    }
                    if dirty && store.state != .offline {
                        store.restartIfActive()
                        store.showToast("Applied")
                    }
                }
                .transition(.opacity)
                .zIndex(10)
            }

            if importModalVisible {
                importModal
                    .transition(.opacity)
                    .zIndex(20)
            }

            if let toast = store.toastMessage {
                VStack {
                    Spacer()
                    Text(toast)
                        .font(.system(size: 11, weight: .bold, design: .monospaced))
                        .foregroundColor(Theme.white)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 9)
                        .pillBox(fill: Color(red: 16.0 / 255.0, green: 16.0 / 255.0, blue: 16.0 / 255.0), stroke: Theme.borderHi, radius: 18)
                        .padding(.bottom, 28)
                }
                .allowsHitTesting(false)
                .transition(.opacity)
                .zIndex(30)
            }
        }
        .preferredColorScheme(.dark)
        .onOpenURL { url in
            if url.scheme?.lowercased() == "rtcmux" {
                _ = store.addOrSelect(rawLink: url.absoluteString)
            }
        }
    }

    private var mainScreen: some View {
        VStack(spacing: 0) {
            topBar
                .padding(.bottom, 8)

            Spacer(minLength: 12)

            VStack(spacing: 0) {
                PowerButtonView(
                    state: store.state,
                    activityLevel: store.activityLevel
                ) {
                    store.togglePower {
                        onQuickAdd()
                    }
                }

                Text(store.durationText.isEmpty ? " " : store.durationText)
                    .font(.system(size: 13.5, weight: .regular, design: .monospaced))
                    .tracking(1.6)
                    .foregroundColor(store.state == .connected ? Theme.white : Theme.muted)
                    .lineLimit(1)
                    .padding(.top, 18)

                Button {
                    Theme.hapticLight()
                    withAnimation(.easeOut(duration: 0.15)) {
                        settingsVisible = true
                    }
                } label: {
                    Text(store.configSummary)
                        .font(.system(size: 10.5, weight: .regular, design: .monospaced))
                        .tracking(0.6)
                        .foregroundColor(Theme.muted)
                        .lineLimit(1)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .pillBox(fill: Theme.term, stroke: Theme.hairline, radius: 14)
                }
                .buttonStyle(.plain)
                .padding(.top, 10)
            }

            Spacer(minLength: 12)

            metricsBar
                .padding(.bottom, 12)

            profilesRow

            if logsVisible {
                logDrawer
                    .padding(.top, 12)
                    .transition(.opacity)
            }
        }
        .padding(.horizontal, 18)
        .padding(.top, 12)
        .padding(.bottom, 18)
    }

    private var topBar: some View {
        HStack(spacing: 8) {
            Text("RTCMUX")
                .font(.system(size: 15, weight: .bold))
                .tracking(3.6)
                .foregroundColor(Theme.white)

            Spacer()

            Button {
                store.copyProxyAddress()
            } label: {
                let live = store.state == .connected
                Text("SOCKS :\(store.state == .offline ? store.socksPort : store.activePort)")
                    .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                    .foregroundColor(live ? Theme.bg : Theme.white)
                    .padding(.horizontal, 12)
                    .frame(height: 34)
                    .pillBox(
                        fill: live ? Theme.white : Theme.surface,
                        stroke: live ? Theme.white : Theme.border,
                        radius: 18
                    )
            }
            .buttonStyle(.plain)

            Button {
                Theme.hapticLight()
                withAnimation(.easeOut(duration: 0.14)) {
                    logsVisible.toggle()
                }
            } label: {
                Text("LOG")
                    .font(.system(size: 10, weight: .bold, design: .monospaced))
                    .foregroundColor(logsVisible ? Theme.bg : Theme.white)
                    .frame(width: 44, height: 34)
                    .pillBox(
                        fill: logsVisible ? Theme.white : Theme.surface,
                        stroke: logsVisible ? Theme.white : Theme.borderHi,
                        radius: 20
                    )
            }
            .buttonStyle(.plain)

            GearIconView(active: settingsVisible) {
                withAnimation(.easeOut(duration: 0.15)) {
                    settingsVisible.toggle()
                }
            }
        }
    }

    private var metricsBar: some View {
        HStack(spacing: 0) {
            metricCell(store.state == .offline ? "DL --" : "DL \(Theme.fmtCompactRate(store.rxRate))")
            Rectangle()
                .fill(Theme.border)
                .frame(width: 1, height: 14)
            metricCell(store.state == .offline ? "UL --" : "UL \(Theme.fmtCompactRate(store.txRate))")
            Rectangle()
                .fill(Theme.border)
                .frame(width: 1, height: 14)
            metricCell(store.minRttMs > 0 ? "\(Int(store.minRttMs.rounded())) ms" : "-- ms")
        }
        .padding(.horizontal, 6)
        .padding(.vertical, 12)
        .pillBox(fill: Theme.surface, stroke: Theme.border, radius: 16)
    }

    private func metricCell(_ value: String) -> some View {
        Text(value)
            .font(.system(size: 12, weight: .bold, design: .monospaced))
            .foregroundColor(Theme.white)
            .lineLimit(1)
            .frame(maxWidth: .infinity)
    }

    private var profilesRow: some View {
        HStack(spacing: 8) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(Array(store.profiles.enumerated()), id: \.element.id) { idx, entry in
                        let active = idx == store.selectedIndex
                        HStack(spacing: 6) {
                            Text(entry.label)
                                .font(.system(size: 12.5, weight: active ? .bold : .regular, design: .monospaced))
                                .foregroundColor(active ? Theme.bg : Theme.white)
                                .lineLimit(1)

                            Button {
                                Theme.hapticLight()
                                store.removeProfile(at: idx)
                            } label: {
                                Text("x")
                                    .font(.system(size: 13, weight: .bold, design: .monospaced))
                                    .foregroundColor(active ? Theme.chipDelActive : Theme.dim)
                                    .padding(.leading, 2)
                                    .padding(.trailing, 2)
                            }
                            .buttonStyle(.plain)
                        }
                        .padding(.leading, 14)
                        .padding(.trailing, 10)
                        .padding(.vertical, 9)
                        .pillBox(
                            fill: active ? Theme.white : Theme.surface,
                            stroke: active ? Theme.white : Theme.border,
                            radius: 20
                        )
                        .onTapGesture {
                            Theme.hapticLight()
                            store.selectProfile(at: idx)
                        }
                    }
                }
            }

            Text("+")
                .font(.system(size: 18, weight: .bold, design: .monospaced))
                .foregroundColor(Theme.white)
                .frame(width: 40, height: 40)
                .pillBox(fill: Theme.surface, stroke: Theme.borderHi, radius: 20)
                .contentShape(Circle())
                .onTapGesture {
                    Theme.hapticLight()
                    onQuickAdd()
                }
                .onLongPressGesture {
                    Theme.hapticLight()
                    openImportModal()
                }
        }
    }

    private var logDrawer: some View {
        VStack(spacing: 6) {
            HStack(spacing: 6) {
                Text("LOGS")
                    .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                    .foregroundColor(Theme.muted)

                Spacer()

                miniBtn("COPY") {
                    store.copyLogs()
                }

                miniBtn("CLEAR") {
                    store.clearLogs()
                }
            }

            ScrollViewReader { proxy in
                ScrollView(showsIndicators: false) {
                    LazyVStack(alignment: .leading, spacing: 2) {
                        ForEach(store.logs) { line in
                            logRow(line)
                                .id(line.id)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(height: 165)
                .background(Theme.term)
                .onChange(of: store.logs.count) { _ in
                    if let last = store.logs.last {
                        proxy.scrollTo(last.id, anchor: .bottom)
                    }
                }
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .pillBox(fill: Theme.term, stroke: Theme.border, radius: 14)
    }

    private func logRow(_ entry: LogEntry) -> some View {
        let msgColor: Color = entry.level == "ERR"
            ? Theme.white
            : (entry.level == "WRN" ? Theme.logWarn : Theme.logInfo)
        let msgWeight: Font.Weight = entry.level == "ERR" ? .bold : .regular

        return (
            Text(entry.time + " ")
                .foregroundColor(Theme.dim)
            + Text("[\(entry.level)] \(entry.text)")
                .foregroundColor(msgColor)
                .fontWeight(msgWeight)
        )
        .font(.system(size: 10, design: .monospaced))
        .fixedSize(horizontal: false, vertical: true)
    }

    private func miniBtn(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 9.5, weight: .bold, design: .monospaced))
                .foregroundColor(Theme.white)
                .padding(.horizontal, 9)
                .padding(.vertical, 4)
                .pillBox(fill: Theme.bg, stroke: Theme.borderHi, radius: 10)
        }
        .buttonStyle(.plain)
    }

    private var importModal: some View {
        ZStack {
            Color.black.opacity(0.76)
                .ignoresSafeArea()
                .onTapGesture {
                    withAnimation(.easeOut(duration: 0.14)) {
                        importModalVisible = false
                    }
                }

            VStack(alignment: .leading, spacing: 0) {
                Text("IMPORT PROFILE")
                    .font(.system(size: 12, weight: .bold, design: .monospaced))
                    .tracking(1.9)
                    .foregroundColor(Theme.white)
                    .padding(.bottom, 12)

                TextField("rtcmux://...", text: $importDraft)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)
                    .font(.system(size: 12, design: .monospaced))
                    .foregroundColor(Theme.white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 11)
                    .pillBox(fill: Theme.bg, stroke: Theme.border, radius: 10)
                    .padding(.bottom, 14)

                HStack(spacing: 8) {
                    Spacer()

                    Button {
                        withAnimation(.easeOut(duration: 0.14)) {
                            importModalVisible = false
                        }
                    } label: {
                        Text("CANCEL")
                            .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                            .foregroundColor(Theme.muted)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 9)
                    }
                    .buttonStyle(.plain)

                    Button {
                        let raw = importDraft
                        withAnimation(.easeOut(duration: 0.14)) {
                            importModalVisible = false
                        }
                        _ = store.addOrSelect(rawLink: raw)
                    } label: {
                        Text("IMPORT")
                            .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                            .foregroundColor(Theme.bg)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 9)
                            .pillBox(fill: Theme.white, stroke: Theme.white, radius: 16)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 16)
            .pillBox(fill: Theme.term, stroke: Theme.borderHi, radius: 18)
            .padding(.horizontal, 24)
        }
    }

    private func onQuickAdd() {
        if let clip = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines),
           clip.lowercased().hasPrefix("rtcmux://") {
            _ = store.addOrSelect(rawLink: clip)
            return
        }
        openImportModal()
    }

    private func openImportModal() {
        importDraft = ""
        withAnimation(.easeOut(duration: 0.15)) {
            importModalVisible = true
        }
    }
}
