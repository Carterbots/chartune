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
        case finished
    }

    @Published private(set) var phase: Phase = .discovering
    @Published private(set) var scenes: [WalkScene] = WalkScene.catalogue
    @Published private(set) var selectedScene: WalkScene?
    @Published private(set) var playback = PlaybackSnapshot()
    @Published private(set) var weather: WeatherSnapshot = .unknown
    @Published private(set) var userCoordinate: GeoCoordinate?
    @Published private(set) var peerCoordinate: GeoCoordinate?
    @Published private(set) var elapsedSeconds: TimeInterval = 0
    @Published private(set) var walkedDistanceM: Double = 0
    @Published var errorMessage: String?

    let locationManager = LocationManager()
    let syncClient: SyncClient
    /// Echo recording / proximity playback / moderation state.
    let echoController: EchoController
    /// Light UGC「把这条路写成歌」flow.
    let ugcViewModel: UGCViewModel

    private let config: AppConfig
    private let weatherClient: WeatherClient
    private var engine: EngineBridge?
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
    /// walking/paused and on the finish page (README: 完走后或在
    /// 指定节点录制). Binds WGS-84 lat/lng, heading and the
    /// nearest score node.
    func beginEchoRecording() {
        guard let scene = selectedScene,
              let coordinate = userCoordinate
                  ?? locationManager.lastSample?.coordinate
        else {
            errorMessage = "还没有定位，无法在此处留下回声"
            return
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
    }

    // MARK: - Discovery / preparation

    func startDiscovery() {
        locationManager.start()
        sortScenesByDistance()
    }

    func select(scene: WalkScene) {
        selectedScene = scene
        mapAdapter = MapAdapterFactory.make(for: scene.startNode?.coordinate)
        phase = .preparing
    }

    func backToDiscovery() {
        stopWalk(releaseEngine: true)
        echoController.reset()
        selectedScene = nil
        phase = .discovering
        sortScenesByDistance()
    }

    private func sortScenesByDistance() {
        guard let userCoordinate else { return }
        scenes.sort {
            ($0.distanceMeters(from: userCoordinate) ?? .greatestFiniteMagnitude)
                < ($1.distanceMeters(from: userCoordinate)
                    ?? .greatestFiniteMagnitude)
        }
    }

    // MARK: - Walking

    /// Load the scene into libctune and start playback. Duo scenes
    /// additionally join the sync room when a room id is supplied.
    func startWalk(roomId: String?) {
        guard let scene = selectedScene else { return }
        do {
            let bridge = try engine ?? EngineBridge()
            engine = bridge
            try bridge.loadScene(
                scoreJSONString: scene.scoreJSONString,
                assetDirectory: try assetDirectory(for: scene))
            try bridge.start()
        } catch {
            errorMessage = error.localizedDescription
            return
        }
        walkedDistanceM = 0
        elapsedSeconds = 0
        walkStartedAt = Date()
        lastWalkCoordinate = userCoordinate
        phase = .walking
        if let roomId, !roomId.isEmpty {
            syncClient.connect(roomId: roomId, token: config.authToken)
        }
        startWeatherRefresh()
        startPlaybackPolling()
        echoController.beginWalk(scene: scene,
                                 coordinate: userCoordinate)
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
        stopWalk(releaseEngine: false)
        phase = .finished
    }

    private func stopWalk(releaseEngine: Bool) {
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
            sortScenesByDistance()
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
        sendSyncState(sample: sample)
        if phase == .walking {
            echoController.updateProximity(
                coordinate: sample.coordinate)
        }
        checkFinish(sample: sample)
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

    /// Reaching the final node after actually walking the route ends
    /// the piece; the rendezvous chorus is the engine's business.
    private func checkFinish(sample: LocationSample) {
        guard phase == .walking,
              let scene = selectedScene,
              let endNode = scene.endNode,
              elapsedSeconds > 60,
              walkedDistanceM > scene.totalDistanceM * 0.5
        else { return }
        let distance = sample.coordinate.distanceMeters(
            to: endNode.coordinate)
        if distance <= endNode.radiusM {
            finishWalk()
        }
    }

    // MARK: - Sync pipeline

    private func wireSync() {
        syncClient.onPeerState = { [weak self] peerState in
            Task { @MainActor in
                guard let self else { return }
                self.peerCoordinate = peerState.coordinate
                self.engine?.updatePeer(
                    coordinate: peerState.coordinate,
                    timestampUtcMs: peerState.timestampMs)
            }
        }
        syncClient.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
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
            weather = try await weatherClient.fetch(
                coordinate: coordinate, region: .current)
            if let sample = locationManager.lastSample {
                pushEnvironment(sample: sample)
            }
        } catch {
            // Weather is an enhancement layer; a failed refresh keeps
            // the last snapshot and never interrupts the music.
            if weather == .unknown {
                errorMessage = "天气暂时不可用，将以未知天气继续"
            }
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

    /// Downloaded .ctune packages unpack into
    /// Documents/ctune/<scene id>/ with stems beside score.json.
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
