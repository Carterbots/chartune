package com.chartune.walk

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private val OVERLAY_SECTION_SPACING = 20.dp
private val OVERLAY_PANEL_PADDING = 16.dp
private val OVERLAY_CLOSE_MIN_SIZE = 48.dp

@Composable
internal fun WalkOverlay(
    title: String,
    onClose: () -> Unit,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        WalkOverlayContent(title, subtitle, onClose, content)
    }
}

@Composable
private fun WalkOverlayContent(
    title: String,
    subtitle: String?,
    onClose: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(AbyssBlack).semantics { paneTitle = title }) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SlatePanel)
                .padding(horizontal = WALK_PAGE_PADDING, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                modifier = Modifier.weight(1f).semantics { heading() },
                color = TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(
                onClick = onClose,
                modifier = Modifier.sizeIn(
                    minWidth = OVERLAY_CLOSE_MIN_SIZE,
                    minHeight = OVERLAY_CLOSE_MIN_SIZE,
                ),
            ) {
                Text("关闭", color = TextMuted)
            }
        }
        HorizontalDivider(color = ContourLine)
        Column(
            modifier = Modifier.weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(WALK_PAGE_PADDING),
            verticalArrangement = Arrangement.spacedBy(OVERLAY_SECTION_SPACING),
        ) {
            subtitle?.let { Text(it, color = TextMuted, fontSize = 14.sp) }
            content()
        }
    }
}

@Composable
internal fun WalkOverlayPanel(
    modifier: Modifier = Modifier,
    spacing: Dp = 12.dp,
    borderColor: Color = ContourLine,
    borderWidth: Dp = 1.dp,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(WALK_CARD_SHAPE)
            .background(SlatePanel)
            .border(borderWidth, borderColor, WALK_CARD_SHAPE)
            .then(modifier)
            .padding(OVERLAY_PANEL_PADDING),
        verticalArrangement = Arrangement.spacedBy(spacing),
        horizontalAlignment = horizontalAlignment,
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WalkOverlayCardActions(content: @Composable () -> Unit) {
    HorizontalDivider(color = ContourLine)
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        content()
    }
}
