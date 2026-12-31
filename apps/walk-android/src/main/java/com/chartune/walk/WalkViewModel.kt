package com.chartune.walk

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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
    val walkedDistanceM: Double = 0.0,
    val arrivalStatus: WalkArrivalStatus = WalkArrivalStatus.UNKNOWN_ENDPOINT,
    val finishResult: WalkFinishResult? = null,
    val exportingWav: Boolean = false,
    val exportedWavUri: android.net.Uri? = null,
    val walkHistory: List<WalkHistoryEntry> = emptyList(),
    val walkHistoryLoading: Boolean = true,
    val walkHistoryError: String? = null,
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
    private val locationTracker = LocationTracker(appContext)
    private val weatherClient = WeatherClient()
    private val walkHistory = WalkHistory(File(appContext.noBackupFilesDir, "walk-history.json"))
    private val historyMutex = Mutex()
    private var finishedWalk: WalkHistoryEntry? = null
    private val sceneClient = SceneClient(File(appContext.noBackupFilesDir, "packages"))
    private var nearby = emptyList<SceneSummary>()
    private val downloaded = mutableMapOf<String, SceneSummary>()
    private var preparationJob: Job? = null
    private var engine: NativeEngine? = null

    private val syncClient = SyncClient(
        onPeerState = { peer ->
            // SyncClient checks the socket and delivers on main; don't queue again.
            if (peer == null) engine?.clearPeer()
            else engine?.updatePeer(peer.latWgs84, peer.lngWgs84, peer.timestampMs)
            _uiState.update { it.copy(peer = peer) }
        },
        onConnectionChanged = { connected ->
            if (!connected) engine?.clearPeer()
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
    private var lastWeatherFetchUtcMs: Long = 0L
    private var lastWeatherPoint: GeoPoint? = null
    private var lastSyncSendUtcMs: Long = 0L
    private var catalogueFetchedFor: GeoPoint? = null
    private var playbackPollJob: Job? = null
    private var walkArrival: WalkArrival? = null
    private data class LoggedEnvironment(val offsetMs: Long, val state: EnvState)
    private val walkEvents = mutableListOf<LoggedEnvironment>()

    init {
        viewModelScope.launch {
            historyMutex.withLock {
                try {
                    val records = withContext(Dispatchers.IO) { walkHistory.read() }
                    _uiState.update { it.copy(walkHistory = records) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    _uiState.update { it.copy(walkHistoryError = "无法读取本机行走记录") }
                } finally {
                    _uiState.update { it.copy(walkHistoryLoading = false) }
                }
            }
        }
        echoController.onEngineDuck = { gain -> engine?.setMasterGain(gain) }
        viewModelScope.launch {
            for (scene in sceneClient.downloadedScenes()) downloaded.putIfAbsent(scene.id, scene)
            publishCatalogue()
        }
        if (locationTracker.hasPermission()) startLocation()
    }

    fun onLocationPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(hasLocationPermission = granted) }
        if (granted) {
            startLocation()
        } else {
            setError("需要定位权限才能让音乐随你的脚步展开")
        }
    }

    fun setRegion(region: Region) {
        _uiState.update { it.copy(region = region) }
        lastFix?.let { refreshWeather(it.point, force = true) }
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
        val scene = state.selectedScene
        val point = state.location
        if (scene?.isLocalImport == true) {
            setError("本地导入作品不支持 Echo 回声")
            return
        }
        if (scene == null || point == null) {
            setError("需要先选一部作品并获得定位，才能留下回声")
            return
        }
        echoController.startRecording(
            EchoController.RecordContext(
                scene = scene,
                point = point,
                headingDeg = state.headingDeg.toDouble(),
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

    fun selectScene(scene: SceneSummary) {
        if (_uiState.value.preparing) return
        _uiState.update {
            it.copy(selectedScene = scene, screen = WalkScreen.PREPARE,
                updateAvailable = hasUpdate(scene), errorMessage = null)
        }
    }

    fun backToDiscover() {
        if (_uiState.value.exportingWav) return
        if (_uiState.value.screen == WalkScreen.FINISHED) {
            stopPlayback()
            finishedWalk = null
            synchronized(walkEvents) { walkEvents.clear() }
        }
        preparationJob?.cancel()
        preparationJob = null
        leaveRoom()
        echoController.reset()
        _uiState.update {
            it.copy(screen = WalkScreen.DISCOVER, selectedScene = null,
                arrivalStatus = WalkArrivalStatus.UNKNOWN_ENDPOINT, finishResult = null,
                preparing = false, updateAvailable = false, errorMessage = null)
        }
    }

    fun refreshCatalogue() {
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

    fun downloadScene() = prepareScene(start = false)
    fun startWalk(isForeground: () -> Boolean) =
        prepareScene(start = true, isForeground = isForeground)

    private fun prepareScene(start: Boolean, isForeground: () -> Boolean = { false }) {
        val state = _uiState.value
        if (state.screen != WalkScreen.PREPARE || state.preparing) return
        val selected = state.selectedScene ?: return
        if (start && !locationTracker.hasPermission()) {
            setError("请先授权定位，再开始行走")
            return
        }
        // A new revision is opt-in. Walking always works with the saved one.
        val scene = if (!start && state.updateAvailable) {
            nearby.firstOrNull { it.id == selected.id } ?: return
        } else selected
        _uiState.update { it.copy(preparing = true, errorMessage = null) }
        preparationJob = viewModelScope.launch {
            var candidate: NativeEngine? = null
            try {
                val player = NativeEngine(deviceSampleRate(), 2)
                candidate = player
                val prepared = sceneClient.prepare(scene, player)
                val ready = prepared.summary
                downloaded[ready.id] = ready
                publishCatalogue()
                if (start) {
                    if (!isForeground()) {
                        setError("离线包已就绪。回到应用后再次点击出发")
                        return@launch
                    }
                    val result = player.start()
                    check(result == NativeEngine.CTUNE_OK) { "音频引擎启动失败（$result）" }
                    WalkForegroundService.start(appContext, ready.title)
                    engine = player
                    candidate = null
                    walkArrival = prepared.arrivalRoute?.let { WalkArrival(it, SystemClock.elapsedRealtime()) }
                    synchronized(walkEvents) { walkEvents.clear() }
                    _uiState.update {
                        it.copy(screen = WalkScreen.WALKING, selectedScene = ready, playback = null,
                            walkStartedAtUtcMs = System.currentTimeMillis(),
                            walkFinishedAtUtcMs = 0L, walkedDistanceM = 0.0,
                            arrivalStatus = if (walkArrival != null) WalkArrivalStatus.EN_ROUTE
                                else WalkArrivalStatus.UNKNOWN_ENDPOINT,
                            finishResult = null, exportingWav = false, exportedWavUri = null)
                    }
                    lastFix?.let {
                        logEnvironment(it)
                        pushEnvironment(it)
                    }
                    if (!ready.isLocalImport) {
                        _uiState.value.peer?.let { player.updatePeer(it.latWgs84, it.lngWgs84, it.timestampMs) }
                        echoController.beginWalk(ready, lastFix?.point)
                    }
                    startPlaybackPolling(player)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isActive) setError(error.message ?: "作品加载失败")
            } finally {
                candidate?.close()
                if (isActive) _uiState.update { it.copy(preparing = false) }
            }
        }
    }

    fun finishWalk() {
        val state = _uiState.value
        if (state.screen != WalkScreen.WALKING) return
        val result = when (state.arrivalStatus) {
            WalkArrivalStatus.ARRIVED -> WalkFinishResult.COMPLETED
            WalkArrivalStatus.EN_ROUTE -> WalkFinishResult.ENDED_EARLY
            WalkArrivalStatus.UNKNOWN_ENDPOINT -> WalkFinishResult.UNVERIFIED
        }
        echoController.endWalk()
        stopPlayback(closeEngine = false)
        val summary = WalkHistoryEntry(
            id = UUID.randomUUID().toString(),
            startedAtUtcMs = state.walkStartedAtUtcMs,
            finishedAtUtcMs = System.currentTimeMillis(),
            sceneTitle = state.selectedScene?.title.orEmpty(),
            sceneId = state.selectedScene?.id.orEmpty(),
            distanceM = state.walkedDistanceM.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            result = result,
            eventCount = synchronized(walkEvents) { walkEvents.size },
        )
        finishedWalk = summary
        _uiState.update {
            it.copy(screen = WalkScreen.FINISHED, finishResult = result,
                walkFinishedAtUtcMs = summary.finishedAtUtcMs, walkedDistanceM = summary.distanceM)
        }
        persistWalkSummary(summary)
    }

    fun exportWalkWav() {
        val state = _uiState.value
        val player = engine ?: return
        val summary = finishedWalk ?: return
        if (state.screen != WalkScreen.FINISHED || state.exportingWav) return
        val duration = (summary.finishedAtUtcMs - summary.startedAtUtcMs).coerceIn(1L, MAX_BOUNCE_DURATION_MS)
        val events = synchronized(walkEvents) { walkEvents.filter { it.offsetMs <= duration } }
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
                        val result = player.bounceToWav(path.absolutePath, duration,
                            LongArray(events.size) { events[it].offsetMs },
                            IntArray(events.size) { BOUNCE_ENVIRONMENT_EVENT }, events.map { it.state })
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
                persistWalkSummary(summary.copy(exportedWavUri = uri.toString()), afterExport = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setError(error.message ?: "WAV 导出失败")
            } finally {
                _uiState.update { it.copy(exportingWav = false) }
            }
        }
    }

    private fun persistWalkSummary(summary: WalkHistoryEntry, afterExport: Boolean = false) {
        viewModelScope.launch {
            historyMutex.withLock {
                try {
                    val records = withContext(Dispatchers.IO + NonCancellable) { walkHistory.save(summary) }
                    _uiState.update { it.copy(walkHistory = records, walkHistoryError = null) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    val message = if (afterExport) "WAV 已导出，但未能更新本机行走记录"
                        else "未能保存本次行走记录"
                    _uiState.update { it.copy(walkHistoryError = message) }
                }
            }
        }
    }

    private fun stopPlayback(closeEngine: Boolean = true) {
        walkArrival = null
        leaveRoom()
        playbackPollJob?.cancel()
        playbackPollJob = null
        engine?.stop()
        if (closeEngine) {
            engine?.close()
            engine = null
        }
        WalkForegroundService.stop(appContext)
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        locationTracker.stop()
        preparationJob?.cancel()
        stopPlayback()
        echoController.reset()
        ugcViewModel.close()
        super.onCleared()
    }

    private fun startLocation() {
        val started = locationTracker.start { fix -> onLocationFix(fix) }
        if (!started) {
            _uiState.update { it.copy(hasLocationPermission = false) }
        }
    }

    private fun onLocationFix(fix: LocationFix) {
        val previous = lastFix
        lastFix = fix
        val state = _uiState.value
        if (state.screen == WalkScreen.WALKING) logEnvironment(fix)
        val walkedDelta = if (state.screen == WalkScreen.WALKING && previous != null) {
            GeoMath.haversineMeters(previous.point, fix.point)
        } else {
            0.0
        }
        val arrived = state.screen == WalkScreen.WALKING &&
            walkArrival?.onFix(fix, SystemClock.elapsedRealtime()) == true
        _uiState.update {
            it.copy(
                location = fix.point,
                speedMps = fix.speedMps,
                headingDeg = fix.headingDeg,
                walkedDistanceM = it.walkedDistanceM + walkedDelta,
                arrivalStatus = if (arrived) WalkArrivalStatus.ARRIVED else it.arrivalStatus,
            )
        }
        pushEnvironment(fix)
        if (state.screen == WalkScreen.WALKING && state.selectedScene?.isLocalImport != true) {
            echoController.updateProximity(fix.point)
        }
        ugcViewModel.onLocationFix(fix)
        if (state.selectedScene?.isLocalImport != true) {
            maybeSendPeerState(fix)
            refreshWeather(fix.point, force = false)
        }
        if (catalogueFetchedFor == null) fetchCatalogue(fix.point)
    }

    private fun logEnvironment(fix: LocationFix) {
        val start = _uiState.value.walkStartedAtUtcMs
        if (start <= 0L) return
        val weather = _uiState.value.weather
        val event = LoggedEnvironment(
            (fix.timestampUtcMs - start).coerceAtLeast(0L),
            EnvState(fix.point.latWgs84, fix.point.lngWgs84, fix.timestampUtcMs,
                weather?.weatherCode ?: WeatherCode.UNKNOWN, weather?.temperatureC ?: 0f,
                weather?.windSpeedMps ?: 0f, fix.speedMps, fix.headingDeg),
        )
        synchronized(walkEvents) {
            val index = walkEvents.binarySearchBy(event.offsetMs) { it.offsetMs }
            walkEvents.add(if (index < 0) -index - 1 else index, event)
            if (walkEvents.size > MAX_BOUNCE_EVENTS) walkEvents.removeAt(1)
        }
    }

    private fun pushEnvironment(fix: LocationFix) {
        if (_uiState.value.screen != WalkScreen.WALKING) return
        val player = engine ?: return
        val weather = _uiState.value.weather
        player.updateEnvironment(
            EnvState(
                latWgs84 = fix.point.latWgs84,
                lngWgs84 = fix.point.lngWgs84,
                timestampUtcMs = fix.timestampUtcMs,
                weatherCode = weather?.weatherCode ?: WeatherCode.UNKNOWN,
                temperatureC = weather?.temperatureC ?: 0f,
                windSpeedMps = weather?.windSpeedMps ?: 0f,
                speedMps = fix.speedMps,
                headingDeg = fix.headingDeg,
            )
        )
    }

    private fun maybeSendPeerState(fix: LocationFix) {
        val state = _uiState.value
        if (!state.syncConnected || state.userId.isBlank()) return
        if (fix.timestampUtcMs - lastSyncSendUtcMs < SYNC_SEND_INTERVAL_MS) return
        lastSyncSendUtcMs = fix.timestampUtcMs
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
        val now = System.currentTimeMillis()
        val movedFar = lastWeatherPoint?.let {
            GeoMath.haversineMeters(it, point) > WEATHER_REFETCH_DISTANCE_M
        } ?: true
        if (!force && !movedFar && now - lastWeatherFetchUtcMs < WEATHER_REFETCH_INTERVAL_MS) {
            return
        }
        lastWeatherFetchUtcMs = now
        lastWeatherPoint = point
        val region = _uiState.value.region
        viewModelScope.launch {
            runCatching { weatherClient.fetchWeather(point, region) }
                .onSuccess { snapshot ->
                    _uiState.update { it.copy(weather = snapshot) }
                    lastFix?.let {
                        if (_uiState.value.screen == WalkScreen.WALKING) logEnvironment(it)
                        pushEnvironment(it)
                    }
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
                updateAvailable = selected?.let(::hasUpdate) ?: false)
        }
    }

    private fun startPlaybackPolling(player: NativeEngine) {
        playbackPollJob?.cancel()
        playbackPollJob = viewModelScope.launch {
            while (isActive) {
                _uiState.update {
                    it.copy(playback = player.playbackState(), sun = player.sunState())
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
        const val MAX_BOUNCE_EVENTS = NativeEngine.MAX_BOUNCE_EVENTS
        const val MAX_BOUNCE_DURATION_MS = 30L * 60 * 1000
        const val BOUNCE_ENVIRONMENT_EVENT = 1
    }
}
