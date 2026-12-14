package com.chartune.walk

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
            viewModel.stopAudition()
            viewModel.stopTrackRecording()
        }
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
                        "把这条路写成歌",
                        color = TextPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "选个风格，走一遍，沿途打点，剩下的交给径音",
                        color = TextMuted,
                        fontSize = 14.sp,
                    )
                }
                TextButton(onClick = onClose) {
                    Text("关闭", color = TextMuted)
                }
            }

            OutlinedTextField(
                value = state.title,
                onValueChange = viewModel::setTitle,
                label = { Text("给这首歌起个名字（例如：毕业那天的湖边）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = echoTextFieldColors(),
            )

            // Step 1: template
            StepTitle(1, "选音乐模板")
            SongTemplate.catalogue.forEach { template ->
                val selected = state.template.id == template.id
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(SlatePanel)
                        .border(
                            width = 1.5.dp,
                            color = if (selected) {
                                MorningAmber
                            } else {
                                ContourLine
                            },
                            shape = RoundedCornerShape(14.dp),
                        )
                        .clickable { viewModel.setTemplate(template) }
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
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
                    Text(
                        "${template.bpm.toInt()} BPM · ${template.key}",
                        color = AuroraCyan,
                        fontSize = 11.sp,
                    )
                }
            }

            // Step 2: route
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SlatePanel)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StepTitle(2, "选一段路")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    UGCViewModel.RouteMode.entries.forEach { mode ->
                        FilterChip(
                            selected = state.routeMode == mode,
                            onClick = { viewModel.setRouteMode(mode) },
                            label = { Text(mode.displayName) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MorningAmber,
                                selectedLabelColor = AbyssBlack,
                                labelColor = TextMuted,
                            ),
                        )
                    }
                }
                if (state.routeMode == UGCViewModel.RouteMode.TRACK) {
                    if (state.isRecordingTrack) {
                        Button(
                            onClick = viewModel::stopTrackRecording,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = EchoViolet,
                                contentColor = AbyssBlack,
                            ),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text("走完了", fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Button(
                            onClick = viewModel::startTrackRecording,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MorningAmber,
                                contentColor = AbyssBlack,
                            ),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                if (state.track.isEmpty()) {
                                    "开始走，录轨迹"
                                } else {
                                    "重新走一遍"
                                },
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    Text(
                        "已录 ${formatDistance(state.trackDistanceM)}" +
                            " · ${state.track.size} 个轨迹点",
                        color = AuroraCyan,
                        fontSize = 12.sp,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = viewModel::setStartPoint,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                if (state.startPoint == null) {
                                    "把当前位置设为起点"
                                } else {
                                    "起点已定"
                                },
                                color = MorningAmber,
                            )
                        }
                        OutlinedButton(
                            onClick = viewModel::setEndPoint,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                if (state.endPoint == null) {
                                    "把当前位置设为终点"
                                } else {
                                    "终点已定"
                                },
                                color = AuroraCyan,
                            )
                        }
                    }
                    val distanceM = viewModel.effectiveDistanceM(state)
                    if (distanceM > 0) {
                        Text(
                            "直线距离 ${formatDistance(distanceM)}",
                            color = AuroraCyan,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            // Step 3: marks
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SlatePanel)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StepTitle(3, "沿途打点（可选）")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = emotionNote,
                        onValueChange = { emotionNote = it },
                        label = { Text("此刻的心情…") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        colors = echoTextFieldColors(),
                    )
                    Button(
                        onClick = {
                            viewModel.addEmotionMark(emotionNote)
                            emotionNote = ""
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EchoViolet,
                            contentColor = AbyssBlack,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("情绪打点")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state.isRecordingVoiceMark) {
                        OutlinedButton(
                            onClick = viewModel::stopVoiceMark,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("录好了", color = EchoViolet)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onStartVoiceMark,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("语音标记", color = EchoViolet)
                        }
                    }
                    OutlinedButton(
                        onClick = { photoPicker.launch("image/*") },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("照片标记", color = RainBlue)
                    }
                }
                state.marks.forEach { mark ->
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
                        Text(
                            formatDistance(mark.distanceAlongM),
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                        TextButton(
                            onClick = { viewModel.removeMark(mark) }
                        ) {
                            Text("删除", color = Color(0xFFE57373))
                        }
                    }
                }
            }

            // Step 4: generate
            StepTitle(4, "生成你的歌")
            Button(
                onClick = viewModel::generateDraft,
                enabled = viewModel.canGenerate(state),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MorningAmber,
                    contentColor = AbyssBlack,
                    disabledContainerColor = ContourLine,
                    disabledContentColor = TextMuted,
                ),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    "自动编排生成 score 草稿",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (!viewModel.canGenerate(state)) {
                Text(
                    "先走出至少 50 米的路线",
                    color = TextMuted,
                    fontSize = 12.sp,
                )
            }

            state.draft?.let { draft ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(SlatePanel)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        draft.title,
                        color = TextPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "${draft.template.name} · " +
                            "${formatDistance(draft.totalDistanceM)} · " +
                            "${draft.nodeCount} 个节点 · " +
                            "${draft.marks.size} 个标记",
                        color = AuroraCyan,
                        fontSize = 12.sp,
                    )
                    if (state.draftNodes.isNotEmpty()) {
                        draftMap(state.draftNodes.map { it.point })
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.isAuditioning) {
                            OutlinedButton(
                                onClick = viewModel::stopAudition,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("停止试听", color = EchoViolet)
                            }
                        } else {
                            OutlinedButton(
                                onClick = viewModel::startAudition,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("本地试听（虚拟行人）", color = AuroraCyan)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(1.0, 5.0, 10.0, 20.0).forEach { speed ->
                                FilterChip(
                                    selected =
                                        state.auditionSpeedMultiplier == speed,
                                    onClick = {
                                        viewModel
                                            .setAuditionSpeedMultiplier(speed)
                                    },
                                    label = { Text("${speed.toInt()}×") },
                                    colors = FilterChipDefaults
                                        .filterChipColors(
                                            selectedContainerColor =
                                                MorningAmber,
                                            selectedLabelColor = AbyssBlack,
                                            labelColor = TextMuted,
                                        ),
                                )
                            }
                        }
                    }
                    if (state.isAuditioning) {
                        LinearProgressIndicator(
                            progress = {
                                (state.auditionDistanceM /
                                    maxOf(draft.totalDistanceM, 1.0))
                                    .toFloat()
                                    .coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            color = MorningAmber,
                            trackColor = ContourLine,
                        )
                        Text(
                            "虚拟行人已走 " +
                                formatDistance(state.auditionDistanceM),
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                    }
                    Button(
                        onClick = viewModel::submitDraft,
                        enabled = !state.isSubmitting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AuroraCyan,
                            contentColor = AbyssBlack,
                        ),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        if (state.isSubmitting) {
                            CircularProgressIndicator(
                                color = AbyssBlack,
                                modifier = Modifier.size(20.dp),
                            )
                        } else {
                            Text(
                                if (draft.submittedObjectKey == null) {
                                    "提交这首歌"
                                } else {
                                    "重新提交"
                                },
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    draft.shareUrl?.let { shareUrl ->
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(
                                        Intent.EXTRA_TEXT,
                                        "「${draft.title}」· 把这条路写成歌\n$shareUrl",
                                    )
                                context.startActivity(
                                    Intent.createChooser(
                                        intent,
                                        "把分享链接送给想送的人",
                                    )
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("把分享链接送给想送的人", color = MorningAmber)
                        }
                    }
                }
            }

            if (state.savedDrafts.isNotEmpty()) {
                Text(
                    "我的草稿",
                    color = TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                state.savedDrafts.forEach { saved ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(SlatePanel)
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                saved.title,
                                color = TextPrimary,
                                fontSize = 15.sp,
                                maxLines = 1,
                            )
                            Text(
                                "${saved.template.name} · " +
                                    formatDistance(saved.totalDistanceM) +
                                    if (saved.submittedObjectKey == null) {
                                        " · 未提交"
                                    } else {
                                        " · 已提交"
                                    },
                                color = TextMuted,
                                fontSize = 12.sp,
                            )
                        }
                        TextButton(
                            onClick = { viewModel.openSavedDraft(saved) }
                        ) {
                            Text("打开", color = MorningAmber)
                        }
                        TextButton(
                            onClick = { viewModel.deleteSavedDraft(saved) }
                        ) {
                            Text("删除", color = Color(0xFFE57373))
                        }
                    }
                }
            }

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
                    TextButton(onClick = viewModel::dismissError) {
                        Text("知道了", color = MorningAmber)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun StepTitle(step: Int, text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(MorningAmber),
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
