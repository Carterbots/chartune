import AVFoundation
import Foundation

// MARK: - Audio session coordination with libctune
//
// EngineBridge owns the session while walking (.playback category,
// lock-screen capable). Echo recording and proximity playback must
// share that session without killing the engine's device:
//
// - Recording: switch to .playAndRecord so the microphone opens
//   while miniaudio keeps rendering, and duck the engine through
//   ctune_set_master_gain (EchoController drives the gain callback)
//   so the music does not bleed into the recording or mask the
//   walker's own voice. .duckOthers would only duck *other* apps,
//   which is why the duck is done on our own master gain.
// - Echo playback: stays on .playback and mixes over the engine;
//   the engine is ducked less deeply so the piece remains present
//   under the memory.
// - Afterwards the category returns to .playback when the walk is
//   still running, or the session deactivates with
//   .notifyOthersOnDeactivation when it is not (finish page).
//
// Changing category can reroute audio (earbuds vs speaker); the
// options below keep Bluetooth/AirPlay routes and default to the
// speaker only when no external route exists.

enum EchoAudioSession {
    static func beginRecording() throws {
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(
            .playAndRecord, mode: .default,
            options: [.defaultToSpeaker, .allowBluetoothA2DP,
                      .allowAirPlay])
        try session.setActive(true)
    }

    static func endRecording(engineRunning: Bool) {
        restore(engineRunning: engineRunning)
    }

    static func beginPlayback() throws {
        let session = AVAudioSession.sharedInstance()
        if session.category != .playback {
            try session.setCategory(.playback, mode: .default)
        }
        try session.setActive(true)
    }

    static func endPlayback(engineRunning: Bool) {
        restore(engineRunning: engineRunning)
    }

    private static func restore(engineRunning: Bool) {
        let session = AVAudioSession.sharedInstance()
        if engineRunning {
            try? session.setCategory(.playback, mode: .default)
            try? session.setActive(true)
        } else {
            try? session.setActive(
                false, options: .notifyOthersOnDeactivation)
        }
    }

    /// Microphone permission. NSMicrophoneUsageDescription must be
    /// present in Info.plist (see README.md).
    static func requestMicrophonePermission() async -> Bool {
        let session = AVAudioSession.sharedInstance()
        switch session.recordPermission {
        case .granted:
            return true
        case .denied:
            return false
        case .undetermined:
            return await withCheckedContinuation { continuation in
                session.requestRecordPermission { granted in
                    continuation.resume(returning: granted)
                }
            }
        @unknown default:
            return false
        }
    }
}

// MARK: - Recorder

/// Records one Echo take: 3-10 seconds of mono WAV (44.1 kHz,
/// 16-bit linear PCM -- the format AVAudioRecorder writes natively
/// and the server accepts alongside .ogg). Files land in
/// Documents/echo-drafts/ until uploaded or discarded.
@MainActor
final class EchoRecorder: NSObject, ObservableObject {
    enum RecorderError: Error, LocalizedError {
        case permissionDenied
        case alreadyRecording
        case recorderFailed
        case tooShort(Int64)

        var errorDescription: String? {
            switch self {
            case .permissionDenied:
                return "需要麦克风权限才能录制回声，请在系统设置中允许"
            case .alreadyRecording:
                return "正在录制中"
            case .recorderFailed:
                return "录音启动失败"
            case .tooShort:
                return "回声至少要录 3 秒，再多说一句吧"
            }
        }
    }

    @Published private(set) var isRecording = false
    @Published private(set) var elapsedMs: Int64 = 0
    /// Normalized input level 0...1 for the level meter.
    @Published private(set) var level: Float = 0

    /// Called when the 10-second cap stops the take automatically.
    var onAutoStop: (@MainActor (URL, Int64) -> Void)?

    private var recorder: AVAudioRecorder?
    private var timer: Timer?
    private var startedAt: Date?
    private var currentFileURL: URL?

    /// Directory holding not-yet-uploaded takes.
    static func draftsDirectory() throws -> URL {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask)[0]
        let directory = documents.appendingPathComponent(
            "echo-drafts", isDirectory: true)
        try FileManager.default.createDirectory(
            at: directory, withIntermediateDirectories: true)
        return directory
    }

    func start() async throws {
        guard !isRecording else { throw RecorderError.alreadyRecording }
        guard await EchoAudioSession.requestMicrophonePermission()
        else { throw RecorderError.permissionDenied }
        try EchoAudioSession.beginRecording()

        let fileURL = try Self.draftsDirectory().appendingPathComponent(
            "echo-\(Int64.nowUtcMs).wav")
        let settings: [String: Any] = [
            AVFormatIDKey: Int(kAudioFormatLinearPCM),
            AVSampleRateKey: 44_100.0,
            AVNumberOfChannelsKey: 1,
            AVLinearPCMBitDepthKey: 16,
            AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false,
        ]
        let newRecorder: AVAudioRecorder
        do {
            newRecorder = try AVAudioRecorder(url: fileURL,
                                              settings: settings)
        } catch {
            throw RecorderError.recorderFailed
        }
        newRecorder.delegate = self
        newRecorder.isMeteringEnabled = true
        guard newRecorder.prepareToRecord(),
              newRecorder.record(
                forDuration: Double(EchoProximity.maxDurationMs) / 1000.0)
        else { throw RecorderError.recorderFailed }

        recorder = newRecorder
        currentFileURL = fileURL
        startedAt = Date()
        elapsedMs = 0
        level = 0
        isRecording = true
        startTimer()
    }

    /// Stop and return the take. Throws tooShort (and deletes the
    /// file) when the walker stopped before the server's 3-second
    /// minimum, so an unregistrable Echo never reaches upload.
    func stop() throws -> (fileURL: URL, durationMs: Int64) {
        guard let recorder, let currentFileURL else {
            throw RecorderError.recorderFailed
        }
        let durationMs = currentDurationMs()
        recorder.stop()
        teardown()
        guard durationMs >= EchoProximity.minDurationMs else {
            try? FileManager.default.removeItem(at: currentFileURL)
            throw RecorderError.tooShort(durationMs)
        }
        return (currentFileURL,
                min(durationMs, EchoProximity.maxDurationMs))
    }

    func cancel() {
        recorder?.stop()
        if let currentFileURL {
            try? FileManager.default.removeItem(at: currentFileURL)
        }
        teardown()
    }

    private func currentDurationMs() -> Int64 {
        guard let startedAt else { return 0 }
        return Int64(Date().timeIntervalSince(startedAt) * 1000)
    }

    private func startTimer() {
        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: 0.1,
                                     repeats: true) { [weak self] _ in
            Task { @MainActor in self?.tick() }
        }
    }

    private func tick() {
        guard isRecording, let recorder else { return }
        elapsedMs = min(currentDurationMs(), EchoProximity.maxDurationMs)
        recorder.updateMeters()
        // Average power is in dBFS (-160...0); map the useful
        // -50...0 range onto 0...1 for the meter.
        let power = recorder.averagePower(forChannel: 0)
        level = max(0, min(1, (power + 50) / 50))
    }

    private func teardown() {
        timer?.invalidate()
        timer = nil
        recorder = nil
        currentFileURL = nil
        startedAt = nil
        isRecording = false
        level = 0
    }
}

extension EchoRecorder: AVAudioRecorderDelegate {
    nonisolated func audioRecorderDidFinishRecording(
        _ recorder: AVAudioRecorder, successfully flag: Bool) {
        Task { @MainActor in
            // Only the automatic 10-second cap reaches here while
            // isRecording is still true; manual stop() tears down
            // first and handles its own result.
            guard self.isRecording, let fileURL = self.currentFileURL
            else { return }
            let durationMs = min(self.currentDurationMs(),
                                 EchoProximity.maxDurationMs)
            self.teardown()
            if flag {
                self.onAutoStop?(fileURL, durationMs)
            }
        }
    }

    nonisolated func audioRecorderEncodeErrorDidOccur(
        _ recorder: AVAudioRecorder, error: Error?) {
        Task { @MainActor in
            if let fileURL = self.currentFileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
            self.teardown()
        }
    }
}
