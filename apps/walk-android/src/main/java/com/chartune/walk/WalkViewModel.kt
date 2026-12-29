package com.chartune.walk

import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class WalkScreen { DISCOVER, PREPARE, WALKING, FINISHED }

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

    init {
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

    fun selectScene(scene: SceneSummary) {
        _uiState.update {
            it.copy(selectedScene = scene, screen = WalkScreen.PREPARE,
                updateAvailable = hasUpdate(scene), errorMessage = null)
        }
    }

    fun backToDiscover() {
        preparationJob?.cancel()
        preparationJob = null
        leaveRoom()
        echoController.reset()
        _uiState.update {
            it.copy(screen = WalkScreen.DISCOVER, selectedScene = null,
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
                val ready = sceneClient.prepare(scene, player)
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
                    _uiState.update {
                        it.copy(screen = WalkScreen.WALKING, playback = null,
                            walkStartedAtUtcMs = System.currentTimeMillis(),
                            walkFinishedAtUtcMs = 0L, walkedDistanceM = 0.0)
                    }
                    lastFix?.let { pushEnvironment(it) }
                    _uiState.value.peer?.let { player.updatePeer(it.latWgs84, it.lngWgs84, it.timestampMs) }
                    echoController.beginWalk(ready, lastFix?.point)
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
        if (_uiState.value.screen != WalkScreen.WALKING) return
        echoController.endWalk()
        stopPlayback()
        _uiState.update {
            it.copy(screen = WalkScreen.FINISHED, walkFinishedAtUtcMs = System.currentTimeMillis())
        }
    }

    private fun stopPlayback() {
        leaveRoom()
        playbackPollJob?.cancel()
        playbackPollJob = null
        engine?.close()
        engine = null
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
        val walkedDelta = if (state.screen == WalkScreen.WALKING && previous != null) {
            GeoMath.haversineMeters(previous.point, fix.point)
        } else {
            0.0
        }
        _uiState.update {
            it.copy(
                location = fix.point,
                speedMps = fix.speedMps,
                headingDeg = fix.headingDeg,
                walkedDistanceM = it.walkedDistanceM + walkedDelta,
            )
        }
        pushEnvironment(fix)
        if (state.screen == WalkScreen.WALKING) {
            echoController.updateProximity(fix.point)
        }
        ugcViewModel.onLocationFix(fix)
        maybeSendPeerState(fix)
        refreshWeather(fix.point, force = false)
        if (catalogueFetchedFor == null) fetchCatalogue(fix.point)
    }

    private fun pushEnvironment(fix: LocationFix) {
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
                    lastFix?.let { pushEnvironment(it) }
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
    }
}
