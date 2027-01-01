import Combine
import Foundation

/// State machine wiring the walk together:
///
///   discovering -> preparing -> walking <-> paused -> finished
///
/// Location samples (WGS-84, throttled by LocationManager) feed
/// libctune's environment input and, in duo mode, the sync room.
/// Weather comes from the chartune backend every 15 minutes. Peer
/// states from sync feed the engine's distance RTPC / rendezvous
/// triggers. Playback state is polled from the engine for the UI;
/// the audio thread itself never touches SwiftUI.
@MainActor
final class WalkViewModel: ObservableObject {
    enum Phase: Equatable {
        case discovering
        case preparing
        case walking
        case paused
        case finished(WalkOutcome)
    }

    enum WalkOutcome: Equatable {
        case completed
        case endedEarly
        case unverified
    }

    @Published private(set) var phase: Phase = .discovering
    @Published private(set) var scenes: [WalkScene] = WalkScene.catalogue
    @Published private(set) var selectedScene: WalkScene?
    @Published private(set) var downloadedScenes: [String: WalkScene] = [:]
    @Published private(set) var isPreparingPackage = false
    @Published private(set) var isImportingPackage = false
    @Published private(set) var isDiscovering = false
    @Published private(set) var discoveryMessage: String?
    @Published private(set) var playback = PlaybackSnapshot()
    @Published private(set) var weather: WeatherSnapshot = .unknown
    @Published private(set) var userCoordinate: GeoCoordinate?
    @Published private(set) var peerCoordinate: GeoCoordinate?
    private var userCoordinateFixInstant: ContinuousClock.Instant?
    private var lastWalkingSample: LocationSample?
    @Published private(set) var elapsedSeconds: TimeInterval = 0
    @Published private(set) var walkedDistanceM: Double = 0
    @Published private(set) var hasArrived = false
    @Published private(set) var routeGuidanceEnabled = false
    @Published private(set) var isOffRoute = false
    @Published private(set) var history = WalkHistoryStore.Snapshot()
    @Published private(set) var finishedTriggerHistory: WalkTriggerHistory?
    @Published private(set) var isDeletingHistoryRecord = false
    @Published private(set) var failedHistoryDeletionID: UUID?

    enum BounceExportState {
        case idle
        case unavailable(String)
        case rendering
        case cancelling
        case ready(URL)
        case failed(String)
    }

    @Published private(set) var bounceExport: BounceExportState = .idle
    @Published var errorMessage: String?

    let locationManager = LocationManager()
    let syncClient: SyncClient
    /// Echo recording / proximity playback / moderation state.
    let echoController: EchoController
    /// Light UGC「把这条路写成歌」flow.
    let ugcViewModel: UGCViewModel

    private let config: AppConfig
    private let weatherClient: WeatherClient
    private let sceneClient: SceneClient
    private var engine: EngineBridge?
    private var nearbyScenes: [WalkScene] = []
    private var lastCatalogueLocation: GeoCoordinate?
    private var catalogueTask: Task<Void, Never>?
    private var prepareTask: Task<Void, Never>?
    private var hasStartedDiscovery = false
    private var mapAdapter: any MapAdapter = MapLibreMapAdapter()
    private var weatherTask: Task<Void, Never>?
    private var playbackTask: Task<Void, Never>?
    private let walkClock = ContinuousClock()
    private var walkStartedAt: ContinuousClock.Instant?
    private static let guidanceMaxAge: Duration = .seconds(10)
    private var lastGuidanceFix: ContinuousClock.Instant?
    private var arrival: WalkArrival?
    private var walkStartedAtUtc = Date()
    private let historyStore = WalkHistoryStore.shared
    private var currentHistoryRecordId: UUID?
    private var bounceDurationMs: Int64 = 0
    private var bounceEvents: [ctune_bounce_event_t] = []
    private var bounceLogIsFull = false
    private var peerHasEngineState = false
    // Four hours at the location pipeline's 250 ms cadence is 57,600
    // samples; leave room for the initial snapshot and weather updates.
    private static let maxBounceEvents = 65_536
    private static let maxBounceDurationMs: Int64 = 4 * 60 * 60 * 1_000
    private var bounceCancellation: BounceCancellation?
    private var lastWalkCoordinate: GeoCoordinate?
    private var resumedAt: ContinuousClock.Instant?
    private var lastSyncSentAt: Date = .distantPast
    private var cancellables: Set<AnyCancellable> = []

    init(config: AppConfig = .fromBundle()) {
        self.config = config
        self.weatherClient = WeatherClient(baseURL: config.apiBaseURL)
        self.sceneClient = SceneClient(baseURL: config.apiBaseURL)
        self.syncClient = SyncClient(baseURL: config.syncBaseURL,
                                     userId: config.userId)
        self.echoController = EchoController(config: config)
        self.ugcViewModel = UGCViewModel(
            config: config, locationManager: locationManager)
        historyStore.load(completion: publishHistory)
        wireLocation()
        wireSync()
        wireEcho()
    }

    // MARK: - Map

    /// Adapter chosen by scene geography: MapKit/GCJ-02 inside
    /// mainland China, MapLibre/OSM (WGS-84) elsewhere. Business
    /// code passes WGS-84 in and out; conversion stays in the adapter.
    func currentMapAdapter() -> any MapAdapter { mapAdapter }

    var canEnableRouteGuidance: Bool {
        guard let scene = selectedScene, scene.navigationStart != nil,
              case .available(_)? = scene.offlineRoute else { return false }
        return true
    }

    func setRouteGuidanceEnabled(_ enabled: Bool) {
        guard phase == .preparing, !isPreparingPackage else { return }
        routeGuidanceEnabled = enabled && canEnableRouteGuidance
    }

    var preparationFix: LocationSample? {
        guard phase == .preparing, locationManager.purpose == .preparation,
              locationManager.isAuthorized, let sample = locationManager.lastSample,
              let instant = sample.fixInstant else { return nil }
        let age = instant.duration(to: walkClock.now)
        guard age >= .zero, age <= .seconds(15) else { return nil }
        return sample
    }

    // MARK: - Echo wiring

    private func wireEcho() {
        echoController.onEngineDuck = { [weak self] gain in
            self?.submitMasterGain(gain)
        }
        echoController.isEngineRunning = { [weak self] in
            self?.phase == .walking
        }
        echoController.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
    }

    /// A public Echo must be anchored to a recent walking-purpose fix.
    /// The finish page can use the final live fix briefly; it must not fall
    /// back to a preparation coordinate or a stale cached sample.
    var canRecordEcho: Bool {
        guard phase == .walking || isFinishedPhase,
              locationManager.purpose == .walking || isFinishedPhase,
              locationManager.isAuthorized || isFinishedPhase,
              let instant = userCoordinateFixInstant else { return false }
        let age = instant.duration(to: walkClock.now)
        return age >= .zero && age <= .seconds(15)
    }

    private var isFinishedPhase: Bool {
        if case .finished = phase { return true }
        return false
    }

    func beginEchoRecording() -> Bool {
        if echoController.recordPhase != .idle { return true }
        guard phase != .paused else {
            errorMessage = "暂停行走期间不能在旧位置录制回声，请先继续并获得新定位"
            return false
        }
        guard canRecordEcho, let scene = selectedScene,
              let coordinate = userCoordinate,
              let liveSample = lastWalkingSample,
              (isCurrentFix(liveSample) || isFinishedPhase)
        else {
            errorMessage = "还没有定位，无法在此处留下回声"
            return false
        }
        guard !scene.isLocalImport else {
            errorMessage = "本地导入作品不支持 Echo 回声"
            return false
        }
        let nearestNode = scene.nodes.min {
            coordinate.distanceMeters(to: $0.coordinate)
                < coordinate.distanceMeters(to: $1.coordinate)
        }
        let nodeId = nearestNode.flatMap { node in
            coordinate.distanceMeters(to: node.coordinate) <= 100
                ? node.id : nil
        } ?? ""
        echoController.startRecording(context: .init(
            scene: scene, coordinate: coordinate,
            headingDeg: Double(liveSample.headingDeg),
            nodeId: nodeId))
        return true
    }

    // MARK: - Discovery / preparation

    func startDiscovery() {
        guard !hasStartedDiscovery else { return }
        hasStartedDiscovery = true
        locationManager.start(.discovery)
        let client = sceneClient
        Task { [weak self] in
            guard let saved = try? await client.downloadedScenes(), let self else { return }
            for scene in saved where self.downloadedScenes[scene.id] == nil {
                self.downloadedScenes[scene.id] = scene
            }
            self.publishCatalogue()
        }
    }

    func select(scene: WalkScene) {
        guard phase == .discovering, !isImportingPackage else { return }
        showPreparation(for: downloadedScenes[scene.id] ?? scene)
    }

    private func showPreparation(for scene: WalkScene) {
        var scene = scene
        if !scene.hasPackage {
            let preview = SceneClient.embeddedPreview(scoreJSON: scene.scoreJSONString)
            scene.checkedNavigationStart = true
            scene.navigationStart = preview.start
            scene.offlineRoute = preview.route
        }
        routeGuidanceEnabled = false
        selectedScene = scene
        mapAdapter = MapAdapterFactory.make(for: scene.startNode?.coordinate)
        phase = .preparing
        locationManager.start(.preparation)
    }

    func importPackage(at url: URL) {
        guard phase == .discovering, !isImportingPackage else { return }
        isImportingPackage = true
        let client = sceneClient
        Task { [weak self] in
            defer { self?.isImportingPackage = false }
            do {
                let scene = try await client.importPackage(at: url)
                guard let self else { return }
                self.downloadedScenes[scene.id] = scene
                self.publishCatalogue()
                if self.phase == .discovering { self.showPreparation(for: scene) }
            } catch is CancellationError {
                return
            } catch {
                self?.errorMessage = "导入失败：\(error.localizedDescription)"
            }
        }
    }

    func backToDiscovery() {
        prepareTask?.cancel()
        prepareTask = nil
        isPreparingPackage = false
        discardBounceExport()
        stopWalk(releaseEngine: true)
        echoController.reset()
        syncClient.resumePeerDelivery()
        selectedScene = nil
        phase = .discovering
        userCoordinate = nil
        userCoordinateFixInstant = nil
        lastWalkingSample = nil
        locationManager.start(.discovery)
        publishCatalogue()
    }

    func refreshCatalogue() {
        guard locationManager.purpose == .discovery,
              let userCoordinate = locationManager.lastSample?.coordinate else {
            discoveryMessage = "等待定位后即可刷新附近作品"
            return
        }
        fetchCatalogue(at: userCoordinate)
    }

    private func refreshCatalogueIfNeeded(at coordinate: GeoCoordinate) {
        if let lastCatalogueLocation,
           lastCatalogueLocation.distanceMeters(to: coordinate) < 1_000 { return }
        fetchCatalogue(at: coordinate)
    }

    private func fetchCatalogue(at coordinate: GeoCoordinate) {
        guard catalogueTask == nil else { return }
        lastCatalogueLocation = coordinate
        isDiscovering = true
        discoveryMessage = nil
        let client = sceneClient
        catalogueTask = Task { [weak self] in
            defer {
                self?.isDiscovering = false
                self?.catalogueTask = nil
            }
            do {
                let nearby = try await client.nearby(at: coordinate)
                try Task.checkCancellation()
                self?.nearbyScenes = nearby
                self?.publishCatalogue()
            } catch is CancellationError {
                return
            } catch {
                self?.discoveryMessage = "附近作品暂时无法刷新，已下载作品仍可播放"
            }
        }
    }

    private func publishCatalogue() {
        var seen: Set<String> = []
        let all = Array(downloadedScenes.values) + nearbyScenes + WalkScene.catalogue
        let coordinate = userCoordinate
        scenes = all.filter { seen.insert($0.id).inserted }.sorted {
            let left = $0.distanceMeters(from: coordinate) ?? .greatestFiniteMagnitude
            let right = $1.distanceMeters(from: coordinate) ?? .greatestFiniteMagnitude
            return left == right ? $0.id < $1.id : left < right
        }
        if phase == .discovering {
            mapAdapter = MapAdapterFactory.make(for: userCoordinate ?? scenes.first?.startNode?.coordinate)
        }
    }

    func isDownloaded(_ scene: WalkScene) -> Bool {
        downloadedScenes[scene.id] != nil
    }

    func packageUpdate(for scene: WalkScene) -> WalkScene? {
        guard let saved = downloadedScenes[scene.id]?.packageRevision,
              let latest = nearbyScenes.first(where: { $0.id == scene.id }),
              let revision = latest.packageRevision, revision.isNewer(than: saved)
        else { return nil }
        return latest
    }

    func readSelectedPackagePreview() {
        guard let id = selectedScene?.id, let saved = downloadedScenes[id] else { return }
        preparePackage(saved, startsWalk: false, roomId: nil, cachedOnly: true)
    }

    func downloadSelectedScene() {
        guard let scene = selectedScene, !scene.isLocalImport else { return }
        let candidate = packageUpdate(for: scene) ?? scene
        preparePackage(candidate, startsWalk: false, roomId: nil)
    }

    // MARK: - Walking

    /// Load the scene into libctune and start playback. Duo scenes
    /// additionally join the sync room when a room id is supplied.
    func startWalk(roomId: String?) {
        guard phase == .preparing, !isPreparingPackage, let scene = selectedScene else { return }
        guard locationManager.isAuthorized else {
            locationManager.requestAuthorization()
            errorMessage = "请先授权定位，再开始行走"
            return
        }
        if scene.hasPackage {
            preparePackage(downloadedScenes[scene.id] ?? scene, startsWalk: true, roomId: roomId)
            return
        }
        do {
            let bridge = try EngineBridge()
            try bridge.loadScene(
                scoreJSONString: scene.scoreJSONString,
                assetDirectory: try assetDirectory(for: scene))
            let route = SceneClient.embeddedArrivalRoute(scoreJSON: scene.scoreJSONString)
            try beginWalk(scene: scene, arrivalRoute: route, bridge: bridge, roomId: roomId)
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func preparePackage(_ scene: WalkScene, startsWalk: Bool, roomId: String?,
                                cachedOnly: Bool = false) {
        guard phase == .preparing, prepareTask == nil, scene.hasPackage
        else { return }
        isPreparingPackage = true
        let client = sceneClient
        prepareTask = Task { [weak self] in
            defer {
                if !Task.isCancelled {
                    self?.prepareTask = nil
                    self?.isPreparingPackage = false
                }
            }
            do {
                let bridge = try EngineBridge()
                let prepared = try await client.prepare(scene, using: bridge, cachedOnly: cachedOnly)
                let ready = prepared.scene
                try Task.checkCancellation()
                guard let self, self.phase == .preparing, self.selectedScene?.id == ready.id
                else { return }
                self.downloadedScenes[ready.id] = ready
                self.selectedScene = ready
                // A revalidated or updated package may no longer have a fixed route.
                if !self.canEnableRouteGuidance { self.routeGuidanceEnabled = false }
                self.mapAdapter = MapAdapterFactory.make(for: ready.startNode?.coordinate)
                self.publishCatalogue()
                if startsWalk {
                    try self.beginWalk(scene: ready, arrivalRoute: prepared.arrivalRoute,
                                       bridge: bridge, roomId: roomId)
                }
            } catch is CancellationError {
                return
            } catch {
                if !Task.isCancelled { self?.errorMessage = error.localizedDescription }
            }
        }
    }

    private func beginWalk(scene: WalkScene, arrivalRoute: ArrivalRoute?,
                           bridge: EngineBridge, roomId: String?) throws {
        try bridge.start()
        engine = bridge
        bridge.onSystemPause = { [weak self, weak bridge] in
            guard let self, self.engine === bridge else { return }
            self.didPauseWalk()
        }
        bridge.onSystemResume = { [weak self, weak bridge] in
            guard let self, self.engine === bridge else { return }
            self.resumeWalk()
        }
        playback = PlaybackSnapshot()
        weather = .unknown
        walkedDistanceM = 0
        elapsedSeconds = 0
        hasArrived = false
        isOffRoute = false
        lastGuidanceFix = nil
        let startedAt = walkClock.now
        walkStartedAt = startedAt
        walkStartedAtUtc = Date()
        arrival = arrivalRoute.map { WalkArrival(route: $0, startedAt: startedAt) }
        currentHistoryRecordId = nil
        finishedTriggerHistory = nil
        bounceDurationMs = 0
        bounceEvents.removeAll(keepingCapacity: true)
        bounceLogIsFull = false
        peerHasEngineState = false
        bounceExport = .idle
        lastWalkCoordinate = nil
        resumedAt = nil
        userCoordinate = nil
        userCoordinateFixInstant = nil
        lastWalkingSample = nil
        // Preparation fixes and the score origin are not walking evidence.
        // Wait for the walking-purpose manager to deliver a new fix before
        // submitting location triggers or starting nearby Echo discovery.
        phase = .walking
        locationManager.start(.walking)
        if !scene.isLocalImport {
            if let roomId, !roomId.isEmpty {
                syncClient.connect(roomId: roomId, token: config.authToken)
            }
            startWeatherRefresh()
            echoController.beginWalk(scene: scene, coordinate: nil)
        }
        startPlaybackPolling()
    }

    func pauseWalk() {
        // A manual request during an interruption also revokes auto-resume,
        // but the bridge returns false so we never log a second pause.
        guard phase == .walking || phase == .paused, engine?.pause() == true else { return }
        didPauseWalk()
    }

    private func didPauseWalk() {
        guard phase == .walking else { return }
        appendControlEvent(CTUNE_BOUNCE_EVENT_PAUSE)
        // ctune_pause already cleared the detector (manual and system pauses).
        isOffRoute = false
        lastGuidanceFix = nil
        phase = .paused
        locationManager.stop()
        userCoordinate = nil
        userCoordinateFixInstant = nil
        lastWalkingSample = nil
        lastWalkCoordinate = nil
        peerHasEngineState = false // ctune_pause already invalidated the peer.
        peerCoordinate = nil
        echoController.pauseForWalk()
        syncClient.pausePeerDelivery()
    }

    func resumeWalk() {
        guard phase == .paused, let engine else { return }
        guard locationManager.isAuthorized else {
            locationManager.requestAuthorization()
            errorMessage = "请重新授权定位后再继续行走"
            return
        }
        do {
            guard try engine.start() else { return }
            appendControlEvent(CTUNE_BOUNCE_EVENT_RESUME)
            let now = walkClock.now
            resumedAt = now
            isOffRoute = false
            lastGuidanceFix = nil
            arrival?.resume(at: now)
            echoController.resumeForWalk()
            syncClient.resumePeerDelivery()
            phase = .walking
            locationManager.start(.walking)
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    func finishWalk() {
        guard phase == .walking || phase == .paused else { return }
        let outcome: WalkOutcome
        if hasArrived {
            outcome = .completed
        } else if arrival != nil {
            outcome = .endedEarly
        } else {
            outcome = .unverified
        }
        // Freeze at the finish action, not at the later export button press.
        elapsedSeconds = walkElapsedSeconds()
        locationManager.stop()
        // Echo playback can finish fading after the walk ends. Restore
        // unity while the log is still open, rather than in that callback.
        submitMasterGain(1)
        stopWalk(releaseEngine: false)
        // stopWalk may synchronously clear the peer / restore Echo gain;
        // include those final commands before freezing the replay duration.
        bounceDurationMs = max(1, max(
            Int64((elapsedSeconds * 1_000).rounded(.up)),
            (bounceEvents.last?.offset_ms ?? -1) + 1))
        if bounceDurationMs > Self.maxBounceDurationMs {
            bounceExport = .unavailable("本次行走超过 4 小时，无法生成 WAV。")
        } else if bounceLogIsFull {
            bounceExport = .unavailable("本次重放事件超过记录上限，无法完整重放。")
        } else if bounceEvents.isEmpty {
            bounceExport = .unavailable("本次没有可重放的事件。")
        } else {
            bounceExport = .idle
        }
        saveFinishedWalk(outcome: outcome)
        phase = .finished(outcome)
    }

    private func stopWalk(releaseEngine: Bool) {
        arrival = nil
        resumedAt = nil
        clearRouteGuidance()
        routeGuidanceEnabled = false
        echoController.cancelRecording()
        // Only finish retains the engine for export. Keep this snapshot separate
        // from the asynchronous store and never add it to the bounce log.
        finishedTriggerHistory = engine?.stop(captureTriggerHistory: !releaseEngine)
        echoController.endWalk()
        if releaseEngine { engine = nil }
        syncClient.disconnect()
        clearPeer()
        weatherTask?.cancel()
        playbackTask?.cancel()
        weatherTask = nil
        playbackTask = nil
    }

    // MARK: - Location pipeline

    private func wireLocation() {
        locationManager.onSample = { [weak self] sample in
            // Do not queue fixes across a purpose change or a pause.
            MainActor.assumeIsolated { self?.handleLocation(sample) }
        }
        locationManager.onError = { [weak self] _ in
            Task { @MainActor in
                self?.errorMessage = "定位权限被拒绝，无法开始行走"
            }
        }
        locationManager.onAuthorizationChanged = { [weak self] authorized in
            Task { @MainActor in
                guard let self, !authorized, self.phase == .walking else { return }
                self.pauseWalk()
                self.errorMessage = "定位权限已关闭，行走已暂停；重新授权并继续后等待新定位"
            }
        }
        locationManager.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
    }

    private func handleLocation(_ sample: LocationSample) {
        if phase == .discovering, locationManager.purpose == .discovery {
            let firstFix = userCoordinate == nil
            userCoordinate = sample.coordinate
            if firstFix { publishCatalogue() }
            refreshCatalogueIfNeeded(at: sample.coordinate)
        }
        guard phase == .walking, locationManager.purpose == .walking,
              locationManager.isAuthorized, isCurrentFix(sample),
              let instant = sample.fixInstant else { return }
        let needsInitialWeather = userCoordinateFixInstant == nil
        userCoordinate = sample.coordinate
        userCoordinateFixInstant = instant
        lastWalkingSample = sample
        if let last = lastWalkCoordinate {
            let step = last.distanceMeters(to: sample.coordinate)
            // Ignore GPS teleports; a walker cannot cover 100 m
            // between 250 ms samples.
            if step < 100 { walkedDistanceM += step }
        }
        lastWalkCoordinate = sample.coordinate
        pushEnvironment(sample: sample)
        if selectedScene?.isLocalImport != true {
            sendSyncState(sample: sample)
            echoController.updateProximity(coordinate: sample.coordinate)
            if needsInitialWeather {
                Task { [weak self] in await self?.refreshWeather() }
            }
        }
        // Only live walking fixes count. Initial and weather snapshots feed audio only.
        if !hasArrived, arrival?.onFix(sample, now: walkClock.now) == true {
            hasArrived = true
            clearRouteGuidance()
        } else if routeGuidanceEnabled, !hasArrived {
            submitRouteGuidance(sample)
        }
    }

    private func submitRouteGuidance(_ sample: LocationSample) {
        guard locationManager.purpose == .walking, locationManager.isAuthorized,
              let engine, let walkStartedAt, let fixInstant = sample.fixInstant,
              fixInstant > walkStartedAt, isFreshGuidanceFix(fixInstant) else { return }
        if let lastGuidanceFix, fixInstant <= lastGuidanceFix { return }
        // Capture time, including paused time; never use UTC or callback time.
        let duration = walkStartedAt.duration(to: fixInstant).components
        let elapsedMs = duration.seconds * 1_000 + duration.attoseconds / 1_000_000_000_000_000
        lastGuidanceFix = fixInstant
        let status = engine.updateRouteGuidance(
            coordinate: sample.coordinate, elapsedMs: elapsedMs,
            accuracyM: Float(sample.horizontalAccuracyM), speedMps: sample.speedMps,
            courseDeg: sample.guidanceCourseDeg)
        // A persistent state, not an instruction to play another cue. Both
        // unknown (-1) and on-route (0) remove a previous warning.
        if isOffRoute != (status == 1) { isOffRoute = status == 1 }
    }

    private func clearRouteGuidance() {
        if lastGuidanceFix != nil { engine?.clearRouteGuidance() }
        isOffRoute = false
        lastGuidanceFix = nil
    }

    private func isFreshGuidanceFix(_ instant: ContinuousClock.Instant) -> Bool {
        let age = instant.duration(to: walkClock.now)
        return age >= .zero && age <= Self.guidanceMaxAge
    }

    // A throttled fix or weather refresh can outlive the pause. Compare
    // capture time, not the time the main actor received the callback.
    private func isCurrentFix(_ sample: LocationSample) -> Bool {
        guard let instant = sample.fixInstant,
              instant.duration(to: walkClock.now) <= .seconds(15) else { return false }
        return resumedAt.map { instant > $0 } ?? true
    }

    private func pushEnvironment(sample: LocationSample, atStart: Bool = false) {
        pushEnvironment(EngineBridge.environmentState(
            coordinate: sample.coordinate, timestampUtcMs: sample.timestampUtcMs,
            weather: weather, speedMps: sample.speedMps, headingDeg: sample.courseDeg),
            atStart: atStart)
    }

    private func pushEnvironment(_ state: ctune_env_state_t, atStart: Bool) {
        guard let engine else { return }
        guard let event = engine.submit(.environment(state)) else { return }
        appendBounceEvent(event, atStart: atStart)
    }

    /// Record immediately after submitting the corresponding engine command.
    /// The main-actor walk pipeline serializes submissions and this append,
    /// preserving equal-offset commit order for the core bounce replayer.
    private func appendControlEvent(_ type: ctune_bounce_event_type_t) {
        var event = ctune_bounce_event_t()
        event.type = Int32(type.rawValue)
        appendBounceEvent(event)
    }

    private func appendBounceEvent(_ submittedEvent: ctune_bounce_event_t,
                                   atStart: Bool = false) {
        guard walkStartedAt != nil, !bounceLogIsFull else { return }
        let offsetMs = atStart ? 0 : Int64((walkElapsedSeconds() * 1_000).rounded(.down))
        guard offsetMs <= Self.maxBounceDurationMs,
              bounceEvents.count < Self.maxBounceEvents else {
            bounceLogIsFull = true
            return
        }
        var event = submittedEvent
        event.offset_ms = max(offsetMs, bounceEvents.last?.offset_ms ?? 0)
        bounceEvents.append(event)
    }

    private func submitMasterGain(_ gain: Float) {
        guard phase == .walking || phase == .paused,
              let event = engine?.submit(.masterGain(gain)) else { return }
        appendBounceEvent(event)
    }

    private func recordPeer(coordinate: GeoCoordinate?, timestampUtcMs: Int64) {
        guard phase == .walking || phase == .paused, let engine else { return }
        if phase == .paused, coordinate != nil { return }
        let input: EngineBridge.WalkInput
        if let coordinate {
            input = .peer(coordinate, timestampUtcMs: timestampUtcMs)
        } else {
            guard peerHasEngineState else { return }
            input = .clearPeer
        }
        guard let event = engine.submit(input) else { return }
        peerHasEngineState = coordinate != nil
        appendBounceEvent(event)
    }

    private func walkElapsedSeconds() -> TimeInterval {
        guard let walkStartedAt else { return 0 }
        let elapsed = walkStartedAt.duration(to: walkClock.now).components
        return max(0, TimeInterval(elapsed.seconds)
                   + TimeInterval(elapsed.attoseconds) / 1e18)
    }

    private func sendSyncState(sample: LocationSample) {
        let now = Date()
        guard now.timeIntervalSince(lastSyncSentAt) >= 0.5 else { return }
        lastSyncSentAt = now
        syncClient.send(coordinate: sample.coordinate,
                        headingDeg: Double(sample.headingDeg),
                        timestampUtcMs: sample.timestampUtcMs)
    }

    // MARK: - Sync pipeline

    private func wireSync() {
        syncClient.onPeerState = { [weak self] peerState in
            guard let self else { return }
            guard let peerState else {
                self.clearPeer()
                return
            }
            guard self.phase == .walking else { return }
            self.peerCoordinate = peerState.coordinate
            self.recordPeer(coordinate: peerState.coordinate,
                            timestampUtcMs: peerState.timestampMs)
        }
        syncClient.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        syncClient.$state
            .sink { [weak self] state in
                if state != .connected { self?.clearPeer() }
            }
            .store(in: &cancellables)
    }

    private func clearPeer() {
        peerCoordinate = nil
        recordPeer(coordinate: nil,
                   timestampUtcMs: Int64(Date().timeIntervalSince1970 * 1_000))
    }

    // MARK: - Weather refresh (backend cache period: 15 minutes)

    private func startWeatherRefresh() {
        weatherTask?.cancel()
        weatherTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                await self?.refreshWeather()
                try? await Task.sleep(nanoseconds: 900_000_000_000)
            }
        }
    }

    private func refreshWeather() async {
        // Weather is an enhancement, never a substitute for a live walking fix.
        // In particular, do not send the score origin as the listener's location.
        guard phase == .walking, locationManager.purpose == .walking,
              let coordinate = userCoordinate else { return }
        let requestResume = resumedAt
        do {
            let snapshot = try await weatherClient.fetch(
                coordinate: coordinate, region: .current)
            try Task.checkCancellation()
            guard phase == .walking, locationManager.purpose == .walking,
                  locationManager.isAuthorized, resumedAt == requestResume else { return }
            weather = snapshot
            if let sample = lastWalkingSample, isCurrentFix(sample) {
                pushEnvironment(sample: sample)
            }
        } catch {
            // Keep the last known weather when walking offline.
        }
    }

    // MARK: - Playback polling for UI

    private func startPlaybackPolling() {
        playbackTask?.cancel()
        playbackTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                if let engine = self.engine {
                    self.playback = engine.playbackState()
                }
                if self.phase == .walking || self.phase == .paused {
                    self.elapsedSeconds = self.walkElapsedSeconds()
                    if let fix = self.lastGuidanceFix,
                       !self.locationManager.isAuthorized || !self.isFreshGuidanceFix(fix) {
                        self.clearRouteGuidance()
                    }
                }
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
        }
    }

    // MARK: - Local walk history

    private func saveFinishedWalk(outcome: WalkOutcome) {
        guard let scene = selectedScene else { return }
        let exportStatus: WalkHistoryRecord.ExportStatus
        if case .unavailable = bounceExport {
            exportStatus = .unavailable
        } else {
            exportStatus = .notRequested
        }
        let record = WalkHistoryRecord(
            startedAt: walkStartedAtUtc, endedAt: Date(),
            sceneTitle: scene.title, sceneId: scene.id,
            distanceM: walkedDistanceM, outcome: historyOutcome(outcome),
            eventCount: bounceEvents.count, triggerHistory: finishedTriggerHistory,
            exportStatus: exportStatus)
        currentHistoryRecordId = record.id
        historyStore.insert(record, completion: publishHistory)
    }

    private func historyOutcome(_ outcome: WalkOutcome) -> String {
        switch outcome {
        case .completed: return "completed"
        case .endedEarly: return "endedEarly"
        case .unverified: return "unverified"
        }
    }

    func deleteHistoryRecord(id: UUID) {
        guard case .finished = phase, !isDeletingHistoryRecord else { return }
        failedHistoryDeletionID = nil
        isDeletingHistoryRecord = true
        historyStore.delete(id: id) { [weak self] snapshot, result in
            guard let self else { return }
            self.history = snapshot
            self.isDeletingHistoryRecord = false
            switch result {
            case .success:
                // Detach history only; keep the replay log, worker and temporary WAV alive.
                if self.currentHistoryRecordId == id { self.currentHistoryRecordId = nil }
            case .readFailed:
                self.errorMessage = "无法删除：本地行走历史读取失败，原文件未改写。"
            case .saveFailed:
                // A second modal can be lost while the confirmation dialog is dismissing.
                if case .finished = self.phase, snapshot.records.contains(where: { $0.id == id }) {
                    self.failedHistoryDeletionID = id
                } else {
                    self.errorMessage = "本地行走历史保存失败，未能删除摘要。"
                }
            }
        }
    }

    private func updateCurrentHistory(exportFileName: String?, status: WalkHistoryRecord.ExportStatus) {
        guard let currentHistoryRecordId else { return }
        historyStore.updateExport(id: currentHistoryRecordId, fileName: exportFileName,
                                  status: status, completion: publishHistory)
    }

    private var publishHistory: WalkHistoryStore.Completion {
        { [weak self] snapshot in self?.history = snapshot }
    }

    // MARK: - Finished walk export

    func generateBounceExport() {
        guard case .finished = phase, let engine else { return }
        switch bounceExport {
        case .idle, .failed: break
        default: return
        }
        let durationMs = bounceDurationMs
        let events = bounceEvents
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("chartune-walk-\(UUID().uuidString).wav")
        let cancellation = BounceCancellation()
        bounceCancellation = cancellation
        bounceExport = .rendering
        updateCurrentHistory(exportFileName: nil, status: .rendering)

        let worker = Task.detached(priority: .userInitiated) {
            try engine.bounceToWav(events: events, durationMs: durationMs,
                                   outputURL: url, cancellation: cancellation)
        }
        Task { @MainActor [weak self] in
            let result = await worker.result
            // Returning to discovery invalidates the token before a worker
            // can publish. Also honor cancellation that raced finalization.
            guard let self, self.bounceCancellation === cancellation else {
                WalkHistoryStore.shared.removeTemporaryExport(at: url)
                return
            }
            self.bounceCancellation = nil
            if cancellation.isCancelled {
                WalkHistoryStore.shared.removeTemporaryExport(at: url)
                self.bounceExport = .idle
                self.updateCurrentHistory(exportFileName: nil, status: .notRequested)
            } else {
                switch result {
                case .success:
                    self.bounceExport = .ready(url)
                    self.updateCurrentHistory(exportFileName: url.lastPathComponent, status: .ready)
                case .failure(let error):
                    WalkHistoryStore.shared.removeTemporaryExport(at: url)
                    self.bounceExport = .failed(error.localizedDescription)
                    self.updateCurrentHistory(exportFileName: nil, status: .failed)
                }
            }
        }
    }

    func cancelBounceExport() {
        guard case .rendering = bounceExport else { return }
        bounceCancellation?.cancel()
        bounceExport = .cancelling
    }

    private func discardBounceExport() {
        let wasRendering = bounceCancellation != nil
        bounceCancellation?.cancel()
        bounceCancellation = nil
        if case .ready(let url) = bounceExport {
            historyStore.discardReadyExport(at: url, id: currentHistoryRecordId, completion: publishHistory)
        } else if wasRendering {
            updateCurrentHistory(exportFileName: nil, status: .notRequested)
        }
        currentHistoryRecordId = nil
        bounceExport = .idle
        bounceEvents.removeAll()
        bounceLogIsFull = false
        bounceDurationMs = 0
        walkStartedAt = nil
    }

    // MARK: - Assets

    /// Local demo stems live beside their embedded score's assets.
    private func assetDirectory(for scene: WalkScene) throws -> URL {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask)[0]
        let directory = documents
            .appendingPathComponent("ctune", isDirectory: true)
            .appendingPathComponent(scene.id, isDirectory: true)
        try FileManager.default.createDirectory(
            at: directory, withIntermediateDirectories: true)
        return directory
    }
}
