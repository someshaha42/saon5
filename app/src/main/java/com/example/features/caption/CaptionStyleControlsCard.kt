package com.example.features.caption

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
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
 * Caption Style Card with 4 tabs:
 * - Style: Row View (Sentence/Word), Highlight (ON/OFF background-only locked to WORD level
 *          + existing UnifiedColorButton + Background arrow popup for Radius & Size)
 * - Color: Text Color, Shadow, Stroke — each with independent ON/OFF toggle + anchored floating popover
 *          opened strictly when tapping the row label/arrow (NOT when toggling the switch).
 * - Font: System Font default + importable custom .ttf/.otf/.ttc fonts with automatic
 *         script/glyph fallback to System Font preserving weight and slant.
 * - Motion: None + 10 caption animation styles synced between live preview and exported MP4.
 */
@Composable
fun CaptionStyleControlsCard(
    styleSettings: CaptionStyleSettings,
    importedFonts: List<ImportedCaptionFont>,
    activeCaptionSampleText: String,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit,
    onImportFontClick: () -> Unit,
    onSelectFont: (String?) -> Unit,
    onDeleteFont: (String) -> Unit,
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

        // Top tabs: Style | Color | Font | Motion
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
                    value = CaptionStyleTab.FONT,
                    label = stringResource(R.string.caption_tab_font),
                    testTag = "caption_tab_font"
                ),
                SegmentedOption(
                    value = CaptionStyleTab.ANIMATION,
                    label = stringResource(R.string.caption_tab_animation),
                    testTag = "caption_tab_animation"
                )
            ),
            selectedValue = activeTab,
            onSelect = { activeTab = it },
            labelFontSizeSp = 12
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

            CaptionStyleTab.FONT -> {
                FontTabContent(
                    importedFonts = importedFonts,
                    selectedFontId = styleSettings.selectedFontId,
                    activeCaptionSampleText = activeCaptionSampleText,
                    onImportFontClick = onImportFontClick,
                    onSelectFont = onSelectFont,
                    onDeleteFont = onDeleteFont
                )
            }

            CaptionStyleTab.ANIMATION -> {
                AnimationTabContent(
                    styleSettings = styleSettings,
                    onUpdateStyleSettings = onUpdateStyleSettings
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
private fun FontTabContent(
    importedFonts: List<ImportedCaptionFont>,
    selectedFontId: String?,
    activeCaptionSampleText: String,
    onImportFontClick: () -> Unit,
    onSelectFont: (String?) -> Unit,
    onDeleteFont: (String) -> Unit
) {
    val palette = LocalS5Palette.current
    val selectedFont = remember(importedFonts, selectedFontId) {
        selectedFontId?.let { id -> importedFonts.firstOrNull { it.id == id } }
    }
    val resolvedForCaption = remember(selectedFont, activeCaptionSampleText) {
        CaptionFontManager.resolveCaptionFont(selectedFont, activeCaptionSampleText)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Import font button (.ttf / .otf / .ttc)
        Button(
            onClick = onImportFontClick,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlue,
                contentColor = palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("caption_font_import_button")
        ) {
            Icon(
                imageVector = AppIcons.Media.upload,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.caption_font_import),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp
            )
        }

        // Script mismatch fallback notice (e.g. English font selected for Hindi/Bengali captions)
        if (selectedFont != null && resolvedForCaption.isFallbackToSystem) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.accentBlueSurface)
                    .border(1.dp, palette.accentBlue.copy(alpha = 0.28f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp)
            ) {
                Text(
                    text = stringResource(R.string.caption_font_script_fallback_note),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
            }
        }

        // 1. Default System Font row
        val isSystemSelected = selectedFont == null
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .border(
                    width = 1.dp,
                    color = if (isSystemSelected) palette.accentBlue else palette.borderSubtle,
                    shape = RoundedCornerShape(12.dp)
                )
                .clickable(role = Role.RadioButton) { onSelectFont(null) }
                .semantics { selected = isSystemSelected }
                .padding(horizontal = 14.dp)
                .testTag("caption_font_system_row"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.caption_font_system),
                    color = palette.textPrimary,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.caption_font_system_subtitle),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (isSystemSelected) {
                Icon(
                    imageVector = AppIcons.Common.checkCircle,
                    contentDescription = null,
                    tint = palette.accentBlue,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // 2. Imported fonts listed line by line
        if (importedFonts.isEmpty()) {
            Text(
                text = stringResource(R.string.caption_font_empty_hint),
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        } else {
            importedFonts.forEach { font ->
                val isSelected = font.id == selectedFontId
                val previewResolved = remember(font) {
                    CaptionFontManager.resolveCaptionFont(font, font.displayName)
                }
                val weightLabel = remember(font) {
                    CaptionFontManager.describeWeight(font)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.cardRecessed)
                        .border(
                            width = 1.dp,
                            color = if (isSelected) palette.accentBlue else palette.borderSubtle,
                            shape = RoundedCornerShape(12.dp)
                        )
                        .clickable(role = Role.RadioButton) { onSelectFont(font.id) }
                        .semantics { selected = isSelected }
                        .padding(start = 14.dp, end = 4.dp)
                        .testTag("caption_font_row_${font.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = font.displayName,
                            color = palette.textPrimary,
                            fontFamily = previewResolved.fontFamily,
                            fontWeight = previewResolved.fontWeight,
                            fontStyle = previewResolved.fontStyle,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = weightLabel,
                            color = palette.textSecondary,
                            fontFamily = JetBrainsMonoFont,
                            fontSize = 10.sp,
                            maxLines = 1
                        )
                    }
                    if (isSelected) {
                        Icon(
                            imageVector = AppIcons.Common.checkCircle,
                            contentDescription = null,
                            tint = palette.accentBlue,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = { onDeleteFont(font.id) },
                        modifier = Modifier.testTag("caption_font_delete_${font.id}")
                    ) {
                        Icon(
                            imageVector = AppIcons.Common.deleteOutlined,
                            contentDescription = stringResource(R.string.cd_caption_delete_font, font.displayName),
                            tint = palette.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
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

@Composable
private fun AnimationTabContent(
    styleSettings: CaptionStyleSettings,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit
) {
    val palette = LocalS5Palette.current
    val selectedStyle = styleSettings.animationStyle
    val accentPreviewColor = remember(styleSettings.highlightColorArgb) {
        Color(styleSettings.highlightColorArgb.toInt())
    }
    val presets = remember {
        CaptionAnimationStyle.entries.filter { it != CaptionAnimationStyle.NONE }
    }
    val presetRows = remember(presets) { presets.chunked(2) }
    val capabilities = remember(selectedStyle) {
        CaptionAnimationEngine.capabilitiesFor(selectedStyle)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.caption_animation_hint),
            color = palette.textSecondary,
            fontFamily = InterFont,
            fontSize = 11.sp,
            lineHeight = 16.sp
        )

        // Full-width Classic Static ("None") option
        CaptionAnimationPresetCard(
            style = CaptionAnimationStyle.NONE,
            isSelected = selectedStyle == CaptionAnimationStyle.NONE,
            accentPreviewColor = accentPreviewColor,
            onClick = {
                onUpdateStyleSettings { cur ->
                    CaptionAnimationEngine.applyAnimationPreset(CaptionAnimationStyle.NONE, cur)
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        // Balanced 5 x 2 grid for all 10 reference presets (applies full authentic look + motion)
        presetRows.forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                pair.forEach { style ->
                    CaptionAnimationPresetCard(
                        style = style,
                        isSelected = selectedStyle == style,
                        accentPreviewColor = accentPreviewColor,
                        onClick = {
                            onUpdateStyleSettings { cur ->
                                CaptionAnimationEngine.applyAnimationPreset(style, cur)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
                if (pair.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 2.dp),
            color = palette.borderSubtle
        )

        if (!capabilities.hasAnyControls) {
            Text(
                text = stringResource(R.string.caption_anim_none_controls_note),
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                modifier = Modifier.testTag("caption_anim_none_note")
            )
        } else {
            AnimationDynamicControlsSection(
                style = selectedStyle,
                capabilities = capabilities,
                styleSettings = styleSettings,
                onUpdateStyleSettings = onUpdateStyleSettings
            )
        }
    }
}

@Composable
private fun AnimationDynamicControlsSection(
    style: CaptionAnimationStyle,
    capabilities: CaptionAnimationCapabilities,
    styleSettings: CaptionStyleSettings,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit
) {
    val palette = LocalS5Palette.current
    val (titleRes, _) = captionAnimationStrings(style)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.cardRecessed)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(14.dp))
            .padding(12.dp)
            .testTag("caption_anim_dynamic_controls"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Section Header + Reset Look button to snap back to the reference video's preset look
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.caption_anim_controls_title, stringResource(titleRes)),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = {
                    onUpdateStyleSettings { cur ->
                        CaptionAnimationEngine.applyAnimationPreset(style, cur)
                    }
                },
                modifier = Modifier.testTag("caption_anim_reset_look")
            ) {
                Text(
                    text = stringResource(R.string.caption_anim_reset_look),
                    color = palette.accentBlue,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.sp
                )
            }
        }

        // 1. Highlight Box controls (ONLY for SLIDING_BOX, ZOOM_BOX)
        if (capabilities.showHighlightBox) {
            UnifiedColorButton(
                colorArgb = styleSettings.highlightColorArgb,
                onColorChange = { argb ->
                    onUpdateStyleSettings { it.copy(highlightEnabled = true, highlightColorArgb = argb) }
                },
                label = stringResource(R.string.caption_anim_ctrl_box_color),
                testTag = "caption_anim_box_color_button"
            )
            AnimationCompactSlider(
                label = stringResource(R.string.caption_anim_ctrl_box_radius),
                value = styleSettings.highlightRadiusPercent,
                range = 0..100,
                valueText = "${styleSettings.highlightRadiusPercent}%",
                onValueChange = { r -> onUpdateStyleSettings { it.copy(highlightRadiusPercent = r) } },
                testTag = "caption_anim_box_radius_slider"
            )
            AnimationCompactSlider(
                label = stringResource(R.string.caption_anim_ctrl_box_size),
                value = styleSettings.highlightSizePercent,
                range = 0..100,
                valueText = "${styleSettings.highlightSizePercent}%",
                onValueChange = { s -> onUpdateStyleSettings { it.copy(highlightSizePercent = s) } },
                testTag = "caption_anim_box_size_slider"
            )
        }

        // 2. Active / Sweep Color picker (ONLY for KARAOKE_SWEEP, COLOR_GLOW)
        if (capabilities.showActiveTintColor) {
            val tintLabel = stringResource(
                if (capabilities.isKaraokeTint) R.string.caption_anim_ctrl_sweep_color
                else R.string.caption_anim_ctrl_active_color
            )
            UnifiedColorButton(
                colorArgb = styleSettings.highlightColorArgb,
                onColorChange = { argb ->
                    onUpdateStyleSettings { it.copy(highlightEnabled = true, highlightColorArgb = argb) }
                },
                label = tintLabel,
                testTag = "caption_anim_active_color_button"
            )
        }

        // 3. Glow toggle + Intensity slider (ONLY for SLIDING_BOX, COLOR_GLOW, ZOOM_BOX)
        if (capabilities.showGlow) {
            AnimationCompactToggleRow(
                label = stringResource(R.string.caption_anim_ctrl_glow),
                checked = styleSettings.animGlowEnabled,
                onCheckedChange = { enabled ->
                    onUpdateStyleSettings { it.copy(animGlowEnabled = enabled) }
                },
                testTag = "caption_anim_glow_toggle"
            )
            if (styleSettings.animGlowEnabled) {
                AnimationCompactSlider(
                    label = stringResource(R.string.caption_anim_ctrl_glow_intensity),
                    value = styleSettings.animGlowIntensityPercent,
                    range = 0..100,
                    valueText = "${styleSettings.animGlowIntensityPercent}%",
                    onValueChange = { v -> onUpdateStyleSettings { it.copy(animGlowIntensityPercent = v) } },
                    testTag = "caption_anim_glow_intensity_slider"
                )
            }
        }

        // 4. Upcoming / Unspoken Opacity slider (ONLY for SPOTLIGHT_DIM, KARAOKE_SWEEP)
        if (capabilities.showDimOpacity) {
            AnimationCompactSlider(
                label = stringResource(R.string.caption_anim_ctrl_dim_opacity),
                value = styleSettings.animDimOpacityPercent,
                range = 5..80,
                valueText = "${styleSettings.animDimOpacityPercent}%",
                onValueChange = { v -> onUpdateStyleSettings { it.copy(animDimOpacityPercent = v) } },
                testTag = "caption_anim_dim_opacity_slider"
            )
        }

        // 5. Base Text Color picker
        if (capabilities.showTextColor) {
            UnifiedColorButton(
                colorArgb = styleSettings.textColorArgb,
                onColorChange = { argb ->
                    onUpdateStyleSettings {
                        it.copy(
                            textColorEnabled = true,
                            textColorPaintMode = CaptionPaintMode.COLOR,
                            textColorArgb = argb
                        )
                    }
                },
                label = stringResource(R.string.caption_anim_ctrl_text_color),
                testTag = "caption_anim_text_color_button"
            )
        }

        // 6. Border / Stroke controls (ONLY for animations that have outline stroke)
        if (capabilities.showStroke) {
            HorizontalDivider(color = palette.borderSubtle.copy(alpha = 0.6f))
            AnimationCompactToggleRow(
                label = stringResource(R.string.caption_anim_ctrl_stroke),
                checked = styleSettings.strokeEnabled,
                onCheckedChange = { enabled ->
                    onUpdateStyleSettings { it.copy(strokeEnabled = enabled) }
                },
                testTag = "caption_anim_stroke_toggle"
            )
            if (styleSettings.strokeEnabled) {
                UnifiedColorButton(
                    colorArgb = styleSettings.strokeColorArgb,
                    onColorChange = { argb ->
                        onUpdateStyleSettings {
                            it.copy(
                                strokePaintMode = CaptionPaintMode.COLOR,
                                strokeColorArgb = argb
                            )
                        }
                    },
                    label = stringResource(R.string.caption_anim_ctrl_stroke_color),
                    testTag = "caption_anim_stroke_color_button"
                )
                AnimationCompactSlider(
                    label = stringResource(R.string.caption_anim_ctrl_stroke_width),
                    value = styleSettings.strokeWidth,
                    range = 1..20,
                    valueText = "${styleSettings.strokeWidth}px",
                    onValueChange = { w -> onUpdateStyleSettings { it.copy(strokeWidth = w) } },
                    testTag = "caption_anim_stroke_width_slider"
                )
            }
        }

        // 7. Shadow controls (ONLY for animations that have drop shadow)
        if (capabilities.showShadow) {
            HorizontalDivider(color = palette.borderSubtle.copy(alpha = 0.6f))
            AnimationCompactToggleRow(
                label = stringResource(R.string.caption_anim_ctrl_shadow),
                checked = styleSettings.shadowEnabled,
                onCheckedChange = { enabled ->
                    onUpdateStyleSettings { it.copy(shadowEnabled = enabled) }
                },
                testTag = "caption_anim_shadow_toggle"
            )
            if (styleSettings.shadowEnabled) {
                UnifiedColorButton(
                    colorArgb = styleSettings.shadowColorArgb,
                    onColorChange = { argb ->
                        onUpdateStyleSettings { it.copy(shadowColorArgb = argb) }
                    },
                    label = stringResource(R.string.caption_anim_ctrl_shadow_color),
                    testTag = "caption_anim_shadow_color_button"
                )
                AnimationCompactSlider(
                    label = stringResource(R.string.caption_anim_ctrl_shadow_opacity),
                    value = styleSettings.shadowOpacityPercent,
                    range = 0..100,
                    valueText = "${styleSettings.shadowOpacityPercent}%",
                    onValueChange = { o -> onUpdateStyleSettings { it.copy(shadowOpacityPercent = o) } },
                    testTag = "caption_anim_shadow_opacity_slider"
                )
                AnimationCompactSlider(
                    label = stringResource(R.string.caption_anim_ctrl_shadow_blur),
                    value = styleSettings.shadowBlurRadius,
                    range = 0..30,
                    valueText = "${styleSettings.shadowBlurRadius}px",
                    onValueChange = { b -> onUpdateStyleSettings { it.copy(shadowBlurRadius = b) } },
                    testTag = "caption_anim_shadow_blur_slider"
                )
                if (capabilities.showShadowOffsetY) {
                    AnimationCompactSlider(
                        label = stringResource(R.string.caption_anim_ctrl_shadow_offset_y),
                        value = styleSettings.shadowOffsetY,
                        range = -12..16,
                        valueText = "${styleSettings.shadowOffsetY}px",
                        onValueChange = { y -> onUpdateStyleSettings { it.copy(shadowOffsetY = y) } },
                        testTag = "caption_anim_shadow_offset_y_slider"
                    )
                }
            }
        }
    }
}

@Composable
private fun AnimationCompactToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    val palette = LocalS5Palette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onPrimaryAction,
                checkedTrackColor = palette.accentBlue,
                uncheckedThumbColor = palette.textSecondary,
                uncheckedTrackColor = palette.cardElevated
            ),
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun AnimationCompactSlider(
    label: String,
    value: Int,
    range: IntRange,
    valueText: String,
    onValueChange: (Int) -> Unit,
    testTag: String
) {
    val palette = LocalS5Palette.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp
            )
            Text(
                text = valueText,
                color = palette.textPrimary,
                fontFamily = JetBrainsMonoFont,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp
            )
        }
        Slider(
            value = value.toFloat().coerceIn(range.first.toFloat(), range.last.toFloat()),
            onValueChange = { onValueChange(it.roundToInt().coerceIn(range.first, range.last)) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = palette.accentBlue,
                activeTrackColor = palette.accentBlue,
                inactiveTrackColor = palette.cardElevated
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag)
        )
    }
}

@Composable
private fun CaptionAnimationPresetCard(
    style: CaptionAnimationStyle,
    isSelected: Boolean,
    accentPreviewColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val (titleRes, hintRes) = captionAnimationStrings(style)
    val borderColor = if (isSelected) palette.accentBlue else palette.borderSubtle
    val containerColor = if (isSelected) palette.accentBlueSurface else palette.cardRecessed

    Row(
        modifier = modifier
            .height(58.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor)
            .border(
                width = if (isSelected) 1.5.dp else 1.dp,
                color = borderColor,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { selected = isSelected }
            .padding(horizontal = 10.dp)
            .testTag("caption_anim_${style.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AnimationStyleMiniGlyph(
            style = style,
            primaryColor = if (isSelected) palette.accentBlue else palette.textPrimary,
            highlightColor = accentPreviewColor,
            mutedColor = palette.textSecondary.copy(alpha = 0.45f),
            badgeBg = palette.cardElevated
        )

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(hintRes),
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (isSelected) {
            Icon(
                imageVector = AppIcons.Common.checkCircle,
                contentDescription = null,
                tint = palette.accentBlue,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun AnimationStyleMiniGlyph(
    style: CaptionAnimationStyle,
    primaryColor: Color,
    highlightColor: Color,
    mutedColor: Color,
    badgeBg: Color
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(badgeBg),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val w = size.width
            val h = size.height
            val cy = h * 0.5f

            when (style) {
                CaptionAnimationStyle.NONE -> {
                    drawLine(
                        color = primaryColor,
                        start = Offset(w * 0.14f, cy),
                        end = Offset(w * 0.86f, cy),
                        strokeWidth = 2.6.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                CaptionAnimationStyle.TYPEWRITER -> {
                    drawLine(
                        color = primaryColor,
                        start = Offset(w * 0.12f, cy),
                        end = Offset(w * 0.62f, cy),
                        strokeWidth = 2.4.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = highlightColor,
                        start = Offset(w * 0.74f, h * 0.24f),
                        end = Offset(w * 0.74f, h * 0.76f),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                CaptionAnimationStyle.WORD_BUILD -> {
                    drawRoundRect(
                        color = primaryColor,
                        topLeft = Offset(w * 0.08f, h * 0.38f),
                        size = Size(w * 0.26f, h * 0.24f),
                        cornerRadius = CornerRadius(2.dp.toPx())
                    )
                    drawRoundRect(
                        color = primaryColor.copy(alpha = 0.65f),
                        topLeft = Offset(w * 0.40f, h * 0.38f),
                        size = Size(w * 0.24f, h * 0.24f),
                        cornerRadius = CornerRadius(2.dp.toPx())
                    )
                    drawRoundRect(
                        color = mutedColor,
                        topLeft = Offset(w * 0.70f, h * 0.38f),
                        size = Size(w * 0.22f, h * 0.24f),
                        cornerRadius = CornerRadius(2.dp.toPx())
                    )
                }

                CaptionAnimationStyle.SPOTLIGHT_DIM -> {
                    drawLine(
                        color = primaryColor,
                        start = Offset(w * 0.08f, cy),
                        end = Offset(w * 0.46f, cy),
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = mutedColor,
                        start = Offset(w * 0.58f, cy),
                        end = Offset(w * 0.92f, cy),
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                CaptionAnimationStyle.WORD_POP -> {
                    drawRoundRect(
                        color = highlightColor.copy(alpha = 0.28f),
                        topLeft = Offset(w * 0.14f, h * 0.18f),
                        size = Size(w * 0.72f, h * 0.64f),
                        cornerRadius = CornerRadius(4.dp.toPx())
                    )
                    drawCircle(
                        color = primaryColor,
                        radius = w * 0.18f,
                        center = Offset(w * 0.5f, cy)
                    )
                }

                CaptionAnimationStyle.SLIDING_BOX -> {
                    drawRoundRect(
                        color = highlightColor,
                        topLeft = Offset(w * 0.08f, h * 0.26f),
                        size = Size(w * 0.42f, h * 0.48f),
                        cornerRadius = CornerRadius(4.dp.toPx())
                    )
                    drawLine(
                        color = mutedColor,
                        start = Offset(w * 0.60f, cy),
                        end = Offset(w * 0.90f, cy),
                        strokeWidth = 2.6.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                CaptionAnimationStyle.FADE -> {
                    drawCircle(
                        color = primaryColor.copy(alpha = 0.25f),
                        radius = w * 0.34f,
                        center = Offset(w * 0.38f, cy)
                    )
                    drawCircle(
                        color = primaryColor.copy(alpha = 0.85f),
                        radius = w * 0.22f,
                        center = Offset(w * 0.60f, cy)
                    )
                }

                CaptionAnimationStyle.KARAOKE_SWEEP -> {
                    drawLine(
                        color = highlightColor,
                        start = Offset(w * 0.08f, cy),
                        end = Offset(w * 0.56f, cy),
                        strokeWidth = 3.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = highlightColor.copy(alpha = 0.28f),
                        start = Offset(w * 0.58f, cy),
                        end = Offset(w * 0.92f, cy),
                        strokeWidth = 3.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                CaptionAnimationStyle.CLEAN_RISE -> {
                    drawLine(
                        color = primaryColor,
                        start = Offset(w * 0.5f, h * 0.76f),
                        end = Offset(w * 0.5f, h * 0.24f),
                        strokeWidth = 2.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = primaryColor,
                        start = Offset(w * 0.28f, h * 0.44f),
                        end = Offset(w * 0.5f, h * 0.22f),
                        strokeWidth = 2.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = primaryColor,
                        start = Offset(w * 0.72f, h * 0.44f),
                        end = Offset(w * 0.5f, h * 0.22f),
                        strokeWidth = 2.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                CaptionAnimationStyle.COLOR_GLOW -> {
                    drawCircle(
                        color = highlightColor.copy(alpha = 0.30f),
                        radius = w * 0.38f,
                        center = Offset(w * 0.5f, cy)
                    )
                    drawCircle(
                        color = highlightColor,
                        radius = w * 0.19f,
                        center = Offset(w * 0.5f, cy)
                    )
                }

                CaptionAnimationStyle.ZOOM_BOX -> {
                    drawRoundRect(
                        color = primaryColor.copy(alpha = 0.45f),
                        topLeft = Offset(w * 0.10f, h * 0.16f),
                        size = Size(w * 0.80f, h * 0.68f),
                        cornerRadius = CornerRadius(4.dp.toPx()),
                        style = Stroke(width = 1.6.dp.toPx())
                    )
                    drawRoundRect(
                        color = highlightColor,
                        topLeft = Offset(w * 0.26f, h * 0.34f),
                        size = Size(w * 0.48f, h * 0.32f),
                        cornerRadius = CornerRadius(3.dp.toPx())
                    )
                }
            }
        }
    }
}

private fun captionAnimationStrings(style: CaptionAnimationStyle): Pair<Int, Int> = when (style) {
    CaptionAnimationStyle.NONE -> R.string.caption_anim_none to R.string.caption_anim_none_hint
    CaptionAnimationStyle.TYPEWRITER -> R.string.caption_anim_typewriter to R.string.caption_anim_typewriter_hint
    CaptionAnimationStyle.WORD_BUILD -> R.string.caption_anim_word_build to R.string.caption_anim_word_build_hint
    CaptionAnimationStyle.SPOTLIGHT_DIM -> R.string.caption_anim_spotlight_dim to R.string.caption_anim_spotlight_dim_hint
    CaptionAnimationStyle.WORD_POP -> R.string.caption_anim_word_pop to R.string.caption_anim_word_pop_hint
    CaptionAnimationStyle.SLIDING_BOX -> R.string.caption_anim_sliding_box to R.string.caption_anim_sliding_box_hint
    CaptionAnimationStyle.FADE -> R.string.caption_anim_fade to R.string.caption_anim_fade_hint
    CaptionAnimationStyle.KARAOKE_SWEEP -> R.string.caption_anim_karaoke_sweep to R.string.caption_anim_karaoke_sweep_hint
    CaptionAnimationStyle.CLEAN_RISE -> R.string.caption_anim_clean_rise to R.string.caption_anim_clean_rise_hint
    CaptionAnimationStyle.COLOR_GLOW -> R.string.caption_anim_color_glow to R.string.caption_anim_color_glow_hint
    CaptionAnimationStyle.ZOOM_BOX -> R.string.caption_anim_zoom_box to R.string.caption_anim_zoom_box_hint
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
    onSelect: (T) -> Unit,
    labelFontSizeSp: Int = 13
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
                    fontSize = labelFontSizeSp.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
