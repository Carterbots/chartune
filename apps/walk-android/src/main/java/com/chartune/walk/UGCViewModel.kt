package com.chartune.walk

import android.content.Context
import android.os.SystemClock
import androidx.annotation.MainThread
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Light UGC flow state: template -> route (walked track or
 * start/end points) -> marks -> generated score draft -> local
 * audition with a virtual walker -> submit through the storage
 * presign endpoint. Mirrors iOS UGCViewModel. Drafts persist in
 * filesDir/ugc/<draft id>/ (score.json + draft.json + mark media).
 *
 * WalkViewModel owns this and feeds only authoring and recording fixes to
 * [onLocationFix]; audition runs on its own NativeEngine instance
 * so it never disturbs a walk in progress.
 */
class UGCViewModel(
    context: Context,
    private val authTokenProvider: () -> String,
    private val engineSampleRate: Int,
) {
    enum class RouteMode(val displayName: String) {
        TRACK("走一遍录轨迹"),
        ENDPOINTS("选起终点"),
    }

    data class UgcUiState(
        val title: String = "",
        val template: SongTemplate = SongTemplate.catalogue[0],
        val routeMode: RouteMode = RouteMode.TRACK,
        val isRecordingTrack: Boolean = false,
        val awaitingTrackService: Boolean = false,
        val track: List<TrackPoint> = emptyList(),
        val trackDistanceM: Double = 0.0,
        val startPoint: GeoPoint? = null,
        val endPoint: GeoPoint? = null,
        val marks: List<RouteMark> = emptyList(),
        val draft: UgcDraft? = null,
        val draftNodes: List<DraftNode> = emptyList(),
        val savedDrafts: List<UgcDraft> = emptyList(),
        val isAuditioning: Boolean = false,
        val auditionDistanceM: Double = 0.0,
        val auditionSpeedMultiplier: Double = 10.0,
        val submittingDraftId: String? = null,
        val submissionErrors: Map<String, String> = emptyMap(),
        val isRecordingVoiceMark: Boolean = false,
        val errorMessage: String? = null,
        val statusMessage: String? = null,
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val voiceRecorder = EchoRecorder(appContext)

    private val _uiState = MutableStateFlow(
        UgcUiState(savedDrafts = loadSavedDrafts())
    )
    val uiState: StateFlow<UgcUiState> = _uiState.asStateFlow()

    private var currentFix: LocationFix? = null
    internal var onRecordingChanged: ((Boolean) -> Boolean)? = null
    private var voiceAnchor: RouteMark? = null
    private var auditionEngine: NativeEngine? = null
    private var auditionJob: Job? = null
    private val pendingMarkMedia = mutableMapOf<String, File>()

    init {
        voiceRecorder.onAutoStop = { file, _ ->
            scope.launch { finishVoiceMark(file) }
        }
    }

    /** The route that generation will use, per the chosen mode. */
    fun effectiveTrack(state: UgcUiState = _uiState.value): List<TrackPoint> =
        when (state.routeMode) {
            RouteMode.TRACK -> state.track
            RouteMode.ENDPOINTS -> {
                val start = state.startPoint
                val end = state.endPoint
                if (start == null || end == null) {
                    emptyList()
                } else {
                    interpolate(start, end)
                }
            }
        }

    fun effectiveDistanceM(state: UgcUiState = _uiState.value): Double =
        ScoreDraftGenerator.trackDistance(effectiveTrack(state))

    fun canGenerate(state: UgcUiState = _uiState.value): Boolean =
        effectiveTrack(state).size >= 2 &&
            effectiveDistanceM(state) >= ScoreDraftGenerator.MIN_ROUTE_M &&
            !state.isRecordingTrack && !state.isRecordingVoiceMark

    fun setTitle(title: String) {
        _uiState.update { it.copy(title = title) }
    }

    fun setTemplate(template: SongTemplate) {
        _uiState.update { it.copy(template = template) }
    }

    fun setRouteMode(mode: RouteMode) {
        if (_uiState.value.isRecordingTrack || _uiState.value.isRecordingVoiceMark) return
        _uiState.update { it.copy(routeMode = mode) }
    }

    fun setAuditionSpeedMultiplier(multiplier: Double) {
        _uiState.update { it.copy(auditionSpeedMultiplier = multiplier) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun dismissStatus() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    // --- Location feed (from WalkViewModel) ---

    fun onLocationFix(fix: LocationFix) {
        val sampleTime = fix.elapsedRealtimeMs ?: return
        if (SystemClock.elapsedRealtime() - sampleTime !in 0L..LocationTracker.MAX_FIX_AGE_MS) return
        currentFix = fix
        if (!_uiState.value.isRecordingTrack) return
        val point = TrackPoint(
            latWgs84 = fix.point.latWgs84,
            lngWgs84 = fix.point.lngWgs84,
            timestampMs = fix.timestampUtcMs,
        )
        val state = _uiState.value
        val last = state.track.lastOrNull()
        var distanceM = state.trackDistanceM
        if (last != null) {
            val stepM = GeoMath.haversineMeters(last.point, point.point)
            // 5 m sampling keeps the polyline faithful without
            // storing GPS jitter; 100 m steps are teleports.
            if (stepM < 5.0 || stepM >= 100.0) return
            distanceM += stepM
        }
        _uiState.update {
            it.copy(track = it.track + point, trackDistanceM = distanceM)
        }
    }

    // --- Route recording ---

    fun recordingServiceFailed() {
        stopTrackRecording()
        setError("无法启用后台定位，已停止录轨。请检查权限后重试")
    }

    fun recordingPermissionDenied() {
        setError("录轨需要精确定位。请在系统设置中为径音开启精确位置。")
    }

    fun startTrackRecording() {
        val state = _uiState.value
        if (state.isRecordingTrack || state.routeMode != RouteMode.TRACK) return
        if (state.isRecordingVoiceMark) {
            setError("请先结束语音标记")
            return
        }
        if (onRecordingChanged?.invoke(true) != true) {
            setError("需要前台精确定位才能开始录轨，请保持应用在前台并检查定位权限")
            return
        }
        stopAudition()
        // startForegroundService only enqueues a request. Preserve the previous
        // route, marks and draft until Android actually promotes the service.
        _uiState.update { it.copy(isRecordingTrack = true, awaitingTrackService = true, errorMessage = null) }
    }

    internal fun recordingServiceReady() {
        if (!_uiState.value.awaitingTrackService) return
        _uiState.update {
            it.copy(
                track = emptyList(),
                marks = emptyList(),
                trackDistanceM = 0.0,
                draft = null,
                draftNodes = emptyList(),
                awaitingTrackService = false,
            )
        }
    }

    fun stopTrackRecording() {
        if (!_uiState.value.isRecordingTrack) return
        _uiState.update { it.copy(isRecordingTrack = false, awaitingTrackService = false) }
        clearLocation()
        onRecordingChanged?.invoke(false)
    }

    fun clearLocation() {
        currentFix = null
    }

    private fun freshPoint(): GeoPoint? {
        val fix = currentFix ?: return null
        val sampled = fix.elapsedRealtimeMs ?: return null
        return fix.point.takeIf { SystemClock.elapsedRealtime() - sampled in 0L..LocationTracker.MAX_FIX_AGE_MS }
    }

    fun setStartPoint() {
        val point = freshPoint()
        if (point == null) {
            setError("还没有定位，请稍等或允许定位权限")
        } else {
            _uiState.update { it.copy(startPoint = point) }
        }
    }

    fun setEndPoint() {
        val point = freshPoint()
        if (point == null) {
            setError("还没有定位，请稍等或允许定位权限")
        } else {
            _uiState.update { it.copy(endPoint = point) }
        }
    }

    /**
     * Straight-line route between the chosen endpoints, sampled
     * every ~25 m so node spacing and audition behave the same as
     * a walked track. (Road-network snapping needs a routing
     * service the SPEC does not lock yet.)
     */
    private fun interpolate(start: GeoPoint, end: GeoPoint): List<TrackPoint> {
        val distanceM = GeoMath.haversineMeters(start, end)
        val steps = maxOf(2, (distanceM / 25.0).toInt())
        val nowMs = System.currentTimeMillis()
        return (0..steps).map { index ->
            val t = index.toDouble() / steps
            TrackPoint(
                latWgs84 = start.latWgs84 +
                    (end.latWgs84 - start.latWgs84) * t,
                lngWgs84 = start.lngWgs84 +
                    (end.lngWgs84 - start.lngWgs84) * t,
                timestampMs = nowMs + index * 18_000L,
            )
        }
    }

    // --- Marks ---

    fun addEmotionMark(note: String) {
        captureMark(RouteMarkKind.EMOTION, note)?.let(::addMark)
    }

    fun startVoiceMark(anchor: RouteMark) {
        if (_uiState.value.isRecordingVoiceMark) return
        runCatching { voiceRecorder.start() }
            .onSuccess {
                voiceAnchor = anchor
                _uiState.update { it.copy(isRecordingVoiceMark = true) }
            }
            .onFailure { error ->
                setError(error.message ?: "录音启动失败")
            }
    }

    fun stopVoiceMark() {
        if (!_uiState.value.isRecordingVoiceMark) return
        _uiState.update { it.copy(isRecordingVoiceMark = false) }
        runCatching { voiceRecorder.stop() }
            .onSuccess { (file, _) -> finishVoiceMark(file) }
            .onFailure { error ->
                voiceAnchor = null
                setError(error.message ?: "录音失败")
            }
    }

    fun cancelVoiceMark() {
        if (!_uiState.value.isRecordingVoiceMark) return
        voiceAnchor = null
        voiceRecorder.cancel()
        _uiState.update { it.copy(isRecordingVoiceMark = false) }
    }

    private fun finishVoiceMark(file: File) {
        _uiState.update { it.copy(isRecordingVoiceMark = false) }
        val anchor = voiceAnchor
        voiceAnchor = null
        if (anchor == null) {
            file.delete()
            return
        }
        val fileName = "mark-voice-${anchor.id}.wav"
        pendingMarkMedia[fileName] = file
        addMark(anchor.copy(mediaFileName = fileName))
    }

    fun addPhotoMark(imageBytes: ByteArray, anchor: RouteMark) {
        runCatching {
            val directory = pendingMediaDirectory()
            val fileName = "mark-photo-${anchor.id}.jpg"
            val file = File(directory, fileName)
            file.writeBytes(imageBytes)
            pendingMarkMedia[fileName] = file
            addMark(anchor.copy(mediaFileName = fileName))
        }.onFailure {
            setError("照片保存失败")
        }
    }

    // Capture before opening the picker or recording. Foreground-only fixes
    // are deliberately cleared while the system picker hides the editor.
    fun captureMark(kind: RouteMarkKind, note: String = ""): RouteMark? {
        val point = freshPoint()
        if (point == null) {
            setError("请等待新的精确定位后再打点")
            return null
        }
        val state = _uiState.value
        val distanceAlongM = when (state.routeMode) {
            RouteMode.TRACK -> state.trackDistanceM
            RouteMode.ENDPOINTS -> state.startPoint?.let {
                GeoMath.haversineMeters(it, point)
            } ?: 0.0
        }
        return RouteMark(
            id = UUID.randomUUID().toString(),
            kind = kind,
            note = note,
            latWgs84 = point.latWgs84,
            lngWgs84 = point.lngWgs84,
            distanceAlongM = distanceAlongM,
            timestampMs = System.currentTimeMillis(),
            mediaFileName = null,
        )
    }

    private fun addMark(mark: RouteMark) {
        _uiState.update {
            it.copy(
                marks = it.marks + mark,
                statusMessage = "已打点：${mark.kind.displayName}",
            )
        }
    }

    fun removeMark(mark: RouteMark) {
        mark.mediaFileName?.let { fileName ->
            pendingMarkMedia.remove(fileName)?.delete()
        }
        _uiState.update {
            it.copy(marks = it.marks.filterNot { m -> m.id == mark.id })
        }
    }

    // --- Generation ---

    @MainThread
    fun generateDraft() {
        val state = _uiState.value
        if (state.isRecordingTrack || state.isRecordingVoiceMark) return
        val route = effectiveTrack(state)
        val draftId = UUID.randomUUID().toString()
        val draftTitle = state.title.trim().ifBlank { "把这条路写成歌" }
        val generated = ScoreDraftGenerator.generate(
            draftId = draftId,
            title = draftTitle,
            template = state.template,
            track = route,
            marks = state.marks,
        )
        if (generated == null) {
            setError("路线太短，至少走 50 米再生成")
            return
        }
        val draft = UgcDraft(
            id = draftId,
            title = draftTitle,
            templateId = state.template.id,
            createdAtMs = System.currentTimeMillis(),
            totalDistanceM = generated.totalDistanceM,
            nodeCount = generated.nodes.size,
            marks = state.marks,
            track = route,
            submittedObjectKey = null,
            submittedAtMs = null,
            shareUrl = null,
        )
        runCatching { save(draft, generated.scoreJson) }
            .onSuccess {
                _uiState.update {
                    it.copy(
                        draft = draft,
                        draftNodes = generated.nodes,
                        savedDrafts = loadSavedDrafts(),
                        statusMessage = "草稿已生成：${generated.nodes.size} 个节点，" +
                            "全长 ${formatMeters(generated.totalDistanceM)}",
                    )
                }
            }
            .onFailure { error ->
                setError("草稿保存失败：${error.message}")
            }
    }

    @MainThread
    fun openSavedDraft(draftId: String) {
        if (_uiState.value.isRecordingTrack || _uiState.value.isRecordingVoiceMark) {
            setError("请先结束录轨或语音标记")
            return
        }
        val saved = _uiState.value.savedDrafts.firstOrNull { it.id == draftId } ?: return
        stopAudition()
        val generated = ScoreDraftGenerator.generate(
            draftId = saved.id,
            title = saved.title,
            template = saved.template,
            track = saved.track,
            marks = saved.marks,
        )
        _uiState.update {
            it.copy(
                draft = saved,
                title = saved.title,
                template = saved.template,
                marks = saved.marks,
                track = saved.track,
                trackDistanceM = ScoreDraftGenerator.trackDistance(saved.track),
                routeMode = RouteMode.TRACK,
                draftNodes = generated?.nodes ?: emptyList(),
            )
        }
    }

    @MainThread
    fun deleteSavedDraft(draftId: String) {
        if (_uiState.value.savedDrafts.none { it.id == draftId }) return
        val directory = draftDirectory(draftId)
        val deleted = !directory.exists() || directory.deleteRecursively()
        if (!deleted) setError("草稿删除失败，请重试")

        // A partial delete can still remove draft.json; drop that draft from the editor too.
        if (!deleted && File(directory, "draft.json").isFile) return
        if (_uiState.value.draft?.id == draftId) stopAudition()
        _uiState.update { state ->
            val wasSelected = state.draft?.id == draftId
            state.copy(
                draft = if (wasSelected) null else state.draft,
                draftNodes = if (wasSelected) emptyList() else state.draftNodes,
                savedDrafts = state.savedDrafts.filterNot { it.id == draftId },
                submissionErrors = state.submissionErrors - draftId,
            )
        }
    }

    // --- Local audition (virtual walker) ---

    /**
     * Play the draft through libctune while a virtual walker moves
     * along the route, so segment transitions and zone triggers
     * fire exactly as they would on the street. Template stems
     * must exist in filesDir/ctune/templates/<template id>/;
     * missing stems are listed, never silently skipped.
     */
    fun startAudition() {
        val draft = _uiState.value.draft ?: return
        if (_uiState.value.isAuditioning || _uiState.value.isRecordingTrack) return
        runCatching {
            val scoreFile = File(draftDirectory(draft.id), "score.json")
            val scoreJson = scoreFile.readText(Charsets.UTF_8)
            val assetDirectory = templateDirectory(draft.templateId)
            val missing = draft.template.allStems.filter { stem ->
                !File(assetDirectory, stem).isFile
            }
            check(missing.isEmpty()) {
                "模板音色包未下载，缺少：${missing.joinToString("、")}"
            }
            val engine = auditionEngine
                ?: NativeEngine(engineSampleRate, channels = 2)
                    .also { auditionEngine = it }
            val loadResult = engine.loadSceneJson(
                scoreJson,
                assetDirectory.absolutePath,
            )
            check(loadResult == NativeEngine.CTUNE_OK) {
                "乐谱加载失败（$loadResult）"
            }
            val startResult = engine.start()
            check(startResult == NativeEngine.CTUNE_OK) {
                "音频引擎启动失败（$startResult）"
            }
        }.onSuccess {
            _uiState.update {
                it.copy(isAuditioning = true, auditionDistanceM = 0.0)
            }
            startAuditionLoop()
        }.onFailure { error ->
            setError(error.message ?: "试听失败")
        }
    }

    fun stopAudition() {
        auditionJob?.cancel()
        auditionJob = null
        auditionEngine?.stop()
        _uiState.update { it.copy(isAuditioning = false) }
    }

    private fun startAuditionLoop() {
        auditionJob?.cancel()
        auditionJob = scope.launch {
            while (isActive) {
                delay(AUDITION_TICK_MS)
                auditionTick()
            }
        }
    }

    private fun auditionTick() {
        val state = _uiState.value
        val draft = state.draft ?: return
        val engine = auditionEngine ?: return
        if (!state.isAuditioning) return
        // Reference walking speed 1.25 m/s, scaled by the picker.
        val distanceM = state.auditionDistanceM +
            REFERENCE_SPEED_MPS * state.auditionSpeedMultiplier *
            (AUDITION_TICK_MS / 1000.0)
        if (distanceM >= draft.totalDistanceM) {
            _uiState.update {
                it.copy(
                    auditionDistanceM = draft.totalDistanceM,
                    statusMessage = "试听走完啦",
                )
            }
            stopAudition()
            return
        }
        _uiState.update { it.copy(auditionDistanceM = distanceM) }
        val point = pointAlong(draft.track, distanceM) ?: return
        engine.updateEnvironment(
            EnvState(
                latWgs84 = point.latWgs84,
                lngWgs84 = point.lngWgs84,
                timestampUtcMs = System.currentTimeMillis(),
                weatherCode = WeatherCode.UNKNOWN,
                temperatureC = 0f,
                windSpeedMps = 0f,
                speedMps = REFERENCE_SPEED_MPS.toFloat(),
                headingDeg = 0f,
            )
        )
    }

    private fun pointAlong(
        track: List<TrackPoint>,
        distanceM: Double,
    ): GeoPoint? {
        if (track.size < 2) return track.firstOrNull()?.point
        var remainingM = distanceM
        for (index in 1 until track.size) {
            val segmentM = GeoMath.haversineMeters(
                track[index - 1].point,
                track[index].point,
            )
            if (remainingM <= segmentM) {
                val t = if (segmentM > 0) remainingM / segmentM else 0.0
                val from = track[index - 1].point
                val to = track[index].point
                return GeoPoint(
                    latWgs84 = from.latWgs84 +
                        (to.latWgs84 - from.latWgs84) * t,
                    lngWgs84 = from.lngWgs84 +
                        (to.lngWgs84 - from.lngWgs84) * t,
                )
            }
            remainingM -= segmentM
        }
        return track.last().point
    }

    // --- Submit ---

    /**
     * Upload score.json + manifest.json through the generic
     * storage presign endpoint under ugc/{user_id}/{draft_id}/.
     * There is no scene-registration API yet, so submission stores
     * the draft package in object storage and returns its CDN
     * share URL when configured; the local draft stays editable.
     */
    fun submitDraft() {
        val draft = _uiState.value.draft ?: return
        if (_uiState.value.submittingDraftId != null) return
        val token = authTokenProvider().trim()
        if (token.isEmpty()) {
            _uiState.update {
                it.copy(submissionErrors = it.submissionErrors + (draft.id to "需要有效的访问令牌（JWT）"))
            }
            return
        }
        val storageClient = StorageClient { token }
        _uiState.update {
            it.copy(submittingDraftId = draft.id, submissionErrors = it.submissionErrors - draft.id)
        }
        scope.launch {
            try {
                val directory = draftDirectory(draft.id)
                val scoreFile = File(directory, "score.json")
                val ticket = storageClient.uploadBytes(scoreFile.readBytes(), draft.id, "score.json")
                if (_uiState.value.savedDrafts.none { it.id == draft.id }) return@launch
                val manifest = JSONObject()
                    .put("id", draft.id)
                    .put("title", draft.title)
                    .put("template_id", draft.templateId)
                    .put("created_at_ms", draft.createdAtMs)
                    .put("total_distance_m", draft.totalDistanceM)
                    .put("node_count", draft.nodeCount)
                    .put("mark_count", draft.marks.size)
                    .put("score_object_key", ticket.objectKey)
                storageClient.uploadBytes(
                    manifest.toString().toByteArray(Charsets.UTF_8), draft.id, "manifest.json",
                )
                applySubmission(draft.id, ticket)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { state ->
                    if (state.savedDrafts.none { it.id == draft.id }) state
                    else state.copy(submissionErrors = state.submissionErrors +
                        (draft.id to (error.message ?: "提交失败")))
                }
            } finally {
                _uiState.update { it.copy(submittingDraftId = null) }
            }
        }
    }

    private fun applySubmission(draftId: String, ticket: StoragePresignTicket) {
        val saved = _uiState.value.savedDrafts.firstOrNull { it.id == draftId } ?: return
        val directory = draftDirectory(draftId)
        val metadata = File(directory, "draft.json")
        if (!metadata.isFile || !File(directory, "score.json").isFile) return
        val submitted = saved.copy(
            submittedObjectKey = ticket.objectKey,
            submittedAtMs = System.currentTimeMillis(),
            shareUrl = ticket.downloadUrl,
        )
        val temporary = File.createTempFile("draft-", ".json.tmp", directory)
        try {
            temporary.writeText(submitted.toJson().toString(2), Charsets.UTF_8)
            Files.move(temporary.toPath(), metadata.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
        _uiState.update { state ->
            val selected = state.draft?.id == draftId
            state.copy(
                draft = if (selected) submitted else state.draft,
                savedDrafts = state.savedDrafts.map { if (it.id == draftId) submitted else it },
                statusMessage = if (selected) "草稿已提交" else state.statusMessage,
            )
        }
    }

    fun close() {
        cancelVoiceMark()
        stopAudition()
        stopTrackRecording()
        onRecordingChanged = null
        auditionEngine?.close()
        auditionEngine = null
    }

    // --- Persistence ---

    private fun save(draft: UgcDraft, scoreJson: JSONObject) {
        val directory = draftDirectory(draft.id)
        Files.createDirectories(directory.toPath())
        File(directory, "score.json")
            .writeText(scoreJson.toString(2), Charsets.UTF_8)
        saveDraftMetadata(draft)
        // Move mark media into the draft directory.
        for (mark in draft.marks) {
            val fileName = mark.mediaFileName ?: continue
            val source = pendingMarkMedia[fileName] ?: continue
            if (source.isFile) {
                source.copyTo(File(directory, fileName), overwrite = true)
            }
        }
    }

    private fun saveDraftMetadata(draft: UgcDraft) {
        File(draftDirectory(draft.id), "draft.json")
            .writeText(draft.toJson().toString(2), Charsets.UTF_8)
    }

    private fun draftDirectory(id: String): File =
        File(File(appContext.filesDir, "ugc"), id)

    private fun templateDirectory(templateId: String): File =
        File(
            File(File(appContext.filesDir, "ctune"), "templates"),
            templateId,
        ).apply { mkdirs() }

    private fun pendingMediaDirectory(): File =
        File(appContext.filesDir, "ugc-pending-media").apply { mkdirs() }

    private fun loadSavedDrafts(): List<UgcDraft> {
        val root = File(appContext.filesDir, "ugc")
        val entries = root.listFiles() ?: return emptyList()
        return entries.mapNotNull { directory ->
            val metadata = File(directory, "draft.json")
            if (!metadata.isFile || !File(directory, "score.json").isFile) return@mapNotNull null
            runCatching {
                UgcDraft.fromJson(JSONObject(metadata.readText(Charsets.UTF_8)))
                    .takeIf { it.id == directory.name && UUID.fromString(it.id).toString() == it.id }
            }.getOrNull()
        }.sortedByDescending { it.createdAtMs }
    }

    private fun setError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    private companion object {
        const val REFERENCE_SPEED_MPS = 1.25
        const val AUDITION_TICK_MS = 250L
    }
}

/** Shared distance formatting for Echo/UGC surfaces. */
internal fun formatMeters(meters: Double): String =
    if (meters >= 1000.0) {
        "%.2f km".format(meters / 1000.0)
    } else {
        "${meters.toInt()} m"
    }
