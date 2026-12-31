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

    /** ctune_update_peer. */
    @Synchronized
    @Synchronized
    fun updatePeer(latWgs84: Double, lngWgs84: Double, timestampUtcMs: Long) {
        nativeUpdatePeer(requireHandle(), latWgs84, lngWgs84, timestampUtcMs)
    }

    @Synchronized
    @Synchronized
    fun clearPeer() = nativeClearPeer(requireHandle())

    /** ctune_start. Returns a ctune_result_t code (0 = CTUNE_OK). */
    @Synchronized
    fun start(): Int = nativeStart(requireHandle())

    /** ctune_stop. */
    @Synchronized
    fun stop() {
        if (isAlive) nativeStop(handle)
    }

    /** ctune_render into interleaved float PCM. Only for hosts driving
     * their own audio callback; not while [start] is running. */
    @Synchronized
    fun render(interleavedOut: FloatArray, frameCount: Int): Int =
        nativeRender(requireHandle(), interleavedOut, frameCount, channels)

    /** ctune_set_master_gain. */
    @Synchronized
    @Synchronized
    fun setMasterGain(gainLinear: Float) {
        nativeSetMasterGain(requireHandle(), gainLinear)
    }

    /** ctune_get_sun_state. */
    @Synchronized
    @Synchronized
    fun sunState(): SunState = nativeGetSunState(requireHandle())

    /** ctune_get_playback_state. */
    @Synchronized
    @Synchronized
    fun playbackState(): PlaybackState = nativeGetPlaybackState(requireHandle())

    /** Replays a bounded environment log into a WAV while the engine is stopped. */
    @Synchronized
    fun bounceToWav(outputPath: String, durationMs: Long, offsetsMs: LongArray,
                    types: IntArray, states: List<EnvState>): Int {
        check(offsetsMs.size == states.size && types.size == states.size)
        check(states.size <= MAX_BOUNCE_EVENTS && durationMs > 0)
        check(offsetsMs.indices.all { offsetsMs[it] >= 0 && (it == 0 || offsetsMs[it] >= offsetsMs[it - 1]) })
        val stoppedHandle = requireHandle()
        nativeStop(stoppedHandle)
        return nativeBounceToWav(
            stoppedHandle, outputPath, durationMs, 16, minOf(5_000L, durationMs).toInt(),
            offsetsMs, types,
            DoubleArray(states.size) { states[it].latWgs84 },
            DoubleArray(states.size) { states[it].lngWgs84 },
            LongArray(states.size) { states[it].timestampUtcMs },
            IntArray(states.size) { states[it].weatherCode.nativeValue },
            FloatArray(states.size) { states[it].temperatureC },
            FloatArray(states.size) { states[it].windSpeedMps },
            FloatArray(states.size) { states[it].speedMps },
            FloatArray(states.size) { states[it].headingDeg }, states.size,
        )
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
    private external fun nativeStart(handle: Long): Int
    private external fun nativeStop(handle: Long)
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
        speeds: FloatArray, headings: FloatArray, count: Int,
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

        init {
            System.loadLibrary("ctune_jni")
        }
    }
}
