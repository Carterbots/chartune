import AVFoundation
import Foundation

/// Shared with the synchronous C progress callback; no unsynchronized
/// Swift memory is exposed as the C API's optional cancel flag.
final class BounceCancellation: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    func cancel() {
        lock.lock()
        cancelled = true
        lock.unlock()
    }
}

/// Swift wrapper over the libctune pure-C API (ctune_api.h, imported
/// through ChartuneWalk-Bridging-Header.h).
///
/// Ownership: the bridge owns the opaque ctune_engine_t pointer from
/// ctune_create until deinit, where playback is stopped and
/// ctune_destroy runs exactly once. Control calls serialize on a lock.
/// Offline bounce reserves exclusive access under that lock, then releases
/// it for rendering so main-thread callbacks can skip the reserved engine.
/// Coordinates passed in are always WGS-84.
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
        case noScene
        case bounceBusy
        case bounceIO
        case bounceFailed(String)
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
            case CTUNE_ERR_NO_SCENE.rawValue: self = .noScene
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
            case .noScene: return "没有可导出的乐谱"
            case .bounceBusy: return "请先停止播放，并等待当前导出结束"
            case .bounceIO: return "无法写入 WAV，请检查设备的可用空间后重试"
            case .bounceFailed(let detail): return "无法生成 WAV：\(detail)"
            case .unknown(let code): return "引擎错误（\(code)）"
            }
        }
    }

    private var engine: OpaquePointer?
    private let lock = NSLock()
    private enum Transport { case stopped, playing, paused }
    private var transport: Transport = .stopped
    private var isRunning: Bool { transport == .playing }
    private var isBouncing = false
    private var interruptionResumeEligible = false
    // A fresh engine starts at unity. Offline bounce restores the prior gain.
    private var masterGain: Float = 1
    private var interruptionObserver: NSObjectProtocol?
    @MainActor var onSystemPause: (() -> Void)?
    @MainActor var onSystemResume: (() -> Void)?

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
        guard !isBouncing else { throw EngineError.bounceBusy }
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
        guard !isBouncing else { throw EngineError.bounceBusy }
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
        _ = submit(.environment(Self.environmentState(
            coordinate: coordinate, timestampUtcMs: timestampUtcMs,
            weather: weather, speedMps: speedMps, headingDeg: headingDeg)))
    }

    static func environmentState(coordinate: GeoCoordinate, timestampUtcMs: Int64,
                                 weather: WeatherSnapshot, speedMps: Float = 0,
                                 headingDeg: Float = 0) -> ctune_env_state_t {
        ctune_env_state_t(
            lat_wgs84: coordinate.lat,
            lng_wgs84: coordinate.lng,
            timestamp_utc_ms: timestampUtcMs,
            weather_code: weather.weatherCode.rawValue,
            temperature_c: weather.temperatureC,
            wind_speed_mps: weather.windSpeedMps,
            speed_mps: speedMps,
            heading_deg: headingDeg)
    }

    enum WalkInput {
        case environment(ctune_env_state_t)
        case peer(GeoCoordinate, timestampUtcMs: Int64)
        case clearPeer
        case masterGain(Float)
    }

    func updateEnvironment(_ environment: ctune_env_state_t) {
        _ = submit(.environment(environment))
    }

    /// Route guidance is deliberately outside WalkInput and the bounce log.
    /// Only fresh live walking fixes call this control-thread API.
    func updateRouteGuidance(coordinate: GeoCoordinate, elapsedMs: Int64,
                             accuracyM: Float, speedMps: Float,
                             courseDeg: Float) -> Int32 {
        lock.lock()
        defer { lock.unlock() }
        guard let engine, isRunning, !isBouncing else { return -1 }
        return ctune_update_route_guidance(engine, coordinate.lat, coordinate.lng,
                                           elapsedMs, accuracyM, speedMps, courseDeg)
    }

    func clearRouteGuidance() {
        lock.lock()
        defer { lock.unlock() }
        guard let engine, !isBouncing else { return }
        ctune_clear_route_guidance(engine)
    }

    /// Return the exact input submitted to C, not a speculative event for a
    /// skipped control call. The walk owns the clock and the ordered log.
    func submit(_ input: WalkInput) -> ctune_bounce_event_t? {
        lock.lock()
        defer { lock.unlock() }
        guard !isBouncing, let engine else { return nil }
        var event = ctune_bounce_event_t()
        switch input {
        case .environment(let state):
            guard isRunning else { return nil }
            event.type = Int32(CTUNE_BOUNCE_EVENT_ENVIRONMENT.rawValue)
            event.env = state
            ctune_update_environment(engine, &event.env)
        case .peer(let coordinate, let timestampUtcMs):
            guard isRunning else { return nil }
            event.type = Int32(CTUNE_BOUNCE_EVENT_PEER.rawValue)
            event.peer_lat_wgs84 = coordinate.lat
            event.peer_lng_wgs84 = coordinate.lng
            event.peer_timestamp_utc_ms = timestampUtcMs
            ctune_update_peer(engine, coordinate.lat, coordinate.lng, timestampUtcMs)
        case .clearPeer:
            event.type = Int32(CTUNE_BOUNCE_EVENT_CLEAR_PEER.rawValue)
            ctune_clear_peer(engine)
        case .masterGain(let gain):
            guard gain.isFinite, gain >= 0, gain != masterGain else { return nil }
            event.type = Int32(CTUNE_BOUNCE_EVENT_MASTER_GAIN.rawValue)
            event.master_gain = gain
            ctune_set_master_gain(engine, gain)
            masterGain = gain
        }
        return event
    }

    @discardableResult
    func start() throws -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { throw EngineError.createFailed }
        guard !isBouncing else { throw EngineError.bounceBusy }
        interruptionResumeEligible = false
        if isRunning { return false }
        try activateAudioSession()
        let result = ctune_start(engine)
        guard result == CTUNE_OK.rawValue else {
            try? AVAudioSession.sharedInstance().setActive(
                false, options: .notifyOthersOnDeactivation)
            throw EngineError(resultCode: result)
        }
        transport = .playing
        return true
    }

    /// Freeze the core clock and device without changing master gain.
    /// Returns true only for a real running-to-paused transition.
    func pause(forInterruption: Bool = false) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if !forInterruption { interruptionResumeEligible = false }
        guard let engine, isRunning, !isBouncing else { return false }
        ctune_pause(engine)
        transport = .paused
        interruptionResumeEligible = forInterruption
        if !forInterruption {
            try? AVAudioSession.sharedInstance().setActive(
                false, options: .notifyOthersOnDeactivation)
        }
        return true
    }

    func stop() {
        _ = stop(captureTriggerHistory: false)
    }

    /// Finish even a paused walk. Hold the same lock through stop and the
    /// snapshot so a bounce cannot reserve and reset the engine in between.
    func stop(captureTriggerHistory: Bool) -> WalkTriggerHistory? {
        lock.lock()
        defer { lock.unlock() }
        interruptionResumeEligible = false
        guard let engine, !isBouncing, transport != .stopped else { return nil }
        let wasRunning = isRunning
        ctune_stop(engine)
        transport = .stopped
        defer {
            if wasRunning {
                try? AVAudioSession.sharedInstance().setActive(
                    false, options: .notifyOthersOnDeactivation)
            }
        }
        guard captureTriggerHistory else { return nil }
        var buffer = [ctune_trigger_event_t](repeating: ctune_trigger_event_t(),
                                             count: WalkTriggerHistory.capacity)
        let total = buffer.withUnsafeMutableBufferPointer { entries in
            ctune_get_trigger_history(engine, entries.baseAddress, Int32(entries.count))
        }
        guard total >= 0 else { return nil }
        var events: [WalkTriggerHistory.Event] = []
        for entry in buffer.prefix(Int(min(total, Int64(buffer.count)))) {
            guard let kind = WalkTriggerHistory.Kind(rawValue: entry.kind) else { return nil }
            events.append(.init(barIndex: entry.bar_index, kind: kind, flags: entry.flags))
        }
        return WalkTriggerHistory(total: total, events: events)
    }

    /// Call on a worker. The core resets playback and replays the events
    /// against the loaded scene; the reserved engine remains stopped.
    func bounceToWav(events: [ctune_bounce_event_t], durationMs: Int64,
                     outputURL: URL, cancellation: BounceCancellation) throws {
        guard durationMs > 0, outputURL.isFileURL,
              let eventCount = Int32(exactly: events.count) else {
            throw EngineError.invalidArgument
        }
        let engine = try reserveStoppedEngineForBounce()
        defer {
            lock.lock()
            isBouncing = false
            lock.unlock()
        }
        guard !cancellation.isCancelled else { throw CancellationError() }

        // The C call is synchronous; every pointer lives through the call.
        let token = Unmanaged.passRetained(cancellation)
        defer { token.release() }
        let code = outputURL.path.withCString { path in
            events.withUnsafeBufferPointer { buffer in
                var options = ctune_bounce_options_t()
                options.output_wav_path = path
                options.duration_ms = durationMs
                options.bits_per_sample = 16
                // Start neutral; WalkViewModel's ordered gain events replay
                // Echo duck/restore transitions at their recorded offsets.
                options.master_gain = 1
                options.fade_out_ms = Int32(min(500, durationMs))
                options.events = buffer.baseAddress
                options.event_count = eventCount
                options.progress = { context, _, _ in
                    guard let context else { return 0 }
                    let token = Unmanaged<BounceCancellation>.fromOpaque(context)
                    return token.takeUnretainedValue().isCancelled ? 1 : 0
                }
                options.progress_user_data = token.toOpaque()
                return ctune_bounce_to_wav(engine, &options, nil)
            }
        }
        switch code {
        case CTUNE_OK.rawValue: return
        case CTUNE_ERR_CANCELLED.rawValue: throw CancellationError()
        case CTUNE_ERR_IO.rawValue: throw EngineError.bounceIO
        default:
            // last_error is thread-local: read it on this worker before returning.
            var buffer = [CChar](repeating: 0, count: 512)
            let detail = buffer.withUnsafeMutableBufferPointer { bytes -> String in
                guard let base = bytes.baseAddress,
                      ctune_get_last_error(base, Int32(bytes.count)) > 0
                else { return "" }
                return String(validatingUTF8: base) ?? ""
            }
            if code == CTUNE_ERR_NO_SCENE.rawValue || detail.isEmpty {
                throw EngineError(resultCode: code)
            }
            throw EngineError.bounceFailed(detail)
        }
    }

    private func reserveStoppedEngineForBounce() throws -> OpaquePointer {
        lock.lock()
        defer { lock.unlock() }
        guard let engine else { throw EngineError.createFailed }
        guard transport == .stopped, !isBouncing else { throw EngineError.bounceBusy }
        isBouncing = true
        interruptionResumeEligible = false
        return engine
    }

    func playbackState() -> PlaybackSnapshot {
        lock.lock()
        defer { lock.unlock() }
        guard !isBouncing, let engine else { return PlaybackSnapshot() }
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
        guard !isBouncing, let engine else { return SunSnapshot() }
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

    /// Consume a system pause once. Manual pause, stop, start and bounce
    /// all revoke it, even if the device was already stopped.
    private func takeInterruptedPause() -> Bool {
        lock.lock()
        defer {
            interruptionResumeEligible = false
            lock.unlock()
        }
        return interruptionResumeEligible && !isRunning && !isBouncing
    }

    /// Deliver synchronously on the main queue, outside the bridge lock:
    /// a queued task could reorder pause/resume with location or finish.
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
                guard self.pause(forInterruption: true) else { return }
                MainActor.assumeIsolated { self.onSystemPause?() }
            case .ended:
                let optionsRaw = notification.userInfo?[
                    AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
                let options = AVAudioSession.InterruptionOptions(
                    rawValue: optionsRaw)
                guard self.takeInterruptedPause(), options.contains(.shouldResume) else { return }
                MainActor.assumeIsolated {
                    if let resume = self.onSystemResume {
                        resume()
                    } else {
                        // Standalone UGC audition has no walk event log.
                        _ = try? self.start()
                    }
                }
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
