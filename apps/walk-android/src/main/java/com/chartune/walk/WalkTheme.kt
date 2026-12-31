package com.chartune.walk

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

internal val WALK_PAGE_PADDING = 20.dp
internal val WALK_SECTION_SPACING = 20.dp
internal val WALK_ITEM_SPACING = 12.dp
internal val WALK_CARD_PADDING = 16.dp
internal val WALK_CARD_SHAPE = RoundedCornerShape(16.dp)
internal val WALK_MAP_SHAPE = RoundedCornerShape(20.dp)
internal val WALK_BORDER_WIDTH = 1.dp
internal val WALK_MIN_TOUCH_TARGET = 48.dp
internal val WALK_UGC_ENTRY_BORDER = EchoViolet.copy(alpha = 0.45f)
internal val WalkError = Color(0xFFE57373)

@Composable
internal fun WalkPanel(
    modifier: Modifier = Modifier,
    borderColor: Color = ContourLine,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(modifier)
            .clip(WALK_CARD_SHAPE)
            .background(SlatePanel)
            .border(WALK_BORDER_WIDTH, borderColor, WALK_CARD_SHAPE)
            .padding(WALK_CARD_PADDING),
        verticalArrangement = Arrangement.spacedBy(WALK_ITEM_SPACING),
        horizontalAlignment = horizontalAlignment,
        content = content,
    )
}

@Composable
internal fun walkTextFieldColors(accent: Color = MorningAmber) = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    cursorColor = accent,
    focusedBorderColor = accent,
    unfocusedBorderColor = ContourLine,
    focusedLabelColor = accent,
    unfocusedLabelColor = TextMuted,
    errorCursorColor = WalkError,
    errorBorderColor = WalkError,
    errorLabelColor = WalkError,
)

@Composable
internal fun WalkChoiceChip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    FilterChip(
        enabled = enabled,
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        modifier = Modifier.sizeIn(minWidth = WALK_MIN_TOUCH_TARGET, minHeight = WALK_MIN_TOUCH_TARGET),
        border = BorderStroke(WALK_BORDER_WIDTH, if (selected) MorningAmber else ContourLine),
            colors = FilterChipDefaults.filterChipColors(
            containerColor = SlatePanel,
            labelColor = TextMuted,
            selectedContainerColor = MorningAmber,
            selectedLabelColor = AbyssBlack,
        ),
    )
}

@Composable
internal fun walkFilledActionColors(accent: Color = MorningAmber) = ButtonDefaults.buttonColors(
    containerColor = accent,
    contentColor = AbyssBlack,
    disabledContainerColor = ContourLine,
    disabledContentColor = TextMuted,
)

@Composable
internal fun WalkOutlinedAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color = MorningAmber,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = WALK_CARD_PADDING, vertical = WALK_ITEM_SPACING),
    labelStyle: TextStyle = MaterialTheme.typography.labelLarge,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.sizeIn(minWidth = WALK_MIN_TOUCH_TARGET, minHeight = WALK_MIN_TOUCH_TARGET),
        shape = WALK_CARD_SHAPE,
        border = BorderStroke(WALK_BORDER_WIDTH, if (enabled) accent.copy(alpha = 0.55f) else ContourLine),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = accent, disabledContentColor = TextMuted),
        contentPadding = contentPadding,
    ) {
        Text(label, style = labelStyle, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun WalkTextAction(label: String, onClick: () -> Unit, color: Color, enabled: Boolean = true) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.sizeIn(minWidth = WALK_MIN_TOUCH_TARGET, minHeight = WALK_MIN_TOUCH_TARGET),
        colors = ButtonDefaults.textButtonColors(contentColor = color, disabledContentColor = TextMuted),
    ) {
        Text(label, textAlign = TextAlign.Center)
    }
}
