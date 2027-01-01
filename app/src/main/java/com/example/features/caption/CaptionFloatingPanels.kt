package com.example.features.caption

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.features.panels.tools.UnifiedColorButton
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.roundToInt

/**
 * Centered floating popover card anchored vertically near the tapped row.
 * - Never touches screen edges (generous horizontal margins).
 * - Tapping any empty area around it dismisses it while preserving all adjusted values.
 * - Light scrim keeps the live caption preview visible above while dragging sliders.
 */
@Composable
fun CaptionAnchoredFloatingPopover(
    title: String,
    anchorTopWindowPx: Int,
    anchorHeightPx: Int,
    onDismiss: () -> Unit,
    testTag: String,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = LocalS5Palette.current
    val density = LocalDensity.current
    var cardHeightPx by remember { mutableIntStateOf(0) }

    val backdropInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.22f))
                .clickable(
                    interactionSource = backdropInteraction,
                    indication = null,
                    onClick = onDismiss
                )
        ) {
            val containerHeightPx = with(density) { maxHeight.roundToPx().coerceAtLeast(1) }
            val safeMarginPx = with(density) { 28.dp.roundToPx() }
            val maxTopPx = (containerHeightPx - cardHeightPx - safeMarginPx).coerceAtLeast(safeMarginPx)
            val desiredTopPx = if (cardHeightPx > 0) {
                val centeredOnAnchor = anchorTopWindowPx + (anchorHeightPx / 2) - (cardHeightPx / 2)
                centeredOnAnchor.coerceIn(safeMarginPx, maxTopPx)
            } else {
                val fallbackMax = (containerHeightPx / 2).coerceAtLeast(safeMarginPx)
                anchorTopWindowPx.coerceIn(safeMarginPx, fallbackMax)
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(x = 0, y = desiredTopPx.coerceAtLeast(0)) }
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 396.dp)
                        .fillMaxWidth()
                        .onSizeChanged { cardHeightPx = it.height }
                        .shadow(18.dp, RoundedCornerShape(18.dp))
                        .clip(RoundedCornerShape(18.dp))
                        .background(palette.cardSurface)
                        .border(1.dp, palette.borderSubtle, RoundedCornerShape(18.dp))
                        .clickable(
                            interactionSource = cardInteraction,
                            indication = null,
                            onClick = {}
                        )
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                        .testTag(testTag),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = title,
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("${testTag}_close")
                        ) {
                            Icon(
                                imageVector = AppIcons.Common.close,
                                contentDescription = stringResource(R.string.cd_close),
                                tint = palette.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    content()
                }
            }
        }
    }
}

/**
 * Floating popup for Highlight Background — strictly the 2 controllers requested:
 * 1. Radius (0%..100%)
 * 2. Size (0%..100%, with Reset)
 */
@Composable
fun BackgroundRadiusSizePopoverContent(
    radiusPercent: Int,
    sizePercent: Int,
    onRadiusChange: (Int) -> Unit,
    onSizeChange: (Int) -> Unit,
    onResetSize: () -> Unit
) {
    CaptionLabeledSlider(
        label = stringResource(R.string.caption_bg_radius_label),
        valueText = "$radiusPercent%",
        value = radiusPercent.toFloat(),
        valueRange = 0f..100f,
        onValueChange = { onRadiusChange(it.roundToInt()) },
        testTag = "caption_bg_radius_slider"
    )

    CaptionLabeledSlider(
        label = stringResource(R.string.caption_bg_size_label),
        valueText = "$sizePercent%",
        value = sizePercent.toFloat(),
        valueRange = 0f..100f,
        onValueChange = { onSizeChange(it.roundToInt()) },
        onReset = onResetSize,
        testTag = "caption_bg_size_slider"
    )
}

/**
 * Floating popup for Color Tab -> 1. Text Color (Color | Gradient)
 */
@Composable
fun TextColorPopoverContent(
    settings: CaptionStyleSettings,
    onUpdate: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit
) {
    CaptionPaintModeSelector(
        selectedMode = settings.textColorPaintMode,
        onSelectMode = { mode -> onUpdate { it.copy(textColorPaintMode = mode) } },
        testTagPrefix = "caption_text_paint"
    )

    if (settings.textColorPaintMode == CaptionPaintMode.COLOR) {
        UnifiedColorButton(
            colorArgb = settings.textColorArgb,
            onColorChange = { argb -> onUpdate { it.copy(textColorArgb = argb) } },
            label = stringResource(R.string.caption_color_text_title),
            testTag = "caption_text_color_button"
        )
    } else {
        CaptionGradientSwatchRow(
            currentGradient = settings.textGradient,
            onSelectGradient = { grad -> onUpdate { it.copy(textGradient = grad) } },
            testTagPrefix = "caption_text_gradient"
        )
    }
}

/**
 * Floating popup for Color Tab -> 2. Shadow & Outer Glow
 */
@Composable
fun ShadowPopoverContent(
    settings: CaptionStyleSettings,
    onUpdate: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit
) {
    val palette = LocalS5Palette.current

    UnifiedColorButton(
        colorArgb = settings.shadowColorArgb,
        onColorChange = { argb -> onUpdate { it.copy(shadowColorArgb = argb) } },
        label = stringResource(R.string.caption_color_shadow_title),
        testTag = "caption_shadow_color_button"
    )

    CaptionLabeledSlider(
        label = stringResource(R.string.caption_shadow_opacity),
        valueText = "${settings.shadowOpacityPercent}%",
        value = settings.shadowOpacityPercent.toFloat(),
        valueRange = 0f..100f,
        onValueChange = { v -> onUpdate { it.copy(shadowOpacityPercent = v.roundToInt()) } },
        testTag = "caption_shadow_opacity_slider"
    )

    CaptionLabeledSlider(
        label = stringResource(R.string.caption_shadow_blur),
        valueText = "${settings.shadowBlurRadius}",
        value = settings.shadowBlurRadius.toFloat(),
        valueRange = 0f..50f,
        onValueChange = { v -> onUpdate { it.copy(shadowBlurRadius = v.roundToInt()) } },
        testTag = "caption_shadow_blur_slider"
    )

    // Outer Glow independent toggle
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.cardRecessed)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.caption_shadow_outer_glow),
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.Medium,
            fontSize = 13.sp
        )
        Switch(
            checked = settings.shadowOuterGlowEnabled,
            onCheckedChange = { enabled -> onUpdate { it.copy(shadowOuterGlowEnabled = enabled) } },
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onPrimaryAction,
                checkedTrackColor = palette.accentBlue,
                uncheckedThumbColor = palette.textSecondary,
                uncheckedTrackColor = palette.cardElevated
            ),
            modifier = Modifier.testTag("caption_shadow_outer_glow_switch")
        )
    }

    CaptionLabeledSlider(
        label = stringResource(R.string.caption_shadow_offset_x),
        valueText = "${settings.shadowOffsetX}",
        value = settings.shadowOffsetX.toFloat(),
        valueRange = -50f..50f,
        onValueChange = { v -> onUpdate { it.copy(shadowOffsetX = v.roundToInt()) } },
        onReset = { onUpdate { it.copy(shadowOffsetX = 0) } },
        testTag = "caption_shadow_offset_x_slider"
    )

    CaptionLabeledSlider(
        label = stringResource(R.string.caption_shadow_offset_y),
        valueText = "${settings.shadowOffsetY}",
        value = settings.shadowOffsetY.toFloat(),
        valueRange = -50f..50f,
        onValueChange = { v -> onUpdate { it.copy(shadowOffsetY = v.roundToInt()) } },
        onReset = { onUpdate { it.copy(shadowOffsetY = 0) } },
        testTag = "caption_shadow_offset_y_slider"
    )
}

/**
 * Floating popup for Color Tab -> 3. Stroke (Color | Gradient + Stroke Width)
 */
@Composable
fun StrokePopoverContent(
    settings: CaptionStyleSettings,
    onUpdate: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit
) {
    CaptionPaintModeSelector(
        selectedMode = settings.strokePaintMode,
        onSelectMode = { mode -> onUpdate { it.copy(strokePaintMode = mode) } },
        testTagPrefix = "caption_stroke_paint"
    )

    if (settings.strokePaintMode == CaptionPaintMode.COLOR) {
        UnifiedColorButton(
            colorArgb = settings.strokeColorArgb,
            onColorChange = { argb -> onUpdate { it.copy(strokeColorArgb = argb) } },
            label = stringResource(R.string.caption_color_stroke_title),
            testTag = "caption_stroke_color_button"
        )
    } else {
        CaptionGradientSwatchRow(
            currentGradient = settings.strokeGradient,
            onSelectGradient = { grad -> onUpdate { it.copy(strokeGradient = grad) } },
            testTagPrefix = "caption_stroke_gradient"
        )
    }

    CaptionLabeledSlider(
        label = stringResource(R.string.caption_stroke_width),
        valueText = "${settings.strokeWidth}",
        value = settings.strokeWidth.toFloat(),
        valueRange = 0f..40f,
        onValueChange = { v -> onUpdate { it.copy(strokeWidth = v.roundToInt()) } },
        onReset = { onUpdate { it.copy(strokeWidth = 8) } },
        testTag = "caption_stroke_width_slider"
    )
}

@Composable
private fun CaptionPaintModeSelector(
    selectedMode: CaptionPaintMode,
    onSelectMode: (CaptionPaintMode) -> Unit,
    testTagPrefix: String
) {
    val palette = LocalS5Palette.current
    val options = listOf(
        CaptionPaintMode.COLOR to stringResource(R.string.caption_paint_mode_color),
        CaptionPaintMode.GRADIENT to stringResource(R.string.caption_paint_mode_gradient)
    )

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
        options.forEach { (mode, label) ->
            val isSelected = mode == selectedMode
            val bgColor by animateColorAsState(
                targetValue = if (isSelected) palette.accentBlue else Color.Transparent,
                animationSpec = tween(140),
                label = "paint_mode_bg"
            )
            val textColor by animateColorAsState(
                targetValue = if (isSelected) palette.onPrimaryAction else palette.textSecondary,
                animationSpec = tween(140),
                label = "paint_mode_text"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(9.dp))
                    .background(bgColor)
                    .clickable(role = Role.Tab) { onSelectMode(mode) }
                    .semantics { selected = isSelected }
                    .testTag("${testTagPrefix}_${mode.name.lowercase()}"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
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

@Composable
private fun CaptionLabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    testTag: String,
    onReset: (() -> Unit)? = null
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
                fontSize = 12.sp
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = valueText,
                    color = palette.accentBlue,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
                if (onReset != null) {
                    TextButton(
                        onClick = onReset,
                        modifier = Modifier.testTag("${testTag}_reset")
                    ) {
                        Text(
                            text = stringResource(R.string.caption_reset),
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { onValueChange((value - 1f).coerceIn(valueRange.start, valueRange.endInclusive)) },
                modifier = Modifier.testTag("${testTag}_dec")
            ) {
                Icon(
                    imageVector = AppIcons.Common.remove,
                    contentDescription = "Decrease $label",
                    tint = palette.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Slider(
                value = value.coerceIn(valueRange.start, valueRange.endInclusive),
                onValueChange = onValueChange,
                valueRange = valueRange,
                colors = SliderDefaults.colors(
                    thumbColor = palette.accentBlue,
                    activeTrackColor = palette.accentBlue,
                    inactiveTrackColor = palette.cardRecessed
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag(testTag)
            )
            IconButton(
                onClick = { onValueChange((value + 1f).coerceIn(valueRange.start, valueRange.endInclusive)) },
                modifier = Modifier.testTag("${testTag}_inc")
            ) {
                Icon(
                    imageVector = AppIcons.Common.add,
                    contentDescription = "Increase $label",
                    tint = palette.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
