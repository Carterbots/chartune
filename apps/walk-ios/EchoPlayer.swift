import AVFoundation
import Combine
import Foundation

/// Proximity playback for one Echo at a time. Audio is downloaded
/// from the CDN / presigned download_url into Documents/echo-cache/
/// (SPEC 4.3: local sandbox files, never streamed through the Go
/// server), then played with AVAudioPlayer while EchoController
/// feeds it distance-attenuated volume. The engine keeps rendering
/// underneath at a ducked master gain.
@MainActor
final class EchoPlayer: NSObject, ObservableObject {
    enum PlayerError: Error, LocalizedError {
        case missingDownloadURL
        case downloadFailed
        case playbackFailed

        var errorDescription: String? {
            switch self {
            case .missingDownloadURL: return "回声音频地址缺失"
            case .downloadFailed: return "回声音频下载失败"
            case .playbackFailed: return "回声播放失败"
            }
        }
    }

    @Published private(set) var playingEchoId: String?
    @Published private(set) var isPreviewingDraft = false

    /// Fired when playback ends naturally or is stopped, so the
    /// controller can restore the engine gain.
    var onPlaybackEnded: (@MainActor () -> Void)?

    private var player: AVAudioPlayer?
    private var fadeTimer: Timer?
    private let session: URLSession

    init(session: URLSession = .shared) {
        self.session = session
        super.init()
    }

    var isPlaying: Bool { player?.isPlaying == true }

    /// Download (or reuse the cache) and start an Echo at the gain
    /// for the walker's current distance.
    func play(echo: EchoItem,
              distanceAtStart: @MainActor () -> Double?) async throws {
        let fileURL = try await cachedFile(for: echo)
        try Task.checkCancellation()
        guard let distanceM = distanceAtStart() else { throw CancellationError() }
        try startPlayer(fileURL: fileURL,
                        volume: EchoProximity.gain(distanceM: distanceM))
        playingEchoId = echo.id
        isPreviewingDraft = false
    }

    /// Preview a just-recorded local draft before uploading.
    func playDraft(fileURL: URL) throws {
        try startPlayer(fileURL: fileURL, volume: 1)
        playingEchoId = nil
        isPreviewingDraft = true
    }

    /// Distance attenuation update from the location pipeline.
    func updateVolume(distanceM: Double) {
        guard fadeTimer == nil, isPlaying, playingEchoId != nil else { return }
        player?.volume = EchoProximity.gain(distanceM: distanceM)
    }

    /// Fade out over ~0.8 s (leaving the exit radius, pausing the
    /// walk) instead of cutting the memory off mid-word.
    func fadeOutAndStop() {
        guard let player, player.isPlaying else {
            finish()
            return
        }
        guard fadeTimer == nil else { return }
        fadeTimer = Timer.scheduledTimer(
            withTimeInterval: 0.08, repeats: true) { [weak self] timer in
            Task { @MainActor in
                guard let self, self.fadeTimer === timer, let player = self.player else {
                    timer.invalidate()
                    return
                }
                player.volume *= 0.65
                if player.volume < 0.02 {
                    timer.invalidate()
                    self.finish()
                }
            }
        }
    }

    func stopImmediately() {
        finish()
    }

    // MARK: - Cache

    private func cacheDirectory() throws -> URL {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask)[0]
        let directory = documents.appendingPathComponent(
            "echo-cache", isDirectory: true)
        try FileManager.default.createDirectory(
            at: directory, withIntermediateDirectories: true)
        return directory
    }

    private func cachedFile(for echo: EchoItem) async throws -> URL {
        let ext = echo.fileExtension.isEmpty ? "wav" : echo.fileExtension
        let destination = try cacheDirectory()
            .appendingPathComponent("\(echo.id).\(ext)")
        if FileManager.default.fileExists(atPath: destination.path) {
            return destination
        }
        guard let downloadUrl = echo.downloadUrl,
              let url = URL(string: downloadUrl)
        else { throw PlayerError.missingDownloadURL }
        let (temporaryURL, response) = try await session.download(
            from: url)
        guard let http = response as? HTTPURLResponse,
              (200..<300).contains(http.statusCode)
        else { throw PlayerError.downloadFailed }
        try? FileManager.default.removeItem(at: destination)
        try FileManager.default.moveItem(at: temporaryURL,
                                         to: destination)
        return destination
    }

    // MARK: - Player plumbing

    private func startPlayer(fileURL: URL, volume: Float) throws {
        let newPlayer: AVAudioPlayer
        do {
            newPlayer = try AVAudioPlayer(contentsOf: fileURL)
        } catch {
            throw PlayerError.playbackFailed
        }
        newPlayer.delegate = self
        newPlayer.volume = volume
        finish()
        do {
            try EchoAudioSession.beginPlayback()
            newPlayer.prepareToPlay()
            guard newPlayer.play() else { throw PlayerError.playbackFailed }
        } catch {
            onPlaybackEnded?()
            throw error
        }
        player = newPlayer
    }

    private func finish() {
        fadeTimer?.invalidate()
        fadeTimer = nil
        let wasPlaying = player != nil
        player?.stop()
        player = nil
        playingEchoId = nil
        isPreviewingDraft = false
        if wasPlaying {
            onPlaybackEnded?()
        }
    }
}

extension EchoPlayer: AVAudioPlayerDelegate {
    nonisolated func audioPlayerDidFinishPlaying(
        _ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor in
            if self.player === player { self.finish() }
        }
    }

    nonisolated func audioPlayerDecodeErrorDidOccur(
        _ player: AVAudioPlayer, error: Error?) {
        Task { @MainActor in
            if self.player === player { self.finish() }
        }
    }
}
