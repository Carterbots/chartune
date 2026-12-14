import Combine
import Foundation

/// Echo state and orchestration for one walk: nearby pull,
/// proximity-triggered playback with distance attenuation,
/// recording at the current spot, presigned upload, and the local
/// record of my submissions (moderation status).
///
/// WalkViewModel owns this controller and feeds it location samples;
/// engine ducking goes through callbacks so this file never touches
/// libctune directly:
/// - recording ducks the engine to 0.12 (-18 dB) so music does not
///   bleed into the take;
/// - Echo playback ducks it to 0.35 so the piece stays present
///   under the memory;
/// - both restore 1.0 afterwards.
@MainActor
final class EchoController: ObservableObject {
    enum RecordPhase: Equatable {
        case idle
        case recording
        case reviewing
        case uploading
    }

    @Published private(set) var nearbyEchoes: [EchoItem] = []
    @Published private(set) var myEchoes: [LocalEchoRecord] = []
    @Published private(set) var recordPhase: RecordPhase = .idle
    @Published private(set) var draft: EchoDraft?
    @Published private(set) var nearestEchoDistanceM: Double?
    @Published var errorMessage: String?
    @Published var statusMessage: String?

    let recorder = EchoRecorder()
    let player = EchoPlayer()

    /// Set by WalkViewModel: duck/restore the engine master gain.
    var onEngineDuck: (@MainActor (Float) -> Void)?
    /// Set by WalkViewModel: whether the walk (engine) is running,
    /// which decides audio-session restoration.
    var isEngineRunning: @MainActor () -> Bool = { false }

    private let client: EchoClient
    private let userId: String
    private var scene: WalkScene?
    private var lastCoordinate: GeoCoordinate?
    private var playedThisWalk: Set<String> = []
    private var proximityTask: Task<Void, Never>?
    private var cancellables: Set<AnyCancellable> = []

    private static let myEchoesDefaultsKey = "chartune.myEchoes.v1"
    private static let recordingDuckGain: Float = 0.12
    private static let playbackDuckGain: Float = 0.35

    init(config: AppConfig) {
        client = EchoClient(baseURL: config.apiBaseURL,
                            authToken: config.authToken)
        userId = config.userId
        myEchoes = Self.loadMyEchoes()
        recorder.onAutoStop = { [weak self] fileURL, durationMs in
            self?.finishRecording(fileURL: fileURL,
                                  durationMs: durationMs)
        }
        player.onPlaybackEnded = { [weak self] in
            guard let self else { return }
            self.onEngineDuck?(1.0)
            EchoAudioSession.endPlayback(
                engineRunning: self.isEngineRunning())
            self.objectWillChange.send()
        }
        recorder.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        player.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
    }

    var playingEchoId: String? { player.playingEchoId }

    /// Echoes sorted by distance from the walker, nearest first.
    var nearbyByDistance: [(echo: EchoItem, distanceM: Double)] {
        guard let lastCoordinate else {
            return nearbyEchoes.map { ($0, .greatestFiniteMagnitude) }
        }
        return nearbyEchoes.compactMap { echo in
            echo.coordinate.map {
                (echo, lastCoordinate.distanceMeters(to: $0))
            }
        }.sorted { $0.1 < $1.1 }
    }

    // MARK: - Walk lifecycle (called by WalkViewModel)

    func beginWalk(scene: WalkScene, coordinate: GeoCoordinate?) {
        self.scene = scene
        playedThisWalk = []
        nearbyEchoes = []
        nearestEchoDistanceM = nil
        if let coordinate {
            lastCoordinate = coordinate
            refreshNearby(coordinate: coordinate)
        }
    }

    func endWalk() {
        player.fadeOutAndStop()
        proximityTask?.cancel()
        proximityTask = nil
    }

    func reset() {
        endWalk()
        if recordPhase == .recording {
            recorder.cancel()
            onEngineDuck?(1.0)
            EchoAudioSession.endRecording(
                engineRunning: isEngineRunning())
        }
        discardDraft()
        scene = nil
        nearbyEchoes = []
        nearestEchoDistanceM = nil
        recordPhase = .idle
    }

    // MARK: - Nearby pull

    func refreshNearby(coordinate: GeoCoordinate) {
        guard let scene else { return }
        lastCoordinate = coordinate
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                let echoes = try await self.client.listEchoes(
                    sceneId: scene.id, coordinate: coordinate,
                    radiusM: 1000, limit: 50)
                self.nearbyEchoes = echoes
                self.reconcileMyEchoes(with: echoes)
                self.updateNearestDistance()
            } catch {
                // Echoes are an enhancement layer; a failed pull
                // (offline, not logged in, scene not registered on
                // the server yet) never interrupts the music.
                if self.nearbyEchoes.isEmpty {
                    self.statusMessage = "附近回声暂时不可用"
                }
            }
        }
    }

    /// A public Echo of mine appearing in the nearby list has been
    /// approved; reflect that in the local moderation record.
    private func reconcileMyEchoes(with echoes: [EchoItem]) {
        let approvedIds = Set(echoes.map(\.id))
        var changed = false
        for index in myEchoes.indices
        where myEchoes[index].moderationStatus == .pending
            && approvedIds.contains(myEchoes[index].id) {
            myEchoes[index].moderationStatus = .approved
            changed = true
        }
        if changed { saveMyEchoes() }
    }

    private func updateNearestDistance() {
        nearestEchoDistanceM = nearbyByDistance.first?.distanceM
    }

    // MARK: - Proximity playback

    /// Called on every throttled location sample while walking.
    func updateProximity(coordinate: GeoCoordinate) {
        lastCoordinate = coordinate
        updateNearestDistance()

        if let playingId = player.playingEchoId {
            guard let echo = nearbyEchoes.first(where: {
                $0.id == playingId
            }), let echoCoordinate = echo.coordinate else {
                player.fadeOutAndStop()
                return
            }
            let distance = coordinate.distanceMeters(to: echoCoordinate)
            if distance > EchoProximity.exitRadiusM {
                player.fadeOutAndStop()
            } else {
                player.updateVolume(distanceM: distance)
            }
            return
        }

        guard recordPhase == .idle,
              proximityTask == nil,
              let candidate = nearbyByDistance.first(where: {
                  $0.distanceM <= EchoProximity.triggerRadiusM
                      && !playedThisWalk.contains($0.echo.id)
                      && $0.echo.userId != userId
              })
        else { return }

        playedThisWalk.insert(candidate.echo.id)
        let echo = candidate.echo
        let distance = candidate.distanceM
        proximityTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.proximityTask = nil }
            do {
                try await self.player.play(echo: echo,
                                           distanceM: distance)
                self.onEngineDuck?(Self.playbackDuckGain)
                self.statusMessage = echo.featured
                    ? "精选回声 · 来自一位旅人"
                    : "你听见了一段时空回声"
                // Play counting is best-effort and never blocks.
                _ = try? await self.client.recordPlay(echoId: echo.id)
            } catch {
                // Download/playback failure: stay silent, keep
                // walking; the Echo remains listed in the sheet.
            }
        }
    }

    /// Manual play from the nearby list (also used to hear my own
    /// approved/private Echo again).
    func playManually(echo: EchoItem) {
        let distance = lastCoordinate.flatMap { coordinate in
            echo.coordinate.map { coordinate.distanceMeters(to: $0) }
        } ?? EchoProximity.fullVolumeRadiusM
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                try await self.player.play(
                    echo: echo,
                    distanceM: min(distance,
                                   EchoProximity.fullVolumeRadiusM))
                self.onEngineDuck?(Self.playbackDuckGain)
                _ = try? await self.client.recordPlay(echoId: echo.id)
            } catch {
                self.errorMessage = error.localizedDescription
            }
        }
    }

    func stopPlayback() {
        player.fadeOutAndStop()
    }

    func report(echo: EchoItem, reason: String) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                try await self.client.report(echoId: echo.id,
                                             reason: reason)
                self.statusMessage = "已举报，审核会复查这段回声"
            } catch {
                self.errorMessage = error.localizedDescription
            }
        }
    }

    // MARK: - Recording

    /// Context captured at the moment the walker taps record: the
    /// Echo binds to where they stand, which way they face, and the
    /// nearest score node.
    struct RecordContext {
        var scene: WalkScene
        var coordinate: GeoCoordinate
        var headingDeg: Double
        var nodeId: String
    }

    private var pendingContext: RecordContext?

    func startRecording(context: RecordContext) {
        guard recordPhase == .idle else { return }
        pendingContext = context
        scene = context.scene
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                onEngineDuck?(Self.recordingDuckGain)
                try await recorder.start()
                recordPhase = .recording
            } catch {
                onEngineDuck?(1.0)
                EchoAudioSession.endRecording(
                    engineRunning: isEngineRunning())
                errorMessage = error.localizedDescription
                pendingContext = nil
            }
        }
    }

    func stopRecording() {
        guard recordPhase == .recording else { return }
        do {
            let take = try recorder.stop()
            finishRecording(fileURL: take.fileURL,
                            durationMs: take.durationMs)
        } catch {
            onEngineDuck?(1.0)
            EchoAudioSession.endRecording(
                engineRunning: isEngineRunning())
            errorMessage = error.localizedDescription
            recordPhase = .idle
            pendingContext = nil
        }
    }

    func cancelRecording() {
        recorder.cancel()
        onEngineDuck?(1.0)
        EchoAudioSession.endRecording(engineRunning: isEngineRunning())
        recordPhase = .idle
        pendingContext = nil
    }

    private func finishRecording(fileURL: URL, durationMs: Int64) {
        onEngineDuck?(1.0)
        EchoAudioSession.endRecording(engineRunning: isEngineRunning())
        guard let context = pendingContext else {
            try? FileManager.default.removeItem(at: fileURL)
            recordPhase = .idle
            return
        }
        draft = EchoDraft(
            fileURL: fileURL,
            durationMs: durationMs,
            sceneId: context.scene.id,
            sceneTitle: context.scene.title,
            nodeId: context.nodeId,
            coordinate: context.coordinate,
            headingDeg: context.headingDeg,
            recordedAtMs: Int64.nowUtcMs)
        recordPhase = .reviewing
        pendingContext = nil
    }

    func previewDraft() {
        guard let draft else { return }
        do {
            try player.playDraft(fileURL: draft.fileURL)
            onEngineDuck?(Self.playbackDuckGain)
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    func discardDraft() {
        player.stopImmediately()
        if let draft {
            try? FileManager.default.removeItem(at: draft.fileURL)
        }
        draft = nil
        if recordPhase == .reviewing {
            recordPhase = .idle
        }
    }

    // MARK: - Upload

    /// Presigned PUT straight to object storage, then register.
    /// The scene id must be a server-registered UUID; bundled
    /// catalogue scenes are rejected with a clear message until the
    /// catalogue endpoint ships real ids.
    func submitDraft(visibility: EchoVisibility, transcript: String) {
        guard let draft, recordPhase == .reviewing else { return }
        guard UUID(uuidString: draft.sceneId) != nil else {
            errorMessage = "这部作品尚未在服务器登记，暂时无法发布回声"
            return
        }
        recordPhase = .uploading
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                let ticket = try await client.requestUploadURL(
                    sceneId: draft.sceneId)
                try await client.uploadAudio(fileURL: draft.fileURL,
                                             ticket: ticket)
                let echo = try await client.createEcho(
                    CreateEchoRequest(
                        sceneId: draft.sceneId,
                        anchorId: nil,
                        nodeId: draft.nodeId,
                        objectKey: ticket.objectKey,
                        durationMs: draft.durationMs,
                        visibility: visibility,
                        transcript: transcript,
                        lat: draft.coordinate.lat,
                        lng: draft.coordinate.lng,
                        expiresAtMs: nil))
                let record = LocalEchoRecord(
                    echo: echo, sceneTitle: draft.sceneTitle,
                    headingDeg: draft.headingDeg,
                    recordedAtMs: draft.recordedAtMs)
                myEchoes.insert(record, at: 0)
                saveMyEchoes()
                try? FileManager.default.removeItem(at: draft.fileURL)
                self.draft = nil
                recordPhase = .idle
                statusMessage = visibility == .public
                    ? "回声已提交，审核通过后会融入未来旅人的演奏"
                    : "私密回声已保存，重走这条路时你会听见它"
                if let coordinate = lastCoordinate {
                    refreshNearby(coordinate: coordinate)
                }
            } catch {
                recordPhase = .reviewing
                errorMessage = error.localizedDescription
            }
        }
    }

    func deleteMyEcho(_ record: LocalEchoRecord) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                _ = try await client.delete(echoId: record.id)
                myEchoes.removeAll { $0.id == record.id }
                nearbyEchoes.removeAll { $0.id == record.id }
                saveMyEchoes()
                statusMessage = "回声已删除"
            } catch {
                errorMessage = error.localizedDescription
            }
        }
    }

    // MARK: - Local persistence

    private static func loadMyEchoes() -> [LocalEchoRecord] {
        guard let data = UserDefaults.standard.data(
            forKey: myEchoesDefaultsKey),
              let records = try? JSONDecoder().decode(
                [LocalEchoRecord].self, from: data)
        else { return [] }
        return records
    }

    private func saveMyEchoes() {
        if let data = try? JSONEncoder().encode(myEchoes) {
            UserDefaults.standard.set(data,
                                      forKey: Self.myEchoesDefaultsKey)
        }
    }
}
