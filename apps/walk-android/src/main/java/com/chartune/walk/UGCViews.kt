package com.chartune.walk

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val UGC_ACTION_MIN_HEIGHT = 48.dp
private val UGC_GENERATE_MIN_HEIGHT = 52.dp
private val UGC_STEP_BADGE_MIN_SIZE = 20.dp
private val UGC_AUDITION_SPEEDS = listOf(1.0, 5.0, 10.0, 20.0)

/**
 * 「把这条路写成歌」: template -> route -> marks -> draft ->
 * audition / submit, in one scrolling overlay in the house style,
 * mirroring iOS UGCViews.swift.
 *
 * [draftMap] renders the generated nodes on the region map (the
 * MapAdapter lives in MainActivity); [onStartVoiceMark] lets the
 * host request RECORD_AUDIO before recording starts.
 */
@Composable
internal fun UgcOverlay(
    viewModel: UGCViewModel,
    authToken: String,
    onSetAuthToken: (String) -> Unit,
    onStartVoiceMark: () -> Unit,
    draftMap: @Composable (List<GeoPoint>) -> Unit,
    onClose: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var emotionNote by remember { mutableStateOf("") }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use {
                    it.readBytes()
                }
            }.getOrNull()
            if (bytes != null) {
                viewModel.addPhotoMark(bytes, note = "")
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.cancelVoiceMark()
            viewModel.stopAudition()
            viewModel.stopTrackRecording()
        }
    }

    WalkOverlay(
        title = "把这条路写成歌",
        subtitle = "选个风格，走一遍，沿途打点，剩下的交给径音",
        onClose = onClose,
    ) {
        OutlinedTextField(
            value = state.title,
            onValueChange = viewModel::setTitle,
            label = { Text("给这首歌起个名字（例如：毕业那天的湖边）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = echoTextFieldColors(),
        )

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            StepTitle(1, "选音乐模板")
            SongTemplate.catalogue.forEach { template ->
                UgcTemplateCard(
                    template = template,
                    selected = state.template.id == template.id,
                    onSelect = { viewModel.setTemplate(template) },
                )
            }
        }

        UgcRoutePanel(state, viewModel)

        UgcMarksPanel(
            state = state,
            emotionNote = emotionNote,
            onEmotionNoteChange = { emotionNote = it },
            onAddEmotionMark = {
                viewModel.addEmotionMark(emotionNote)
                emotionNote = ""
            },
            onVoiceMark = if (state.isRecordingVoiceMark) viewModel::stopVoiceMark else onStartVoiceMark,
            onPickPhoto = { photoPicker.launch("image/*") },
            onRemoveMark = viewModel::removeMark,
        )
        UgcGenerateControls(
            canGenerate = viewModel.canGenerate(state),
            onGenerate = viewModel::generateDraft,
        )

        state.draft?.let { draft ->
            UgcDraftPanel(draft, state, viewModel, draftMap, authToken, onSetAuthToken)
        }
        if (state.savedDrafts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "我的草稿",
                    color = TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                state.savedDrafts.forEach { saved ->
                    UgcSavedDraftCard(
                        saved = saved,
                        onOpen = { viewModel.openSavedDraft(saved.id) },
                        onDelete = { viewModel.deleteSavedDraft(saved.id) },
                    )
                }
            }
        }
        UgcFeedback(state, onDismissError = viewModel::dismissError)
    }
}

@Composable
private fun UgcTemplateCard(template: SongTemplate, selected: Boolean, onSelect: () -> Unit) {
    WalkOverlayPanel(
        modifier = Modifier.clickable(onClick = onSelect),
        spacing = 3.dp,
        borderColor = if (selected) MorningAmber else ContourLine,
        borderWidth = 1.5.dp,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                template.name,
                color = TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Text("已选", color = MorningAmber, fontSize = 13.sp)
            }
        }
        Text(template.mood, color = TextMuted, fontSize = 12.sp)
        Text("${template.bpm.toInt()} BPM · ${template.key}", color = AuroraCyan, fontSize = 11.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UgcRoutePanel(state: UGCViewModel.UgcUiState, viewModel: UGCViewModel) {
    WalkOverlayPanel(spacing = 10.dp) {
        StepTitle(2, "选一段路")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            UGCViewModel.RouteMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.routeMode == mode,
                    onClick = { viewModel.setRouteMode(mode) },
                    label = { Text(mode.displayName) },
                    colors = ugcChipColors(),
                )
            }
        }
        when (state.routeMode) {
            UGCViewModel.RouteMode.TRACK -> UgcTrackControls(
                state = state,
                onToggleRecording = if (state.isRecordingTrack) {
                    viewModel::stopTrackRecording
                } else {
                    viewModel::startTrackRecording
                },
            )
            UGCViewModel.RouteMode.ENDPOINTS -> UgcEndpointControls(
                startSet = state.startPoint != null,
                endSet = state.endPoint != null,
                distanceM = viewModel.effectiveDistanceM(state),
                onSetStart = viewModel::setStartPoint,
                onSetEnd = viewModel::setEndPoint,
            )
        }
    }
}

@Composable
private fun UgcTrackControls(state: UGCViewModel.UgcUiState, onToggleRecording: () -> Unit) {
    val label = when {
        state.isRecordingTrack -> "走完了"
        state.track.isEmpty() -> "开始走，录轨迹"
        else -> "重新走一遍"
    }
    Button(
        onClick = onToggleRecording,
        modifier = Modifier.fillMaxWidth().heightIn(min = UGC_ACTION_MIN_HEIGHT),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (state.isRecordingTrack) EchoViolet else MorningAmber,
            contentColor = AbyssBlack,
        ),
        shape = WALK_CARD_SHAPE,
    ) {
        Text(label, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
    Text(
        "已录 ${formatDistance(state.trackDistanceM)} · ${state.track.size} 个轨迹点",
        color = AuroraCyan,
        fontSize = 12.sp,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UgcEndpointControls(
    startSet: Boolean,
    endSet: Boolean,
    distanceM: Double,
    onSetStart: () -> Unit,
    onSetEnd: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        OutlinedButton(onClick = onSetStart) {
            Text(if (startSet) "起点已定" else "把当前位置设为起点", color = MorningAmber)
        }
        OutlinedButton(onClick = onSetEnd) {
            Text(if (endSet) "终点已定" else "把当前位置设为终点", color = AuroraCyan)
        }
    }
    if (distanceM > 0) {
        Text("直线距离 ${formatDistance(distanceM)}", color = AuroraCyan, fontSize = 12.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UgcMarksPanel(
    state: UGCViewModel.UgcUiState,
    emotionNote: String,
    onEmotionNoteChange: (String) -> Unit,
    onAddEmotionMark: () -> Unit,
    onVoiceMark: () -> Unit,
    onPickPhoto: () -> Unit,
    onRemoveMark: (RouteMark) -> Unit,
) {
    WalkOverlayPanel(spacing = 10.dp) {
        StepTitle(3, "沿途打点（可选）")
        OutlinedTextField(
            value = emotionNote,
            onValueChange = onEmotionNoteChange,
            label = { Text("此刻的心情…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = echoTextFieldColors(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Button(
                onClick = onAddEmotionMark,
                modifier = Modifier.heightIn(min = UGC_ACTION_MIN_HEIGHT),
                colors = ButtonDefaults.buttonColors(
                    containerColor = EchoViolet,
                    contentColor = AbyssBlack,
                ),
                shape = WALK_CARD_SHAPE,
            ) {
                Text("情绪打点")
            }
            OutlinedButton(onClick = onVoiceMark) {
                Text(if (state.isRecordingVoiceMark) "录好了" else "语音标记", color = EchoViolet)
            }
            OutlinedButton(onClick = onPickPhoto) {
                Text("照片标记", color = RainBlue)
            }
        }
        state.marks.forEach { mark ->
            UgcMarkRow(mark, onDelete = { onRemoveMark(mark) })
        }
    }
}

@Composable
private fun UgcMarkRow(mark: RouteMark, onDelete: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            mark.note.ifBlank { mark.kind.displayName },
            color = TextPrimary,
            fontSize = 14.sp,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        Text(formatDistance(mark.distanceAlongM), color = TextMuted, fontSize = 12.sp)
        TextButton(onClick = onDelete) {
            Text("删除", color = Color(0xFFE57373))
        }
    }
}

@Composable
private fun UgcGenerateControls(canGenerate: Boolean, onGenerate: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StepTitle(4, "生成你的歌")
        Button(
            onClick = onGenerate,
            enabled = canGenerate,
            modifier = Modifier.fillMaxWidth().heightIn(min = UGC_GENERATE_MIN_HEIGHT),
            colors = ButtonDefaults.buttonColors(
                containerColor = MorningAmber,
                contentColor = AbyssBlack,
                disabledContainerColor = ContourLine,
                disabledContentColor = TextMuted,
            ),
            shape = WALK_CARD_SHAPE,
        ) {
            Text(
                "自动编排生成 score 草稿",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
        }
        if (!canGenerate) {
            Text("先走出至少 50 米的路线", color = TextMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun UgcDraftPanel(
    draft: UgcDraft,
    state: UGCViewModel.UgcUiState,
    viewModel: UGCViewModel,
    draftMap: @Composable (List<GeoPoint>) -> Unit,
    authToken: String,
    onSetAuthToken: (String) -> Unit,
) {
    WalkOverlayPanel {
        Text(draft.title, color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "${draft.template.name} · ${formatDistance(draft.totalDistanceM)} · " +
                "${draft.nodeCount} 个节点 · ${draft.marks.size} 个标记",
            color = AuroraCyan,
            fontSize = 12.sp,
        )
        if (state.draftNodes.isNotEmpty()) {
            draftMap(state.draftNodes.map { it.point })
        }
        UgcAuditionControls(
            state = state,
            totalDistanceM = draft.totalDistanceM,
            onToggleAudition = if (state.isAuditioning) viewModel::stopAudition else viewModel::startAudition,
            onSetSpeed = viewModel::setAuditionSpeedMultiplier,
        )
        OutlinedTextField(
            value = authToken,
            onValueChange = onSetAuthToken,
            label = { Text("提交访问令牌（JWT）") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            enabled = state.submittingDraftId == null,
            modifier = Modifier.fillMaxWidth(),
            colors = echoTextFieldColors(),
        )
        UgcSubmitButton(
            isSubmitting = state.submittingDraftId == draft.id,
            canSubmit = state.submittingDraftId == null,
            hasSubmitted = draft.submittedObjectKey != null,
            onSubmit = viewModel::submitDraft,
        )
        state.submissionErrors[draft.id]?.let { message ->
            Text(message, color = Color(0xFFE57373), fontSize = 14.sp)
        }
        draft.shareUrl?.let { shareUrl -> UgcShareButton(draft.title, shareUrl) }
    }
}

@Composable
private fun UgcAuditionControls(
    state: UGCViewModel.UgcUiState,
    totalDistanceM: Double,
    onToggleAudition: () -> Unit,
    onSetSpeed: (Double) -> Unit,
) {
    OutlinedButton(
        onClick = onToggleAudition,
        modifier = Modifier.fillMaxWidth().heightIn(min = UGC_ACTION_MIN_HEIGHT),
    ) {
        Text(
            if (state.isAuditioning) "停止试听" else "本地试听（虚拟行人）",
            color = if (state.isAuditioning) EchoViolet else AuroraCyan,
            textAlign = TextAlign.Center,
        )
    }
    UgcAuditionSpeeds(state.auditionSpeedMultiplier, onSetSpeed)
    if (state.isAuditioning) {
        LinearProgressIndicator(
            progress = {
                (state.auditionDistanceM / maxOf(totalDistanceM, 1.0)).toFloat().coerceIn(0f, 1f)
            },
            modifier = Modifier.fillMaxWidth(),
            color = MorningAmber,
            trackColor = ContourLine,
        )
        Text(
            "虚拟行人已走 ${formatDistance(state.auditionDistanceM)}",
            color = TextMuted,
            fontSize = 12.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UgcAuditionSpeeds(currentSpeed: Double, onSetSpeed: (Double) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("试听倍速", color = TextMuted, fontSize = 12.sp)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            UGC_AUDITION_SPEEDS.forEach { speed ->
                FilterChip(
                    selected = currentSpeed == speed,
                    onClick = { onSetSpeed(speed) },
                    label = { Text("${speed.toInt()}×") },
                    colors = ugcChipColors(),
                )
            }
        }
    }
}

@Composable
private fun UgcSubmitButton(
    isSubmitting: Boolean,
    canSubmit: Boolean,
    hasSubmitted: Boolean,
    onSubmit: () -> Unit,
) {
    Button(
        onClick = onSubmit,
        enabled = canSubmit,
        modifier = Modifier.fillMaxWidth().heightIn(min = UGC_ACTION_MIN_HEIGHT),
        colors = ButtonDefaults.buttonColors(containerColor = AuroraCyan, contentColor = AbyssBlack),
        shape = WALK_CARD_SHAPE,
    ) {
        if (isSubmitting) {
            CircularProgressIndicator(color = AbyssBlack, modifier = Modifier.size(20.dp))
        } else {
            Text(
                if (hasSubmitted) "重新提交" else "提交这首歌",
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun UgcShareButton(title: String, shareUrl: String) {
    val context = LocalContext.current
    val label = "把分享链接送给想送的人"
    OutlinedButton(
        onClick = {
            val intent = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "「$title」· 把这条路写成歌\n$shareUrl")
            context.startActivity(Intent.createChooser(intent, label))
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(label, color = MorningAmber, textAlign = TextAlign.Center)
    }
}

@Composable
private fun UgcSavedDraftCard(saved: UgcDraft, onOpen: () -> Unit, onDelete: () -> Unit) {
    val submissionStatus = if (saved.submittedObjectKey == null) "未提交" else "已提交"
    WalkOverlayPanel(spacing = 8.dp) {
        Text(saved.title, color = TextPrimary, fontSize = 15.sp)
        Text(
            "${saved.template.name} · ${formatDistance(saved.totalDistanceM)} · $submissionStatus",
            color = TextMuted,
            fontSize = 12.sp,
        )
        WalkOverlayCardActions {
            TextButton(onClick = onOpen) { Text("打开", color = MorningAmber) }
            TextButton(onClick = onDelete) { Text("删除", color = Color(0xFFE57373)) }
        }
    }
}

@Composable
private fun UgcFeedback(state: UGCViewModel.UgcUiState, onDismissError: () -> Unit) {
    state.statusMessage?.let { status ->
        Text(status, color = AuroraCyan, fontSize = 14.sp)
    }
    state.errorMessage?.let { error ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                error,
                color = Color(0xFFE57373),
                fontSize = 14.sp,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismissError) {
                Text("知道了", color = MorningAmber)
            }
        }
    }
}

@Composable
private fun ugcChipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MorningAmber,
    selectedLabelColor = AbyssBlack,
    labelColor = TextMuted,
)

@Composable
private fun StepTitle(step: Int, text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .sizeIn(minWidth = UGC_STEP_BADGE_MIN_SIZE, minHeight = UGC_STEP_BADGE_MIN_SIZE)
                .clip(CircleShape)
                .background(MorningAmber)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                step.toString(),
                color = AbyssBlack,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Text(
            text,
            color = TextPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
