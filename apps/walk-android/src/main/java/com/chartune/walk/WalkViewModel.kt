package com.chartune.walk

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chartune.walk.LocationTracker.Purpose
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class WalkScreen { DISCOVER, PREPARE, WALKING, FINISHED }
enum class WalkArrivalStatus { UNKNOWN_ENDPOINT, EN_ROUTE, ARRIVED }
enum class WalkFinishResult { COMPLETED, ENDED_EARLY, UNVERIFIED }

data class WalkUiState(
    val screen: WalkScreen = WalkScreen.DISCOVER,
    val region: Region = Region.CN,
    val mapPrivacyConsented: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val catalogue: List<SceneSummary> = emptyList(),
    val catalogueLoading: Boolean = false,
    val preparing: Boolean = false,
    val updateAvailable: Boolean = false,
    val selectedScene: SceneSummary? = null,
    val location: GeoPoint? = null,
    val preparationFix: LocationFix? = null,
    /** Last accepted walk coordinate, retained only for the finished-page Echo action. */
    val finishedLocation: GeoPoint? = null,
    val speedMps: Float = 0f,
    val headingDeg: Float = 0f,
    val weather: WeatherSnapshot? = null,
    val sun: SunState? = null,
    val playback: PlaybackState? = null,
    val peer: PeerState? = null,
    val syncConnected: Boolean = false,
    val roomId: String = "",
    val userId: String = "",
    /** Backend JWT for Echo/UGC; held in memory only. */
    val authToken: String = "",
    val walkStartedAtUtcMs: Long = 0L,
    val walkFinishedAtUtcMs: Long = 0L,
    val walkDurationMs: Long = 0L,
    val walkedDistanceM: Double = 0.0,
    val arrivalStatus: WalkArrivalStatus = WalkArrivalStatus.UNKNOWN_ENDPOINT,
    val finishResult: WalkFinishResult? = null,
    val finishedWalkId: String? = null,
    val finishedTriggerHistory: WalkTriggerHistory? = null,
    val walkPaused: Boolean = false,
    val routeGuidanceEnabled: Boolean = false,
    val isOffRoute: Boolean = false,
    val waitingForFocus: Boolean = false,
    val exportingWav: Boolean = false,
    val exportedWavUri: android.net.Uri? = null,
    val wavExportUnavailableReason: String? = null,
    val walkHistory: List<WalkHistoryEntry> = emptyList(),
    val walkHistoryLoading: Boolean = true,
    val walkHistoryPartial: Boolean = false,
    val walkHistoryError: String? = null,
    val deletingHistoryId: String? = null,
    val failedHistoryDeleteId: String? = null,
    val errorMessage: String? = null,
)

/**
 * Wires the walk together: LocationTracker (WGS-84) -> libctune
 * environment updates, WeatherClient (own backend) -> weather fields,
 * SyncClient peer_state <-> engine peer updates. GCJ-02 never appears
 * here; it is confined to the AMap MapAdapter.
 */
class WalkViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val locationTracker = LocationTracker(appContext)
    private val weatherClient = WeatherClient()
    private val walkHistory = WalkHistory(File(appContext.noBackupFilesDir, "walk-history.json"))
    private val historyMutex = Mutex()
    private val sceneClient = SceneClient(File(appContext.noBackupFilesDir, "packages"))
    private var nearby = emptyList<SceneSummary>()
    private val downloaded = mutableMapOf<String, SceneSummary>()
    private var preparationJob: Job? = null
    private var engine: NativeEngine? = null

    private val syncClient = SyncClient(
        onPeerState = { peer ->
            // SyncClient checks the socket and delivers on main; don't queue again.
            if (!_uiState.value.walkPaused) {
                submitPeer(peer)
                _uiState.update { it.copy(peer = peer) }
            }
        },
        onConnectionChanged = { connected ->
            if (!connected) submitPeer(null)
            _uiState.update { it.copy(syncConnected = connected, peer = if (connected) it.peer else null) }
        },
    )

    /**
     * Echo (record/playback/moderation) and light UGC, wired to the
     * same location feed and engine as the walk. Ducking goes
     * through the engine master gain: 0.12 while recording, 0.35
     * while an Echo plays, 1.0 otherwise (see EchoController).
     */
    val echoController = EchoController(
        context = appContext,
        authTokenProvider = { _uiState.value.authToken },
        userIdProvider = { _uiState.value.userId },
    )

    val ugcViewModel = UGCViewModel(
        context = appContext,
        authTokenProvider = { _uiState.value.authToken },
        engineSampleRate = deviceSampleRate(),
    )

    private val _uiState = MutableStateFlow(
        WalkUiState(hasLocationPermission = locationTracker.hasPermission())
    )
    val uiState: StateFlow<WalkUiState> = _uiState.asStateFlow()

    private var lastFix: LocationFix? = null
    private var finishedLocationElapsedMs: Long? = null
    private var finishedLocationHeadingDeg: Float = 0f
    private var lastGuidanceFixMs: Long? = null
    private var lastWeatherFetchElapsedMs: Long = 0L
    private var lastWeatherPoint: GeoPoint? = null
    private var weatherRequestId = 0L
    private var lastSyncSendElapsedMs: Long? = null
    private var catalogueFetchedFor: GeoPoint? = null
    private var playbackPollJob: Job? = null
    private var walkArrival: WalkArrival? = null
    private var walkStartedElapsedRealtimeMs: Long? = null
    private var resumedAtElapsedMs: Long? = null
    private var authoringActive = false
    private var visible = false
    private var cleared = false
    private var walkSampleRate = 0
    // Main-thread only; export snapshots this log before switching to Dispatchers.IO.
    private val walkEvents = mutableListOf<LoggedBounceEvent>()
    private var walkEventCount = 0
    private var replayEventCount = 0
    private var loggedPeer: PeerState? = null
    private var walkMasterGain = 1.0f
    private var audioFocusRequest: AudioFocusRequest? = null
    private var foregroundSession: WalkForegroundService.Session? = null

    init {
        viewModelScope.launch {
            historyMutex.withLock {
                try {
                    val snapshot = withContext(Dispatchers.IO) { walkHistory.read() }
                    _uiState.update {
                        it.copy(walkHistory = snapshot.records, walkHistoryPartial = !snapshot.complete)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    _uiState.update { it.copy(walkHistoryError = "无法读取本机行走记录") }
                } finally {
                    _uiState.update { it.copy(walkHistoryLoading = false) }
                }
            }
        }
        echoController.onEngineDuck = ::setWalkMasterGain
        ugcViewModel.onRecordingChanged = ::changeTrackRecording
        viewModelScope.launch {
            for (scene in sceneClient.downloadedScenes()) downloaded.putIfAbsent(scene.id, scene)
            publishCatalogue()
        }
    }

    fun onVisibilityChanged(started: Boolean) {
        visible = started
        syncLocation()
    }

    fun setAuthoringActive(active: Boolean) {
        authoringActive = active
        if (!active) ugcViewModel.stopTrackRecording()
        syncLocation()
    }

    fun onLocationPermissionResult(granted: Boolean) {
        syncLocation()
        if (!granted) setError("需要定位权限才能让音乐随你的脚步展开")
    }

    fun setRegion(region: Region) {
        _uiState.update { it.copy(region = region) }
        if (authoringActive || _uiState.value.selectedScene?.isLocalImport == true) return
        lastFix?.takeIf { it.isFreshAt(SystemClock.elapsedRealtime()) }
            ?.let { refreshWeather(it.point, force = true) }
    }

    fun setMapPrivacyConsented(consented: Boolean) {
        _uiState.update { it.copy(mapPrivacyConsented = consented) }
    }

    fun setRoomId(roomId: String) {
        _uiState.update { it.copy(roomId = roomId) }
    }

    fun setUserId(userId: String) {
        _uiState.update { it.copy(userId = userId) }
    }

    fun setAuthToken(token: String) {
        _uiState.update { it.copy(authToken = token) }
    }

    /**
     * Begin an Echo take at the walker's current spot, bound to
     * the selected scene, heading and nearest score node. The UI
     * requests RECORD_AUDIO first; EchoRecorder double-checks.
     */
    fun beginEchoRecording() {
        val state = _uiState.value
        if (state.walkPaused) return
        if (state.screen != WalkScreen.WALKING && state.screen != WalkScreen.FINISHED) return
        val scene = state.selectedScene
        val finishPage = state.screen == WalkScreen.FINISHED
        val fix = lastFix?.takeIf { it.isFreshAt(SystemClock.elapsedRealtime()) }
        val finishedFixFresh = finishedLocationElapsedMs?.let { sampledAt ->
            SystemClock.elapsedRealtime() - sampledAt in 0L..LocationTracker.MAX_FIX_AGE_MS
        } == true
        val point = when {
            finishPage && finishedFixFresh -> state.finishedLocation
            finishPage -> null
            else -> fix?.point
        }
        if (scene?.isLocalImport == true) {
            setError("本地导入作品不支持 Echo 回声")
            return
        }
        if (scene == null || point == null || (!finishPage &&
                (locationTracker.activePurpose != Purpose.WALKING || fix == null))) {
            setError("需要先选一部作品并获得新鲜行走定位，才能留下回声")
            return
        }
        echoController.startRecording(
            EchoController.RecordContext(
                scene = scene,
                point = point,
                headingDeg = (if (finishPage) finishedLocationHeadingDeg
                    else fix?.headingDeg ?: state.headingDeg).toDouble(),
                nodeId = state.playback?.nearestNodeId.orEmpty(),
            )
        )
    }

    fun importLocalPackage(uri: android.net.Uri) {
        if (_uiState.value.screen != WalkScreen.DISCOVER || _uiState.value.preparing) return
        _uiState.update { it.copy(preparing = true, errorMessage = null) }
        preparationJob = viewModelScope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    val work = Files.createTempDirectory(appContext.noBackupFilesDir.toPath(),
                        "chartune-import-").toFile()
                    try {
                        val input = appContext.contentResolver.openInputStream(uri)
                            ?: throw java.io.IOException("无法读取所选文件")
                        val packageFile = File(work, "import.ctune")
                        input.use { source ->
                            packageFile.outputStream().use { target ->
                                val buffer = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    check(total <= (1L shl 30)) { "离线包超过 1 GiB" }
                                    target.write(buffer, 0, count)
                                }
                                check(total > 0) { "所选文件为空" }
                            }
                        }
                        NativeEngine(deviceSampleRate(), 2).use { player ->
                            sceneClient.importLocal(packageFile, work, player)
                        }
                    } finally {
                        work.deleteRecursively()
                    }
                }
                downloaded[imported.id] = imported
                publishCatalogue()
                if (_uiState.value.screen == WalkScreen.DISCOVER) {
                    _uiState.update {
                        it.copy(selectedScene = imported, screen = WalkScreen.PREPARE,
                            updateAvailable = false, errorMessage = null)
                    }
                    syncLocation()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isActive) setError(error.message ?: "本地作品导入失败")
            } finally {
                if (isActive) _uiState.update { it.copy(preparing = false) }
            }
        }
    }

    fun setRouteGuidanceEnabled(enabled: Boolean) {
        _uiState.update { state ->
            if (state.screen != WalkScreen.PREPARE || state.preparing) state
            else state.copy(routeGuidanceEnabled = enabled && state.selectedScene?.canEnableRouteGuidance == true)
        }
    }

    fun selectScene(scene: SceneSummary) {
        if (_uiState.value.preparing) return
        _uiState.update {
            it.copy(selectedScene = scene, screen = WalkScreen.PREPARE, routeGuidanceEnabled = false,
                updateAvailable = hasUpdate(scene), errorMessage = null)
        }
        syncLocation()
    }

    fun backToDiscover() {
        val state = _uiState.value
        if (state.exportingWav || state.deletingHistoryId != null) return
        val returningFromWalk = state.screen == WalkScreen.FINISHED
        if (returningFromWalk) {
            stopPlayback()
            walkEvents.clear()
            finishedLocationElapsedMs = null
            finishedLocationHeadingDeg = 0f
        }
        preparationJob?.cancel()
        preparationJob = null
        leaveRoom()
        echoController.reset()
        _uiState.update {
            it.copy(screen = WalkScreen.DISCOVER, selectedScene = null, finishedWalkId = null,
                routeGuidanceEnabled = false, isOffRoute = false,
                finishedLocation = null, finishedTriggerHistory = null,
                failedHistoryDeleteId = null,
                arrivalStatus = WalkArrivalStatus.UNKNOWN_ENDPOINT, finishResult = null,
                preparing = false, updateAvailable = false, errorMessage = null)
        }
        syncLocation()
    }

    fun refreshCatalogue() {
        if (!visible || authoringActive || _uiState.value.screen != WalkScreen.DISCOVER) return
        if (locationTracker.activePurpose == null) syncLocation()
        val center = lastFix?.point
        if (center == null) {
            setError("等待定位后才能发现附近的作品")
            return
        }
        fetchCatalogue(center)
    }

    /** Join a duo/multiplayer room. [token] is the backend-issued JWT. */
    fun joinRoom(token: String) {
        val state = _uiState.value
        if (state.selectedScene?.isLocalImport == true) {
            setError("本地导入作品仅支持单人离线播放")
            return
        }
        if (state.roomId.isBlank() || state.userId.isBlank()) {
            setError("双人模式需要房间口令和你的用户 ID")
            return
        }
        setAuthToken(token)
        runCatching { syncClient.connect(state.roomId, token) }
            .onFailure { setError("同步连接失败：${it.message}") }
    }

    fun leaveRoom() {
        syncClient.disconnect()
    }

    fun reportMapUnavailable() = setError("无法打开外部地图，请检查是否安装了地图应用或浏览器")

    fun downloadScene() = prepareScene(start = false)
    fun readSelectedPackageGeometry() = prepareScene(start = false, cachedOnly = true)
    fun startWalk(isForeground: () -> Boolean) =
        prepareScene(start = true, isForeground = isForeground)

    private fun prepareScene(
        start: Boolean,
        isForeground: () -> Boolean = { false },
        cachedOnly: Boolean = false,
    ) {
        val state = _uiState.value
        if (state.screen != WalkScreen.PREPARE || state.preparing) return
        val selected = state.selectedScene ?: return
        if (start && !locationTracker.hasPermission()) {
            setError("请先授权定位，再开始行走")
            return
        }
        // A new revision is opt-in. Walking always works with the saved one.
        val scene = if (!start && !cachedOnly && state.updateAvailable) {
            nearby.firstOrNull { it.id == selected.id } ?: return
        } else selected
        _uiState.update { it.copy(preparing = true, errorMessage = null) }
        preparationJob = viewModelScope.launch {
            var candidate: NativeEngine? = null
            var acquiredFocus = false
            try {
                val sampleRate = deviceSampleRate()
                val player = NativeEngine(sampleRate, WALK_CHANNELS)
                candidate = player
                val prepared = sceneClient.prepare(scene, player, cachedOnly)
                val ready = prepared.summary
                downloaded[ready.id] = ready
                publishCatalogue()
                if (start) {
                    if (!isForeground()) {
                        setError("离线包已就绪。回到应用后再次点击出发")
                        return@launch
                    }
                    check(startLocation(Purpose.WALKING)) { "请开启系统定位并授权后再出发" }
                    acquiredFocus = requestAudioFocus()
                    check(acquiredFocus) { "无法取得音频焦点，请稍后重试" }
                    val result = player.start()
                    check(result == NativeEngine.CTUNE_OK) { "音频引擎启动失败（$result）" }
                    val startedElapsedMs = SystemClock.elapsedRealtime()
                    val startedUtcMs = System.currentTimeMillis()
                    startWalkService(ready.title)
                    engine = player
                    candidate = null
                    walkMasterGain = 1.0f
                    walkArrival = prepared.arrivalRoute?.let { WalkArrival(it, startedElapsedMs) }
                    walkStartedElapsedRealtimeMs = startedElapsedMs
                    resumedAtElapsedMs = startedElapsedMs
                    walkSampleRate = sampleRate
                    walkEvents.clear()
                    walkEventCount = 0
                    replayEventCount = 0
                    loggedPeer = null

                    finishedLocationElapsedMs = null
                    _uiState.update {
                        it.copy(screen = WalkScreen.WALKING, selectedScene = ready, playback = null,
                            location = null, preparationFix = null, finishedLocation = null,
                            finishedTriggerHistory = null,
                            headingDeg = 0f, speedMps = -1f,
                            walkStartedAtUtcMs = startedUtcMs,
                            walkFinishedAtUtcMs = 0L, walkDurationMs = 0L, walkedDistanceM = 0.0,
                            arrivalStatus = if (walkArrival != null) WalkArrivalStatus.EN_ROUTE
                                else WalkArrivalStatus.UNKNOWN_ENDPOINT,
                            finishResult = null, walkPaused = false, exportingWav = false, exportedWavUri = null,
                            wavExportUnavailableReason = null)
                    }
                    if (!ready.isLocalImport) {
                        submitPeer(_uiState.value.peer)
                        echoController.beginWalk(ready, null)
                    }
                    startPlaybackPolling(player)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isActive) setError(error.message ?: "作品加载失败")
            } finally {
                if (acquiredFocus && candidate != null) abandonAudioFocus()
                candidate?.close()
                if (start && candidate != null && isActive) syncLocation()
                if (isActive) _uiState.update { it.copy(preparing = false) }
            }
        }
    }

    private fun startWalkService(title: String) {
        val session = WalkForegroundService.Session(appContext, title, ::pauseWalk, ::resumeWalk) {
            foregroundSession = null
            pauseWalk()
            setError("无法启用后台行走，已暂停。请检查定位权限后重试")
        }
        session.start()
        foregroundSession = session
    }

    fun pauseWalk() = pauseWalk(allowFocusResume = false)

    private fun pauseWalk(allowFocusResume: Boolean) {
        val state = _uiState.value
        if (state.screen != WalkScreen.WALKING || walkStartedElapsedRealtimeMs == null) return
        if (state.walkPaused) {
            if (!allowFocusResume && state.waitingForFocus) keepPaused()
            return
        }
        val player = engine ?: return
        player.pause()
        lastGuidanceFixMs = null // ctune_pause clears the native detector and pending cue.
        if (!allowFocusResume) abandonAudioFocus()
        recordBounceEvent(walkOffsetMs(), WalkBounceEvent.Pause)
        playbackPollJob?.cancel()
        syncClient.setPeerDeliveryPaused(true)
        loggedPeer = null // ctune_pause already cleared the peer.
        locationTracker.stop()
        lastFix = null
        lastWeatherPoint = null // Refetch on the first fresh fix.
        weatherRequestId++
        _uiState.update {
            it.copy(walkPaused = true, isOffRoute = false, waitingForFocus = allowFocusResume, peer = null, location = null)
        }
        echoController.setWalkPaused(true)
        foregroundSession?.update(paused = true, waiting = allowFocusResume)
    }

    private fun keepPaused() {
        abandonAudioFocus()
        _uiState.update { it.copy(waitingForFocus = false) }
        foregroundSession?.update(paused = true, waiting = false)
    }

    fun resumeWalk() = resumePlayback(focusRegained = false)

    private fun resumePlayback(focusRegained: Boolean) {
        val state = _uiState.value
        if (state.screen != WalkScreen.WALKING || !state.walkPaused || state.waitingForFocus != focusRegained) return
        val started = walkStartedElapsedRealtimeMs ?: return
        val player = engine ?: return
        if (!startLocation(Purpose.WALKING)) {
            keepPaused()
            setError("请开启系统定位并授权后再继续行走")
            return
        }
        if (!focusRegained && !requestAudioFocus()) {
            keepPaused()
            locationTracker.stop()
            setError("无法取得音频焦点，请稍后重试")
            return
        }
        if (foregroundSession == null) {
            try {
                startWalkService(state.selectedScene?.title ?: "径音 · 行走")
            } catch (_: RuntimeException) {
                locationTracker.stop()
                keepPaused()
                setError("无法启动后台行走，请回到应用后再试")
                return
            }
        }
        if (player.start() != NativeEngine.CTUNE_OK) {
            keepPaused()
            locationTracker.stop()
            setError("音频恢复失败，请稍后重试或结束行走")
            return
        }
        val now = SystemClock.elapsedRealtime()
        recordBounceEvent(now - started, WalkBounceEvent.Resume)
        resumedAtElapsedMs = now
        syncClient.setPeerDeliveryPaused(false)
        walkArrival?.resetAfterPause()
        echoController.setWalkPaused(false)
        _uiState.update { it.copy(walkPaused = false, waitingForFocus = false, errorMessage = null) }
        foregroundSession?.update(paused = false, waiting = false)
        startPlaybackPolling(player)
    }

    fun finishWalk() {
        val state = _uiState.value
        if (state.screen != WalkScreen.WALKING) return
        val result = when (state.arrivalStatus) {
            WalkArrivalStatus.ARRIVED -> WalkFinishResult.COMPLETED
            WalkArrivalStatus.EN_ROUTE -> WalkFinishResult.ENDED_EARLY
            WalkArrivalStatus.UNKNOWN_ENDPOINT -> WalkFinishResult.UNVERIFIED
        }
        val startedElapsedMs = walkStartedElapsedRealtimeMs ?: return
        // History and bounce share a single elapsed timeline, including paused silence.
        val durationMs = SystemClock.elapsedRealtime() - startedElapsedMs
        val finishedUtcMs = System.currentTimeMillis()
        val finishedFix = lastFix?.takeIf { it.isFreshAt(SystemClock.elapsedRealtime()) }
        val finalLocation = finishedFix?.point
        finishedLocationElapsedMs = finishedFix?.elapsedRealtimeMs
        finishedLocationHeadingDeg = finishedFix?.headingDeg ?: 0f
        // Disconnect while logging is still active; then freeze before
        // returning to the main loop, where Echo's fade can finish later.
        echoController.endWalk()
        // The Echo fade may finish after this method returns. Restore the
        // engine synchronously while the walk log is still open.
        setWalkMasterGain(1.0f)
        val triggerHistory = stopPlayback(closeEngine = false)
        locationTracker.stop()
        lastFix = null
        lastWeatherPoint = null
        weatherRequestId++
        walkStartedElapsedRealtimeMs = null
        val summary = WalkHistoryEntry(
            id = UUID.randomUUID().toString(),
            startedAtUtcMs = state.walkStartedAtUtcMs,
            finishedAtUtcMs = finishedUtcMs,
            durationMs = durationMs,
            sceneTitle = state.selectedScene?.title.orEmpty(),
            sceneId = state.selectedScene?.id.orEmpty(),
            distanceM = state.walkedDistanceM.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            result = result,
            eventCount = walkEventCount,
            replayEventCount = replayEventCount,
            triggerHistory = triggerHistory,
        )
        val unavailableReason = wavExportUnavailableReason(durationMs)
        _uiState.update {
            it.copy(screen = WalkScreen.FINISHED, routeGuidanceEnabled = false, isOffRoute = false,
                walkPaused = false, waitingForFocus = false, location = null,
                finishedLocation = finalLocation,
                finishResult = result, finishedWalkId = summary.id, finishedTriggerHistory = triggerHistory,
                walkFinishedAtUtcMs = summary.finishedAtUtcMs, walkDurationMs = durationMs,
                walkedDistanceM = summary.distanceM, wavExportUnavailableReason = unavailableReason)
        }
        updateHistory(HistoryChange.SAVE, summary.id) { walkHistory.save(summary) }
    }

    fun exportWalkWav() {
        val state = _uiState.value
        val player = engine ?: return
        val walkId = state.finishedWalkId ?: return
        if (state.screen != WalkScreen.FINISHED || state.exportingWav || state.wavExportUnavailableReason != null) return
        val duration = wavRenderDurationMs(state.walkDurationMs)
        val events = walkEvents.toList()
        _uiState.update { it.copy(exportingWav = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val uri = withContext(Dispatchers.IO + NonCancellable) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, "chartune-walk-${state.walkStartedAtUtcMs}.wav")
                        put(android.provider.MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                            put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, "Music/chartune")
                            put(android.provider.MediaStore.Audio.Media.IS_PENDING, 1)
                        }
                    }
                    val collection = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    val target = appContext.contentResolver.insert(collection, values)
                        ?: throw java.io.IOException("无法创建 WAV 文件")
                    val path = File(appContext.cacheDir, "walk-export-${state.walkStartedAtUtcMs}.wav")
                    try {
                        val result = player.bounceToWav(path.absolutePath, duration, events)
                        check(result == NativeEngine.CTUNE_OK) { "WAV 生成失败（$result）" }
                        appContext.contentResolver.openOutputStream(target, "w")?.use { output ->
                            path.inputStream().use { it.copyTo(output) }
                        } ?: throw java.io.IOException("无法写入 WAV")
                        path.delete()
                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                            val updated = appContext.contentResolver.update(target, android.content.ContentValues().apply {
                                put(android.provider.MediaStore.Audio.Media.IS_PENDING, 0)
                            }, null, null)
                            check(updated == 1) { "无法发布 WAV" }
                        }
                        target
                    } catch (error: Exception) {
                        path.delete()
                        runCatching { appContext.contentResolver.delete(target, null, null) }
                        throw error
                    }
                }
                _uiState.update { it.copy(exportedWavUri = uri) }
                updateHistory(HistoryChange.EXPORT, walkId) {
                    walkHistory.markExported(walkId, uri.toString())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setError(error.message ?: "WAV 导出失败")
            } finally {
                _uiState.update { it.copy(exportingWav = false) }
            }
        }
    }

    // Native bounce does not apply an event at the exclusive end of the WAV.
    // Include the last event's millisecond if it shares the finish timestamp.
    private fun wavRenderDurationMs(durationMs: Long): Long =
        maxOf(1L, durationMs, (walkEvents.lastOrNull()?.offsetMs ?: -1L) + 1L)

    private fun wavExportUnavailableReason(durationMs: Long): String? {
        val reasons = mutableListOf<String>()
        val renderDurationMs = wavRenderDurationMs(durationMs)
        if (durationMs > MAX_BOUNCE_DURATION_MS) {
            reasons.add("行走超过 30 分钟")
        } else if (renderDurationMs > MAX_BOUNCE_DURATION_MS) {
            reasons.add("最后一条重放事件位于 30 分钟导出上限，无法完整重放")
        }
        if (renderDurationMs <= MAX_BOUNCE_DURATION_MS) {
            val totalFrames = wavFrameAt(renderDurationMs)
            // Native writes 16-bit PCM with a 36-byte RIFF size overhead.
            if (totalFrames * WALK_CHANNELS * 2L > MAX_RIFF_DATA_BYTES) {
                reasons.add("WAV 文件会超过 RIFF 4 GiB 容量上限")
            }
            if (totalFrames == 0L || walkEvents.lastOrNull()?.let { wavFrameAt(it.offsetMs) >= totalFrames } == true) {
                reasons.add("以当前采样率无法为最后的行走时间或重放事件生成音频帧")
            }
        }
        if (replayEventCount > MAX_BOUNCE_EVENTS) {
            reasons.add("重放事件超过 $MAX_BOUNCE_EVENTS 条")
        } else if (hasEnvironmentFrameOverflow()) {
            reasons.add("同一音频帧的环境事件超过引擎重放容量（$BOUNCE_ENV_QUEUE_CAPACITY 条）")
        } else if (hasPeerFrameOverflow()) {
            reasons.add("同一音频帧的同伴事件超过引擎重放容量（$BOUNCE_ENV_QUEUE_CAPACITY 条）")
        }
        return if (reasons.isEmpty()) null else "无法导出完整 WAV：${reasons.joinToString("；")}。"
    }

    private fun hasEnvironmentFrameOverflow(): Boolean = hasFrameOverflow { it is WalkBounceEvent.Environment }

    // clearPeer is a generation increment, not an item in the native peer ring buffer.
    private fun hasPeerFrameOverflow(): Boolean = hasFrameOverflow { it is WalkBounceEvent.Peer }

    private fun hasFrameOverflow(include: (WalkBounceEvent) -> Boolean): Boolean {
        var frame = -1L
        var eventsInFrame = 0
        for (logged in walkEvents) {
            if (!include(logged.event)) continue
            val nextFrame = wavFrameAt(logged.offsetMs)
            if (nextFrame != frame) {
                frame = nextFrame
                eventsInFrame = 0
            }
            if (++eventsInFrame > BOUNCE_ENV_QUEUE_CAPACITY) return true
        }
        return false
    }

    private fun wavFrameAt(offsetMs: Long): Long = offsetMs * walkSampleRate / 1_000L

    fun deleteHistoryEntry(id: String) {
        val state = _uiState.value
        if (state.screen != WalkScreen.FINISHED || state.deletingHistoryId != null ||
            state.walkHistoryPartial || state.walkHistory.none { it.id == id }) return

        // Keep the finished session, replay events and share URI independent of its history row.
        _uiState.update { it.copy(deletingHistoryId = id, failedHistoryDeleteId = null) }
        updateHistory(HistoryChange.DELETE, id) { walkHistory.delete(id) }
    }

    private enum class HistoryChange { SAVE, EXPORT, DELETE }

    private fun updateHistory(
        change: HistoryChange,
        id: String,
        write: () -> List<WalkHistoryEntry>,
    ) {
        viewModelScope.launch {
            historyMutex.withLock {
                try {
                    val records = withContext(Dispatchers.IO + NonCancellable) { write() }
                    _uiState.update { state ->
                        // Deleting another row or skipping a missing export target
                        // must not hide a failure to save the current walk.
                        val clearError = when (change) {
                            HistoryChange.SAVE -> true
                            HistoryChange.EXPORT -> records.any { it.id == id }
                            HistoryChange.DELETE -> id == state.finishedWalkId
                        }
                        state.copy(walkHistory = records, walkHistoryPartial = false,
                            walkHistoryError = if (clearError) null else state.walkHistoryError)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    _uiState.update { state ->
                        when (change) {
                            HistoryChange.SAVE -> state.copy(walkHistoryError = "未能保存本次行走记录")
                            HistoryChange.EXPORT -> state.copy(walkHistoryError = "WAV 已导出，但未能更新本机行走记录")
                            HistoryChange.DELETE -> state.copy(failedHistoryDeleteId = id)
                        }
                    }
                } finally {
                    if (change == HistoryChange.DELETE) _uiState.update { it.copy(deletingHistoryId = null) }
                }
            }
        }
    }

    private fun stopPlayback(closeEngine: Boolean = true): WalkTriggerHistory? {
        abandonAudioFocus()
        walkArrival = null
        leaveRoom()
        playbackPollJob?.cancel()
        playbackPollJob = null
        lastGuidanceFixMs = null
        // Only finish keeps the engine for export. Snapshot before a bounce
        // can reset the scheduler, including when the walk was already paused.
        val triggers = if (closeEngine) {
            engine?.stop()
            engine?.close()
            engine = null
            null
        } else engine?.stopAndReadTriggerHistory()
        foregroundSession?.close()
        foregroundSession = null
        return triggers
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        cleared = true
        visible = false
        ugcViewModel.onRecordingChanged = null
        locationTracker.stop()
        preparationJob?.cancel()
        stopPlayback()
        echoController.reset()
        ugcViewModel.close()
        super.onCleared()
    }

    private fun requestAudioFocus(): Boolean {
        // One listener per grant: a queued callback from an abandoned request
        // must not pause a new walk or resume a later interruption.
        lateinit var request: AudioFocusRequest
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            if (audioFocusRequest === request) {
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> pauseWalk(allowFocusResume = true)
                    AudioManager.AUDIOFOCUS_LOSS -> pauseWalk()
                    AudioManager.AUDIOFOCUS_GAIN -> resumePlayback(focusRegained = true)
                }
            }
        }
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setOnAudioFocusChangeListener(listener)
            .setWillPauseWhenDucked(true)
            .build()
        if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        audioFocusRequest = request
        return true
    }

    private fun abandonAudioFocus() {
        val request = audioFocusRequest ?: return
        audioFocusRequest = null
        audioManager.abandonAudioFocusRequest(request)
    }

    private fun changeTrackRecording(recording: Boolean): Boolean {
        if (!recording) {
            foregroundSession?.takeIf { it.recording }?.let {
                it.close()
                foregroundSession = null
            }
            syncLocation()
            return true
        }
        val state = _uiState.value
        if (!visible || !authoringActive || state.screen != WalkScreen.DISCOVER ||
            state.preparing || foregroundSession != null || !locationTracker.hasPrecisePermission()
        ) return false
        if (startLocation(Purpose.RECORDING)) {
            val session = WalkForegroundService.Session(
                appContext, "径音 · 创作录轨", ugcViewModel::stopTrackRecording, resume = null,
                onStarted = ugcViewModel::recordingServiceReady,
            ) {
                foregroundSession = null
                ugcViewModel.recordingServiceFailed()
            }
            try {
                session.start()
                foregroundSession = session
                return true
            } catch (_: RuntimeException) {
                // The OS may reject an FGS launch during a foreground transition.
            }
        }
        syncLocation()
        return false
    }

    private fun syncLocation() {
        if (cleared) return
        val state = _uiState.value
        val granted = locationTracker.hasPermission()
        _uiState.update { it.copy(hasLocationPermission = granted) }
        val recording = ugcViewModel.uiState.value.isRecordingTrack
        if (recording && !locationTracker.hasPrecisePermission()) {
            ugcViewModel.stopTrackRecording()
            ugcViewModel.recordingPermissionDenied()
            return
        }
        if (!granted && state.screen == WalkScreen.WALKING) pauseWalk()
        val purpose = when {
            !granted || state.walkPaused || state.screen == WalkScreen.FINISHED -> null
            state.screen == WalkScreen.WALKING -> Purpose.WALKING
            recording -> Purpose.RECORDING
            !visible -> null
            state.screen == WalkScreen.PREPARE -> Purpose.PREPARATION
            authoringActive -> Purpose.AUTHORING
            else -> Purpose.DISCOVERY
        }
        if (locationTracker.activePurpose == purpose) return
        if (purpose != null) startLocation(purpose) else {
            locationTracker.stop()
            clearLocation()
        }
    }

    private fun clearLocation() {
        lastFix = null
        lastWeatherPoint = null
        weatherRequestId++
        ugcViewModel.clearLocation()
        _uiState.update {
            it.copy(location = null, preparationFix = null, speedMps = -1f, headingDeg = 0f, weather = null)
        }
    }

    private fun startLocation(purpose: Purpose): Boolean {
        clearLocation()
        val started = locationTracker.start(purpose, ::onLocationFix)
        _uiState.update { it.copy(hasLocationPermission = locationTracker.hasPermission()) }
        return started
    }

    private fun LocationFix.isFreshAt(now: Long): Boolean {
        val sampledAt = elapsedRealtimeMs ?: return false
        return now - sampledAt in 0L..LocationTracker.MAX_FIX_AGE_MS
    }

    private fun onLocationFix(fix: LocationFix) {
        val state = _uiState.value
        if (state.walkPaused || state.screen == WalkScreen.FINISHED) return
        if (fix.elapsedRealtimeMs == null) {
            _uiState.update { it.copy(location = fix.point) }
            return
        }
        if (locationTracker.activePurpose == Purpose.RECORDING && foregroundSession?.foreground != true) return
        if (locationTracker.activePurpose == Purpose.AUTHORING || locationTracker.activePurpose == Purpose.RECORDING) {
            ugcViewModel.onLocationFix(fix)
            _uiState.update { it.copy(location = fix.point) }
            return // Authoring coordinates never feed discovery, weather, peers or the walk.
        }
        // Filter by sample time, not delivery time. Cached fixes have no capture clock.
        val resumed = resumedAtElapsedMs
        if (state.screen == WalkScreen.WALKING) {
            if (!fix.isFreshAt(SystemClock.elapsedRealtime())) return
            if (resumed != null && fix.elapsedRealtimeMs <= resumed) return
        }
        val previous = lastFix
        lastFix = fix
        val gapMs = previous?.elapsedRealtimeMs?.let { fix.elapsedRealtimeMs - it }
        val walkedDelta = if (state.screen == WalkScreen.WALKING && previous != null &&
            gapMs != null && gapMs in 1L..LocationTracker.MAX_FIX_AGE_MS
        ) {
            val step = GeoMath.haversineMeters(previous.point, fix.point)
            step.takeIf { it.isFinite() && it <= 10 + 6.0 * gapMs / 1_000 } ?: 0.0
        } else {
            0.0
        }
        val arrived = state.screen == WalkScreen.WALKING &&
            walkArrival?.onFix(fix, SystemClock.elapsedRealtime()) == true
        // Only real walking samples reach guidance, not weather resubmissions.
        val offRoute = when {
            !state.routeGuidanceEnabled || state.screen != WalkScreen.WALKING -> false
            arrived || state.arrivalStatus == WalkArrivalStatus.ARRIVED -> {
                if (lastGuidanceFixMs != null) engine?.clearRouteGuidance()
                lastGuidanceFixMs = null
                false
            }
            else -> submitRouteGuidance(fix)
        }
        val preparationFix = fix.takeIf {
            state.screen == WalkScreen.PREPARE && locationTracker.activePurpose == Purpose.PREPARATION &&
                it.accuracyM in 0f..65f && it.isFreshAt(SystemClock.elapsedRealtime())
        }
        _uiState.update {
            it.copy(
                location = fix.point,
                preparationFix = preparationFix,
                isOffRoute = offRoute,
                speedMps = fix.speedMps,
                headingDeg = fix.headingDeg,
                walkedDistanceM = it.walkedDistanceM + walkedDelta,
                arrivalStatus = if (arrived) WalkArrivalStatus.ARRIVED else it.arrivalStatus,
            )
        }
        submitEnvironment(fix)
        if (state.screen == WalkScreen.WALKING && state.selectedScene?.isLocalImport != true) {
            echoController.updateProximity(fix.point)
        }
        if (state.selectedScene?.isLocalImport != true) {
            maybeSendPeerState(fix)
            refreshWeather(fix.point, force = false)
        }
        if (locationTracker.activePurpose == Purpose.DISCOVERY && catalogueFetchedFor == null) {
            fetchCatalogue(fix.point)
        }
    }

    private fun submitRouteGuidance(fix: LocationFix): Boolean {
        val captured = fix.elapsedRealtimeMs ?: return false
        val started = walkStartedElapsedRealtimeMs ?: return false
        if (locationTracker.activePurpose != Purpose.WALKING || !locationTracker.hasPermission() ||
            SystemClock.elapsedRealtime() - captured !in 0L..GUIDANCE_MAX_AGE_MS ||
            captured <= (lastGuidanceFixMs ?: started)
        ) return false
        lastGuidanceFixMs = captured
        return engine?.updateRouteGuidance(fix, captured - started) == 1
    }

    private fun submitEnvironment(fix: LocationFix) {
        val ui = _uiState.value
        if (ui.screen != WalkScreen.WALKING || ui.walkPaused) return
        val player = engine ?: return
        val startedElapsedMs = walkStartedElapsedRealtimeMs ?: return
        // Delayed weather callbacks must not resubmit an old GPS measurement.
        if (!fix.isFreshAt(SystemClock.elapsedRealtime())) return
        val weather = ui.weather
        val state = EnvState(
            latWgs84 = fix.point.latWgs84,
            lngWgs84 = fix.point.lngWgs84,
            timestampUtcMs = fix.timestampUtcMs, // SunCalc input, not a replay clock.
            weatherCode = weather?.weatherCode ?: WeatherCode.UNKNOWN,
            temperatureC = weather?.temperatureC ?: 0f,
            windSpeedMps = weather?.windSpeedMps ?: 0f,
            speedMps = fix.speedMps,
            headingDeg = fix.courseDeg,
        )
        val offsetMs = SystemClock.elapsedRealtime() - startedElapsedMs
        player.updateEnvironment(state)
        walkEventCount++
        recordBounceEvent(offsetMs, WalkBounceEvent.Environment(state))
    }

    private fun submitPeer(peer: PeerState?) {
        val current = _uiState.value
        if (current.screen != WalkScreen.WALKING || current.walkPaused || walkStartedElapsedRealtimeMs == null) return
        val player = engine ?: return
        if (peer == null) {
            if (loggedPeer == null) return
            player.clearPeer()
            loggedPeer = null
            recordBounceEvent(walkOffsetMs(), WalkBounceEvent.ClearPeer)
        } else {
            player.updatePeer(peer.latWgs84, peer.lngWgs84, peer.timestampMs)
            loggedPeer = peer
            recordBounceEvent(walkOffsetMs(), WalkBounceEvent.Peer(
                peer.latWgs84, peer.lngWgs84, peer.timestampMs,
            ))
        }
    }

    private fun setWalkMasterGain(gain: Float) {
        if (_uiState.value.screen != WalkScreen.WALKING || walkStartedElapsedRealtimeMs == null ||
            !gain.isFinite() || gain < 0f || gain == walkMasterGain) return
        val player = engine ?: return
        player.setMasterGain(gain)
        walkMasterGain = gain
        recordBounceEvent(walkOffsetMs(), WalkBounceEvent.MasterGain(gain))
    }

    private fun walkOffsetMs(): Long =
        (SystemClock.elapsedRealtime() - (walkStartedElapsedRealtimeMs ?: SystemClock.elapsedRealtime()))
            .coerceAtLeast(0L)

    private fun recordBounceEvent(offsetMs: Long, event: WalkBounceEvent) {
        replayEventCount++
        if (walkEvents.size < MAX_BOUNCE_EVENTS) {
            // Appending preserves same-offset submission order.
            walkEvents.add(LoggedBounceEvent(maxOf(offsetMs, walkEvents.lastOrNull()?.offsetMs ?: 0L), event))
        }
    }

    private fun maybeSendPeerState(fix: LocationFix) {
        val state = _uiState.value
        if (!state.syncConnected || state.userId.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        if (lastSyncSendElapsedMs?.let { now - it < SYNC_SEND_INTERVAL_MS } == true) return
        lastSyncSendElapsedMs = now
        syncClient.sendPeerState(
            PeerState(
                userId = state.userId,
                latWgs84 = fix.point.latWgs84,
                lngWgs84 = fix.point.lngWgs84,
                headingDeg = fix.headingDeg.toDouble(),
                timestampMs = fix.timestampUtcMs,
            )
        )
    }

    private fun refreshWeather(point: GeoPoint, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val movedFar = lastWeatherPoint?.let {
            GeoMath.haversineMeters(it, point) > WEATHER_REFETCH_DISTANCE_M
        } ?: true
        if (!force && !movedFar && now - lastWeatherFetchElapsedMs < WEATHER_REFETCH_INTERVAL_MS) {
            return
        }
        lastWeatherFetchElapsedMs = now
        lastWeatherPoint = point
        val requestId = ++weatherRequestId
        val region = _uiState.value.region
        viewModelScope.launch {
            runCatching { weatherClient.fetchWeather(point, region) }
                .onSuccess { snapshot ->
                    val current = _uiState.value
                    if (current.walkPaused || current.selectedScene?.isLocalImport == true ||
                        requestId != weatherRequestId) return@onSuccess
                    _uiState.update { it.copy(weather = snapshot) }
                    lastFix?.let(::submitEnvironment)
                }
                .onFailure {
                    // Weather is an enhancement layer; keep walking with
                    // the last known snapshot instead of surfacing noise.
                }
        }
    }

    private fun fetchCatalogue(center: GeoPoint) {
        if (_uiState.value.catalogueLoading) return
        catalogueFetchedFor = center
        _uiState.update { it.copy(catalogueLoading = true) }
        viewModelScope.launch {
            try {
                nearby = sceneClient.fetchNearbyScenes(center)
                publishCatalogue()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setError(if (downloaded.isEmpty()) "附近作品加载失败：${error.message}" else "网络不可用，可播放已下载作品")
            } finally {
                _uiState.update { it.copy(catalogueLoading = false) }
            }
        }
    }

    private fun hasUpdate(scene: SceneSummary): Boolean = scene.downloaded && nearby.any {
        it.id == scene.id && (it.updatedAtMs > scene.updatedAtMs ||
            (it.updatedAtMs == scene.updatedAtMs && it.packageObjectKey != scene.packageObjectKey))
    }

    private fun publishCatalogue() {
        val scenes = (downloaded.values + nearby).distinctBy { it.id }
        _uiState.update { state ->
            val selected = state.selectedScene?.let { downloaded[it.id] ?: it }
            state.copy(catalogue = scenes, selectedScene = selected,
                routeGuidanceEnabled = state.routeGuidanceEnabled && selected?.canEnableRouteGuidance == true,
                updateAvailable = selected?.let(::hasUpdate) ?: false)
        }
    }

    private fun startPlaybackPolling(player: NativeEngine) {
        playbackPollJob?.cancel()
        playbackPollJob = viewModelScope.launch {
            while (isActive) {
                val captured = lastGuidanceFixMs
                if (captured != null && (SystemClock.elapsedRealtime() - captured > GUIDANCE_MAX_AGE_MS ||
                        !locationTracker.hasPermission())) {
                    player.clearRouteGuidance()
                    lastGuidanceFixMs = null
                }
                _uiState.update {
                    it.copy(playback = player.playbackState(), sun = player.sunState(),
                        isOffRoute = it.isOffRoute && lastGuidanceFixMs != null)
                }
                delay(PLAYBACK_POLL_INTERVAL_MS)
            }
        }
    }

    private fun deviceSampleRate(): Int {
        val audioManager =
            appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val rate = audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
        return rate?.takeIf { it > 0 } ?: 48_000
    }

    private fun setError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    private companion object {
        const val SYNC_SEND_INTERVAL_MS = 1_000L
        const val WEATHER_REFETCH_INTERVAL_MS = 15 * 60 * 1_000L
        const val WEATHER_REFETCH_DISTANCE_M = 1_000.0
        const val PLAYBACK_POLL_INTERVAL_MS = 500L
        const val GUIDANCE_MAX_AGE_MS = 10_000L
        const val MAX_BOUNCE_EVENTS = NativeEngine.MAX_BOUNCE_EVENTS
        // Matches Scheduler::env_queue_: bounce submits a whole frame's events before rendering it.
        const val BOUNCE_ENV_QUEUE_CAPACITY = 64
        const val MAX_BOUNCE_DURATION_MS = 30L * 60 * 1000
        const val WALK_CHANNELS = 2
        const val MAX_RIFF_DATA_BYTES = 0xFFFF_FFFFL - 36L
    }
}
