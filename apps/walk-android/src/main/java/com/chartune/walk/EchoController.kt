package com.chartune.walk

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray

/**
 * Echo state and orchestration for one walk: nearby pull,
 * proximity-triggered playback with distance attenuation,
 * recording at the current spot, presigned upload, and the local
 * record of my submissions (moderation status). Mirrors iOS
 * EchoController, including the duck gains:
 * - recording ducks the engine to 0.12 (-18 dB) so music does not
 *   bleed into the take;
 * - Echo playback ducks it to 0.35 so the piece stays present
 *   under the memory;
 * - both restore 1.0 afterwards.
 *
 * WalkViewModel owns this controller, feeds it location fixes and
 * wires [onEngineDuck] to NativeEngine.setMasterGain.
 */
class EchoController(
    context: Context,
    private val authTokenProvider: () -> String,
    private val userIdProvider: () -> String,
) {
    enum class RecordPhase { IDLE, RECORDING, REVIEWING, UPLOADING }

    data class EchoUiState(
        val nearbyEchoes: List<EchoItem> = emptyList(),
        val myEchoes: List<LocalEchoRecord> = emptyList(),
        val recordPhase: RecordPhase = RecordPhase.IDLE,
        val draft: EchoDraft? = null,
        val nearestEchoDistanceM: Double? = null,
        val playingEchoId: String? = null,
        val errorMessage: String? = null,
        val statusMessage: String? = null,
    )

    /** Context captured at the moment the walker taps record: the
     * Echo binds to where they stand, which way they face, and the
     * nearest score node. */
    data class RecordContext(
        val scene: SceneSummary,
        val point: GeoPoint,
        val headingDeg: Double,
        val nodeId: String,
    )

    private val appContext = context.applicationContext
    private val client = EchoClient(authTokenProvider)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val recorder = EchoRecorder(appContext)
    val player = EchoPlayer(appContext)

    /** Set by WalkViewModel: duck/restore the engine master gain. */
    var onEngineDuck: ((Float) -> Unit)? = null

    private val _uiState = MutableStateFlow(
        EchoUiState(myEchoes = loadMyEchoes())
    )
    val uiState: StateFlow<EchoUiState> = _uiState.asStateFlow()

    private var scene: SceneSummary? = null
    private var lastPoint: GeoPoint? = null
    private var lastNearbyFetchPoint: GeoPoint? = null
    private var nearbyRetryAtMs: Long? = null
    private var playedThisWalk: MutableSet<String> = mutableSetOf()
    private var nearbyJob: Job? = null
    private var playbackRequestJob: Job? = null
    private var walkPaused = false
    private var tracksPlaybackDistance = false
    private var pendingContext: RecordContext? = null

    init {
        recorder.onAutoStop = { file, durationMs ->
            scope.launch { finishRecording(file, durationMs) }
        }
        player.onPlaybackEnded = {
            tracksPlaybackDistance = false
            onEngineDuck?.invoke(1.0f)
            _uiState.update { it.copy(playingEchoId = null) }
        }
    }

    /** Echoes sorted by distance from the walker, nearest first. */
    fun nearbyByDistance(): List<Pair<EchoItem, Double>> {
        val echoes = _uiState.value.nearbyEchoes
        val center = lastPoint
            ?: return echoes.map { it to Double.MAX_VALUE }
        return echoes.mapNotNull { echo ->
            echo.point?.let { point ->
                echo to GeoMath.haversineMeters(center, point)
            }
        }.sortedBy { it.second }
    }

    // --- Walk lifecycle (called by WalkViewModel) ---

    fun beginWalk(scene: SceneSummary, point: GeoPoint?) {
        nearbyJob?.cancel()
        nearbyJob = null
        walkPaused = false
        stopImmediately()
        this.scene = scene
        lastPoint = point
        lastNearbyFetchPoint = null
        nearbyRetryAtMs = null
        playedThisWalk = mutableSetOf()
        _uiState.update {
            it.copy(nearbyEchoes = emptyList(), nearestEchoDistanceM = null)
        }
        if (point != null) refreshNearby(point)
    }

    fun setWalkPaused(paused: Boolean) {
        walkPaused = paused
        if (!paused) return
        stopImmediately() // Cancel any pending download too; don't fade across the pause.
        if (_uiState.value.recordPhase == RecordPhase.RECORDING) stopRecording()
        lastPoint = null
        lastNearbyFetchPoint = null
        nearbyRetryAtMs = null
        nearbyJob?.cancel()
        nearbyJob = null
        _uiState.update { it.copy(nearbyEchoes = emptyList(), nearestEchoDistanceM = null) }
    }

    fun endWalk() {
        walkPaused = false
        // The finished screen still offers the list and new manual playback.
        stopPlayback()
    }

    fun reset() {
        walkPaused = false
        nearbyJob?.cancel()
        nearbyJob = null
        lastPoint = null
        lastNearbyFetchPoint = null
        nearbyRetryAtMs = null
        if (_uiState.value.recordPhase == RecordPhase.RECORDING) {
            recorder.cancel()
            onEngineDuck?.invoke(1.0f)
        }
        if (_uiState.value.recordPhase == RecordPhase.UPLOADING) {
            // The detached upload owns its file until the request completes.
            stopImmediately()
            _uiState.update { it.copy(draft = null) }
        } else {
            discardDraft()
        }
        pendingContext = null
        scene = null
        _uiState.update {
            it.copy(
                nearbyEchoes = emptyList(),
                nearestEchoDistanceM = null,
                recordPhase = RecordPhase.IDLE,
            )
        }
    }

    // --- Nearby pull ---

    fun refreshNearby(point: GeoPoint) {
        val currentScene = scene ?: return
        if (walkPaused || nearbyJob?.isActive == true) return
        lastPoint = point
        nearbyJob = scope.launch {
            try {
                val echoes = client.listEchoes(
                    sceneId = currentScene.id,
                    center = point,
                    radiusM = EchoProximity.NEARBY_RADIUS_M,
                    limit = 50,
                )
                ensureActive()
                lastNearbyFetchPoint = point
                nearbyRetryAtMs = null
                _uiState.update { it.copy(nearbyEchoes = echoes) }
                reconcileMyEchoes(echoes)
                updateNearestDistance()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                nearbyRetryAtMs = SystemClock.elapsedRealtime() + NEARBY_RETRY_INTERVAL_MS
                // A failed pull never interrupts the walk.
                if (isActive && _uiState.value.nearbyEchoes.isEmpty()) {
                    _uiState.update { it.copy(statusMessage = "附近回声暂时不可用") }
                }
            }
        }
    }

    /** A public Echo of mine appearing in the nearby list has been
     * approved; reflect that in the local moderation record. */
    private fun reconcileMyEchoes(echoes: List<EchoItem>) {
        val approvedIds = echoes.map { it.id }.toSet()
        var changed = false
        val updated = _uiState.value.myEchoes.map { record ->
            if (record.moderationStatus == EchoModerationStatus.PENDING &&
                approvedIds.contains(record.id)
            ) {
                changed = true
                record.copy(
                    moderationStatus = EchoModerationStatus.APPROVED
                )
            } else {
                record
            }
        }
        if (changed) {
            _uiState.update { it.copy(myEchoes = updated) }
            saveMyEchoes(updated)
        }
    }

    private fun updateNearestDistance() {
        val nearest = lastPoint?.let { nearbyByDistance().firstOrNull()?.second }
        _uiState.update { it.copy(nearestEchoDistanceM = nearest) }
    }

    // --- Proximity playback ---

    /** Called on every throttled location fix while walking. */
    fun updateProximity(point: GeoPoint) {
        if (walkPaused) return
        lastPoint = point
        val moved = lastNearbyFetchPoint?.let {
            GeoMath.haversineMeters(it, point) >= NEARBY_REFRESH_DISTANCE_M
        } ?: true
        val canRetry = nearbyRetryAtMs?.let { SystemClock.elapsedRealtime() >= it } ?: true
        if (moved && canRetry) refreshNearby(point)
        updateNearestDistance()

        val playingId = player.state.value.playingEchoId
        if (playingId != null) {
            if (!tracksPlaybackDistance) return
            val echo = _uiState.value.nearbyEchoes
                .firstOrNull { it.id == playingId }
            val echoPoint = echo?.point
            if (echoPoint == null) {
                player.fadeOutAndStop()
                return
            }
            val distanceM = GeoMath.haversineMeters(point, echoPoint)
            if (distanceM > EchoProximity.EXIT_RADIUS_M) {
                player.fadeOutAndStop()
            } else {
                player.updateVolume(distanceM)
            }
            return
        }

        if (_uiState.value.recordPhase != RecordPhase.IDLE || player.state.value.isPreviewingDraft) return
        if (playbackRequestJob?.isActive == true) return
        val userId = userIdProvider()
        val candidate = nearbyByDistance().firstOrNull { (echo, distanceM) ->
            distanceM <= EchoProximity.TRIGGER_RADIUS_M &&
                !playedThisWalk.contains(echo.id) &&
                echo.userId != userId
        } ?: return

        requestPlayback(candidate.first, manual = false)
    }

    /** Manual play from the nearby list (also used to hear my own
     * approved/private Echo again). */
    fun playManually(echo: EchoItem) {
        if (_uiState.value.recordPhase != RecordPhase.IDLE) return
        if (_uiState.value.nearbyEchoes.none { it.id == echo.id }) return
        requestPlayback(echo, manual = true)
    }

    private fun requestPlayback(echo: EchoItem, manual: Boolean) {
        if (walkPaused) return
        stopImmediately()
        playbackRequestJob = scope.launch {
            try {
                val started = player.play(echo) {
                    // Location and list membership can change during download.
                    val current = _uiState.value.nearbyEchoes.firstOrNull { it.id == echo.id }
                        ?: return@play null
                    if (manual) return@play EchoProximity.FULL_VOLUME_RADIUS_M
                    val center = lastPoint ?: return@play null
                    val point = current.point ?: return@play null
                    GeoMath.haversineMeters(center, point).takeIf { it <= EchoProximity.EXIT_RADIUS_M }
                }
                if (!started) return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Proximity failures are silent; manual playback can be retried.
                if (manual && isActive) setError("回声播放失败")
                return@launch
            }
            if (!manual) playedThisWalk += echo.id
            tracksPlaybackDistance = !manual
            onEngineDuck?.invoke(PLAYBACK_DUCK_GAIN)
            _uiState.update {
                val status = when {
                    manual -> it.statusMessage
                    echo.featured -> "精选回声 · 来自一位旅人"
                    else -> "你听见了一段时空回声"
                }
                it.copy(playingEchoId = echo.id, statusMessage = status)
            }
            playbackRequestJob = null // Play accounting must not block the next trigger.
            try {
                client.recordPlay(echo.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.d("EchoController", "Play count unavailable: ${error.javaClass.simpleName}")
            }
        }
    }

    fun stopPlayback() {
        playbackRequestJob?.cancel()
        playbackRequestJob = null
        tracksPlaybackDistance = false
        player.fadeOutAndStop()
    }

    private fun stopImmediately() {
        playbackRequestJob?.cancel()
        playbackRequestJob = null
        player.stopImmediately()
    }

    fun report(echo: EchoItem, reason: String) {
        scope.launch {
            runCatching { client.report(echo.id, reason) }
                .onSuccess {
                    _uiState.update {
                        it.copy(statusMessage = "已举报，审核会复查这段回声")
                    }
                }
                .onFailure { error ->
                    setError(error.message ?: "举报失败")
                }
        }
    }

    // --- Recording ---

    fun startRecording(context: RecordContext) {
        if (_uiState.value.recordPhase != RecordPhase.IDLE) return
        stopImmediately()
        pendingContext = context
        scene = context.scene
        onEngineDuck?.invoke(RECORDING_DUCK_GAIN)
        runCatching { recorder.start() }
            .onSuccess {
                _uiState.update { it.copy(recordPhase = RecordPhase.RECORDING) }
            }
            .onFailure { error ->
                onEngineDuck?.invoke(1.0f)
                pendingContext = null
                setError(error.message ?: "录音启动失败")
            }
    }

    fun stopRecording() {
        if (_uiState.value.recordPhase != RecordPhase.RECORDING) return
        runCatching { recorder.stop() }
            .onSuccess { (file, durationMs) ->
                finishRecording(file, durationMs)
            }
            .onFailure { error ->
                onEngineDuck?.invoke(1.0f)
                pendingContext = null
                _uiState.update { it.copy(recordPhase = RecordPhase.IDLE) }
                setError(error.message ?: "录音失败")
            }
    }

    fun cancelRecording() {
        recorder.cancel()
        onEngineDuck?.invoke(1.0f)
        pendingContext = null
        _uiState.update { it.copy(recordPhase = RecordPhase.IDLE) }
    }

    private fun finishRecording(file: java.io.File, durationMs: Long) {
        onEngineDuck?.invoke(1.0f)
        val context = pendingContext
        if (context == null) {
            file.delete()
            _uiState.update { it.copy(recordPhase = RecordPhase.IDLE) }
            return
        }
        val draft = EchoDraft(
            file = file,
            durationMs = durationMs,
            sceneId = context.scene.id,
            sceneTitle = context.scene.title,
            nodeId = context.nodeId,
            point = context.point,
            headingDeg = context.headingDeg,
            recordedAtMs = System.currentTimeMillis(),
        )
        pendingContext = null
        _uiState.update {
            it.copy(draft = draft, recordPhase = RecordPhase.REVIEWING)
        }
    }

    fun previewDraft() {
        if (walkPaused || _uiState.value.recordPhase != RecordPhase.REVIEWING) return
        val draft = _uiState.value.draft ?: return
        stopImmediately()
        runCatching { player.playDraft(draft.file) }
            .onSuccess { onEngineDuck?.invoke(PLAYBACK_DUCK_GAIN) }
            .onFailure { error -> setError(error.message ?: "试听失败") }
    }

    fun discardDraft() {
        stopImmediately()
        _uiState.value.draft?.file?.delete()
        _uiState.update {
            it.copy(
                draft = null,
                recordPhase = if (it.recordPhase == RecordPhase.REVIEWING) {
                    RecordPhase.IDLE
                } else {
                    it.recordPhase
                },
            )
        }
    }

    // --- Upload ---

    /**
     * Presigned PUT straight to object storage, then register.
     * The scene id must be a server-registered UUID; catalogue
     * scenes without one are rejected with a clear message until
     * the catalogue endpoint ships real ids (same as iOS).
     */
    fun submitDraft(visibility: EchoVisibility, transcript: String) {
        val draft = _uiState.value.draft ?: return
        if (_uiState.value.recordPhase != RecordPhase.REVIEWING) return
        if (!isUuid(draft.sceneId)) {
            setError("这部作品尚未在服务器登记，暂时无法发布回声")
            return
        }
        val token = authTokenProvider().trim()
        val uploadClient = EchoClient { token }
        stopImmediately()
        _uiState.update { it.copy(recordPhase = RecordPhase.UPLOADING) }
        scope.launch {
            runCatching {
                val ticket = uploadClient.requestUploadTicket(draft.sceneId)
                uploadClient.uploadAudio(draft.file, ticket)
                uploadClient.createEcho(
                    sceneId = draft.sceneId,
                    nodeId = draft.nodeId,
                    objectKey = ticket.objectKey,
                    durationMs = draft.durationMs,
                    visibility = visibility,
                    transcript = transcript,
                    point = draft.point,
                )
            }.onSuccess { echo ->
                val record = LocalEchoRecord.fromEcho(
                    echo = echo,
                    sceneTitle = draft.sceneTitle,
                    headingDeg = draft.headingDeg,
                    recordedAtMs = draft.recordedAtMs,
                )
                val updated = listOf(record) + _uiState.value.myEchoes
                draft.file.delete()
                saveMyEchoes(updated)
                if (_uiState.value.draft?.file != draft.file) {
                    _uiState.update { it.copy(myEchoes = updated) }
                    return@onSuccess
                }
                _uiState.update {
                    it.copy(
                        myEchoes = updated,
                        draft = null,
                        recordPhase = RecordPhase.IDLE,
                        statusMessage = if (
                            visibility == EchoVisibility.PUBLIC
                        ) {
                            "回声已提交，审核通过后会融入未来旅人的演奏"
                        } else {
                            "私密回声已保存，重走这条路时你会听见它"
                        },
                    )
                }
                lastPoint?.let { refreshNearby(it) }
            }.onFailure { error ->
                if (_uiState.value.draft?.file != draft.file) {
                    draft.file.delete()
                    return@onFailure
                }
                _uiState.update {
                    it.copy(recordPhase = RecordPhase.REVIEWING)
                }
                setError(error.message ?: "回声提交失败")
            }
        }
    }

    fun deleteMyEcho(record: LocalEchoRecord) {
        scope.launch {
            runCatching { client.delete(record.id) }
                .onSuccess {
                    val updated = _uiState.value.myEchoes
                        .filterNot { it.id == record.id }
                    _uiState.update {
                        it.copy(
                            myEchoes = updated,
                            nearbyEchoes = it.nearbyEchoes
                                .filterNot { echo -> echo.id == record.id },
                            statusMessage = "回声已删除",
                        )
                    }
                    saveMyEchoes(updated)
                }
                .onFailure { error ->
                    setError(error.message ?: "删除失败")
                }
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun dismissStatus() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private fun setError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    private fun isUuid(value: String): Boolean =
        runCatching { UUID.fromString(value) }.isSuccess

    // --- Local persistence (SharedPreferences JSON, like iOS
    // UserDefaults) ---

    private fun loadMyEchoes(): List<LocalEchoRecord> {
        val text = appContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MY_ECHOES, null)
            ?: return emptyList()
        return runCatching {
            val array = JSONArray(text)
            buildList {
                for (i in 0 until array.length()) {
                    add(LocalEchoRecord.fromJson(array.getJSONObject(i)))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveMyEchoes(records: List<LocalEchoRecord>) {
        val array = JSONArray()
        records.forEach { array.put(it.toJson()) }
        appContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MY_ECHOES, array.toString())
            .apply()
    }

    private companion object {
        const val RECORDING_DUCK_GAIN = 0.12f
        const val PLAYBACK_DUCK_GAIN = 0.35f
        const val NEARBY_REFRESH_DISTANCE_M = 500.0
        const val NEARBY_RETRY_INTERVAL_MS = 30_000L
        const val PREFS_NAME = "chartune.echo"
        const val KEY_MY_ECHOES = "chartune.myEchoes.v1"
    }
}
