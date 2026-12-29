import AVFoundation
import Foundation

/// Swift wrapper over the libctune pure-C API (ctune_api.h, imported
/// through ChartuneWalk-Bridging-Header.h).
///
/// Ownership: the bridge owns the opaque ctune_engine_t pointer from
/// ctune_create until deinit, where playback is stopped and
/// ctune_destroy runs exactly once. Every entry point is serialized
/// with a lock so a destroy can never race an update; the C update
/// calls themselves are lock-free inside the engine and only push
/// into its ring buffers. Coordinates passed in are always WGS-84.
final class EngineBridge: @unchecked Sendable {
    enum EngineError: Error, LocalizedError {
        case createFailed
        case invalidArgument
        case invalidScene
        case assetNotFound
        case notSupported
        case deviceFailed
        case invalidPackage
        case checksumMismatch
        case unsupportedPackage
        case packageIO
        case unknown(Int32)

        init(resultCode: Int32) {
            // C enums import into Swift as RawRepresentable structs;
            // the engine functions themselves return plain Int32.
            switch resultCode {
            case CTUNE_ERR_INVALID_ARGUMENT.rawValue: self = .invalidArgument
            case CTUNE_ERR_INVALID_SCENE.rawValue: self = .invalidScene
            case CTUNE_ERR_ASSET_NOT_FOUND.rawValue: self = .assetNotFound
            case CTUNE_ERR_NOT_SUPPORTED.rawValue: self = .notSupported
            case CTUNE_ERR_DEVICE.rawValue: self = .deviceFailed
            case CTUNE_ERR_INVALID_PACKAGE.rawValue: self = .invalidPackage
            case CTUNE_ERR_CHECKSUM_MISMATCH.rawValue: self = .checksumMismatch
            case CTUNE_ERR_UNSUPPORTED_PACKAGE.rawValue: self = .unsupportedPackage
            case CTUNE_ERR_IO.rawValue: self = .packageIO
            default: self = .unknown(resultCode)
            }
        }

        var errorDescription: String? {
            switch self {
            case .createFailed: return "音频引擎创建失败"
            case .invalidArgument: return "引擎参数无效"
            case .invalidScene: return "空间乐谱解析失败"
            case .assetNotFound: return "音频分轨缺失，请先下载离线包"
            case .notSupported: return "当前构建不支持设备播放"
            case .deviceFailed: return "音频设备启动失败"
            case .invalidPackage: return "离线包无效"
            case .checksumMismatch: return "离线包校验失败"
            case .unsupportedPackage: return "暂不支持此离线包格式"
            case .packageIO: return "离线包读写失败，请检查可用空间"
            case .unknown(let code): return "引擎错误（\(code)）"
            }
        }
    }

    private var engine: OpaquePointer?
    private let lock = NSLock()
    private var isRunning = false
    private var interruptionObserver: NSObjectProtocol?

    init(sampleRate: Int32 = 48_000, channels: Int32 = 2) throws {
        guard let created = ctune_create(sampleRate, channels) else {
            throw EngineError.createFailed
        }
        engine = created
        observeAudioInterruptions()
    }

    deinit {
        if let interruptionObserver {
            NotificationCenter.default.removeObserver(interruptionObserver)
        }
        lock.lock()
        if let engine {
            ctune_stop(engine)
            ctune_destroy(engine)
        }
        engine = nil
        lock.unlock()
    }

    /// Load a score.json document. `assetDirectory` is the sandbox
    /// directory holding the .ogg/.wav stems the score references.
    func loadScene(scoreJSONString: String, assetDirectory: URL) throws {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { throw EngineError.createFailed }
        let result = scoreJSONString.withCString { jsonPointer in
            assetDirectory.path.withCString { dirPointer in
                ctune_load_scene_json(engine, jsonPointer, dirPointer)
            }
        }
        guard result == CTUNE_OK.rawValue else {
            throw EngineError(resultCode: result)
        }
    }

    /// Validate and decode the package while playback is stopped.
    func loadPackage(at archive: URL, extractingTo directory: URL) throws {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { throw EngineError.createFailed }
        guard !isRunning else { throw EngineError.invalidArgument }
        let result = archive.path.withCString { path in
            directory.path.withCString { target in
                ctune_load_package(engine, path, target, nil)
            }
        }
        guard result == CTUNE_OK.rawValue else {
            throw EngineError(resultCode: result)
        }
    }

    /// Push the latest environment state. Called every 100-500 ms from
    /// the location pipeline; the engine runs SunCalc internally.
    func updateEnvironment(coordinate: GeoCoordinate,
                           timestampUtcMs: Int64,
                           weather: WeatherSnapshot,
                           speedMps: Float,
                           headingDeg: Float) {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { return }
        var state = ctune_env_state_t(
            lat_wgs84: coordinate.lat,
            lng_wgs84: coordinate.lng,
            timestamp_utc_ms: timestampUtcMs,
            weather_code: weather.weatherCode.rawValue,
            temperature_c: weather.temperatureC,
            wind_speed_mps: weather.windSpeedMps,
            speed_mps: speedMps,
            heading_deg: headingDeg)
        ctune_update_environment(engine, &state)
    }

    /// Push the companion's WGS-84 position for distance RTPC mixing
    /// and rendezvous triggers.
    func updatePeer(coordinate: GeoCoordinate, timestampUtcMs: Int64) {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { return }
        ctune_update_peer(engine, coordinate.lat, coordinate.lng,
                          timestampUtcMs)
    }

    func clearPeer() {
        lock.lock()
        defer { lock.unlock() }
        if let engine { ctune_clear_peer(engine) }
    }

    func start() throws {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { throw EngineError.createFailed }
        if isRunning { return }
        try activateAudioSession()
        let result = ctune_start(engine)
        guard result == CTUNE_OK.rawValue else {
            try? AVAudioSession.sharedInstance().setActive(
                false, options: .notifyOthersOnDeactivation)
            throw EngineError(resultCode: result)
        }
        isRunning = true
    }

    func stop() {
        lock.lock()
        defer { lock.unlock() }
        guard let engine, isRunning else { return }
        ctune_stop(engine)
        isRunning = false
        try? AVAudioSession.sharedInstance().setActive(
            false, options: .notifyOthersOnDeactivation)
    }

    func setMasterGain(_ gainLinear: Float) {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { return }
        ctune_set_master_gain(engine, gainLinear)
    }

    func playbackState() -> PlaybackSnapshot {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { return PlaybackSnapshot() }
        var state = ctune_playback_state_t()
        ctune_get_playback_state(engine, &state)
        return PlaybackSnapshot(
            segmentId: Self.string(fromCCharTuple: &state.segment_id),
            nearestNodeId: Self.string(fromCCharTuple: &state.nearest_node_id),
            distanceToNearestNodeM: state.distance_to_nearest_node_m,
            peerDistanceM: state.peer_distance_m,
            barIndex: state.bar_index,
            beatInBar: state.beat_in_bar,
            reverbWet: state.reverb_wet,
            sunPhase: state.sun_phase)
    }

    func sunState() -> SunSnapshot {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { return SunSnapshot() }
        var state = ctune_sun_state_t()
        ctune_get_sun_state(engine, &state)
        return SunSnapshot(
            altitudeDeg: state.altitude_deg,
            azimuthDeg: state.azimuth_deg,
            phase: state.phase,
            sunriseUtcMs: state.sunrise_utc_ms,
            sunsetUtcMs: state.sunset_utc_ms)
    }

    // MARK: - Audio session

    private func activateAudioSession() throws {
        let session = AVAudioSession.sharedInstance()
        // Playback category keeps audio alive on the lock screen;
        // the UI prompts for transparency mode on supported earbuds
        // so the walker still hears the street (docs/architecture.md §5.2).
        try session.setCategory(.playback, mode: .default)
        try session.setActive(true)
    }

    /// Phone calls / alarms: the system fades us out; when the
    /// interruption ends and we were playing, resume so the engine
    /// re-enters at the nearest bar for the current position.
    private func observeAudioInterruptions() {
        interruptionObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] notification in
            guard let self,
                  let rawType = notification.userInfo?[
                      AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: rawType)
            else { return }
            switch type {
            case .began:
                self.lock.lock()
                if let engine = self.engine, self.isRunning {
                    ctune_stop(engine)
                }
                self.lock.unlock()
            case .ended:
                let optionsRaw = notification.userInfo?[
                    AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
                let options = AVAudioSession.InterruptionOptions(
                    rawValue: optionsRaw)
                guard options.contains(.shouldResume) else { return }
                self.lock.lock()
                defer { self.lock.unlock() }
                guard let engine = self.engine, self.isRunning else { return }
                try? self.activateAudioSession()
                _ = ctune_start(engine)
            @unknown default:
                break
            }
        }
    }

    // MARK: - C string conversion

    /// ctune_playback_state_t carries fixed char[64] fields, imported
    /// into Swift as tuples of Int8. Read them as C strings in place.
    private static func string<T>(fromCCharTuple tuple: inout T) -> String {
        withUnsafeBytes(of: &tuple) { rawBuffer in
            guard let base = rawBuffer.baseAddress else { return "" }
            return String(cString: base.assumingMemoryBound(to: CChar.self))
        }
    }
}
