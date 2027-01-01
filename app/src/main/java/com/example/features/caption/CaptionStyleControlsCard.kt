package com.example.features.caption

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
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
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.roundToInt

private enum class CaptionPopoverTarget {
    BACKGROUND_RADIUS_SIZE,
    TEXT_COLOR,
    SHADOW,
    STROKE
}

/**
 * Caption Style Card with 3 tabs:
 * - Style: Row View (Sentence/Word), Highlight (ON/OFF background-only locked to WORD level
 *          + existing UnifiedColorButton + Background arrow popup for Radius & Size)
 * - Color: Text Color, Shadow, Stroke — each with independent ON/OFF toggle + anchored floating popover
 *          opened strictly when tapping the row label/arrow (NOT when toggling the switch).
 * - Emoji: Single ON/OFF toggle. Word-level emojis are always generated in the background.
 */
@Composable
fun CaptionStyleControlsCard(
    styleSettings: CaptionStyleSettings,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    var activeTab by remember { mutableStateOf(CaptionStyleTab.STYLE) }
    var activePopover by remember { mutableStateOf<CaptionPopoverTarget?>(null) }
    var anchorTopPx by remember { mutableIntStateOf(0) }
    var anchorHeightPx by remember { mutableIntStateOf(0) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Card header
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

        // Top tabs: Style | Color | Emoji
        CaptionSegmentedSelector(
            options = listOf(
                SegmentedOption(
                    value = CaptionStyleTab.STYLE,
                    label = stringResource(R.string.caption_tab_style),
                    testTag = "caption_tab_style"
                ),
                SegmentedOption(
                    value = CaptionStyleTab.COLOR,
                    label = stringResource(R.string.caption_tab_color),
                    testTag = "caption_tab_color"
                ),
                SegmentedOption(
                    value = CaptionStyleTab.EMOJI,
                    label = stringResource(R.string.caption_tab_emoji),
                    testTag = "caption_tab_emoji"
                )
            ),
            selectedValue = activeTab,
            onSelect = { activeTab = it }
        )

        when (activeTab) {
            CaptionStyleTab.STYLE -> {
                StyleTabContent(
                    styleSettings = styleSettings,
                    onUpdateStyleSettings = onUpdateStyleSettings,
                    onOpenBackgroundPopup = { top, height ->
                        anchorTopPx = top
                        anchorHeightPx = height
                        activePopover = CaptionPopoverTarget.BACKGROUND_RADIUS_SIZE
                    }
                )
            }

            CaptionStyleTab.COLOR -> {
                ColorTabContent(
                    styleSettings = styleSettings,
                    onUpdateStyleSettings = onUpdateStyleSettings,
                    onOpenPopover = { target, top, height ->
                        anchorTopPx = top
                        anchorHeightPx = height
                        activePopover = target
                    }
                )
            }

            CaptionStyleTab.EMOJI -> {
                EmojiTabContent(
                    enabled = styleSettings.emojiEnabled,
                    onToggle = { enabled ->
                        onUpdateStyleSettings { it.copy(emojiEnabled = enabled) }
                    }
                )
            }
        }
    }

    // Anchored floating popovers — tapping outside closes popover while keeping all values saved
    when (activePopover) {
        CaptionPopoverTarget.BACKGROUND_RADIUS_SIZE -> {
            CaptionAnchoredFloatingPopover(
                title = stringResource(R.string.caption_bg_settings_label),
                anchorTopWindowPx = anchorTopPx,
                anchorHeightPx = anchorHeightPx,
                onDismiss = { activePopover = null },
                testTag = "caption_popover_background"
            ) {
                BackgroundRadiusSizePopoverContent(
                    radiusPercent = styleSettings.highlightRadiusPercent,
                    sizePercent = styleSettings.highlightSizePercent,
                    onRadiusChange = { r -> onUpdateStyleSettings { it.copy(highlightRadiusPercent = r) } },
                    onSizeChange = { s -> onUpdateStyleSettings { it.copy(highlightSizePercent = s) } },
                    onResetSize = { onUpdateStyleSettings { it.copy(highlightSizePercent = 24) } }
                )
            }
        }

        CaptionPopoverTarget.TEXT_COLOR -> {
            CaptionAnchoredFloatingPopover(
                title = stringResource(R.string.caption_color_text_title),
                anchorTopWindowPx = anchorTopPx,
                anchorHeightPx = anchorHeightPx,
                onDismiss = { activePopover = null },
                testTag = "caption_popover_text_color"
            ) {
                TextColorPopoverContent(
                    settings = styleSettings,
                    onUpdate = onUpdateStyleSettings
                )
            }
        }

        CaptionPopoverTarget.SHADOW -> {
            CaptionAnchoredFloatingPopover(
                title = stringResource(R.string.caption_color_shadow_title),
                anchorTopWindowPx = anchorTopPx,
                anchorHeightPx = anchorHeightPx,
                onDismiss = { activePopover = null },
                testTag = "caption_popover_shadow"
            ) {
                ShadowPopoverContent(
                    settings = styleSettings,
                    onUpdate = onUpdateStyleSettings
                )
            }
        }

        CaptionPopoverTarget.STROKE -> {
            CaptionAnchoredFloatingPopover(
                title = stringResource(R.string.caption_color_stroke_title),
                anchorTopWindowPx = anchorTopPx,
                anchorHeightPx = anchorHeightPx,
                onDismiss = { activePopover = null },
                testTag = "caption_popover_stroke"
            ) {
                StrokePopoverContent(
                    settings = styleSettings,
                    onUpdate = onUpdateStyleSettings
                )
            }
        }

        null -> Unit
    }
}

@Composable
private fun StyleTabContent(
    styleSettings: CaptionStyleSettings,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit,
    onOpenBackgroundPopup: (topWindowPx: Int, heightPx: Int) -> Unit
) {
    val palette = LocalS5Palette.current

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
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
                onSelect = { mode -> onUpdateStyleSettings { it.copy(rowView = mode) } }
            )
        }

        // 2. Highlight (Locked to WORD level in backend; toggle + color picker + Background popup)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.caption_highlight_label),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.sp
                )
                Switch(
                    checked = styleSettings.highlightEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateStyleSettings { it.copy(highlightEnabled = enabled) }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = palette.onPrimaryAction,
                        checkedTrackColor = palette.accentBlue,
                        uncheckedThumbColor = palette.textSecondary,
                        uncheckedTrackColor = palette.cardRecessed
                    ),
                    modifier = Modifier.testTag("caption_highlight_toggle")
                )
            }

            // Existing color button / wheel / triangle / HEX / opacity picker style kept intact
            UnifiedColorButton(
                colorArgb = styleSettings.highlightColorArgb,
                onColorChange = { argb ->
                    onUpdateStyleSettings { it.copy(highlightColorArgb = argb) }
                },
                label = stringResource(R.string.caption_highlight_color),
                testTag = "caption_highlight_color_button"
            )

            // Arrow button row — opens floating popup with ONLY Radius & Size controls
            var bgRowTop by remember { mutableIntStateOf(0) }
            var bgRowHeight by remember { mutableIntStateOf(0) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .onGloballyPositioned { coords ->
                        bgRowTop = coords.positionInWindow().y.roundToInt()
                        bgRowHeight = coords.size.height
                    }
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.cardRecessed)
                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) {
                        onOpenBackgroundPopup(bgRowTop, bgRowHeight)
                    }
                    .padding(horizontal = 12.dp)
                    .testTag("caption_bg_settings_row"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.DrawingAndMask.fillColor,
                        contentDescription = null,
                        tint = palette.accentBlue,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.caption_bg_settings_label),
                        color = palette.textPrimary,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "R ${styleSettings.highlightRadiusPercent}% • S ${styleSettings.highlightSizePercent}%",
                        color = palette.textSecondary,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 11.sp
                    )
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = palette.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmojiTabContent(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val palette = LocalS5Palette.current

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .border(
                    width = 1.dp,
                    color = if (enabled) palette.accentBlue.copy(alpha = 0.45f) else palette.borderSubtle,
                    shape = RoundedCornerShape(12.dp)
                )
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = AppIcons.EffectsAndDepth.sparkle,
                    contentDescription = null,
                    tint = if (enabled) palette.accentBlue else palette.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.caption_emoji_toggle_label),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
            }

            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = palette.onPrimaryAction,
                    checkedTrackColor = palette.accentBlue,
                    uncheckedThumbColor = palette.textSecondary,
                    uncheckedTrackColor = palette.cardElevated
                ),
                modifier = Modifier.testTag("caption_emoji_toggle")
            )
        }

        Text(
            text = stringResource(R.string.caption_emoji_hint),
            color = palette.textSecondary,
            fontFamily = InterFont,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
    }
}

@Composable
private fun ColorTabContent(
    styleSettings: CaptionStyleSettings,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit,
    onOpenPopover: (target: CaptionPopoverTarget, topWindowPx: Int, heightPx: Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 1. Text Color
        val textSummary = if (styleSettings.textColorPaintMode == CaptionPaintMode.GRADIENT) {
            stringResource(R.string.caption_paint_mode_gradient)
        } else {
            "#%06X".format(styleSettings.textColorArgb.toInt() and 0xFFFFFF)
        }
        CaptionFloatingOptionRow(
            icon = AppIcons.DrawingAndMask.fillColor,
            label = stringResource(R.string.caption_color_text_title),
            summary = textSummary,
            enabled = styleSettings.textColorEnabled,
            onToggle = { enabled -> onUpdateStyleSettings { it.copy(textColorEnabled = enabled) } },
            onOpenPopover = { top, height -> onOpenPopover(CaptionPopoverTarget.TEXT_COLOR, top, height) },
            testTagPrefix = "caption_color_text"
        )

        // 2. Shadow (+ Outer Glow inside popup)
        val shadowSummary = buildString {
            append("${styleSettings.shadowOpacityPercent}% • B${styleSettings.shadowBlurRadius}")
            if (styleSettings.shadowOuterGlowEnabled) append(" • Glow")
        }
        CaptionFloatingOptionRow(
            icon = AppIcons.EffectsAndDepth.vignette,
            label = stringResource(R.string.caption_color_shadow_title),
            summary = shadowSummary,
            enabled = styleSettings.shadowEnabled,
            onToggle = { enabled -> onUpdateStyleSettings { it.copy(shadowEnabled = enabled) } },
            onOpenPopover = { top, height -> onOpenPopover(CaptionPopoverTarget.SHADOW, top, height) },
            testTagPrefix = "caption_color_shadow"
        )

        // 3. Stroke (Color / Gradient + Width inside popup)
        val strokeSummary = "${
            if (styleSettings.strokePaintMode == CaptionPaintMode.GRADIENT)
                stringResource(R.string.caption_paint_mode_gradient)
            else stringResource(R.string.caption_paint_mode_color)
        } • W${styleSettings.strokeWidth}"
        CaptionFloatingOptionRow(
            icon = AppIcons.DrawingAndMask.brush,
            label = stringResource(R.string.caption_color_stroke_title),
            summary = strokeSummary,
            enabled = styleSettings.strokeEnabled,
            onToggle = { enabled -> onUpdateStyleSettings { it.copy(strokeEnabled = enabled) } },
            onOpenPopover = { top, height -> onOpenPopover(CaptionPopoverTarget.STROKE, top, height) },
            testTagPrefix = "caption_color_stroke"
        )
    }
}

/**
 * Option row with strictly separated controls:
 * - Tapping the label/arrow area ALWAYS opens its floating popover (even if switch is OFF).
 * - Tapping the Switch on the right ONLY toggles ON/OFF (never opens or closes popover).
 */
@Composable
private fun CaptionFloatingOptionRow(
    icon: ImageVector,
    label: String,
    summary: String,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onOpenPopover: (topWindowPx: Int, heightPx: Int) -> Unit,
    testTagPrefix: String
) {
    val palette = LocalS5Palette.current
    var rowTopPx by remember { mutableIntStateOf(0) }
    var rowHeightPx by remember { mutableIntStateOf(0) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp)
            .onGloballyPositioned { coords ->
                rowTopPx = coords.positionInWindow().y.roundToInt()
                rowHeightPx = coords.size.height
            }
            .clip(RoundedCornerShape(12.dp))
            .background(palette.cardRecessed)
            .border(
                width = 1.dp,
                color = if (enabled) palette.accentBlue.copy(alpha = 0.45f) else palette.borderSubtle,
                shape = RoundedCornerShape(12.dp)
            )
            .padding(start = 12.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button) {
                    onOpenPopover(rowTopPx, rowHeightPx)
                }
                .padding(horizontal = 4.dp)
                .testTag("${testTagPrefix}_row"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) palette.accentBlue else palette.textSecondary,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = summary,
                    color = palette.textSecondary,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = "Open $label options",
                tint = palette.textSecondary,
                modifier = Modifier.size(20.dp)
            )
        }

        Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onPrimaryAction,
                checkedTrackColor = palette.accentBlue,
                uncheckedThumbColor = palette.textSecondary,
                uncheckedTrackColor = palette.cardElevated
            ),
            modifier = Modifier.testTag("${testTagPrefix}_toggle")
        )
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
            val bgColor = if (isSelected) palette.accentBlue else Color.Transparent
            val textColor = if (isSelected) palette.onPrimaryAction else palette.textSecondary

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
