package com.chartune.walk

/**
 * Kotlin face of libctune. Each external fun maps 1:1 onto a ctune_*
 * function in ctune_api.h through the pure-C JNI bridge
 * (src/main/cpp/jni_bridge.c). The native engine is held as an opaque
 * handle; [close] destroys it exactly once.
 *
 * Coordinates are always WGS-84 here. GCJ-02 must never be passed in.
 */
class NativeEngine(sampleRate: Int, private val channels: Int) : AutoCloseable {

    private var handle: Long = nativeCreate(sampleRate, channels)

    val isAlive: Boolean get() = handle != 0L

    init {
        require(channels == 1 || channels == 2) { "channels must be 1 or 2" }
        check(handle != 0L) { "ctune_create failed (sampleRate=$sampleRate)" }
    }

    /** ctune_load_scene_json. [assetDir] is the sandbox directory
     * holding the .ogg/.wav stems referenced by the score. */
    @Synchronized
    fun loadSceneJson(json: String, assetDir: String): Int =
        nativeLoadSceneJson(requireHandle(), json, assetDir)

    /** Validates the archive and decodes all stems while stopped. */
    @Synchronized
    fun loadPackage(packagePath: String, extractDir: String): Int =
        nativeLoadPackage(requireHandle(), packagePath, extractDir)

    /** ctune_update_environment. Lock-free on the native side. */
    @Synchronized
    fun updateEnvironment(state: EnvState) {
        nativeUpdateEnvironment(
            requireHandle(),
            state.latWgs84,
            state.lngWgs84,
            state.timestampUtcMs,
            state.weatherCode.nativeValue,
            state.temperatureC,
            state.windSpeedMps,
            state.speedMps,
            state.headingDeg,
        )
    }

    /** Live fixes only. Neither these calls nor their audio cues enter the bounce log. */
    @Synchronized
    fun updateRouteGuidance(fix: LocationFix, elapsedMs: Long): Int = nativeUpdateRouteGuidance(
        requireHandle(), fix.point.latWgs84, fix.point.lngWgs84, elapsedMs,
        fix.accuracyM, fix.speedMps, fix.guidanceCourseDeg,
    )

    @Synchronized
    fun clearRouteGuidance() = nativeClearRouteGuidance(requireHandle())

    /** ctune_update_peer. */
    @Synchronized
    fun updatePeer(latWgs84: Double, lngWgs84: Double, timestampUtcMs: Long) {
        nativeUpdatePeer(requireHandle(), latWgs84, lngWgs84, timestampUtcMs)
    }

    @Synchronized
    fun clearPeer() = nativeClearPeer(requireHandle())

    /** ctune_start. Returns a ctune_result_t code (0 = CTUNE_OK). */
    @Synchronized
    fun start(): Int = nativeStart(requireHandle())

    /** Freeze the score and discard pending inputs; [start] resumes it. */
    @Synchronized
    fun pause() = nativePause(requireHandle())

    /** ctune_stop. */
    @Synchronized
    fun stop() {
        if (isAlive) nativeStop(handle)
    }

    /** Keep the stop and snapshot under the same monitor as bounceToWav. */
    @Synchronized
    fun stopAndReadTriggerHistory(): WalkTriggerHistory? {
        if (!isAlive) return null
        nativeStop(handle)
        val values = nativeGetTriggerHistory(handle) ?: return null
        if (values.isEmpty() || values.size % 3 != 1) return null
        val total = values[0]
        val count = (values.size - 1) / 3
        if (total < 0L || count != minOf(total, WalkTriggerHistory.CAPACITY.toLong()).toInt()) return null
        val events = ArrayList<WalkTriggerEvent>(count)
        for (index in 0 until count) {
            val offset = 1 + index * 3
            val kind = values[offset + 1]
            val flags = values[offset + 2]
            if (kind !in 1L..4L || flags !in 1L..63L) return null
            events.add(WalkTriggerEvent(values[offset], kind.toInt(), flags.toInt()))
        }
        return WalkTriggerHistory.checked(total, events)
    }

    /** ctune_render into interleaved float PCM. Only for hosts driving
     * their own audio callback; not while [start] is running. */
    @Synchronized
    fun render(interleavedOut: FloatArray, frameCount: Int): Int =
        nativeRender(requireHandle(), interleavedOut, frameCount, channels)

    /** ctune_set_master_gain. */
    @Synchronized
    fun setMasterGain(gainLinear: Float) {
        nativeSetMasterGain(requireHandle(), gainLinear)
    }

    /** ctune_get_sun_state. */
    @Synchronized
    fun sunState(): SunState = nativeGetSunState(requireHandle())

    /** ctune_get_playback_state. */
    @Synchronized
    fun playbackState(): PlaybackState = nativeGetPlaybackState(requireHandle())

    /** Replays a bounded typed event log into a WAV while the engine is stopped. */
    @Synchronized
    fun bounceToWav(outputPath: String, durationMs: Long, events: List<LoggedBounceEvent>): Int {
        check(events.size <= MAX_BOUNCE_EVENTS && durationMs > 0)
        check(events.all { it.offsetMs >= 0L && it.offsetMs <= durationMs })
        check(events.indices.all { it == 0 || events[it].offsetMs >= events[it - 1].offsetMs })
        val stoppedHandle = requireHandle()
        nativeStop(stoppedHandle)
        return nativeBounceToWav(
            stoppedHandle, outputPath, durationMs, 16, minOf(5_000L, durationMs).toInt(),
            LongArray(events.size) { events[it].offsetMs },
            IntArray(events.size) { events[it].event.nativeType },
            DoubleArray(events.size) { (events[it].event as? WalkBounceEvent.Environment)?.state?.latWgs84 ?: 0.0 },
            DoubleArray(events.size) { (events[it].event as? WalkBounceEvent.Environment)?.state?.lngWgs84 ?: 0.0 },
            LongArray(events.size) { event -> when (val value = events[event].event) {
                is WalkBounceEvent.Environment -> value.state.timestampUtcMs
                is WalkBounceEvent.Peer -> value.timestampUtcMs
                else -> 0L
            } },
            IntArray(events.size) { (events[it].event as? WalkBounceEvent.Environment)?.state?.weatherCode?.nativeValue ?: 0 },
            FloatArray(events.size) { (events[it].event as? WalkBounceEvent.Environment)?.state?.temperatureC ?: 0f },
            FloatArray(events.size) { (events[it].event as? WalkBounceEvent.Environment)?.state?.windSpeedMps ?: 0f },
            FloatArray(events.size) { (events[it].event as? WalkBounceEvent.Environment)?.state?.speedMps ?: 0f },
            FloatArray(events.size) { (events[it].event as? WalkBounceEvent.Environment)?.state?.headingDeg ?: 0f },
            DoubleArray(events.size) { (events[it].event as? WalkBounceEvent.Peer)?.latWgs84 ?: 0.0 },
            DoubleArray(events.size) { (events[it].event as? WalkBounceEvent.Peer)?.lngWgs84 ?: 0.0 },
            FloatArray(events.size) { (events[it].event as? WalkBounceEvent.MasterGain)?.gainLinear ?: 0f },
            events.size,
        )
    }

    private val WalkBounceEvent.nativeType: Int get() = when (this) {
        is WalkBounceEvent.Environment -> BOUNCE_ENVIRONMENT_EVENT
        is WalkBounceEvent.Peer -> BOUNCE_PEER_EVENT
        WalkBounceEvent.ClearPeer -> BOUNCE_CLEAR_PEER_EVENT
        WalkBounceEvent.Pause -> BOUNCE_PAUSE_EVENT
        WalkBounceEvent.Resume -> BOUNCE_RESUME_EVENT
        is WalkBounceEvent.MasterGain -> BOUNCE_MASTER_GAIN_EVENT
    }

    /** ctune_destroy, idempotent. */
    @Synchronized
    override fun close() {
        if (isAlive) {
            val h = handle
            handle = 0L
            nativeDestroy(h)
        }
    }

    private fun requireHandle(): Long {
        check(isAlive) { "NativeEngine already closed" }
        return handle
    }

    // --- JNI declarations, 1:1 with ctune_api.h ---
    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeLoadPackage(handle: Long, packagePath: String, extractDir: String): Int
    private external fun nativeLoadSceneJson(
        handle: Long,
        jsonStr: String,
        assetDir: String,
    ): Int
    private external fun nativeUpdateEnvironment(
        handle: Long,
        latWgs84: Double,
        lngWgs84: Double,
        timestampUtcMs: Long,
        weatherCode: Int,
        temperatureC: Float,
        windSpeedMps: Float,
        speedMps: Float,
        headingDeg: Float,
    )
    private external fun nativeUpdatePeer(
        handle: Long,
        latWgs84: Double,
        lngWgs84: Double,
        timestampUtcMs: Long,
    )
    private external fun nativeClearPeer(handle: Long)
    private external fun nativeUpdateRouteGuidance(
        handle: Long, lat: Double, lng: Double, elapsedMs: Long,
        accuracyM: Float, speedMps: Float, courseDeg: Float,
    ): Int
    private external fun nativeClearRouteGuidance(handle: Long)
    private external fun nativeStart(handle: Long): Int
    private external fun nativePause(handle: Long)
    private external fun nativeStop(handle: Long)
    private external fun nativeGetTriggerHistory(handle: Long): LongArray?
    private external fun nativeRender(
        handle: Long,
        interleavedOut: FloatArray,
        frameCount: Int,
        channels: Int,
    ): Int
    private external fun nativeSetMasterGain(handle: Long, gainLinear: Float)
    private external fun nativeGetSunState(handle: Long): SunState
    private external fun nativeGetPlaybackState(handle: Long): PlaybackState
    private external fun nativeBounceToWav(
        handle: Long, outputPath: String, durationMs: Long, sampleBits: Int, fadeOutMs: Int,
        offsetsMs: LongArray, types: IntArray, latitudes: DoubleArray, longitudes: DoubleArray,
        timestamps: LongArray, weatherCodes: IntArray, temperatures: FloatArray, winds: FloatArray,
        speeds: FloatArray, headings: FloatArray, peerLatitudes: DoubleArray, peerLongitudes: DoubleArray,
        masterGains: FloatArray, count: Int,
    ): Int

    companion object {
        // ctune_result_t codes from ctune_api.h.
        const val CTUNE_OK = 0
        const val CTUNE_ERR_INVALID_ARGUMENT = -1
        const val CTUNE_ERR_INVALID_SCENE = -2
        const val CTUNE_ERR_ASSET_NOT_FOUND = -3
        const val CTUNE_ERR_NOT_SUPPORTED = -4
        const val CTUNE_ERR_DEVICE = -5
        const val CTUNE_ERR_INVALID_PACKAGE = -6
        const val CTUNE_ERR_CHECKSUM_MISMATCH = -7
        const val CTUNE_ERR_UNSUPPORTED_PACKAGE = -8
        const val CTUNE_ERR_IO = -9
        const val CTUNE_ERR_CANCELLED = -10
        const val MAX_BOUNCE_EVENTS = 4096
        const val BOUNCE_ENVIRONMENT_EVENT = 1
        const val BOUNCE_PEER_EVENT = 2
        const val BOUNCE_MASTER_GAIN_EVENT = 3
        const val BOUNCE_CLEAR_PEER_EVENT = 4
        const val BOUNCE_PAUSE_EVENT = 5
        const val BOUNCE_RESUME_EVENT = 6

        init {
            System.loadLibrary("ctune_jni")
        }
    }
}
