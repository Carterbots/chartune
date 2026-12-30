package com.chartune.walk

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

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
            horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                modifier = Modifier.weight(1f).semantics { heading() },
                color = TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
            )
            WalkTextAction("关闭", onClose, TextMuted)
        }
        HorizontalDivider(thickness = WALK_BORDER_WIDTH, color = ContourLine)
        Column(
            modifier = Modifier.weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(WALK_PAGE_PADDING),
            verticalArrangement = Arrangement.spacedBy(WALK_SECTION_SPACING),
        ) {
            subtitle?.let { Text(it, color = TextMuted, fontSize = 14.sp) }
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WalkOverlayCardActions(content: @Composable () -> Unit) {
    HorizontalDivider(thickness = WALK_BORDER_WIDTH, color = ContourLine)
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        content()
    }
}
