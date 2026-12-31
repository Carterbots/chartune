package com.chartune.walk

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay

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
                    error = WalkError,
                    onPrimary = AbyssBlack,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary,
                    onError = AbyssBlack,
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
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val echoState by viewModel.echoController.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    var overlay by remember { mutableStateOf(Overlay.NONE) }
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val closeOverlay: () -> Unit = {
        pendingMicAction = null
        overlay = Overlay.NONE
    }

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
        val echoLocation = state.location ?: state.finishedLocation
        if (state.selectedScene == null || echoLocation == null) {
            viewModel.beginEchoRecording()
        } else {
            overlay = Overlay.ECHO_RECORD
            requestMicThen { viewModel.beginEchoRecording() }
        }
    }

    val packagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(viewModel::importLocalPackage) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        viewModel.onLocationPermissionResult(granted)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onVisibilityChanged(true)
                Lifecycle.Event.ON_STOP -> viewModel.onVisibilityChanged(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onVisibilityChanged(false)
        }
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
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(snackbarData = data, containerColor = SlatePanel, contentColor = WalkError)
            }
        },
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
                    onImportPackage = { packagePicker.launch(arrayOf("*/*")) },
                )
                WalkScreen.PREPARE -> PrepareScreen(
                    state = state,
                    viewModel = viewModel,
                    echoPoints = echoState.nearbyEchoes
                        .mapNotNull { it.point },
                )
                WalkScreen.WALKING -> WalkingScreen(
                    state = state,
                    echoState = echoState,
                    onRecordEcho = startEchoRecording,
                    onOpenEchoList = { overlay = Overlay.ECHO_LIST },
                    onPauseOrResume = if (state.walkPaused && !state.waitingForFocus) {
                        viewModel::resumeWalk
                    } else viewModel::pauseWalk,
                    onFinishWalk = viewModel::finishWalk,
                )
                WalkScreen.FINISHED -> FinishedScreen(
                    state = state,
                    onRecordEcho = startEchoRecording,
                    onOpenEchoList = { overlay = Overlay.ECHO_LIST },
                    onBackToDiscover = viewModel::backToDiscover,
                    onExportWav = viewModel::exportWalkWav,
                    onDeleteHistory = viewModel::deleteHistoryEntry,
                    onShareWav = { uri ->
                        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "audio/wav"
                            putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(android.content.Intent.createChooser(intent, "分享行走 WAV"))
                    },
                )
            }
            when (overlay) {
                Overlay.NONE -> Unit
                Overlay.UGC -> {
                    DisposableEffect(viewModel) {
                        viewModel.setAuthoringActive(true)
                        onDispose { viewModel.setAuthoringActive(false) }
                    }
                    UgcOverlay(
                        viewModel = viewModel.ugcViewModel,
                        authToken = state.authToken,
                        onSetAuthToken = viewModel::setAuthToken,
                        onStartVoiceMark = { anchor ->
                            requestMicThen { viewModel.ugcViewModel.startVoiceMark(anchor) }
                        },
                        draftMap = { nodePoints ->
                            MapPanel(
                                state = state,
                                scene = null,
                                modifier = Modifier.height(200.dp),
                                routePoints = nodePoints,
                            )
                        },
                        onClose = closeOverlay,
                    )
                }
                Overlay.ECHO_RECORD -> EchoRecordOverlay(
                    controller = viewModel.echoController,
                    onStartRecording = startEchoRecording,
                    onClose = closeOverlay,
                )
                Overlay.ECHO_LIST -> EchoListOverlay(
                    controller = viewModel.echoController,
                    onClose = closeOverlay,
                )
            }
        }
    }
}

private val DISCOVERY_MAP_HEIGHT = 240.dp
private val PREPARATION_MAP_HEIGHT = 280.dp

@Composable
private fun DiscoverScreen(
    state: WalkUiState,
    viewModel: WalkViewModel,
    onOpenUgc: () -> Unit,
    onImportPackage: () -> Unit,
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
    val sectionGapExtra = WALK_SECTION_SPACING - WALK_ITEM_SPACING
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(WALK_PAGE_PADDING),
        verticalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
    ) {
        item {
            Box(Modifier.padding(bottom = sectionGapExtra)) {
                DiscoveryHeader(state, viewModel::setRegion, viewModel::setMapPrivacyConsented)
            }
        }
        item {
            Box(Modifier.padding(bottom = sectionGapExtra)) {
                MapPanel(state, scene = null, modifier = Modifier.height(DISCOVERY_MAP_HEIGHT))
            }
        }
        item {
            Box(Modifier.padding(bottom = sectionGapExtra)) { UgcEntryCard(!state.preparing, onOpenUgc) }
        }
        item {
            WalkOutlinedAction(
                label = if (state.preparing) "正在校验本地作品…" else "导入本地 .ctune 文件",
                onClick = onImportPackage,
                enabled = !state.preparing,
                modifier = Modifier.fillMaxWidth(),
                accent = AuroraCyan,
            )
        }
        item {
            Box(Modifier.padding(bottom = sectionGapExtra)) {
                CatalogueHeader(filter, { filter = it }, viewModel::refreshCatalogue)
            }
        }
        if (visibleScenes.isEmpty()) {
            item { EmptyCatalogue(state.catalogueLoading, state.hasLocationPermission) }
        }
        items(visibleScenes, key = { it.id }) { scene ->
            SceneCard(scene = scene, userLocation = state.location) {
                viewModel.selectScene(scene)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiscoveryHeader(
    state: WalkUiState,
    onRegionChange: (Region) -> Unit,
    onConsentChange: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "chartune",
                modifier = Modifier.semantics { heading() },
                color = TextPrimary,
                fontSize = 34.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text("径音 · 城市是唱片，你是唱针", color = MorningAmber, fontSize = 14.sp)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
            verticalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
        ) {
            WalkChoiceChip(label = "中国大陆 · 高德", selected = state.region == Region.CN) {
                onRegionChange(Region.CN)
            }
            WalkChoiceChip(label = "海外 · MapLibre", selected = state.region == Region.GLOBAL) {
                onRegionChange(Region.GLOBAL)
            }
        }
        if (state.region == Region.CN && !state.mapPrivacyConsented) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = state.mapPrivacyConsented,
                    onCheckedChange = onConsentChange,
                    modifier = Modifier.semantics { contentDescription = "同意高德地图隐私政策" },
                )
                Text("同意高德地图隐私政策后显示地图", color = TextMuted, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun UgcEntryCard(enabled: Boolean, onOpenUgc: () -> Unit) {
    Card(
        enabled = enabled,
        onClick = onOpenUgc,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = SlatePanel),
        shape = WALK_CARD_SHAPE,
        border = BorderStroke(WALK_BORDER_WIDTH, WALK_UGC_ENTRY_BORDER),
    ) {
        Column(
            modifier = Modifier.padding(WALK_CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("把这条路写成歌", color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text("选个风格，走一遍，沿途打点，生成只属于这条路的歌", color = TextMuted, fontSize = 14.sp)
        }
    }
}

@Composable
private fun CatalogueHeader(
    filter: SceneFilter,
    onFilterChange: (SceneFilter) -> Unit,
    onRefresh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "附近与已下载作品",
                modifier = Modifier.weight(1f).semantics { heading() },
                color = TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            WalkTextAction("刷新", onRefresh, MorningAmber)
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
        ) {
            SceneFilter.entries.forEach { option ->
                WalkChoiceChip(label = option.label, selected = filter == option) {
                    onFilterChange(option)
                }
            }
        }
    }
}

@Composable
private fun EmptyCatalogue(loading: Boolean, hasLocationPermission: Boolean) {
    if (loading) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = MorningAmber)
        }
    } else {
        Text(
            if (hasLocationPermission) {
                "附近还没有可走的作品，换个地方或稍后再来"
            } else {
                "授予定位权限后，这里会出现附近可走的音乐"
            },
            color = TextMuted,
        )
    }
}

@Composable
private fun SceneCard(scene: SceneSummary, userLocation: GeoPoint?, onClick: () -> Unit) {
    val details = buildList {
        userLocation?.let { add("距起点 ${formatDistance(GeoMath.haversineMeters(it, scene.startPoint))}") }
        add("全长 ${formatDistance(scene.lengthM)}")
        add("${scene.playersMin}-${scene.playersMax} 人")
        if (scene.weatherTag.isNotBlank()) add(scene.weatherTag)
        if (scene.mood.isNotBlank()) add(scene.mood)
        if (scene.accessible) add("无障碍友好")
    }
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = SlatePanel),
        shape = WALK_CARD_SHAPE,
        border = BorderStroke(WALK_BORDER_WIDTH, ContourLine),
    ) {
        Column(modifier = Modifier.padding(WALK_CARD_PADDING), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(scene.title, color = TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text(scene.artist, color = TextMuted, fontSize = 14.sp)
            if (scene.downloaded) {
                Text("已下载", color = AuroraCyan, fontSize = 13.sp)
            }
            Text(details.joinToString(" · "), color = TextMuted, fontSize = 13.sp)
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
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(WALK_PAGE_PADDING),
        verticalArrangement = Arrangement.spacedBy(WALK_SECTION_SPACING),
    ) {
        TextButton(
            onClick = viewModel::backToDiscover,
            modifier = Modifier.heightIn(min = WALK_MIN_TOUCH_TARGET),
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
        ) { Text("‹ 返回发现", color = MorningAmber) }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                scene.title,
                modifier = Modifier.semantics { heading() },
                color = TextPrimary,
                fontSize = 30.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(scene.artist, color = TextMuted, fontSize = 15.sp)
        }
        val fix = freshPreparationFix(state.preparationFix)
        PreparationMap(scene, state, echoPoints, fix, viewModel::readSelectedPackageGeometry)
        PreparationDetails(scene, state)
        StartDirections(scene, state, fix, viewModel)
        WalkPanel {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("偏航听觉提示", modifier = Modifier.weight(1f), color = TextPrimary, fontSize = 17.sp)
                Switch(
                    checked = state.routeGuidanceEnabled,
                    enabled = scene.canEnableRouteGuidance && !state.preparing,
                    onCheckedChange = viewModel::setRouteGuidanceEnabled,
                    modifier = Modifier.semantics { contentDescription = "偏航听觉提示" },
                )
            }
            if (!scene.canEnableRouteGuidance) {
                Text("需先确认固定起点和可用的离线路线图。", color = TextMuted, fontSize = 14.sp)
            }
            Text(
                "走上路线后，持续偏离时会响起提示音。左右声道表示乐谱路线的大致方位，方向不明时居中。直连线不一定是道路，请勿按提示音直接转向。",
                color = TextMuted, fontSize = 13.sp,
            )
        }
        Text(
            "安全须知：建议开启耳机通透模式；过街时留意交通；夜间无照明路段请结伴。",
            color = TextMuted,
            fontSize = 13.sp,
        )
        OfflinePackageControl(scene, state, viewModel::downloadScene)
        if (!scene.isLocalImport) SyncControls(state, viewModel)
        WalkPrimaryButton(
            label = when {
                state.preparing -> "正在准备离线包…"
                scene.downloaded -> "开始音乐行走"
                else -> "下载并出发"
            },
            onClick = { viewModel.startWalk { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) } },
            enabled = !state.preparing,
        )
    }
}

@Composable
private fun PreparationMap(
    scene: SceneSummary,
    state: WalkUiState,
    echoPoints: List<GeoPoint>,
    fix: LocationFix?,
    onReadGeometry: () -> Unit,
) {
    var preferOffline by remember(scene.id) { mutableStateOf(true) }
    val route = scene.offlineRoute
    val hasRoute = route != null && route.lines.isNotEmpty()
    val mapModifier = Modifier.fillMaxWidth().height(PREPARATION_MAP_HEIGHT)
    if (scene.downloaded) {
        Row(horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING)) {
            WalkChoiceChip("离线路线图", selected = preferOffline) { preferOffline = true }
            WalkChoiceChip("在线底图", selected = !preferOffline) { preferOffline = false }
        }
    }
    if (scene.downloaded && preferOffline && !hasRoute) {
        WalkPanel {
            Text(
                if (route == null) "此离线包尚未读取路线图。" else "暂无可显示的固定路线，可能尚未落位、路段无效或超出预览上限。",
                color = TextMuted, fontSize = 13.sp,
            )
            if (route == null) {
                WalkOutlinedAction("读取包内路线", onReadGeometry, enabled = !state.preparing)
            }
        }
    } else if (route != null && hasRoute && preferOffline) {
        OfflineRouteMapAdapter.Map(route, scene.navigationStart, fix?.point, mapModifier)
        Text("上北下南 · 仅示意乐谱路线，不含街道底图或导航。", color = TextMuted, fontSize = 13.sp)
        Text(
            if (fix == null) "暂无新定位，仅显示路线。" else "青色圆点表示图内的当前位置。",
            color = if (fix == null) TextMuted else AuroraCyan, fontSize = 13.sp,
        )
        if (route.lines.any { it.isChord }) {
            Text("虚线表示节点直连，不代表实际道路。", color = TextMuted, fontSize = 13.sp)
        }
    } else {
        // Catalogues and older indexes may contain only unordered preview nodes.
        // Keep them as markers rather than suggesting nonexistent links.
        MapPanel(
            state, scene, mapModifier, echoPoints = echoPoints,
            routeEdges = remember(route) { route?.lines?.map { it.points }.orEmpty() },
            userLocation = fix?.point,
        )
    }
}

@Composable
private fun freshPreparationFix(fix: LocationFix?): LocationFix? {
    val expiresAt = fix?.elapsedRealtimeMs?.let { it + LocationTracker.MAX_FIX_AGE_MS + 1 }
    var expired by remember(expiresAt) {
        mutableStateOf(expiresAt == null || expiresAt <= SystemClock.elapsedRealtime())
    }
    LaunchedEffect(expiresAt) {
        if (expiresAt == null) return@LaunchedEffect
        delay((expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        expired = true
    }
    return fix.takeUnless { expired }
}

@Composable
private fun PreparationDetails(scene: SceneSummary, state: WalkUiState) {
    val routeDetails = listOfNotNull(
        "全长 ${formatDistance(scene.lengthM)}",
        "${scene.playersMin}-${scene.playersMax} 人",
        scene.weatherTag.takeIf { it.isNotBlank() },
    )
    WalkPanel {
        Text(routeDetails.joinToString(" · "), color = TextPrimary, fontSize = 15.sp)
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
    }
}

@Composable
private fun StartDirections(scene: SceneSummary, state: WalkUiState, fix: LocationFix?, viewModel: WalkViewModel) {
    val destination = scene.navigationStart
    val context = LocalContext.current
    var confirming by remember(scene.id, destination, state.region, state.preparing) { mutableStateOf(false) }
    WalkPanel {
        Text("前往起点", color = TextPrimary, fontWeight = FontWeight.SemiBold)
        if (destination == null) {
            val message = when {
                scene.checkedNavigationStart -> "这份乐谱没有可用于导航的固定起点。"
                !scene.downloaded -> "下载离线包后，按乐谱确认起点。"
                else -> "这份离线包尚未确认起点。"
            }
            Text(message, color = TextMuted)
            if (scene.downloaded && scene.offlineRoute != null && !scene.checkedNavigationStart) {
                WalkOutlinedAction("读取包内起点", viewModel::readSelectedPackageGeometry, enabled = !state.preparing)
            }
        } else {
            if (fix == null) {
                Text("等待新定位。仍可在地图中查看步行路线。", color = TextMuted)
            } else {
                val distance = GeoMath.haversineMeters(fix.point, destination)
                val bearing = if (distance > maxOf(10.0, fix.accuracyM.toDouble())) {
                    " · ${GeoMath.cardinalDirection(fix.point, destination)}"
                } else ""
                Text("直线距起点 ${formatDistance(distance)}$bearing", color = TextMuted)
            }
            val provider = if (state.region == Region.CN) "高德地图" else "Google 地图"
            WalkOutlinedAction("使用${provider}规划步行路线", { confirming = true }, enabled = !state.preparing)
            if (confirming && !state.preparing) {
                AlertDialog(
                    onDismissRequest = { confirming = false },
                    title = { Text("打开$provider？") },
                    text = { Text("仅将乐谱起点坐标交给地图，不发送你在径音中的当前位置。") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirming = false
                            val uri = MapAdapterFactory.walkingDirectionsUri(state.region, destination)
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                            } catch (_: ActivityNotFoundException) {
                                viewModel.reportMapUnavailable()
                            } catch (_: SecurityException) {
                                viewModel.reportMapUnavailable()
                            }
                        }) { Text("打开地图") }
                    },
                    dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } },
                )
            }
        }
    }
}

@Composable
private fun OfflinePackageControl(scene: SceneSummary, state: WalkUiState, onDownload: () -> Unit) {
    if (!scene.downloaded || state.updateAvailable) {
        WalkOutlinedAction(
            label = if (state.updateAvailable) "更新离线包" else "下载离线包",
            onClick = onDownload,
            enabled = !state.preparing,
            modifier = Modifier.fillMaxWidth(),
            accent = AuroraCyan,
        )
    } else {
        Text(
            if (scene.isLocalImport) "本地导入完成，仅支持单人离线播放"
            else "乐谱和音频已下载，可离线播放",
            color = AuroraCyan,
            fontSize = 14.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyncControls(state: WalkUiState, viewModel: WalkViewModel) {
    var token by remember { mutableStateOf(state.authToken) }
    // The same backend JWT authorizes Echo/UGC uploads.
    LaunchedEffect(token) { viewModel.setAuthToken(token) }
    WalkPanel {
        Text(
            "双人 / 多人同步（可选）",
            color = TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        SyncField("房间口令", state.roomId, viewModel::setRoomId)
        SyncField("你的用户 ID", state.userId, viewModel::setUserId)
        SyncField("同步令牌（JWT）", token) { token = it }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
            verticalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
        ) {
            WalkOutlinedAction(
                label = if (state.syncConnected) "已连接同步" else "加入房间",
                onClick = { viewModel.joinRoom(token) },
            )
            if (state.syncConnected) {
                WalkOutlinedAction("离开房间", viewModel::leaveRoom)
            }
        }
    }
}

@Composable
private fun SyncField(label: String, value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        colors = walkTextFieldColors(),
    )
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
    routeEdges: List<List<GeoPoint>>? = null,
    userLocation: GeoPoint? = state.location,
) {
    val context = LocalContext.current
    val needsConsent = state.region == Region.CN && !state.mapPrivacyConsented
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(WALK_MAP_SHAPE)
            .background(SlatePanel)
            .border(WALK_BORDER_WIDTH, ContourLine, WALK_MAP_SHAPE),
        contentAlignment = Alignment.Center,
    ) {
        if (needsConsent) {
            Text("同意地图隐私政策后显示地图", color = TextMuted, fontSize = 14.sp)
            return@Box
        }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val adapter = remember(context, lifecycle, state.region, state.mapPrivacyConsented) {
            MapAdapterFactory.create(context, state.region, state.mapPrivacyConsented)
        }
        key(adapter) {
            AndroidView(
                factory = { ctx -> adapter.createMapView(ctx) },
                modifier = Modifier.fillMaxSize(),
            )
        }
        ObserveMapLifecycle(adapter, lifecycle)
        val points = routePoints ?: scene?.let { preview ->
            preview.routePoints.ifEmpty { listOf(preview.startPoint) }
        }.orEmpty()
        val routeStart = if (routePoints != null) routePoints.firstOrNull()
            else scene?.navigationStart ?: scene?.startPoint
        LaunchedEffect(adapter, points, routeEdges) {
            if (routeEdges != null) adapter.showRouteEdges(routeEdges, points)
            else adapter.showRoute(points, points)
        }
        LaunchedEffect(adapter, echoPoints) {
            adapter.showEchoes(echoPoints)
        }
        LaunchedEffect(adapter, userLocation) {
            adapter.showUserLocation(userLocation)
        }
        val cameraCenter = routeStart ?: state.location.takeIf { routePoints == null }
        LaunchedEffect(adapter, cameraCenter, routeStart) {
            cameraCenter?.let { adapter.moveCamera(it, if (routeStart != null) 15.0 else 14.0) }
        }
    }
}

@Composable
private fun ObserveMapLifecycle(adapter: MapAdapter, lifecycle: Lifecycle) {
    DisposableEffect(adapter, lifecycle) {
        var phase = Lifecycle.State.INITIALIZED
        fun destroyMap() {
            if (phase == Lifecycle.State.DESTROYED) return
            if (phase == Lifecycle.State.RESUMED) adapter.onPause()
            if (phase.isAtLeast(Lifecycle.State.STARTED)) adapter.onStop()
            phase = Lifecycle.State.DESTROYED
            adapter.onDestroy()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_CREATE -> adapter.onCreate(null)
                Lifecycle.Event.ON_START -> adapter.onStart()
                Lifecycle.Event.ON_RESUME -> adapter.onResume()
                Lifecycle.Event.ON_PAUSE -> adapter.onPause()
                Lifecycle.Event.ON_STOP -> adapter.onStop()
                Lifecycle.Event.ON_DESTROY -> destroyMap()
                Lifecycle.Event.ON_ANY -> return@LifecycleEventObserver
            }
            phase = event.targetState
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            destroyMap()
        }
    }
}

internal fun formatDistance(meters: Double): String =
    if (meters >= 1000.0) "%.2f km".format(meters / 1000.0)
    else "${meters.toInt()} m"

private fun sunPhaseLabel(phase: SunPhase): String = when (phase) {
    SunPhase.NIGHT -> "夜晚"
    SunPhase.DAWN -> "晨昏蒙影 · 黎明"
    SunPhase.DAY -> "白昼"
    SunPhase.DUSK -> "晨昏蒙影 · 黄昏"
}
