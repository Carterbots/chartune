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
        case requestingPermission
        case recording
        case reviewing
        case uploading
    }

    @Published private(set) var nearbyEchoes: [EchoItem] = []
    @Published private(set) var myEchoes: [LocalEchoRecord] = []
    @Published private(set) var recordPhase: RecordPhase = .idle
    @Published private(set) var draft: EchoDraft?
    @Published private(set) var nearestEchoDistanceM: Double?
    @Published private(set) var playbackPaused = false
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
    private var lastNearbyFetchCoordinate: GeoCoordinate?
    private let nearbyClock = ContinuousClock()
    private var nearbyRetryAt: ContinuousClock.Instant?
    private var playedThisWalk: Set<String> = []
    private var playbackRequest: (id: UUID, task: Task<Void, Never>)?
    private var nearbyRequest: (id: UUID, task: Task<Void, Never>)?
    private var manualPlaybackID: String?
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
        recorder.onFailure = { [weak self] error in
            self?.handleRecordingFailure(error)
        }
        player.onPlaybackEnded = { [weak self] in
            guard let self else { return }
            self.manualPlaybackID = nil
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
        cancelPlaybackRequest()
        cancelNearbyRequest()
        player.stopImmediately()
        self.scene = scene
        playbackPaused = false
        playedThisWalk = []
        nearbyEchoes = []
        nearestEchoDistanceM = nil
        lastCoordinate = coordinate
        lastNearbyFetchCoordinate = nil
        nearbyRetryAt = nil
        if let coordinate {
            refreshNearby(coordinate: coordinate)
        }
    }

    func pauseForWalk() {
        playbackPaused = true
        cancelPlaybackRequest()
        player.stopImmediately()
        cancelRecording()
        nearbyEchoes = []
        nearestEchoDistanceM = nil
        lastCoordinate = nil
        lastNearbyFetchCoordinate = nil
        nearbyRetryAt = nil
        cancelNearbyRequest()
    }

    func resumeForWalk() {
        playbackPaused = false
    }

    func endWalk() {
        stopPlayback()
        cancelNearbyRequest()
        playbackPaused = false // Allow reviews on the finish page.
    }

    func reset() {
        endWalk()
        cancelRecording()
        if recordPhase == .uploading {
            // The detached upload owns its file until the request completes.
            player.stopImmediately()
            draft = nil
        } else {
            discardDraft()
        }
        scene = nil
        lastCoordinate = nil
        lastNearbyFetchCoordinate = nil
        nearbyRetryAt = nil
        nearbyEchoes = []
        nearestEchoDistanceM = nil
        recordPhase = .idle
    }

    // MARK: - Nearby pull

    func refreshNearby(coordinate: GeoCoordinate) {
        guard let scene, !playbackPaused, nearbyRequest == nil else { return }
        lastCoordinate = coordinate
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.nearbyRequest?.id == id { self.nearbyRequest = nil }
            }
            do {
                let echoes = try await self.client.listEchoes(
                    sceneId: scene.id, coordinate: coordinate,
                    radiusM: 1000, limit: 50)
                guard self.nearbyRequest?.id == id else { return }
                self.lastNearbyFetchCoordinate = coordinate
                self.nearbyRetryAt = nil
                self.nearbyEchoes = echoes
                self.reconcileMyEchoes(with: echoes)
                self.updateNearestDistance()
            } catch {
                guard self.nearbyRequest?.id == id else { return }
                self.nearbyRetryAt = self.nearbyClock.now.advanced(by: EchoProximity.retryInterval)
                if self.nearbyEchoes.isEmpty {
                    self.statusMessage = "附近回声暂时不可用"
                }
            }
        }
        nearbyRequest = (id, task)
    }

    private func cancelNearbyRequest() {
        let task = nearbyRequest?.task
        nearbyRequest = nil
        task?.cancel()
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
        guard !playbackPaused else { return }
        lastCoordinate = coordinate
        let movedFarEnough = lastNearbyFetchCoordinate.map {
            $0.distanceMeters(to: coordinate) >= EchoProximity.refreshDistanceM
        } ?? true
        let canRetry = nearbyRetryAt.map { nearbyClock.now >= $0 } ?? true
        if movedFarEnough && canRetry {
            refreshNearby(coordinate: coordinate)
        }
        updateNearestDistance()

        if let playingId = player.playingEchoId {
            if playingId == manualPlaybackID { return }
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
              playbackRequest == nil,
              let candidate = nearbyByDistance.first(where: {
                  $0.distanceM <= EchoProximity.triggerRadiusM
                      && !playedThisWalk.contains($0.echo.id)
                      && $0.echo.userId != userId
              })
        else { return }

        requestPlayback(echo: candidate.echo, manual: false)
    }

    /// Manual play from the nearby list (also used to hear my own
    /// approved/private Echo again).
    func playManually(echo: EchoItem) {
        guard recordPhase == .idle else { return }
        requestPlayback(echo: echo, manual: true)
    }

    private func requestPlayback(echo: EchoItem, manual: Bool) {
        guard !playbackPaused else { return }
        cancelPlaybackRequest()
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.playbackRequest?.id == id { self.playbackRequest = nil }
            }
            do {
                try await self.player.play(echo: echo) {
                    guard self.playbackRequest?.id == id, self.recordPhase == .idle else {
                        return nil
                    }
                    if manual { return EchoProximity.fullVolumeRadiusM }
                    guard let center = self.lastCoordinate,
                          let point = self.nearbyEchoes.first(where: { $0.id == echo.id })?.coordinate
                    else { return nil }
                    let distance = center.distanceMeters(to: point)
                    return distance <= EchoProximity.exitRadiusM ? distance : nil
                }
                guard self.playbackRequest?.id == id else { return }
                self.manualPlaybackID = manual ? echo.id : nil
                if !manual {
                    self.playedThisWalk.insert(echo.id)
                    self.statusMessage = echo.featured
                        ? "精选回声 · 来自一位旅人"
                        : "你听见了一段时空回声"
                }
                self.onEngineDuck?(Self.playbackDuckGain)
                self.playbackRequest = nil
                // Play accounting does not own the current playback request.
                _ = try? await self.client.recordPlay(echoId: echo.id)
            } catch is CancellationError {
                return
            } catch {
                if manual, self.playbackRequest?.id == id {
                    self.errorMessage = error.localizedDescription
                }
            }
        }
        playbackRequest = (id, task)
    }

    private func cancelPlaybackRequest() {
        let task = playbackRequest?.task
        playbackRequest = nil
        task?.cancel()
    }

    func stopPlayback() {
        cancelPlaybackRequest()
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
    private var recordingStartTask: Task<Void, Never>?

    func startRecording(context: RecordContext) {
        guard recordPhase == .idle else { return }
        cancelPlaybackRequest()
        errorMessage = nil
        pendingContext = context
        scene = context.scene
        recordPhase = .requestingPermission
        recordingStartTask = Task { @MainActor [weak self] in
            do {
                try await EchoAudioSession.requireMicrophonePermission()
                guard !Task.isCancelled, let self,
                      self.recordPhase == .requestingPermission else { return }
                try self.beginAuthorizedRecording()
                self.recordingStartTask = nil
                self.recordPhase = .recording
            } catch {
                // The system prompt can outlive the sheet. Never let its
                // result clear a newer request or change playback state.
                guard !Task.isCancelled else { return }
                self?.handleRecordingFailure(error)
            }
        }
    }

    private func beginAuthorizedRecording() throws {
        player.stopImmediately()
        onEngineDuck?(Self.recordingDuckGain)
        do {
            try recorder.startAuthorizedRecording(engineRunning: isEngineRunning())
        } catch {
            onEngineDuck?(1.0)
            throw error
        }
    }

    func stopRecording() {
        guard recordPhase == .recording else { return }
        do {
            let take = try recorder.stop()
            finishRecording(fileURL: take.fileURL,
                            durationMs: take.durationMs)
        } catch {
            handleRecordingFailure(error)
        }
    }

    func cancelRecording() {
        switch recordPhase {
        case .requestingPermission:
            recordingStartTask?.cancel()
            recordingStartTask = nil
        case .recording:
            recorder.cancel()
            restoreRecordingAudio()
        case .idle, .reviewing, .uploading:
            return
        }
        pendingContext = nil
        recordPhase = .idle
    }

    private func restoreRecordingAudio() {
        onEngineDuck?(1.0)
        EchoAudioSession.endRecording(engineRunning: isEngineRunning())
    }

    private func handleRecordingFailure(_ error: Error) {
        cancelRecording()
        errorMessage = error.localizedDescription
    }

    private func finishRecording(fileURL: URL, durationMs: Int64) {
        guard recordPhase == .recording, let context = pendingContext else {
            EchoRecorder.deleteRecording(at: fileURL)
            cancelRecording()
            return
        }
        restoreRecordingAudio()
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
        guard !playbackPaused, let draft, recordPhase == .reviewing else { return }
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
        player.stopImmediately()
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
                guard self.draft?.fileURL == draft.fileURL else { return }
                self.draft = nil
                recordPhase = .idle
                statusMessage = visibility == .public
                    ? "回声已提交，审核通过后会融入未来旅人的演奏"
                    : "私密回声已保存，重走这条路时你会听见它"
                if let coordinate = lastCoordinate {
                    refreshNearby(coordinate: coordinate)
                }
            } catch {
                guard self.draft?.fileURL == draft.fileURL else {
                    try? FileManager.default.removeItem(at: draft.fileURL)
                    return
                }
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
