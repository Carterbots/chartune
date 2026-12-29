package com.chartune.walk

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel

// Visual identity (docs/architecture.md §5.1): abyss black, slate, morning amber,
// aurora cyan. Audio-first: the walking screen stays near-empty.
internal val AbyssBlack = Color(0xFF0B0D12)
internal val SlatePanel = Color(0xFF141821)
internal val ContourLine = Color(0xFF232A38)
internal val MorningAmber = Color(0xFFF5B971)
internal val AuroraCyan = Color(0xFF64E3D4)
internal val RainBlue = Color(0xFF5B8DEF)
internal val TextPrimary = Color(0xFFF2EFE9)
internal val TextMuted = Color(0xFF9AA3B2)
internal val EchoViolet = Color(0xFFB39DDB) // echo violet

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = MorningAmber,
                    secondary = AuroraCyan,
                    background = AbyssBlack,
                    surface = SlatePanel,
                    onPrimary = AbyssBlack,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary,
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = AbyssBlack) {
                    WalkApp()
                }
            }
        }
    }
}

private enum class SceneFilter(val label: String) {
    ALL("全部"),
    SOLO("单人"),
    DUO("双人"),
    RAIN("雨天"),
    ACCESSIBLE("无障碍"),
}

private enum class Overlay { NONE, UGC, ECHO_RECORD, ECHO_LIST }

@Composable
private fun WalkApp(viewModel: WalkViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsState()
    val echoState by viewModel.echoController.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    var overlay by remember { mutableStateOf(Overlay.NONE) }
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingMicAction
        pendingMicAction = null
        if (granted) {
            action?.invoke()
        }
    }
    val requestMicThen: (() -> Unit) -> Unit = { action ->
        if (viewModel.echoController.recorder.hasPermission()) {
            action()
        } else {
            pendingMicAction = action
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val startEchoRecording: () -> Unit = {
        overlay = Overlay.ECHO_RECORD
        requestMicThen { viewModel.beginEchoRecording() }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        viewModel.onLocationPermissionResult(granted)
    }
    LaunchedEffect(Unit) {
        if (!state.hasLocationPermission) {
            val permissions = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissions += Manifest.permission.POST_NOTIFICATIONS
            }
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }
    LaunchedEffect(state.errorMessage) {
        state.errorMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.dismissError()
        }
    }

    Scaffold(
        containerColor = AbyssBlack,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(AbyssBlack)
        ) {
            when (state.screen) {
                WalkScreen.DISCOVER -> DiscoverScreen(
                    state = state,
                    viewModel = viewModel,
                    onOpenUgc = { overlay = Overlay.UGC },
                )
                WalkScreen.PREPARE -> PrepareScreen(
                    state = state,
                    viewModel = viewModel,
                    echoPoints = echoState.nearbyEchoes
                        .mapNotNull { it.point },
                )
                WalkScreen.WALKING -> WalkingScreen(
                    state = state,
                    viewModel = viewModel,
                    echoState = echoState,
                    onRecordEcho = startEchoRecording,
                    onOpenEchoList = { overlay = Overlay.ECHO_LIST },
                )
                WalkScreen.FINISHED -> FinishedScreen(
                    state = state,
                    viewModel = viewModel,
                    onRecordEcho = startEchoRecording,
                    onOpenEchoList = { overlay = Overlay.ECHO_LIST },
                )
            }
            when (overlay) {
                Overlay.NONE -> Unit
                Overlay.UGC -> UgcOverlay(
                    viewModel = viewModel.ugcViewModel,
                    onStartVoiceMark = {
                        requestMicThen {
                            viewModel.ugcViewModel.startVoiceMark()
                        }
                    },
                    draftMap = { nodePoints ->
                        MapPanel(
                            state = state,
                            scene = null,
                            modifier = Modifier.height(200.dp),
                            routePoints = nodePoints,
                        )
                    },
                    onClose = { overlay = Overlay.NONE },
                )
                Overlay.ECHO_RECORD -> EchoRecordOverlay(
                    controller = viewModel.echoController,
                    onStartRecording = startEchoRecording,
                    onClose = { overlay = Overlay.NONE },
                )
                Overlay.ECHO_LIST -> EchoListOverlay(
                    controller = viewModel.echoController,
                    onClose = { overlay = Overlay.NONE },
                )
            }
        }
    }
}

@Composable
private fun DiscoverScreen(
    state: WalkUiState,
    viewModel: WalkViewModel,
    onOpenUgc: () -> Unit,
) {
    var filter by remember { mutableStateOf(SceneFilter.ALL) }
    val visibleScenes = state.catalogue.filter { scene ->
        when (filter) {
            SceneFilter.ALL -> true
            SceneFilter.SOLO -> scene.playersMin <= 1
            SceneFilter.DUO -> scene.playersMax >= 2
            SceneFilter.RAIN -> scene.weatherTag.contains("雨")
            SceneFilter.ACCESSIBLE -> scene.accessible
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Text("chartune", color = MorningAmber, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Text("径音 · 城市是唱片，你是唱针", color = TextMuted, fontSize = 14.sp)
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = state.region == Region.CN,
                    onClick = { viewModel.setRegion(Region.CN) },
                    label = { Text("中国大陆 · 高德") },
                    colors = chipColors(),
                )
                FilterChip(
                    selected = state.region == Region.GLOBAL,
                    onClick = { viewModel.setRegion(Region.GLOBAL) },
                    label = { Text("海外 · MapLibre") },
                    colors = chipColors(),
                )
            }
            if (state.region == Region.CN && !state.mapPrivacyConsented) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = state.mapPrivacyConsented,
                        onCheckedChange = viewModel::setMapPrivacyConsented,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        "同意高德地图隐私政策后显示地图",
                        color = TextMuted,
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenUgc),
                colors = CardDefaults.cardColors(containerColor = SlatePanel),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "把这条路写成歌",
                        color = EchoViolet,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "选个风格，走一遍，沿途打点，生成只属于这条路的歌",
                        color = TextMuted,
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            MapPanel(state = state, scene = null, modifier = Modifier.height(220.dp))
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("附近与已下载作品", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = viewModel::refreshCatalogue) { Text("刷新") }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SceneFilter.entries.forEach { option ->
                    FilterChip(
                        selected = filter == option,
                        onClick = { filter = option },
                        label = { Text(option.label) },
                        colors = chipColors(),
                    )
                }
            }
        }
        if (state.catalogueLoading && visibleScenes.isEmpty()) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MorningAmber)
            }
        } else if (visibleScenes.isEmpty()) {
            Text(
                if (state.hasLocationPermission) {
                    "附近还没有可走的作品，换个地方或稍后再来"
                } else {
                    "授予定位权限后，这里会出现附近可走的音乐"
                },
                color = TextMuted,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
        }
        }
        items(visibleScenes, key = { it.id }) { scene ->
            SceneCard(scene = scene, userLocation = state.location) {
                viewModel.selectScene(scene)
            }
        }
        item { Spacer(Modifier.height(20.dp)) }
    }
}

@Composable
private fun SceneCard(scene: SceneSummary, userLocation: GeoPoint?, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .padding(horizontal = 20.dp)
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = SlatePanel),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(scene.title, color = TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text(scene.artist + if (scene.downloaded) " · 已下载" else "", color = MorningAmber, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            val distanceText = userLocation?.let {
                "距起点 ${formatDistance(GeoMath.haversineMeters(it, scene.startPoint))} · "
            } ?: ""
            Text(
                distanceText +
                    "全长 ${formatDistance(scene.lengthM)} · " +
                    "${scene.playersMin}-${scene.playersMax} 人" +
                    if (scene.weatherTag.isNotBlank()) " · ${scene.weatherTag}" else "" +
                    if (scene.mood.isNotBlank()) " · ${scene.mood}" else "" +
                    if (scene.accessible) " · 无障碍友好" else "",
                color = TextMuted,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun PrepareScreen(
    state: WalkUiState,
    viewModel: WalkViewModel,
    echoPoints: List<GeoPoint>,
) {
    val scene = state.selectedScene ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var token by remember { mutableStateOf(state.authToken) }
    // The same backend JWT authorizes Echo/UGC uploads.
    LaunchedEffect(token) { viewModel.setAuthToken(token) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Text(scene.title, color = TextPrimary, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(scene.artist, color = MorningAmber, fontSize = 15.sp)
        Spacer(Modifier.height(14.dp))
        MapPanel(
            state = state,
            scene = scene,
            modifier = Modifier.height(260.dp),
            echoPoints = echoPoints,
        )
        Spacer(Modifier.height(14.dp))
        Text(
            "全长 ${formatDistance(scene.lengthM)} · ${scene.playersMin}-${scene.playersMax} 人" +
                if (scene.weatherTag.isNotBlank()) " · ${scene.weatherTag}" else "",
            color = TextPrimary,
            fontSize = 15.sp,
        )
        state.location?.let { location ->
            Text(
                "距起点 ${formatDistance(GeoMath.haversineMeters(location, scene.startPoint))}" +
                    "，前往第一小节",
                color = TextMuted,
                fontSize = 14.sp,
            )
        }
        state.weather?.let { weather ->
            Text(
                "当前天气 ${weatherLabel(weather.weatherCode)} · " +
                    "${weather.temperatureC.toInt()}°C · 风速 ${weather.windSpeedMps} m/s",
                color = RainBlue,
                fontSize = 14.sp,
            )
        }
        state.sun?.let { sun ->
            Text(
                "太阳高度角 ${"%.1f".format(sun.altitudeDeg)}° · ${sunPhaseLabel(sun.sunPhase)}",
                color = TextMuted,
                fontSize = 14.sp,
            )
        }
        Spacer(Modifier.height(10.dp))
        if (!scene.downloaded || state.updateAvailable) {
            OutlinedButton(
                onClick = viewModel::downloadScene,
                enabled = !state.preparing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (state.updateAvailable) "更新离线包" else "下载离线包")
            }
        } else {
            Text("乐谱和音频已下载，可离线播放", color = AuroraCyan, fontSize = 14.sp)
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "安全须知：建议开启耳机通透模式；过街时留意交通；夜间无照明路段请结伴。",
            color = TextMuted,
            fontSize = 13.sp,
        )
        Spacer(Modifier.height(20.dp))
        Text("双人 / 多人同步（可选）", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = state.roomId,
            onValueChange = viewModel::setRoomId,
            label = { Text("房间口令") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = textFieldColors(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = state.userId,
            onValueChange = viewModel::setUserId,
            label = { Text("你的用户 ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = textFieldColors(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("同步令牌（JWT）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = textFieldColors(),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { viewModel.joinRoom(token) }) {
                Text(if (state.syncConnected) "已连接同步" else "加入房间")
            }
            if (state.syncConnected) {
                OutlinedButton(onClick = viewModel::leaveRoom) { Text("离开房间") }
            }
        }
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = { viewModel.startWalk { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) } },
            enabled = !state.preparing,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MorningAmber,
                contentColor = AbyssBlack,
            ),
            shape = RoundedCornerShape(16.dp),
        ) {
            Text(
                when {
                    state.preparing -> "正在准备离线包…"
                    scene.downloaded -> "出发"
                    else -> "下载并出发"
                },
                fontSize = 18.sp, fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = viewModel::backToDiscover,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("返回发现") }
    }
}

@Composable
private fun WalkingScreen(
    state: WalkUiState,
    viewModel: WalkViewModel,
    echoState: EchoController.EchoUiState,
    onRecordEcho: () -> Unit,
    onOpenEchoList: () -> Unit,
) {
    val scene = state.selectedScene
    val transition = rememberInfiniteTransition(label = "breathing")
    val scale by transition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breathingScale",
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(scene?.title ?: "行走中", color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(36.dp))
        Box(
            modifier = Modifier
                .size(150.dp)
                .scale(scale)
                .clip(CircleShape)
                .background(SlatePanel)
                .border(2.dp, MorningAmber, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(CircleShape)
                    .background(MorningAmber)
            )
        }
        Spacer(Modifier.height(36.dp))
        val playback = state.playback
        Text(
            playback?.segmentId?.ifBlank { "第一小节" } ?: "第一小节",
            color = MorningAmber,
            fontSize = 17.sp,
        )
        if (playback != null && playback.nearestNodeId.isNotBlank()) {
            Text(
                "距 ${playback.nearestNodeId} ${formatDistance(playback.distanceToNearestNodeM)}" +
                    " · 第 ${playback.barIndex + 1} 小节",
                color = TextMuted,
                fontSize = 14.sp,
            )
        }
        if (playback != null && playback.peerDistanceM >= 0) {
            Text(
                "同伴在 ${formatDistance(playback.peerDistanceM)} 外，声部正在靠近",
                color = AuroraCyan,
                fontSize = 14.sp,
            )
        }
        state.weather?.let { weather ->
            Text(
                "${weatherLabel(weather.weatherCode)} · ${weather.temperatureC.toInt()}°C",
                color = RainBlue,
                fontSize = 14.sp,
            )
        }
        echoState.nearestEchoDistanceM?.let { distanceM ->
            Text(
                "最近的回声在 ${formatDistance(distanceM)} 外",
                color = EchoViolet,
                fontSize = 14.sp,
            )
        }
        echoState.statusMessage?.let { status ->
            Text(status, color = EchoViolet, fontSize = 14.sp)
        }
        Spacer(Modifier.height(16.dp))
        Text("请收起手机，把眼睛留给风景", color = TextMuted, fontSize = 15.sp)
        Spacer(Modifier.height(28.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = onRecordEcho,
                colors = ButtonDefaults.buttonColors(
                    containerColor = EchoViolet,
                    contentColor = AbyssBlack,
                ),
                shape = RoundedCornerShape(16.dp),
            ) { Text("录回声", fontWeight = FontWeight.Bold) }
            OutlinedButton(onClick = onOpenEchoList) {
                Text("附近回声 ${echoState.nearbyEchoes.size}")
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = viewModel::finishWalk) { Text("结束这次行走") }
    }
}

@Composable
private fun FinishedScreen(
    state: WalkUiState,
    viewModel: WalkViewModel,
    onRecordEcho: () -> Unit,
    onOpenEchoList: () -> Unit,
) {
    val elapsedMs = if (state.walkFinishedAtUtcMs > state.walkStartedAtUtcMs) {
        state.walkFinishedAtUtcMs - state.walkStartedAtUtcMs
    } else {
        0L
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("完走", color = MorningAmber, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(state.selectedScene?.title ?: "", color = TextPrimary, fontSize = 20.sp)
        Spacer(Modifier.height(24.dp))
        Text("行走 ${formatDistance(state.walkedDistanceM)}", color = TextPrimary, fontSize = 17.sp)
        Text("耗时 ${formatDuration(elapsedMs)}", color = TextMuted, fontSize = 15.sp)
        state.playback?.let { playback ->
            if (playback.segmentId.isNotBlank()) {
                Text("结束乐段 ${playback.segmentId}", color = TextMuted, fontSize = 15.sp)
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "这条路已经有了自己的原声带。再走一遍，会听见不一样的声部。",
            color = TextMuted,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = onRecordEcho,
                colors = ButtonDefaults.buttonColors(
                    containerColor = EchoViolet,
                    contentColor = AbyssBlack,
                ),
                shape = RoundedCornerShape(16.dp),
            ) { Text("在此留一段回声", fontWeight = FontWeight.Bold) }
            OutlinedButton(onClick = onOpenEchoList) { Text("我的回声") }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = viewModel::backToDiscover,
            colors = ButtonDefaults.buttonColors(
                containerColor = MorningAmber,
                contentColor = AbyssBlack,
            ),
            shape = RoundedCornerShape(16.dp),
        ) { Text("回到发现") }
    }
}

/**
 * Map surface. The adapter is recreated when region/consent changes;
 * all coordinates handed to it are WGS-84.
 */
@Composable
private fun MapPanel(
    state: WalkUiState,
    scene: SceneSummary?,
    modifier: Modifier = Modifier,
    echoPoints: List<GeoPoint> = emptyList(),
    routePoints: List<GeoPoint>? = null,
) {
    val context = LocalContext.current
    val needsConsent = state.region == Region.CN && !state.mapPrivacyConsented
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SlatePanel)
            .border(1.dp, ContourLine, RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (needsConsent) {
            Text("同意地图隐私政策后显示地图", color = TextMuted, fontSize = 14.sp)
            return@Box
        }
        val adapter = remember(state.region, state.mapPrivacyConsented) {
            MapAdapterFactory.create(context, state.region, state.mapPrivacyConsented)
        }
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(adapter, lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_CREATE -> adapter.onCreate(null)
                    Lifecycle.Event.ON_RESUME -> adapter.onResume()
                    Lifecycle.Event.ON_PAUSE -> adapter.onPause()
                    Lifecycle.Event.ON_DESTROY -> adapter.onDestroy()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                adapter.onDestroy()
            }
        }
        AndroidView(
            factory = { ctx -> adapter.createMapView(ctx) },
            modifier = Modifier.fillMaxSize(),
        )
        LaunchedEffect(adapter, scene, state.location, echoPoints, routePoints) {
            if (routePoints != null) {
                adapter.showRoute(routePoints, routePoints)
                routePoints.firstOrNull()?.let { start ->
                    adapter.moveCamera(start, 15.0)
                }
            } else if (scene != null) {
                adapter.showRoute(scene.routePoints, scene.routePoints)
                adapter.moveCamera(scene.startPoint, 15.0)
            }
            adapter.showEchoes(echoPoints)
            state.location?.let { location ->
                adapter.showUserLocation(location)
                if (scene == null && routePoints == null) {
                    adapter.moveCamera(location, 14.0)
                }
            }
        }
    }
}

@Composable
private fun chipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MorningAmber,
    selectedLabelColor = AbyssBlack,
    labelColor = TextMuted,
)

@Composable
private fun textFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = MorningAmber,
    unfocusedBorderColor = ContourLine,
    focusedLabelColor = MorningAmber,
    unfocusedLabelColor = TextMuted,
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
)

internal fun formatDistance(meters: Double): String =
    if (meters >= 1000.0) "%.2f km".format(meters / 1000.0)
    else "${meters.toInt()} m"

private fun formatDuration(elapsedMs: Long): String {
    val totalSeconds = elapsedMs / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (minutes > 0) "$minutes 分 $seconds 秒" else "$seconds 秒"
}

private fun weatherLabel(code: WeatherCode): String = when (code) {
    WeatherCode.UNKNOWN -> "天气未知"
    WeatherCode.CLEAR -> "晴"
    WeatherCode.CLOUDY -> "多云"
    WeatherCode.OVERCAST -> "阴"
    WeatherCode.RAIN -> "雨"
    WeatherCode.SNOW -> "雪"
    WeatherCode.FOG -> "雾"
    WeatherCode.THUNDERSTORM -> "雷阵雨"
}

private fun sunPhaseLabel(phase: SunPhase): String = when (phase) {
    SunPhase.NIGHT -> "夜晚"
    SunPhase.DAWN -> "晨昏蒙影 · 黎明"
    SunPhase.DAY -> "白昼"
    SunPhase.DUSK -> "晨昏蒙影 · 黄昏"
}
