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
    @Published private(set) var elapsedSeconds: TimeInterval = 0
    @Published private(set) var walkedDistanceM: Double = 0
    @Published private(set) var hasArrived = false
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
    private var walkStartedAt: Date?
    private var lastWalkCoordinate: GeoCoordinate?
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
        wireLocation()
        wireSync()
        wireEcho()
    }

    // MARK: - Map

    /// Adapter chosen by scene geography: MapKit/GCJ-02 inside
    /// mainland China, MapLibre/OSM (WGS-84) elsewhere. Business
    /// code passes WGS-84 in and out; conversion stays in the adapter.
    func currentMapAdapter() -> any MapAdapter { mapAdapter }

    // MARK: - Echo wiring

    private func wireEcho() {
        echoController.onEngineDuck = { [weak self] gain in
            self?.engine?.setMasterGain(gain)
        }
        echoController.isEngineRunning = { [weak self] in
            self?.phase == .walking
        }
        echoController.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
    }

    /// Start recording an Echo at the current spot. Allowed while
    /// walking/paused and on the finish page (docs/architecture.md §4.3).
    /// Binds WGS-84 lat/lng, heading and the
    /// nearest score node.
    func beginEchoRecording() -> Bool {
        if echoController.recordPhase != .idle { return true }
        guard let scene = selectedScene,
              let coordinate = userCoordinate
                  ?? locationManager.lastSample?.coordinate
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
            headingDeg: Double(
                locationManager.lastSample?.headingDeg ?? 0),
            nodeId: nodeId))
        return true
    }

    // MARK: - Discovery / preparation

    func startDiscovery() {
        guard !hasStartedDiscovery else { return }
        hasStartedDiscovery = true
        locationManager.start()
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
        selectedScene = scene
        mapAdapter = MapAdapterFactory.make(for: scene.startNode?.coordinate)
        phase = .preparing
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
        stopWalk(releaseEngine: true)
        echoController.reset()
        selectedScene = nil
        phase = .discovering
        locationManager.start()
        publishCatalogue()
        if let userCoordinate { refreshCatalogueIfNeeded(at: userCoordinate) }
    }

    func refreshCatalogue() {
        guard let userCoordinate else {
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
            try beginWalk(scene: scene, bridge: bridge, roomId: roomId)
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func preparePackage(_ scene: WalkScene, startsWalk: Bool, roomId: String?) {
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
                let ready = try await client.prepare(scene, using: bridge)
                try Task.checkCancellation()
                guard let self, self.phase == .preparing, self.selectedScene?.id == ready.id
                else { return }
                self.downloadedScenes[ready.id] = ready
                self.selectedScene = ready
                self.mapAdapter = MapAdapterFactory.make(for: ready.startNode?.coordinate)
                self.publishCatalogue()
                if startsWalk {
                    try self.beginWalk(scene: ready, bridge: bridge, roomId: roomId)
                }
            } catch is CancellationError {
                return
            } catch {
                if !Task.isCancelled { self?.errorMessage = error.localizedDescription }
            }
        }
    }

    private func beginWalk(scene: WalkScene, bridge: EngineBridge, roomId: String?) throws {
        try bridge.start()
        engine = bridge
        playback = PlaybackSnapshot()
        weather = .unknown
        walkedDistanceM = 0
        elapsedSeconds = 0
        hasArrived = false
        walkStartedAt = Date()
        lastWalkCoordinate = userCoordinate
        phase = .walking
        if !scene.isLocalImport {
            if let roomId, !roomId.isEmpty {
                syncClient.connect(roomId: roomId, token: config.authToken)
            }
            startWeatherRefresh()
            echoController.beginWalk(scene: scene, coordinate: userCoordinate)
        }
        startPlaybackPolling()
        if let sample = locationManager.lastSample {
            pushEnvironment(sample: sample)
        }
    }

    func pauseWalk() {
        guard phase == .walking else { return }
        engine?.stop()
        echoController.stopPlayback()
        phase = .paused
    }

    func resumeWalk() {
        guard phase == .paused else { return }
        do {
            try engine?.start()
            phase = .walking
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    func finishWalk() {
        guard phase == .walking || phase == .paused else { return }
        let outcome: WalkOutcome
        if hasArrived {
            outcome = .completed
        } else if selectedScene?.endNode != nil {
            outcome = .endedEarly
        } else {
            outcome = .unverified
        }
        locationManager.stop()
        stopWalk(releaseEngine: false)
        phase = .finished(outcome)
    }

    private func stopWalk(releaseEngine: Bool) {
        echoController.cancelRecording()
        engine?.stop()
        echoController.endWalk()
        if releaseEngine { engine = nil }
        syncClient.disconnect()
        weatherTask?.cancel()
        playbackTask?.cancel()
        weatherTask = nil
        playbackTask = nil
        peerCoordinate = nil
    }

    // MARK: - Location pipeline

    private func wireLocation() {
        locationManager.onSample = { [weak self] sample in
            Task { @MainActor in
                self?.handleLocation(sample)
            }
        }
        locationManager.onError = { [weak self] _ in
            Task { @MainActor in
                self?.errorMessage = "定位权限被拒绝，无法开始行走"
            }
        }
        locationManager.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
    }

    private func handleLocation(_ sample: LocationSample) {
        userCoordinate = sample.coordinate
        if phase == .discovering {
            refreshCatalogueIfNeeded(at: sample.coordinate)
        }
        guard phase == .walking || phase == .paused else { return }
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
            if phase == .walking {
                echoController.updateProximity(coordinate: sample.coordinate)
            }
        }
        checkArrival(sample: sample)
    }

    private func pushEnvironment(sample: LocationSample) {
        engine?.updateEnvironment(
            coordinate: sample.coordinate,
            timestampUtcMs: sample.timestampUtcMs,
            weather: weather,
            speedMps: sample.speedMps,
            headingDeg: sample.headingDeg)
    }

    private func sendSyncState(sample: LocationSample) {
        let now = Date()
        guard now.timeIntervalSince(lastSyncSentAt) >= 0.5 else { return }
        lastSyncSentAt = now
        syncClient.send(coordinate: sample.coordinate,
                        headingDeg: Double(sample.headingDeg),
                        timestampUtcMs: sample.timestampUtcMs)
    }

    /// Arrival is geographic, not musical completion. Keep playback
    /// and sync running until the walker explicitly finishes.
    private func checkArrival(sample: LocationSample) {
        guard !hasArrived, phase == .walking,
              let scene = selectedScene,
              let endNode = scene.endNode,
              elapsedSeconds > 60,
              walkedDistanceM > scene.totalDistanceM * 0.5
        else { return }
        let distance = sample.coordinate.distanceMeters(
            to: endNode.coordinate)
        if distance <= endNode.radiusM {
            hasArrived = true
        }
    }

    // MARK: - Sync pipeline

    private func wireSync() {
        syncClient.onPeerState = { [weak self] peerState in
            guard let self else { return }
            guard let peerState else {
                self.clearPeer()
                return
            }
            self.peerCoordinate = peerState.coordinate
            self.engine?.updatePeer(
                coordinate: peerState.coordinate,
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
        engine?.clearPeer()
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
        guard let coordinate = userCoordinate
            ?? selectedScene?.startNode?.coordinate
        else { return }
        do {
            let snapshot = try await weatherClient.fetch(
                coordinate: coordinate, region: .current)
            try Task.checkCancellation()
            weather = snapshot
            if let sample = locationManager.lastSample {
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
                if let startedAt = self.walkStartedAt,
                   self.phase == .walking {
                    self.elapsedSeconds = Date().timeIntervalSince(startedAt)
                }
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
        }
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
