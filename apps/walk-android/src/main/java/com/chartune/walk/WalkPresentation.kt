package com.chartune.walk

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

private const val PULSE_BAR_COUNT = 24
private const val PULSE_ACCENT_STRIDE = 6

@Composable
internal fun WalkingScreen(
    state: WalkUiState,
    echoState: EchoController.EchoUiState,
    onRecordEcho: () -> Unit,
    onOpenEchoList: () -> Unit,
    onPauseOrResume: () -> Unit,
    onFinishWalk: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        ActivePage(Modifier.weight(1f)) {
            if (!state.walkPaused) WalkingPulse()
            WalkingHeading(state.selectedScene?.title ?: "行走中", state.playback, state.walkPaused)
            if (!state.walkPaused) WalkingDetails(state, echoState)
            if (state.isOffRoute && !state.walkPaused && state.arrivalStatus != WalkArrivalStatus.ARRIVED) {
                Text("已偏离乐谱路线，请先留意周围路况。", color = MorningAmber, fontSize = 14.sp)
            }
            if (state.waitingForFocus) {
                Text("音频被打断，焦点恢复后将自动继续。", color = TextMuted, fontSize = 14.sp)
            }
            WalkOutlinedAction(
                label = when {
                    state.waitingForFocus -> "保持暂停"
                    state.walkPaused -> "继续行走"
                    else -> "暂停行走"
                },
                onClick = onPauseOrResume,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!state.walkPaused && state.selectedScene?.isLocalImport != true) {
                EchoActions(
                    recordLabel = "录回声",
                    listLabel = "附近回声 ${echoState.nearbyEchoes.size}",
                    onRecordEcho = onRecordEcho,
                    onOpenEchoList = onOpenEchoList,
                )
            }
        }
        WalkingFooter(state.arrivalStatus, onFinishWalk)
    }
}

@Composable
private fun WalkingFooter(arrivalStatus: WalkArrivalStatus, onFinishWalk: () -> Unit) {
    Surface(color = SlatePanel, modifier = Modifier.fillMaxWidth()) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalDivider(thickness = WALK_BORDER_WIDTH, color = ContourLine)
            val status = when (arrivalStatus) {
                WalkArrivalStatus.UNKNOWN_ENDPOINT -> "此路线暂无法确认终点"
                WalkArrivalStatus.EN_ROUTE -> "尚未确认到达终点"
                WalkArrivalStatus.ARRIVED -> "已到达终点"
            }
            Text(
                status,
                modifier = Modifier.padding(horizontal = WALK_PAGE_PADDING).padding(top = WALK_ITEM_SPACING),
                color = if (arrivalStatus == WalkArrivalStatus.ARRIVED) MorningAmber else TextMuted,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
            WalkOutlinedAction(
                label = if (arrivalStatus == WalkArrivalStatus.ARRIVED) "结束并查看完走结果" else "结束这次行走",
                onClick = onFinishWalk,
                modifier = Modifier
                    .padding(horizontal = WALK_PAGE_PADDING, vertical = WALK_ITEM_SPACING)
                    .fillMaxWidth(),
                accent = TextMuted,
            )
        }
    }
}

@Composable
private fun WalkingHeading(title: String, playback: PlaybackState?, paused: Boolean) {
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
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Text(
            if (paused) "行走已暂停" else segmentLabel,
            color = MorningAmber,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
        )
        Text(
            if (paused) "暂停期间照常计时，不计距离。导出的 WAV 将保留这段静音。"
            else "请收起手机，把眼睛留给风景",
            color = TextMuted, fontSize = 13.sp, textAlign = TextAlign.Center,
        )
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
        val mutedAmber = MorningAmber.copy(alpha = 0.58f)
        repeat(PULSE_BAR_COUNT) { index ->
            val barHeight = (18.dp.toPx() + 34.dp.toPx() * abs(sin(index * 0.55)).toFloat()) * breathing
            // Match iOS's zero-based accent pattern.
            drawRoundRect(
                color = if (index % PULSE_ACCENT_STRIDE == 0) MorningAmber else mutedAmber,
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
    onExportWav: () -> Unit,
    onShareWav: (android.net.Uri) -> Unit,
    onDeleteHistory: (String) -> Unit,
) {
    val (title, description) = when (state.finishResult) {
        WalkFinishResult.COMPLETED -> "完走" to "已确认到达终点。再走一遍，会听见不一样的声部。"
        WalkFinishResult.ENDED_EARLY -> "提前结束" to "结束时尚未确认到达终点，本次不计为完走。"
        WalkFinishResult.UNVERIFIED, null -> "行走已结束" to "此路线暂无法确认终点，本次不计为完走。"
    }
    ActivePage {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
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
        val triggers = state.finishedTriggerHistory
        if (triggers != null) {
            WalkPanel { TriggerHistoryDetails("本次音乐触发", triggers, state.finishedWalkId) }
        } else {
            Text("本次音乐触发记录不可用", color = TextMuted, fontSize = 14.sp)
        }
        Text(
            description,
            color = TextMuted,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
        val wavUnavailableReason = state.wavExportUnavailableReason
        if (wavUnavailableReason != null) {
            Text(wavUnavailableReason, color = WalkError, fontSize = 14.sp, textAlign = TextAlign.Center)
        } else {
            WalkOutlinedAction(
                label = when {
                    state.exportingWav -> "正在生成 WAV…"
                    state.exportedWavUri != null -> "分享 / 保存 WAV"
                    else -> "生成 WAV 并保存"
                },
                onClick = { state.exportedWavUri?.let(onShareWav) ?: onExportWav() },
                enabled = !state.exportingWav,
                modifier = Modifier.fillMaxWidth(),
                accent = AuroraCyan,
            )
        }
        if (state.selectedScene?.isLocalImport != true) {
            EchoActions(
                recordLabel = "在此留一段回声",
                listLabel = "我的回声",
                onRecordEcho = onRecordEcho,
                onOpenEchoList = onOpenEchoList,
                recordEnabled = state.finishedLocation != null &&
                    state.selectedScene?.isLocalImport == false,
            )
        }
        WalkPrimaryButton("回到发现", onClick = onBackToDiscover,
            enabled = !state.exportingWav && state.deletingHistoryId == null)
        FinishedHistory(state, onDeleteHistory)
    }
}

@Composable
private fun FinishedHistory(state: WalkUiState, onDeleteHistory: (String) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pendingId by rememberSaveable { mutableStateOf<String?>(null) }
    val records = state.walkHistory
    val pending = records.firstOrNull { it.id == pendingId }
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { pendingId = null },
            containerColor = SlatePanel,
            title = { Text("删除这条本机行走记录？", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(pending.displayTitle, color = TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(pending.displayStart, color = TextMuted)
                    Text("仅删除本机摘要，无法撤销。系统媒体库中的 WAV 会保留。", color = TextPrimary)
                    if (pending.id == state.finishedWalkId && state.wavExportUnavailableReason == null) {
                        val message = when {
                            state.exportingWav -> "本次 WAV 将继续生成，完成后仍可分享。"
                            state.exportedWavUri != null -> "仍可在本页分享本次 WAV。"
                            else -> "仍可在本页生成并分享本次 WAV。"
                        }
                        Text(message, color = TextMuted)
                    }
                }
            },
            confirmButton = {
                WalkTextAction("删除", {
                    pendingId = null
                    onDeleteHistory(pending.id)
                }, WalkError, enabled = state.deletingHistoryId == null)
            },
            dismissButton = { WalkTextAction("取消", { pendingId = null }, AuroraCyan) },
        )
    }
    WalkPanel {
        Text(
            "本机行走记录",
            modifier = Modifier.semantics { heading() },
            color = TextPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (state.walkHistoryPartial) {
            Text("部分本机记录无法读取；为保留原文件，历史暂不可写入或删除。",
                color = WalkError, fontSize = 14.sp)
        }
        state.walkHistoryError?.let { Text(it, color = WalkError, fontSize = 14.sp) }
        if (records.isEmpty()) {
            if (state.walkHistoryError == null) {
                Text(if (state.walkHistoryLoading) "正在读取…" else "暂无已保存记录", color = TextMuted, fontSize = 14.sp)
            }
            return@WalkPanel
        }
        SummaryRow("已保存", "${records.size} 次 · 完走 ${records.count { it.result == WalkFinishResult.COMPLETED }} 次")
        records.take(if (expanded) records.size else 3).forEach { entry ->
            HorizontalDivider(color = ContourLine)
            val result = when (entry.result) {
                WalkFinishResult.COMPLETED -> "完走"
                WalkFinishResult.ENDED_EARLY -> "提前结束"
                WalkFinishResult.UNVERIFIED -> "未验证"
            }
            val current = entry.id == state.finishedWalkId
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(entry.displayTitle, color = TextPrimary, fontSize = 15.sp)
                    Text(if (current) "本次 · ${entry.displayStart}" else entry.displayStart,
                        color = TextMuted, fontSize = 13.sp)
                }
                WalkTextAction(
                    label = if (state.deletingHistoryId == entry.id) "删除中…" else "删除",
                    onClick = { pendingId = entry.id },
                    color = WalkError,
                    enabled = state.deletingHistoryId == null && !state.walkHistoryPartial,
                )
            }
            if (state.failedHistoryDeleteId == entry.id) {
                Text("删除失败，记录已保留。请重试。", color = WalkError, fontSize = 14.sp)
            }
            val eventDetails = entry.replayEventCount?.let { "$it 条重放事件" }
                ?: "${entry.eventCount} 条环境事件（旧记录计数）"
            val details = "$result · ${formatDistance(entry.distanceM)} · ${formatDuration(entry.displayDurationMs)} · $eventDetails"
            Text(
                when {
                    current && state.exportingWav -> "$details · 正在生成 WAV…"
                    entry.exportedWavUri != null -> "$details · 已导出 WAV"
                    else -> details
                },
                color = TextMuted, fontSize = 13.sp,
            )
            entry.triggerHistory?.let { TriggerHistoryDetails("音乐触发", it, entry.id) }
        }
        if (records.size > 3) {
            WalkTextAction(if (expanded) "收起记录" else "查看全部 ${records.size} 条",
                { expanded = !expanded }, AuroraCyan, enabled = state.deletingHistoryId == null)
        }
    }
}

@Composable
private fun TriggerHistoryDetails(title: String, history: WalkTriggerHistory, walkId: String?) {
    var expanded by rememberSaveable(walkId) { mutableStateOf(false) }
    val summary = "$title · 共 ${history.total} 次"
    if (history.events.isEmpty()) {
        Text(summary, color = TextMuted, fontSize = 14.sp)
        return
    }
    WalkTextAction("$summary · " + if (expanded) "收起" else "展开", { expanded = !expanded }, AuroraCyan)
    if (history.total > history.events.size.toLong()) {
        Text("仅保留前 ${history.events.size} 条明细", color = TextMuted, fontSize = 13.sp)
    }
    if (!expanded) return
    Text(
        "小节不计暂停时间。这里只记录引擎接受的触发动作，不含连续调节。请求切段不代表已经切换。",
        color = TextMuted, fontSize = 13.sp,
    )
    for (event in history.events) {
        Text(event.description(), color = TextPrimary, fontSize = 14.sp)
    }
}

private fun WalkTriggerEvent.description(): String {
    val reason = when (kind) {
        1 -> "进区"
        2 -> "离区"
        3 -> "路线进度"
        4 -> "相遇"
        else -> "音乐触发"
    }
    val actions = buildList {
        if ((flags and 1) != 0) add("调整分轨音量")
        if ((flags and 2) != 0) add("调整混响")
        if ((flags and 4) != 0) add("请求切段")
    }
    val conditions = buildList {
        if ((flags and 8) != 0) add("驻足")
        if ((flags and 16) != 0) add("天气")
        if ((flags and 32) != 0) add("日照")
    }
    val qualifier = if (conditions.isEmpty()) "" else conditions.joinToString("、", "（条件：", "）")
    val displayBar = if (barIndex == Long.MAX_VALUE) "超出显示范围" else (barIndex + 1).toString()
    return "第 $displayBar 小节 · $reason$qualifier：${actions.joinToString("、")}"
}

private val WalkHistoryEntry.displayTitle: String get() = sceneTitle.ifBlank { sceneId.ifBlank { "未知作品" } }
private val WalkHistoryEntry.displayStart: String get() = "${historyTimeFormatter.format(Instant.ofEpochMilli(startedAtUtcMs))} UTC"

private val historyTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
    .withZone(ZoneOffset.UTC)

@Composable
private fun FinishedSummary(state: WalkUiState) {
    WalkPanel {
        SummaryRow("行走距离", formatDistance(state.walkedDistanceM))
        SummaryRow("用时", formatDuration(state.walkDurationMs))
        SummaryRow("结束乐段", state.playback?.segmentId?.ifBlank { "—" } ?: "—")
    }
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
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
                .padding(WALK_PAGE_PADDING),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(WALK_SECTION_SPACING, Alignment.CenterVertically),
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
    recordEnabled: Boolean = true,
) {
    val labelStyle = MaterialTheme.typography.labelLarge
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val labelWidth = with(LocalDensity.current) {
            ((maxWidth - WALK_ITEM_SPACING) / 2 - WALK_CARD_PADDING * 2).toPx()
        }
        val longestLabel = listOf(recordLabel, listLabel).maxOf { label ->
            textMeasurer.measure(AnnotatedString(label), style = labelStyle, softWrap = false).size.width
        }
        if (longestLabel <= labelWidth) {
            Row(horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING)) {
                WalkOutlinedAction(recordLabel, onRecordEcho, Modifier.weight(1f), accent = EchoViolet,
                    enabled = recordEnabled)
                WalkOutlinedAction(listLabel, onOpenEchoList, Modifier.weight(1f), accent = EchoViolet)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING)) {
                WalkOutlinedAction(recordLabel, onRecordEcho, Modifier.fillMaxWidth(), accent = EchoViolet,
                    enabled = recordEnabled)
                WalkOutlinedAction(listLabel, onOpenEchoList, Modifier.fillMaxWidth(), accent = EchoViolet)
            }
        }
    }
}

@Composable
internal fun WalkPrimaryButton(label: String, onClick: () -> Unit, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        colors = walkFilledActionColors(),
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
