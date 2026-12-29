package com.chartune.walk

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.sin

/**
 * Echo UI (docs/architecture.md §5.1: 回声紫 #B39DDB on abyss black), mirroring
 * iOS EchoViews.swift. Presented as a full-screen overlay from
 * MainActivity; recording itself is driven by EchoController.
 */

@Composable
internal fun EchoRecordOverlay(
    controller: EchoController,
    onStartRecording: () -> Unit,
    onClose: () -> Unit,
) {
    val state by controller.uiState.collectAsState()
    val recorderState by controller.recorder.state.collectAsState()
    var visibility by remember { mutableStateOf(EchoVisibility.PUBLIC) }
    var transcript by remember { mutableStateOf("") }

    var previousPhase by remember {
        mutableStateOf<EchoController.RecordPhase?>(null)
    }
    LaunchedEffect(state.recordPhase) {
        // Close only on the uploading -> idle transition (a
        // successful submit), never on first composition.
        if (previousPhase == EchoController.RecordPhase.UPLOADING &&
            state.recordPhase == EchoController.RecordPhase.IDLE
        ) {
            onClose()
        }
        previousPhase = state.recordPhase
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AbyssBlack),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "时空回声",
                        color = TextPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "在你站的地方，留下一段声音给未来的旅人",
                        color = TextMuted,
                        fontSize = 14.sp,
                    )
                }
                TextButton(onClick = {
                    if (state.recordPhase ==
                        EchoController.RecordPhase.RECORDING
                    ) {
                        controller.cancelRecording()
                    }
                    onClose()
                }) { Text("关闭", color = TextMuted) }
            }

            when (state.recordPhase) {
                EchoController.RecordPhase.IDLE -> EchoIdleCard(
                    onStartRecording = onStartRecording,
                )
                EchoController.RecordPhase.RECORDING -> EchoRecordingCard(
                    elapsedMs = recorderState.elapsedMs,
                    level = recorderState.level,
                    onStop = controller::stopRecording,
                    onCancel = {
                        controller.cancelRecording()
                        onClose()
                    },
                )
                EchoController.RecordPhase.REVIEWING,
                EchoController.RecordPhase.UPLOADING -> EchoReviewCard(
                    state = state,
                    visibility = visibility,
                    onVisibilityChange = { visibility = it },
                    transcript = transcript,
                    onTranscriptChange = { transcript = it },
                    onPreview = controller::previewDraft,
                    onSubmit = {
                        controller.submitDraft(visibility, transcript)
                    },
                    onDiscard = {
                        controller.discardDraft()
                        onClose()
                    },
                )
            }

            state.statusMessage?.let { status ->
                Text(status, color = EchoViolet, fontSize = 14.sp)
            }
            state.errorMessage?.let { error ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        error,
                        color = Color(0xFFE57373),
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = controller::dismissError) {
                        Text("知道了", color = EchoViolet)
                    }
                }
            }
        }
    }
}

@Composable
private fun EchoIdleCard(onStartRecording: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SlatePanel)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            "录 3~10 秒：环境音、哼唱，或一句话寄语",
            color = TextPrimary,
            fontSize = 14.sp,
        )
        Text(
            "公开回声经审核后，会在未来陌生人走近时响起",
            color = TextMuted,
            fontSize = 14.sp,
        )
        Text(
            "私密回声只有你重走这条路时听得见",
            color = TextMuted,
            fontSize = 14.sp,
        )
        Button(
            onClick = onStartRecording,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = EchoViolet,
                contentColor = AbyssBlack,
            ),
            shape = RoundedCornerShape(16.dp),
        ) {
            Text("开始录制", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun EchoRecordingCard(
    elapsedMs: Long,
    level: Float,
    onStop: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SlatePanel)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        LevelMeter(level = level)
        Text(
            "%.1f / 10 秒".format(elapsedMs / 1000.0),
            color = EchoViolet,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (elapsedMs < EchoProximity.MIN_DURATION_MS) {
            Text("至少录 3 秒", color = TextMuted, fontSize = 12.sp)
        }
        Button(
            onClick = onStop,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = EchoViolet,
                contentColor = AbyssBlack,
            ),
            shape = RoundedCornerShape(16.dp),
        ) {
            Text("录好了", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        TextButton(onClick = onCancel) {
            Text("取消", color = Color(0xFFE57373))
        }
    }
}

@Composable
private fun EchoReviewCard(
    state: EchoController.EchoUiState,
    visibility: EchoVisibility,
    onVisibilityChange: (EchoVisibility) -> Unit,
    transcript: String,
    onTranscriptChange: (String) -> Unit,
    onPreview: () -> Unit,
    onSubmit: () -> Unit,
    onDiscard: () -> Unit,
) {
    val uploading =
        state.recordPhase == EchoController.RecordPhase.UPLOADING
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SlatePanel)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        state.draft?.let { draft ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "已录 %.1f 秒 · %s".format(
                        draft.durationMs / 1000.0,
                        draft.sceneTitle,
                    ),
                    color = TextPrimary,
                    fontSize = 15.sp,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = onPreview) {
                    Text("试听", color = EchoViolet)
                }
            }
        }
        EchoVisibility.entries.forEach { option ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onVisibilityChange(option) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = visibility == option,
                    onClick = { onVisibilityChange(option) },
                    colors = RadioButtonDefaults.colors(
                        selectedColor = EchoViolet,
                        unselectedColor = TextMuted,
                    ),
                )
                Text(option.displayName, color = TextPrimary, fontSize = 14.sp)
            }
        }
        OutlinedTextField(
            value = transcript,
            onValueChange = onTranscriptChange,
            label = { Text("一句话说明（可选，帮助审核）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = echoTextFieldColors(),
        )
        Button(
            onClick = onSubmit,
            enabled = !uploading,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = EchoViolet,
                contentColor = AbyssBlack,
            ),
            shape = RoundedCornerShape(16.dp),
        ) {
            if (uploading) {
                CircularProgressIndicator(
                    color = AbyssBlack,
                    modifier = Modifier.size(22.dp),
                )
            } else {
                Text(
                    if (visibility == EchoVisibility.PUBLIC) {
                        "提交审核"
                    } else {
                        "保存私密回声"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        TextButton(onClick = onDiscard, enabled = !uploading) {
            Text("放弃这段", color = Color(0xFFE57373))
        }
    }
}

/** Input level as breathing violet bars, matching the walking UI. */
@Composable
private fun LevelMeter(level: Float) {
    Row(
        modifier = Modifier.height(56.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(24) { index ->
            val threshold = index / 24f
            val barHeight = 14 + 34 * abs(sin(index * 0.55)).toFloat()
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(barHeight.dp)
                    .clip(CircleShape)
                    .background(
                        if (level >= threshold) {
                            EchoViolet
                        } else {
                            TextMuted.copy(alpha = 0.25f)
                        }
                    )
            )
        }
    }
}

/**
 * Nearby Echoes (map markers live on the route map; this is the
 * list form) and my submissions with moderation status.
 */
@Composable
internal fun EchoListOverlay(
    controller: EchoController,
    onClose: () -> Unit,
) {
    val state by controller.uiState.collectAsState()
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AbyssBlack),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "回声",
                    color = TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onClose) {
                    Text("关闭", color = TextMuted)
                }
            }

            Text(
                "附近的回声",
                color = EchoViolet,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            val nearby = controller.nearbyByDistance()
            if (nearby.isEmpty()) {
                Text(
                    "这条路上还没有回声。走近回声标记时，它会自动响起。",
                    color = TextMuted,
                    fontSize = 14.sp,
                )
            }
            nearby.forEach { (echo, distanceM) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(SlatePanel)
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            echo.transcript.ifBlank {
                                if (echo.featured) {
                                    "精选回声"
                                } else {
                                    "一段时空回声"
                                }
                            },
                            color = TextPrimary,
                            fontSize = 15.sp,
                            maxLines = 1,
                        )
                        Text(
                            "${formatDistance(distanceM)} 外 · " +
                                "${echo.durationMs / 1000} 秒 · " +
                                "被听过 ${echo.playCount} 次",
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                    }
                    if (state.playingEchoId == echo.id) {
                        TextButton(onClick = controller::stopPlayback) {
                            Text("停止", color = EchoViolet)
                        }
                    } else {
                        TextButton(
                            onClick = { controller.playManually(echo) }
                        ) {
                            Text("播放", color = EchoViolet)
                        }
                    }
                    TextButton(
                        onClick = { controller.report(echo, "内容不适") }
                    ) {
                        Text("举报", color = TextMuted)
                    }
                }
            }

            Text(
                "我的回声",
                color = MorningAmber,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (state.myEchoes.isEmpty()) {
                Text("你还没有留下回声。", color = TextMuted, fontSize = 14.sp)
            }
            state.myEchoes.forEach { record ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(SlatePanel)
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            record.transcript.ifBlank { record.sceneTitle },
                            color = TextPrimary,
                            fontSize = 15.sp,
                            maxLines = 1,
                        )
                        Text(
                            (if (record.visibility == EchoVisibility.PUBLIC) {
                                "公开"
                            } else {
                                "私密"
                            }) + " · ${record.durationMs / 1000} 秒",
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                        if (record.moderationStatus ==
                            EchoModerationStatus.REJECTED &&
                            record.moderationReason.isNotBlank()
                        ) {
                            Text(
                                record.moderationReason,
                                color = Color(0xFFE57373),
                                fontSize = 12.sp,
                            )
                        }
                    }
                    ModerationChip(status = record.moderationStatus)
                    TextButton(
                        onClick = { controller.deleteMyEcho(record) }
                    ) {
                        Text("删除", color = Color(0xFFE57373))
                    }
                }
            }

            state.statusMessage?.let { status ->
                Text(status, color = EchoViolet, fontSize = 14.sp)
            }
            state.errorMessage?.let { error ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        error,
                        color = Color(0xFFE57373),
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = controller::dismissError) {
                        Text("知道了", color = EchoViolet)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ModerationChip(status: EchoModerationStatus) {
    val chipColor = when (status) {
        EchoModerationStatus.PENDING -> MorningAmber
        EchoModerationStatus.APPROVED -> AuroraCyan
        EchoModerationStatus.REJECTED -> Color(0xFFE57373)
    }
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(chipColor)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            status.displayName,
            color = AbyssBlack,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
internal fun echoTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = EchoViolet,
    unfocusedBorderColor = ContourLine,
    focusedLabelColor = EchoViolet,
    unfocusedLabelColor = TextMuted,
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
)
