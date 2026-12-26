import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct ContentView: View {
    @StateObject private var store = RtcmuxStore()

    @State private var logsVisible = false
    @State private var settingsVisible = false
    @State private var addSheetVisible = false
    @State private var qrEntry: ProfileEntry? = nil
    @State private var importModalVisible = false
    @State private var importDraft = ""
    @State private var showScanner = false
    @State private var showFileImporter = false

    var body: some View {
        ZStack {
            Theme.bg.ignoresSafeArea()

            mainScreen

            if logsVisible {
                LogsOverlayView(store: store) {
                    logsVisible = false
                }
                .zIndex(8)
            }

            if addSheetVisible {
                AddServerOverlayView(
                    store: store,
                    onClose: { addSheetVisible = false },
                    onPasteLink: { onQuickPasteLink() },
                    onScanQr: { showScanner = true },
                    onEnterLink: { openImportModal() },
                    onImportFile: { showFileImporter = true },
                    onShareCurrent: { entry in qrEntry = entry }
                )
                .zIndex(9)
            }

            if let entry = qrEntry {
                QrShareOverlayView(
                    entry: entry,
                    onCopy: { store.showToast("Link copied") },
                    onClose: { qrEntry = nil }
                )
                .zIndex(10)
            }

            if settingsVisible {
                SettingsOverlayView(store: store) { dirty in
                    settingsVisible = false
                    if dirty && store.state != .offline {
                        store.restartIfActive()
                        store.showToast("Applied")
                    }
                }
                .zIndex(12)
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
                        .font(.system(size: 13, weight: .medium))
                        .foregroundColor(Theme.onSurface)
                        .padding(.horizontal, 18)
                        .padding(.vertical, 10)
                        .pillBox(fill: Theme.cardHi, stroke: Color(red: 61.0 / 255.0, green: 61.0 / 255.0, blue: 61.0 / 255.0), radius: 20)
                        .padding(.bottom, 30)
                }
                .allowsHitTesting(false)
                .transition(.opacity)
                .zIndex(30)
            }
        }
        .preferredColorScheme(.dark)
        .sheet(isPresented: $showScanner) {
            QrScannerSheet(
                onCode: { raw in
                    showScanner = false
                    if let found = RtcmuxLinkHelper.extract(from: raw) {
                        _ = store.addOrSelect(rawLink: found)
                    } else {
                        store.showToast("Invalid QR link")
                    }
                },
                onCancel: { showScanner = false }
            )
        }
        .fileImporter(
            isPresented: $showFileImporter,
            allowedContentTypes: [UTType.plainText, UTType.data],
            allowsMultipleSelection: false
        ) { result in
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                let scoped = url.startAccessingSecurityScopedResource()
                defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                if let text = try? String(contentsOf: url, encoding: .utf8),
                   let found = RtcmuxLinkHelper.extract(from: text) {
                    _ = store.addOrSelect(rawLink: found)
                } else {
                    store.showToast("No rtcmux:// link in file")
                }
            case .failure:
                store.showToast("Failed to import file")
            }
        }
        .onOpenURL { url in
            if url.scheme?.lowercased() == "rtcmux" {
                _ = store.addOrSelect(rawLink: url.absoluteString)
            }
        }
    }

    private var mainScreen: some View {
        VStack(spacing: 0) {
            topBar
                .padding(.bottom, 14)

            proxyBar

            Spacer(minLength: 14)

            VStack(spacing: 0) {
                PowerButtonView(
                    state: store.state,
                    activityLevel: store.activityLevel
                ) {
                    store.togglePower {
                        addSheetVisible = true
                    }
                }

                statusCaption
                    .padding(.top, 18)

                Button {
                    Theme.hapticLight()
                    settingsVisible = true
                } label: {
                    HStack(spacing: 7) {
                        Image(systemName: "slider.horizontal.3")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundColor(Theme.muted)
                        Text(store.configSummary)
                            .font(.system(size: 12.5, weight: .medium).monospacedDigit())
                            .foregroundColor(Theme.onSurface)
                            .lineLimit(1)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundColor(Theme.dim)
                    }
                    .padding(.horizontal, 13)
                    .frame(height: 36)
                    .pillBox(fill: Theme.card, stroke: Color(red: 48.0 / 255.0, green: 48.0 / 255.0, blue: 48.0 / 255.0), radius: 18)
                }
                .buttonStyle(M3PressStyle(scale: 0.96))
                .padding(.top, 12)
            }

            Spacer(minLength: 14)

            metricsCard
                .padding(.bottom, 12)

            profilesDock
        }
        .padding(.horizontal, 16)
        .padding(.top, 12)
        .padding(.bottom, 18)
    }

    // Symmetrical top header: wordmark left, two matching 42pt circular tonal buttons right
    private var topBar: some View {
        HStack(spacing: 8) {
            Text("RTCMUX")
                .font(.system(size: 17, weight: .bold))
                .tracking(2.4)
                .foregroundColor(Theme.onSurface)
                .lineLimit(1)
                .padding(.leading, 4)

            Spacer()

            Button {
                Theme.hapticLight()
                logsVisible.toggle()
            } label: {
                Image(systemName: "terminal")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundColor(logsVisible ? Theme.bg : Theme.onSurface)
                    .frame(width: 42, height: 42)
                    .background(
                        Circle()
                            .fill(logsVisible ? Theme.white : Color(red: 29.0 / 255.0, green: 29.0 / 255.0, blue: 29.0 / 255.0))
                    )
                    .overlay(
                        Circle()
                            .stroke(logsVisible ? Theme.white : Color(red: 51.0 / 255.0, green: 51.0 / 255.0, blue: 51.0 / 255.0), lineWidth: 1)
                    )
            }
            .buttonStyle(M3PressStyle(scale: 0.91))
            .accessibilityLabel("Logs")

            GearIconView(active: settingsVisible) {
                settingsVisible.toggle()
            }
        }
        .frame(minHeight: 44)
    }

    // Full-width symmetrical 48pt bar aligned with Android's VPN/SOCKS segmented bar
    private var proxyBar: some View {
        let live = store.state == .connected
        return Button {
            store.copyProxyAddress()
        } label: {
            HStack(spacing: 10) {
                HStack(spacing: 7) {
                    Image(systemName: "arrow.left.arrow.right")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(live ? Theme.onSurface : Theme.muted)
                    Text("SOCKS5")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(Theme.onSurface)
                    Text(store.displayEndpoint)
                        .font(.system(size: 13, weight: .medium).monospacedDigit())
                        .foregroundColor(live ? Theme.onSurface : Theme.muted)
                        .lineLimit(1)
                }
                .padding(.leading, 12)

                Spacer(minLength: 6)

                HStack(spacing: 5) {
                    Image(systemName: "doc.on.doc")
                        .font(.system(size: 11.5, weight: .semibold))
                    Text("Copy")
                        .font(.system(size: 12.5, weight: .semibold))
                }
                .foregroundColor(live ? Theme.bg : Theme.onSurface)
                .padding(.horizontal, 14)
                .frame(height: 40)
                .background(
                    Capsule(style: .continuous)
                        .fill(live ? Theme.white : Theme.cardHi)
                )
            }
            .padding(4)
            .frame(maxWidth: .infinity)
            .frame(height: 48)
            .pillBox(fill: Theme.card, stroke: Color(red: 46.0 / 255.0, green: 46.0 / 255.0, blue: 46.0 / 255.0), radius: 24)
        }
        .buttonStyle(M3PressStyle(scale: 0.985))
    }

    @ViewBuilder
    private var statusCaption: some View {
        switch store.state {
        case .connected:
            Text(store.durationText.isEmpty ? "00:00" : store.durationText)
                .font(.system(size: 20, weight: .semibold).monospacedDigit())
                .foregroundColor(Theme.onSurface)
                .lineLimit(1)
        case .connecting:
            Text("Connecting...")
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(Theme.muted)
                .lineLimit(1)
        case .offline:
            Text("Tap to connect")
                .font(.system(size: 13.5, weight: .medium))
                .foregroundColor(Theme.dim)
                .lineLimit(1)
        }
    }

    private var metricsCard: some View {
        let active = store.state != .offline
        return HStack(spacing: 0) {
            metricCell(
                label: "Download",
                icon: "arrow.down",
                value: active ? Theme.fmtCompactRate(store.rxRate) : "--",
                highlighted: active
            )
            metricDivider
            metricCell(
                label: "Upload",
                icon: "arrow.up",
                value: active ? Theme.fmtCompactRate(store.txRate) : "--",
                highlighted: active
            )
            metricDivider
            metricCell(
                label: "Latency",
                icon: "waveform.path.ecg",
                value: store.minRttMs > 0 ? "\(Int(store.minRttMs.rounded())) ms" : "-- ms",
                highlighted: store.minRttMs > 0
            )
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 14)
        .pillBox(fill: Theme.card, stroke: Theme.cardStroke, radius: 22)
    }

    private var metricDivider: some View {
        Rectangle()
            .fill(Color(red: 47.0 / 255.0, green: 47.0 / 255.0, blue: 47.0 / 255.0))
            .frame(width: 1, height: 30)
    }

    private func metricCell(label: String, icon: String, value: String, highlighted: Bool) -> some View {
        VStack(spacing: 4) {
            HStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.system(size: 10.5, weight: .semibold))
                    .foregroundColor(Theme.muted)
                Text(label)
                    .font(.system(size: 11.5, weight: .medium))
                    .foregroundColor(Theme.muted)
                    .lineLimit(1)
            }
            Text(value)
                .font(.system(size: 15.5, weight: .semibold).monospacedDigit())
                .foregroundColor(highlighted ? Theme.onSurface : Theme.muted)
                .lineLimit(1)
        }
        .frame(maxWidth: .infinity)
    }

    private var profilesDock: some View {
        let isEmpty = store.profiles.isEmpty
        return HStack(spacing: 6) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    if isEmpty {
                        Text("No servers yet")
                            .font(.system(size: 13.5, weight: .medium))
                            .foregroundColor(Theme.muted)
                            .padding(.leading, 10)
                            .padding(.trailing, 6)
                    } else {
                        ForEach(Array(store.profiles.enumerated()), id: \.element.id) { idx, entry in
                            let active = idx == store.selectedIndex
                            HStack(spacing: 8) {
                                Text(entry.label)
                                    .font(.system(size: 13.5, weight: active ? .semibold : .medium))
                                    .foregroundColor(active ? Theme.bg : Theme.onSurface)
                                    .lineLimit(1)

                                Button {
                                    Theme.hapticLight()
                                    store.removeProfile(at: idx)
                                } label: {
                                    Image(systemName: "xmark")
                                        .font(.system(size: 9.5, weight: .bold))
                                        .foregroundColor(active ? Theme.chipDelActive : Theme.muted)
                                        .frame(width: 24, height: 24)
                                        .background(
                                            Circle()
                                                .fill(active ? Color.black.opacity(0.10) : Color(red: 51.0 / 255.0, green: 51.0 / 255.0, blue: 51.0 / 255.0))
                                        )
                                }
                                .buttonStyle(.plain)
                            }
                            .padding(.leading, 14)
                            .padding(.trailing, 8)
                            .frame(height: 42)
                            .pillBox(
                                fill: active ? Theme.white : Color(red: 36.0 / 255.0, green: 36.0 / 255.0, blue: 36.0 / 255.0),
                                stroke: active ? Theme.white : Color(red: 54.0 / 255.0, green: 54.0 / 255.0, blue: 54.0 / 255.0),
                                radius: 21
                            )
                            .contentShape(Capsule())
                            .onTapGesture {
                                Theme.hapticLight()
                                store.selectProfile(at: idx)
                            }
                            .onLongPressGesture {
                                Theme.hapticLight()
                                qrEntry = entry
                            }
                        }
                    }
                }
            }
            .padding(.trailing, 2)

            Button {
                Theme.hapticLight()
                if let sel = store.selectedProfile {
                    qrEntry = sel
                } else {
                    showScanner = true
                }
            } label: {
                Image(systemName: "qrcode")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundColor(Theme.onSurface)
                    .frame(width: 42, height: 42)
                    .pillBox(fill: Theme.cardHi, stroke: Theme.outline, radius: 21)
            }
            .buttonStyle(M3PressStyle(scale: 0.92))
            .accessibilityLabel("QR code")

            Button {
                Theme.hapticLight()
                addSheetVisible = true
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "plus")
                        .font(.system(size: 14, weight: .bold))
                    Text("Add")
                        .font(.system(size: 13.5, weight: .semibold))
                }
                .foregroundColor(isEmpty ? Theme.bg : Theme.onSurface)
                .padding(.leading, 13)
                .padding(.trailing, 15)
                .frame(height: 42)
                .pillBox(
                    fill: isEmpty ? Theme.white : Theme.cardHi,
                    stroke: isEmpty ? Theme.white : Color(red: 62.0 / 255.0, green: 62.0 / 255.0, blue: 62.0 / 255.0),
                    radius: 21
                )
            }
            .buttonStyle(M3PressStyle(scale: 0.94))
            .simultaneousGesture(
                LongPressGesture(minimumDuration: 0.5).onEnded { _ in
                    Theme.hapticLight()
                    onQuickPasteLink()
                }
            )
        }
        .padding(8)
        .pillBox(fill: Theme.card, stroke: Theme.cardStroke, radius: 26)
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
                Text("Enter server link")
                    .font(.system(size: 19, weight: .semibold))
                    .foregroundColor(Theme.onSurface)
                    .padding(.bottom, 14)

                TextField("rtcmux://...", text: $importDraft)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)
                    .font(.system(size: 14, weight: .regular))
                    .foregroundColor(Theme.onSurface)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 13)
                    .pillBox(fill: Theme.field, stroke: Theme.outline, radius: 14)
                    .padding(.bottom, 16)

                HStack(spacing: 8) {
                    Button {
                        Theme.hapticLight()
                        if let clip = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines),
                           !clip.isEmpty {
                            importDraft = clip
                        } else {
                            store.showToast("Clipboard is empty")
                        }
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "doc.on.doc")
                                .font(.system(size: 13, weight: .semibold))
                            Text("Paste")
                                .font(.system(size: 13, weight: .semibold))
                        }
                        .foregroundColor(Theme.onSurface)
                        .padding(.horizontal, 13)
                        .frame(height: 40)
                        .pillBox(fill: Theme.cardHi, stroke: Theme.outline, radius: 20)
                    }
                    .buttonStyle(M3PressStyle(scale: 0.95))

                    Spacer()

                    Button {
                        withAnimation(.easeOut(duration: 0.14)) {
                            importModalVisible = false
                        }
                    } label: {
                        Text("Cancel")
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundColor(Theme.muted)
                            .padding(.horizontal, 14)
                            .frame(height: 40)
                    }
                    .buttonStyle(.plain)

                    Button {
                        let raw = importDraft
                        withAnimation(.easeOut(duration: 0.14)) {
                            importModalVisible = false
                        }
                        _ = store.addOrSelect(rawLink: raw)
                    } label: {
                        Text("Import")
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundColor(Theme.bg)
                            .padding(.horizontal, 20)
                            .frame(height: 40)
                            .pillBox(fill: Theme.white, stroke: Theme.white, radius: 20)
                    }
                    .buttonStyle(M3PressStyle(scale: 0.95))
                }
            }
            .padding(20)
            .pillBox(fill: Theme.sheet, stroke: Color(red: 46.0 / 255.0, green: 46.0 / 255.0, blue: 46.0 / 255.0), radius: 26)
            .padding(.horizontal, 22)
        }
    }

    private func onQuickPasteLink() {
        if let found = RtcmuxLinkHelper.extract(from: UIPasteboard.general.string) {
            _ = store.addOrSelect(rawLink: found)
            return
        }
        store.showToast("No rtcmux:// link in clipboard")
        openImportModal()
    }

    private func openImportModal() {
        importDraft = ""
        withAnimation(.easeOut(duration: 0.15)) {
            importModalVisible = true
        }
    }
}
