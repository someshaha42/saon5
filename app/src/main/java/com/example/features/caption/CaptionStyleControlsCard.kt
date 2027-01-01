package com.example.features.caption

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.features.panels.tools.UnifiedColorButton
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.LocalS5Palette

/**
 * Caption Style controls card:
 * 1. Row View — Sentence | Word (strictly single row)
 * 2. Highlight — Sentence | Word | Letter + Unified Color Picker panel
 * 3. Animation — Simple | Span
 */
@Composable
fun CaptionStyleControlsCard(
    styleSettings: CaptionStyleSettings,
    onSelectRowView: (CaptionRowViewMode) -> Unit,
    onSelectHighlightMode: (CaptionHighlightMode) -> Unit,
    onHighlightColorChange: (Long) -> Unit,
    onSelectAnimationMode: (CaptionAnimationMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = AppIcons.Common.tune,
                contentDescription = null,
                tint = palette.accentBlue,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = stringResource(R.string.caption_style_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
        }

        // 1. Row View (Sentence | Word)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.caption_row_view_label),
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp
            )
            CaptionSegmentedSelector(
                options = listOf(
                    SegmentedOption(
                        value = CaptionRowViewMode.SENTENCE,
                        label = stringResource(R.string.caption_row_sentence),
                        testTag = "caption_row_sentence"
                    ),
                    SegmentedOption(
                        value = CaptionRowViewMode.WORD,
                        label = stringResource(R.string.caption_row_word),
                        testTag = "caption_row_word"
                    )
                ),
                selectedValue = styleSettings.rowView,
                onSelect = onSelectRowView
            )
        }

        // 2. Highlight (Sentence | Word | Letter) + Color panel
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.caption_highlight_label),
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp
            )
            CaptionSegmentedSelector(
                options = listOf(
                    SegmentedOption(
                        value = CaptionHighlightMode.SENTENCE,
                        label = stringResource(R.string.caption_highlight_sentence),
                        testTag = "caption_highlight_sentence"
                    ),
                    SegmentedOption(
                        value = CaptionHighlightMode.WORD,
                        label = stringResource(R.string.caption_highlight_word),
                        testTag = "caption_highlight_word"
                    ),
                    SegmentedOption(
                        value = CaptionHighlightMode.LETTER,
                        label = stringResource(R.string.caption_highlight_letter),
                        testTag = "caption_highlight_letter"
                    )
                ),
                selectedValue = styleSettings.highlightMode,
                onSelect = onSelectHighlightMode
            )

            // Reuses the existing wheel / SV triangle / HEX / vertical opacity picker dialog
            UnifiedColorButton(
                colorArgb = styleSettings.highlightColorArgb,
                onColorChange = onHighlightColorChange,
                label = stringResource(R.string.caption_highlight_color),
                testTag = "caption_highlight_color_button"
            )
        }

        // 3. Animation (Simple | Span)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.caption_animation_label),
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp
            )
            CaptionSegmentedSelector(
                options = listOf(
                    SegmentedOption(
                        value = CaptionAnimationMode.SIMPLE,
                        label = stringResource(R.string.caption_animation_simple),
                        testTag = "caption_anim_simple"
                    ),
                    SegmentedOption(
                        value = CaptionAnimationMode.SPAN,
                        label = stringResource(R.string.caption_animation_span),
                        testTag = "caption_anim_span"
                    )
                ),
                selectedValue = styleSettings.animationMode,
                onSelect = onSelectAnimationMode
            )
        }
    }
}

private data class SegmentedOption<T>(
    val value: T,
    val label: String,
    val testTag: String
)

@Composable
private fun <T> CaptionSegmentedSelector(
    options: List<SegmentedOption<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit
) {
    val palette = LocalS5Palette.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.cardRecessed)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        options.forEach { option ->
            val isSelected = option.value == selectedValue
            val bgColor by animateColorAsState(
                targetValue = if (isSelected) palette.accentBlue else Color.Transparent,
                animationSpec = tween(140),
                label = "segment_bg"
            )
            val textColor by animateColorAsState(
                targetValue = if (isSelected) palette.onPrimaryAction else palette.textSecondary,
                animationSpec = tween(140),
                label = "segment_text"
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(9.dp))
                    .background(bgColor)
                    .clickable(role = Role.Tab) { onSelect(option.value) }
                    .semantics { selected = isSelected }
                    .testTag(option.testTag),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.label,
                    color = textColor,
                    fontFamily = InterFont,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
