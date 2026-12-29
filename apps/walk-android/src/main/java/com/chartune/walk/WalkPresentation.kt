package com.chartune.walk

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.sin

internal val WALK_PAGE_PADDING = 20.dp
internal val WALK_CARD_SHAPE = RoundedCornerShape(16.dp)
internal val WALK_MAP_SHAPE = RoundedCornerShape(20.dp)

private val ACTIVE_PAGE_PADDING = 24.dp
private val ACTIVE_SECTION_SPACING = 24.dp
private val ACTION_SPACING = 12.dp
private val ECHO_HORIZONTAL_PADDING = 16.dp
private const val PULSE_BAR_COUNT = 24

@Composable
internal fun WalkingScreen(
    state: WalkUiState,
    echoState: EchoController.EchoUiState,
    onRecordEcho: () -> Unit,
    onOpenEchoList: () -> Unit,
    onFinishWalk: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        ActivePage(Modifier.weight(1f)) {
            WalkingPulse()
            WalkingHeading(state.selectedScene?.title ?: "行走中", state.playback)
            WalkingDetails(state, echoState)
            EchoActions(
                recordLabel = "录回声",
                listLabel = "附近回声 ${echoState.nearbyEchoes.size}",
                onRecordEcho = onRecordEcho,
                onOpenEchoList = onOpenEchoList,
            )
        }
        WalkingFooter(onFinishWalk)
    }
}

@Composable
private fun WalkingFooter(onFinishWalk: () -> Unit) {
    Surface(color = SlatePanel, modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = onFinishWalk,
            modifier = Modifier
                .padding(horizontal = ACTIVE_PAGE_PADDING, vertical = ACTION_SPACING)
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            shape = WALK_CARD_SHAPE,
            border = BorderStroke(1.dp, TextMuted.copy(alpha = 0.55f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextMuted),
        ) {
            Text("结束这次行走", textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun WalkingHeading(title: String, playback: PlaybackState?) {
    val segmentLabel = if (playback == null || playback.segmentId.isBlank()) {
        "正在进入第一小节…"
    } else {
        "乐段 ${playback.segmentId} · 第 ${playback.barIndex + 1} 小节"
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            title,
            modifier = Modifier.semantics { heading() },
            color = TextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Text(
            segmentLabel,
            color = MorningAmber,
            fontSize = 17.sp,
            textAlign = TextAlign.Center,
        )
        Text("请收起手机，把眼睛留给风景", color = TextMuted, fontSize = 15.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun WalkingDetails(state: WalkUiState, echoState: EchoController.EchoUiState) {
    val playback = state.playback
    val peerDistanceM = if (state.peer != null) playback?.peerDistanceM ?: -1.0 else -1.0
    if (playback?.nearestNodeId.isNullOrBlank() && peerDistanceM < 0 &&
        state.weather == null && echoState.nearestEchoDistanceM == null && echoState.statusMessage == null
    ) return

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (playback != null && playback.nearestNodeId.isNotBlank()) {
            val nodeDistance = "距 ${playback.nearestNodeId} ${formatDistance(playback.distanceToNearestNodeM)}"
            Text(
                if (playback.segmentId.isBlank()) "$nodeDistance · 第 ${playback.barIndex + 1} 小节" else nodeDistance,
                color = TextMuted,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        }
        if (peerDistanceM >= 0) {
            Text(
                "同伴在 ${formatDistance(peerDistanceM)} 外，声部正在靠近",
                color = AuroraCyan,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        }
        state.weather?.let { weather ->
            Text(
                "${weatherLabel(weather.weatherCode)} · ${weather.temperatureC.toInt()}°C",
                color = RainBlue,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        }
        echoState.nearestEchoDistanceM?.let { distanceM ->
            Text(
                "最近的回声在 ${formatDistance(distanceM)} 外",
                color = EchoViolet,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        }
        echoState.statusMessage?.let { status ->
            Text(status, color = EchoViolet, fontSize = 14.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun WalkingPulse() {
    val transition = rememberInfiniteTransition(label = "breathing")
    val breathing by transition.animateFloat(
        initialValue = 0.75f,
        targetValue = 1.2f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1600), RepeatMode.Reverse),
        label = "pulseHeight",
    )
    Canvas(Modifier.width(211.dp).height(96.dp)) {
        val slot = size.width / PULSE_BAR_COUNT
        val barWidth = minOf(4.dp.toPx(), slot / 2)
        val amber = MorningAmber.copy(alpha = 0.58f)
        repeat(PULSE_BAR_COUNT) { index ->
            val barHeight = (18.dp.toPx() + 34.dp.toPx() * abs(sin(index * 0.55)).toFloat()) * breathing
            drawRoundRect(
                color = amber,
                topLeft = Offset(slot * (index + 0.5f) - barWidth / 2, (size.height - barHeight) / 2),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2),
            )
        }
    }
}

@Composable
internal fun FinishedScreen(
    state: WalkUiState,
    onRecordEcho: () -> Unit,
    onOpenEchoList: () -> Unit,
    onBackToDiscover: () -> Unit,
) {
    ActivePage {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "完走",
                modifier = Modifier.semantics { heading() },
                color = TextPrimary,
                fontSize = 30.sp,
                fontWeight = FontWeight.SemiBold,
            )
            state.selectedScene?.let { scene ->
                Text(scene.title, color = TextMuted, fontSize = 20.sp, textAlign = TextAlign.Center)
            }
        }
        FinishedSummary(state)
        Text(
            "这条路已经有了自己的原声带。再走一遍，会听见不一样的声部。",
            color = TextMuted,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
        EchoActions(
            recordLabel = "在此留一段回声",
            listLabel = "我的回声",
            onRecordEcho = onRecordEcho,
            onOpenEchoList = onOpenEchoList,
        )
        WalkPrimaryButton("回到发现", onClick = onBackToDiscover)
    }
}

@Composable
private fun FinishedSummary(state: WalkUiState) {
    val elapsedMs = (state.walkFinishedAtUtcMs - state.walkStartedAtUtcMs).coerceAtLeast(0L)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = WALK_CARD_SHAPE,
        colors = CardDefaults.cardColors(containerColor = SlatePanel),
    ) {
        Column(
            modifier = Modifier.padding(WALK_PAGE_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SummaryRow("行走距离", formatDistance(state.walkedDistanceM))
            SummaryRow("用时", formatDuration(elapsedMs))
            SummaryRow("结束乐段", state.playback?.segmentId?.ifBlank { "—" } ?: "—")
        }
    }
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), color = TextMuted, fontSize = 15.sp)
        Text(
            value,
            modifier = Modifier.weight(1f),
            color = TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun ActivePage(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(ACTIVE_PAGE_PADDING),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(ACTIVE_SECTION_SPACING, Alignment.CenterVertically),
            content = content,
        )
    }
}

@Composable
private fun EchoActions(
    recordLabel: String,
    listLabel: String,
    onRecordEcho: () -> Unit,
    onOpenEchoList: () -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelLarge
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val labelWidth = with(LocalDensity.current) {
            ((maxWidth - ACTION_SPACING) / 2 - ECHO_HORIZONTAL_PADDING * 2).toPx()
        }
        val longestLabel = listOf(recordLabel, listLabel).maxOf { label ->
            textMeasurer.measure(AnnotatedString(label), style = labelStyle, softWrap = false).size.width
        }
        if (longestLabel <= labelWidth) {
            Row(horizontalArrangement = Arrangement.spacedBy(ACTION_SPACING)) {
                EchoButton(recordLabel, labelStyle, onRecordEcho, Modifier.weight(1f))
                EchoButton(listLabel, labelStyle, onOpenEchoList, Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(ACTION_SPACING)) {
                EchoButton(recordLabel, labelStyle, onRecordEcho, Modifier.fillMaxWidth())
                EchoButton(listLabel, labelStyle, onOpenEchoList, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun EchoButton(label: String, style: TextStyle, onClick: () -> Unit, modifier: Modifier) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        shape = WALK_CARD_SHAPE,
        border = BorderStroke(1.dp, EchoViolet.copy(alpha = 0.55f)),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = EchoViolet),
        contentPadding = PaddingValues(horizontal = ECHO_HORIZONTAL_PADDING, vertical = 12.dp),
    ) {
        Text(label, style = style, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun WalkPrimaryButton(label: String, onClick: () -> Unit, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        colors = ButtonDefaults.buttonColors(containerColor = MorningAmber, contentColor = AbyssBlack),
        shape = WALK_CARD_SHAPE,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    ) {
        Text(label, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }
}

private fun formatDuration(elapsedMs: Long): String {
    val totalSeconds = elapsedMs / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (minutes > 0) "$minutes 分 $seconds 秒" else "$seconds 秒"
}

internal fun weatherLabel(code: WeatherCode): String = when (code) {
    WeatherCode.UNKNOWN -> "天气未知"
    WeatherCode.CLEAR -> "晴"
    WeatherCode.CLOUDY -> "多云"
    WeatherCode.OVERCAST -> "阴"
    WeatherCode.RAIN -> "雨"
    WeatherCode.SNOW -> "雪"
    WeatherCode.FOG -> "雾"
    WeatherCode.THUNDERSTORM -> "雷阵雨"
}
