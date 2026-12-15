import Foundation
import RtcmuxCore
import SwiftUI
import UIKit

enum TunnelState: Int {
    case offline = 0
    case connecting = 1
    case connected = 2
}

struct ProfileEntry: Identifiable, Codable, Equatable {
    var id: String { link }
    let link: String
    let label: String
    let summary: String
}

struct LogEntry: Identifiable {
    let id = UUID()
    let time: String
    let level: String
    let text: String

    var formatted: String {
        "\(time) [\(level)] \(text)"
    }
}

final class RtcmuxStore: ObservableObject {
    private static let keyProfiles = "profiles_json"
    private static let keySelected = "selected_idx"
    private static let keyLanes = "lane_count"
    private static let keyQuic = "allow_quic_v2"
    private static let keyIpv6 = "allow_ipv6"
    private static let keySocksPort = "socks_port"
    private static let keyLanBind = "lan_bind"
    private static let keyBackgroundKeepAlive = "bg_audio_keepalive"

    private let defaults = UserDefaults.standard
    private let ctlQueue = DispatchQueue(label: "ru.rtcmux.ctl")
    private let bgAudio = BackgroundAudioKeepAlive()
    private let netMonitor = PhysicalInterfaceMonitor()
    private var timer: Timer?
    private var isInBackground = false
    private var sessionGen: Int = 0
    private var prevRx: UInt64 = 0
    private var prevTx: UInt64 = 0
    private var prevTickMs: Double = 0
    private var toastWork: DispatchWorkItem?

    private let timeFormatter: DateFormatter = {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        return df
    }()

    @Published var profiles: [ProfileEntry] = []
    @Published var selectedIndex: Int = 0
    @Published var laneCount: Int = 6
    @Published var quicEnabled: Bool = false
    @Published var ipv6Enabled: Bool = true
    @Published var socksPort: Int = 10808
    @Published var lanBind: Bool = false
    @Published var backgroundKeepAlive: Bool = true

    @Published var state: TunnelState = .offline
    @Published var upLegs: Int = 0
    @Published var totalLegs: Int = 0
    @Published var activePort: Int = 10808
    @Published var minRttMs: Double = 0
    @Published var rxRate: UInt64 = 0
    @Published var txRate: UInt64 = 0
    @Published var activityLevel: Double = 0
    @Published var durationText: String = ""
    @Published var logs: [LogEntry] = []
    @Published var toastMessage: String? = nil

    init() {
        loadPrefs()
        bgAudio.onLog = { [weak self] level, msg in
            self?.appendLocalLog(level: level, text: msg)
        }
        netMonitor.onInterfaceChange = { [weak self] name, idx in
            guard let self = self, self.state != .offline else { return }
            self.appendLocalLog(level: "INF", text: "Direct interface: \(name) (if=\(idx))")
        }
        netMonitor.start()
        observeLifecycle()
        startPolling()
    }

    deinit {
        timer?.invalidate()
        bgAudio.stop()
        netMonitor.stop()
        NotificationCenter.default.removeObserver(self)
    }

    var selectedProfile: ProfileEntry? {
        guard !profiles.isEmpty else { return nil }
        let idx = min(max(0, selectedIndex), profiles.count - 1)
        return profiles[idx]
    }

    var bindHost: String {
        lanBind ? "0.0.0.0" : "127.0.0.1"
    }

    var displayEndpoint: String {
        let port = state == .offline ? socksPort : activePort
        return "\(bindHost):\(port)"
    }

    var configSummary: String {
        var parts = ["\(laneCount)L", displayEndpoint]
        if backgroundKeepAlive {
            parts.append("BG")
        }
        if ipv6Enabled {
            parts.append("V6")
        }
        if quicEnabled {
            parts.append("QUIC")
        }
        return parts.joined(separator: " · ")
    }

    var appVersion: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.0.19"
    }

    func showToast(_ msg: String) {
        toastWork?.cancel()
        withAnimation(.easeOut(duration: 0.16)) {
            toastMessage = msg
        }
        let work = DispatchWorkItem { [weak self] in
            withAnimation(.easeIn(duration: 0.18)) {
                self?.toastMessage = nil
            }
        }
        toastWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.8, execute: work)
    }

    func copyProxyAddress() {
        let port = state == .offline ? socksPort : activePort
        let addr = "127.0.0.1:\(port)"
        UIPasteboard.general.string = addr
        Theme.hapticLight()
        showToast("Copied \(addr)")
    }

    func addOrSelect(rawLink: String) -> Bool {
        let cleaned = rawLink.components(separatedBy: .whitespacesAndNewlines).joined()
        var labelBuf = [CChar](repeating: 0, count: 128)
        var summaryBuf = [CChar](repeating: 0, count: 256)
        let ok = cleaned.withCString { cLink in
            rtcmux_validate_link(cLink, &labelBuf, labelBuf.count, &summaryBuf, summaryBuf.count)
        }
        guard ok == 1 else {
            showToast("Invalid link")
            return false
        }
        let label = String(cString: labelBuf)
        let summary = String(cString: summaryBuf)
        if let existing = profiles.firstIndex(where: { $0.link == cleaned }) {
            selectedIndex = existing
            savePrefs()
            appendLocalLog(level: "INF", text: "Selected: \(profiles[existing].label)")
            showToast(profiles[existing].label)
            return true
        }
        let entry = ProfileEntry(link: cleaned, label: label.isEmpty ? "rtcmux" : label, summary: summary)
        profiles.append(entry)
        selectedIndex = profiles.count - 1
        savePrefs()
        appendLocalLog(level: "INF", text: "Imported: \(entry.label)")
        showToast("+ \(entry.label)")
        return true
    }

    func selectProfile(at idx: Int) {
        guard idx >= 0 && idx < profiles.count else { return }
        selectedIndex = idx
        savePrefs()
    }

    func removeProfile(at idx: Int) {
        guard idx >= 0 && idx < profiles.count else { return }
        profiles.remove(at: idx)
        if selectedIndex >= profiles.count {
            selectedIndex = max(0, profiles.count - 1)
        }
        savePrefs()
    }

    func togglePower(openImportIfEmpty: () -> Void) {
        if state != .offline {
            stopTunnel()
            return
        }
        guard let entry = selectedProfile else {
            openImportIfEmpty()
            return
        }
        startTunnel(entry: entry)
    }

    func restartIfActive() {
        guard state != .offline, let entry = selectedProfile else { return }
        startTunnel(entry: entry)
    }

    func startTunnel(entry: ProfileEntry) {
        sessionGen += 1
        let gen = sessionGen
        prevRx = 0
        prevTx = 0
        prevTickMs = Date().timeIntervalSince1970 * 1000.0
        state = .connecting
        durationText = "CONNECTING"
        activePort = socksPort
        syncBackgroundKeepAlive()

        let link = entry.link
        let bind = bindHost
        let port = UInt16(clamping: socksPort)
        let lanes = UInt32(laneCount)
        let quic: UInt8 = quicEnabled ? 1 : 0
        let ipv6: UInt8 = ipv6Enabled ? 1 : 0

        ctlQueue.async { [weak self] in
            let bound = link.withCString { cLink in
                bind.withCString { cBind in
                    rtcmux_start(cLink, cBind, port, lanes, quic, ipv6)
                }
            }
            var errText = ""
            if bound <= 0 {
                var buf = [CChar](repeating: 0, count: 512)
                let n = rtcmux_last_error(&buf, buf.count)
                if n > 0 {
                    errText = String(cString: buf)
                }
            }
            DispatchQueue.main.async {
                guard let self = self, self.sessionGen == gen else { return }
                self.drainNativeLogs()
                if bound <= 0 {
                    self.state = .offline
                    self.durationText = ""
                    self.syncBackgroundKeepAlive()
                    self.showToast(errText.isEmpty ? "Start failed" : errText)
                } else {
                    self.activePort = Int(bound)
                }
            }
        }
    }

    func stopTunnel() {
        sessionGen += 1
        state = .offline
        upLegs = 0
        totalLegs = 0
        minRttMs = 0
        rxRate = 0
        txRate = 0
        activityLevel = 0
        durationText = ""
        syncBackgroundKeepAlive()

        ctlQueue.async { [weak self] in
            rtcmux_stop()
            DispatchQueue.main.async {
                self?.drainNativeLogs()
            }
        }
    }

    func resetSettings() {
        laneCount = 6
        quicEnabled = false
        ipv6Enabled = true
        socksPort = 10808
        lanBind = false
        backgroundKeepAlive = true
        savePrefs()
        syncBackgroundKeepAlive()
        showToast("Defaults restored")
    }

    func saveSettings() {
        savePrefs()
        syncBackgroundKeepAlive()
    }

    func copyLogs() {
        let all = logs.map { $0.formatted }.joined(separator: "\n")
        UIPasteboard.general.string = all
        showToast("Copied")
    }

    func clearLogs() {
        rtcmux_clear_logs()
        logs.removeAll()
    }

    private func syncBackgroundKeepAlive() {
        if backgroundKeepAlive && state != .offline {
            bgAudio.start()
        } else {
            bgAudio.stop()
        }
    }

    private func observeLifecycle() {
        let nc = NotificationCenter.default
        nc.addObserver(
            self,
            selector: #selector(handleDidEnterBackground),
            name: UIApplication.didEnterBackgroundNotification,
            object: nil
        )
        nc.addObserver(
            self,
            selector: #selector(handleWillEnterForeground),
            name: UIApplication.willEnterForegroundNotification,
            object: nil
        )
    }

    @objc private func handleDidEnterBackground() {
        isInBackground = true
        timer?.invalidate()
        timer = nil
    }

    @objc private func handleWillEnterForeground() {
        isInBackground = false
        tick()
        startPolling()
    }

    private func startPolling() {
        guard !isInBackground, timer == nil else { return }
        timer = Timer.scheduledTimer(withTimeInterval: 0.45, repeats: true) { [weak self] _ in
            self?.tick()
        }
    }

    private func tick() {
        drainNativeLogs()

        var raw = RtcmuxStats()
        rtcmux_get_stats(&raw)

        let nativeState = TunnelState(rawValue: Int(raw.state)) ?? .offline
        if nativeState != .offline {
            state = nativeState
            upLegs = Int(raw.up_legs)
            totalLegs = Int(raw.total_legs)
            if raw.bound_port > 0 {
                activePort = Int(raw.bound_port)
            }
            minRttMs = raw.min_rtt_ms

            let nowMs = Date().timeIntervalSince1970 * 1000.0
            let dt = max(0.1, (nowMs - prevTickMs) / 1000.0)
            let dRx = raw.rx_bytes >= prevRx ? raw.rx_bytes - prevRx : 0
            let dTx = raw.tx_bytes >= prevTx ? raw.tx_bytes - prevTx : 0
            rxRate = prevTickMs > 0 ? UInt64(Double(dRx) / dt) : 0
            txRate = prevTickMs > 0 ? UInt64(Double(dTx) / dt) : 0
            prevRx = raw.rx_bytes
            prevTx = raw.tx_bytes
            prevTickMs = nowMs

            activityLevel = min(1.0, Double(rxRate + txRate) / (2.0 * 1024.0 * 1024.0))

            if nativeState == .connected && raw.started_at_ms > 0 {
                let elapsed = Int64(nowMs) - raw.started_at_ms
                durationText = Theme.fmtDuration(elapsed)
            } else {
                durationText = "CONNECTING"
            }
        } else if state == .connected {
            state = .offline
            minRttMs = 0
            rxRate = 0
            txRate = 0
            activityLevel = 0
            durationText = ""
            syncBackgroundKeepAlive()
        }
    }

    private func drainNativeLogs() {
        var buf = [CChar](repeating: 0, count: 8192)
        let n = rtcmux_poll_logs(&buf, buf.count)
        guard n > 0 else { return }
        let chunk = String(cString: buf)
        let ts = timeFormatter.string(from: Date())
        for rawLine in chunk.split(separator: "\n", omittingEmptySubsequences: true) {
            let line = String(rawLine)
            if line.hasPrefix("[ERR] ") {
                appendEntry(LogEntry(time: ts, level: "ERR", text: String(line.dropFirst(6))))
            } else if line.hasPrefix("[WRN] ") {
                appendEntry(LogEntry(time: ts, level: "WRN", text: String(line.dropFirst(6))))
            } else if line.hasPrefix("[INF] ") {
                appendEntry(LogEntry(time: ts, level: "INF", text: String(line.dropFirst(6))))
            } else {
                appendEntry(LogEntry(time: ts, level: "INF", text: line))
            }
        }
    }

    private func appendLocalLog(level: String, text: String) {
        let ts = timeFormatter.string(from: Date())
        appendEntry(LogEntry(time: ts, level: level, text: text))
    }

    private func appendEntry(_ entry: LogEntry) {
        logs.append(entry)
        if logs.count > 250 {
            logs.removeFirst(logs.count - 250)
        }
    }

    private func loadPrefs() {
        if let data = defaults.data(forKey: Self.keyProfiles),
           let decoded = try? JSONDecoder().decode([ProfileEntry].self, from: data) {
            profiles = decoded
        }
        selectedIndex = defaults.integer(forKey: Self.keySelected)
        let storedLanes = defaults.integer(forKey: Self.keyLanes)
        laneCount = [2, 4, 6, 8].contains(storedLanes) ? storedLanes : 6
        quicEnabled = defaults.bool(forKey: Self.keyQuic)
        if defaults.object(forKey: Self.keyIpv6) != nil {
            ipv6Enabled = defaults.bool(forKey: Self.keyIpv6)
        }
        let storedPort = defaults.integer(forKey: Self.keySocksPort)
        socksPort = (storedPort >= 1024 && storedPort <= 65535) ? storedPort : 10808
        lanBind = defaults.bool(forKey: Self.keyLanBind)
        if defaults.object(forKey: Self.keyBackgroundKeepAlive) != nil {
            backgroundKeepAlive = defaults.bool(forKey: Self.keyBackgroundKeepAlive)
        }
        activePort = socksPort
    }

    private func savePrefs() {
        if let data = try? JSONEncoder().encode(profiles) {
            defaults.set(data, forKey: Self.keyProfiles)
        }
        defaults.set(selectedIndex, forKey: Self.keySelected)
        defaults.set(laneCount, forKey: Self.keyLanes)
        defaults.set(quicEnabled, forKey: Self.keyQuic)
        defaults.set(ipv6Enabled, forKey: Self.keyIpv6)
        defaults.set(socksPort, forKey: Self.keySocksPort)
        defaults.set(lanBind, forKey: Self.keyLanBind)
        defaults.set(backgroundKeepAlive, forKey: Self.keyBackgroundKeepAlive)
    }
}
