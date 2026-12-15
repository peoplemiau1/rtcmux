import AVFoundation
import Foundation
import UIKit

/// Keeps the iOS process alive in the background (and when the screen is locked)
/// using a silent `.playback` audio session mixed with other apps.
final class BackgroundAudioKeepAlive {
    var onLog: ((String, String) -> Void)?

    private let queue = DispatchQueue(label: "ru.rtcmux.audio.keepalive", qos: .utility)
    private var engine: AVAudioEngine?
    private var sourceNode: AVAudioSourceNode?
    private var shouldRun = false
    private var isInterrupted = false
    private var observersInstalled = false
    private var retryWork: DispatchWorkItem?
    private var configChangeWork: DispatchWorkItem?
    private var retryAttempt = 0
    private var bgTaskId: UIBackgroundTaskIdentifier = .invalid

    private let retryDelays: [TimeInterval] = [0.5, 1.2, 2.5, 5.0]

    deinit {
        NotificationCenter.default.removeObserver(self)
        let taskId = bgTaskId
        if taskId != .invalid {
            DispatchQueue.main.async {
                UIApplication.shared.endBackgroundTask(taskId)
            }
        }
    }

    func start() {
        queue.async { [weak self] in
            guard let self = self else { return }
            self.shouldRun = true
            self.isInterrupted = false
            self.retryAttempt = 0
            self.cancelScheduledWork()
            self.installObserversIfNeeded()
            if self.engine?.isRunning == true {
                return
            }
            self.activateAndStartEngine(rebuild: self.engine == nil, reason: "started")
        }
    }

    func stop() {
        queue.async { [weak self] in
            guard let self = self else { return }
            let wasActive = self.shouldRun || self.engine != nil
            self.shouldRun = false
            self.isInterrupted = false
            self.retryAttempt = 0
            self.cancelScheduledWork()
            self.teardownEngine()
            self.endRecoveryBackgroundTask()
            if wasActive {
                do {
                    try AVAudioSession.sharedInstance().setActive(
                        false,
                        options: [.notifyOthersOnDeactivation]
                    )
                } catch {
                    // Best-effort deactivation; ignore if another app owns audio.
                }
            }
        }
    }

    private func installObserversIfNeeded() {
        guard !observersInstalled else { return }
        observersInstalled = true
        let nc = NotificationCenter.default
        nc.addObserver(
            self,
            selector: #selector(handleInterruption(_:)),
            name: AVAudioSession.interruptionNotification,
            object: nil
        )
        nc.addObserver(
            self,
            selector: #selector(handleMediaServicesReset(_:)),
            name: AVAudioSession.mediaServicesWereResetNotification,
            object: nil
        )
        nc.addObserver(
            self,
            selector: #selector(handleRouteChange(_:)),
            name: AVAudioSession.routeChangeNotification,
            object: nil
        )
        nc.addObserver(
            self,
            selector: #selector(handleEngineConfigurationChange(_:)),
            name: .AVAudioEngineConfigurationChange,
            object: nil
        )
        nc.addObserver(
            self,
            selector: #selector(handleAppDidBecomeActive(_:)),
            name: UIApplication.didBecomeActiveNotification,
            object: nil
        )
    }

    private func activateAndStartEngine(rebuild: Bool, reason: String) {
        guard shouldRun, !isInterrupted else { return }

        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            try session.setActive(true)
        } catch {
            emitLog("WRN", "Audio session error: \(error.localizedDescription)")
            scheduleRetry(reason: "session retry")
            return
        }

        if !rebuild, let existing = engine {
            if existing.isRunning {
                retryAttempt = 0
                endRecoveryBackgroundTask()
                return
            }
            do {
                existing.prepare()
                try existing.start()
                retryAttempt = 0
                endRecoveryBackgroundTask()
                emitLog("INF", "Background audio \(reason)")
                return
            } catch {
                // Fall through to full rebuild below.
            }
        }

        teardownEngine()

        // Prefer minimal 8 kHz mono silence to keep CPU negligible.
        if let lowRateFormat = AVAudioFormat(standardFormatWithSampleRate: 8000, channels: 1),
           startFreshEngine(with: lowRateFormat) {
            retryAttempt = 0
            endRecoveryBackgroundTask()
            emitLog("INF", "Background audio \(reason)")
            return
        }

        // Fallback to standard 44.1 kHz mono if the active audio route rejects 8 kHz conversion.
        if let fallbackFormat = AVAudioFormat(standardFormatWithSampleRate: 44100, channels: 1),
           startFreshEngine(with: fallbackFormat) {
            retryAttempt = 0
            endRecoveryBackgroundTask()
            emitLog("INF", "Background audio \(reason) (44.1kHz)")
            return
        }

        emitLog("WRN", "Background audio start failed, retrying")
        scheduleRetry(reason: "engine retry")
    }

    private func startFreshEngine(with format: AVAudioFormat) -> Bool {
        let newEngine = AVAudioEngine()
        let node = AVAudioSourceNode(format: format) { isSilence, _, _, audioBufferList -> OSStatus in
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            for buffer in abl {
                if let ptr = buffer.mData {
                    memset(ptr, 0, Int(buffer.mDataByteSize))
                }
            }
            // Keep isSilence false so CoreAudio does not suspend the silent render graph.
            isSilence.pointee = ObjCBool(false)
            return noErr
        }

        let outputFormat = newEngine.outputNode.outputFormat(forBus: 0)
        guard outputFormat.sampleRate > 0, outputFormat.channelCount > 0 else {
            return false
        }

        newEngine.attach(node)
        let mixer = newEngine.mainMixerNode
        // Non-zero gain over digital silence (0.0 samples) prevents optimizer suspension.
        mixer.outputVolume = 0.01
        newEngine.connect(node, to: mixer, format: format)
        newEngine.prepare()

        do {
            try newEngine.start()
            self.engine = newEngine
            self.sourceNode = node
            return true
        } catch {
            newEngine.stop()
            newEngine.reset()
            return false
        }
    }

    private func teardownEngine() {
        if let existing = engine {
            existing.stop()
            existing.reset()
        }
        engine = nil
        sourceNode = nil
    }

    private func cancelScheduledWork() {
        retryWork?.cancel()
        retryWork = nil
        configChangeWork?.cancel()
        configChangeWork = nil
    }

    private func scheduleRetry(reason: String) {
        retryWork?.cancel()
        guard shouldRun, !isInterrupted, retryAttempt < retryDelays.count else {
            endRecoveryBackgroundTask()
            return
        }
        let delay = retryDelays[retryAttempt]
        retryAttempt += 1

        let work = DispatchWorkItem { [weak self] in
            self?.activateAndStartEngine(rebuild: true, reason: reason)
        }
        retryWork = work
        queue.asyncAfter(deadline: .now() + delay, execute: work)
    }

    private func beginRecoveryBackgroundTask() {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            if self.bgTaskId != .invalid {
                UIApplication.shared.endBackgroundTask(self.bgTaskId)
                self.bgTaskId = .invalid
            }
            self.bgTaskId = UIApplication.shared.beginBackgroundTask(withName: "rtcmux.audio.recover") { [weak self] in
                guard let self = self else { return }
                if self.bgTaskId != .invalid {
                    UIApplication.shared.endBackgroundTask(self.bgTaskId)
                    self.bgTaskId = .invalid
                }
            }
        }
    }

    private func endRecoveryBackgroundTask() {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.bgTaskId != .invalid else { return }
            UIApplication.shared.endBackgroundTask(self.bgTaskId)
            self.bgTaskId = .invalid
        }
    }

    private func emitLog(_ level: String, _ message: String) {
        let handler = onLog
        DispatchQueue.main.async {
            handler?(level, message)
        }
    }

    @objc private func handleInterruption(_ notification: Notification) {
        guard let userInfo = notification.userInfo,
              let rawType = userInfo[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: rawType) else {
            return
        }

        queue.async { [weak self] in
            guard let self = self, self.shouldRun else { return }
            switch type {
            case .began:
                self.isInterrupted = true
                self.cancelScheduledWork()
                self.engine?.pause()
                self.emitLog("WRN", "Background audio interrupted")
            case .ended:
                self.isInterrupted = false
                self.retryAttempt = 0
                self.beginRecoveryBackgroundTask()
                self.activateAndStartEngine(rebuild: true, reason: "resumed")
            @unknown default:
                break
            }
        }
    }

    @objc private func handleMediaServicesReset(_ notification: Notification) {
        queue.async { [weak self] in
            guard let self = self else { return }
            self.cancelScheduledWork()
            self.teardownEngine()
            self.isInterrupted = false
            self.retryAttempt = 0
            guard self.shouldRun else { return }
            self.beginRecoveryBackgroundTask()
            self.activateAndStartEngine(rebuild: true, reason: "restored after media reset")
        }
    }

    @objc private func handleRouteChange(_ notification: Notification) {
        guard let userInfo = notification.userInfo,
              let rawReason = userInfo[AVAudioSessionRouteChangeReasonKey] as? UInt,
              let reason = AVAudioSession.RouteChangeReason(rawValue: rawReason) else {
            return
        }

        if reason == .oldDeviceUnavailable || reason == .newDeviceAvailable {
            queue.async { [weak self] in
                guard let self = self, self.shouldRun, !self.isInterrupted, self.retryWork == nil else { return }
                if self.engine?.isRunning != true {
                    self.scheduleConfigRecovery()
                }
            }
        }
    }

    @objc private func handleEngineConfigurationChange(_ notification: Notification) {
        let sender = notification.object as AnyObject?
        queue.async { [weak self] in
            guard let self = self, self.shouldRun, !self.isInterrupted else { return }
            if let sender = sender, let current = self.engine, sender !== current {
                return
            }
            self.scheduleConfigRecovery()
        }
    }

    private func scheduleConfigRecovery() {
        configChangeWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.shouldRun, !self.isInterrupted else { return }
            if self.engine?.isRunning != true {
                self.retryAttempt = 0
                self.activateAndStartEngine(rebuild: true, reason: "restarted after route change")
            }
        }
        configChangeWork = work
        queue.asyncAfter(deadline: .now() + 0.15, execute: work)
    }

    @objc private func handleAppDidBecomeActive(_ notification: Notification) {
        queue.async { [weak self] in
            guard let self = self, self.shouldRun else { return }
            if self.engine?.isRunning != true {
                self.isInterrupted = false
                self.retryAttempt = 0
                self.activateAndStartEngine(rebuild: true, reason: "resumed on foreground")
            }
        }
    }
}
