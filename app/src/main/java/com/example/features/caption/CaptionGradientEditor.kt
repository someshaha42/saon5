package com.example.features.caption

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.features.panels.tools.UnifiedColorPickerDialog
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

object CaptionGradientPresets {
    val items: List<CaptionGradientConfig> = listOf(
        CaptionGradientConfig(
            stops = listOf(
                CaptionGradientStop(0xFFFFD60AL, 0f),
                CaptionGradientStop(0xFFFF375FL, 1f)
            ),
            angleDegrees = 0f
        ),
        CaptionGradientConfig(
            stops = listOf(
                CaptionGradientStop(0xFF00E5FFL, 0f),
                CaptionGradientStop(0xFFFF00E5L, 1f)
            ),
            angleDegrees = 45f
        ),
        CaptionGradientConfig(
            stops = listOf(
                CaptionGradientStop(0xFFD6FF1AL, 0f),
                CaptionGradientStop(0xFF00C853L, 1f)
            ),
            angleDegrees = 90f
        ),
        CaptionGradientConfig(
            stops = listOf(
                CaptionGradientStop(0xFFFFFFFFL, 0f),
                CaptionGradientStop(0xFF8A94A6L, 1f)
            ),
            angleDegrees = 90f
        ),
        CaptionGradientConfig(
            stops = listOf(
                CaptionGradientStop(0xFF000000L, 0f),
                CaptionGradientStop(0xFFE50914L, 0.5f),
                CaptionGradientStop(0xFF6B8E23L, 1f)
            ),
            angleDegrees = 180f
        ),
        CaptionGradientConfig(
            stops = listOf(
                CaptionGradientStop(0xFF6A11CBL, 0f),
                CaptionGradientStop(0xFF2575FCL, 1f)
            ),
            angleDegrees = 135f
        )
    )
}

fun CaptionGradientConfig.normalizedStops(): List<CaptionGradientStop> {
    val sanitized = stops.map { stop ->
        val safePos = if (stop.position.isFinite()) stop.position.coerceIn(0f, 1f) else 0f
        stop.copy(position = safePos)
    }.sortedBy { it.position }
    return when {
        sanitized.isEmpty() -> listOf(
            CaptionGradientStop(0xFFFFFFFFL, 0f),
            CaptionGradientStop(0xFF000000L, 1f)
        )
        sanitized.size == 1 -> listOf(
            sanitized.first().copy(position = 0f),
            sanitized.first().copy(position = 1f)
        )
        else -> sanitized
    }
}

fun CaptionGradientConfig.toLinearBrush(
    width: Float,
    height: Float,
    alphaFactor: Float = 1f
): Brush {
    val safeStops = normalizedStops()
    val w = if (width.isFinite()) width.coerceAtLeast(1f) else 1f
    val h = if (height.isFinite()) height.coerceAtLeast(1f) else 1f
    val safeAngle = if (angleDegrees.isFinite()) angleDegrees else 0f
    val rad = safeAngle * (PI.toFloat() / 180f)
    val dx = cos(rad)
    val dy = sin(rad)
    val halfDiag = hypot(w, h) * 0.5f
    val cx = w * 0.5f
    val cy = h * 0.5f
    val start = Offset(cx - dx * halfDiag, cy - dy * halfDiag)
    val end = Offset(cx + dx * halfDiag, cy + dy * halfDiag)
    val safeAlpha = alphaFactor.coerceIn(0f, 1f)
    val colorStops = safeStops.map { stop ->
        val c = Color(stop.colorArgb.toInt())
        stop.position to c.copy(alpha = (c.alpha * safeAlpha).coerceIn(0f, 1f))
    }.toTypedArray()
    return Brush.linearGradient(
        colorStops = colorStops,
        start = start,
        end = end
    )
}

fun CaptionGradientConfig.toHorizontalBarBrush(): Brush {
    val colorStops = normalizedStops().map { it.position to Color(it.colorArgb.toInt()) }.toTypedArray()
    return Brush.horizontalGradient(colorStops = colorStops)
}

/**
 * Compact horizontal row of gradient preset swatches + "+" custom Gradient Editor button.
 */
@Composable
fun CaptionGradientSwatchRow(
    currentGradient: CaptionGradientConfig,
    onSelectGradient: (CaptionGradientConfig) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String = "caption_gradient"
) {
    val palette = LocalS5Palette.current
    var showEditor by remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // "+" button to customize active gradient (or create new)
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(palette.cardRecessed)
                .border(1.5.dp, palette.accentBlue, CircleShape)
                .clickable(role = Role.Button) { showEditor = true }
                .semantics { contentDescription = "Open custom gradient editor" }
                .testTag("${testTagPrefix}_add"),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.Common.add,
                contentDescription = null,
                tint = palette.accentBlue,
                modifier = Modifier.size(22.dp)
            )
        }

        // Current active gradient swatch (tap to fine-tune in editor)
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .border(2.5.dp, Color.White, CircleShape)
                .clickable(role = Role.Button) { showEditor = true }
                .semantics { contentDescription = "Edit current gradient" }
                .testTag("${testTagPrefix}_active")
        ) {
            Canvas(Modifier.fillMaxSize()) {
                drawRect(brush = currentGradient.toLinearBrush(size.width, size.height))
            }
        }

        // Preset swatches
        CaptionGradientPresets.items.forEachIndexed { idx, preset ->
            val isSame = preset == currentGradient
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .border(
                        width = if (isSame) 2.dp else 1.dp,
                        color = if (isSame) palette.accentBlue else palette.borderSubtle,
                        shape = CircleShape
                    )
                    .clickable(role = Role.Button) { onSelectGradient(preset) }
                    .semantics { contentDescription = "Gradient preset ${idx + 1}" }
                    .testTag("${testTagPrefix}_preset_$idx")
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(brush = preset.toLinearBrush(size.width, size.height))
                }
            }
        }
    }

    if (showEditor) {
        CaptionGradientEditorDialog(
            initialGradient = currentGradient,
            onApply = { updated ->
                onSelectGradient(updated)
                showEditor = false
            },
            onDismiss = { showEditor = false }
        )
    }
}

/**
 * Interactive Gradient Editor dialog matching the user's attached reference video:
 * - Square preview with draggable direction/angle line & arrow indicators
 * - Multi-stop color bar with draggable stop handles
 * - Add (+), Remove (-), Reverse (<->), and Edit Stop Color (reuses UnifiedColorPickerDialog)
 */
@Composable
fun CaptionGradientEditorDialog(
    initialGradient: CaptionGradientConfig,
    onApply: (CaptionGradientConfig) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalS5Palette.current
    var stops by remember(initialGradient) { mutableStateOf(initialGradient.normalizedStops()) }
    var angleDegrees by remember(initialGradient) { mutableStateOf(initialGradient.angleDegrees) }
    var selectedStopIndex by remember { mutableIntStateOf(0) }
    var showStopColorPicker by remember { mutableStateOf(false) }

    val safeSelectedIndex = selectedStopIndex.coerceIn(0, (stops.size - 1).coerceAtLeast(0))
    val currentConfig = remember(stops, angleDegrees) {
        CaptionGradientConfig(stops = stops, angleDegrees = angleDegrees)
    }

    val backdropInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val currentStops by rememberUpdatedState(stops)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = backdropInteraction,
                    indication = null,
                    onClick = onDismiss
                )
                .padding(horizontal = 24.dp, vertical = 32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 380.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(palette.cardSurface)
                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(20.dp))
                    .clickable(
                        interactionSource = cardInteraction,
                        indication = null,
                        onClick = {}
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.caption_gradient_editor_title),
                        color = palette.textPrimary,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                    Text(
                        text = "${((angleDegrees % 360f) + 360f).toInt() % 360}°",
                        color = palette.accentBlue,
                        fontFamily = JetBrainsMonoFont,
                        fontWeight = FontWeight.Medium,
                        fontSize = 12.sp
                    )
                }

                // Interactive gradient square with draggable direction arrow line
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1.2f)
                        .clip(RoundedCornerShape(14.dp))
                        .border(1.dp, palette.borderSubtle, RoundedCornerShape(14.dp))
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                val cx = size.width * 0.5f
                                val cy = size.height * 0.5f
                                val rad = atan2(change.position.y - cy, change.position.x - cx)
                                angleDegrees = (rad * (180f / PI.toFloat()) + 360f) % 360f
                            }
                        }
                        .testTag("caption_gradient_angle_pad")
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawRect(brush = currentConfig.toLinearBrush(size.width, size.height))

                        val cx = size.width * 0.5f
                        val cy = size.height * 0.5f
                        val rad = angleDegrees * (PI.toFloat() / 180f)
                        val dx = cos(rad)
                        val dy = sin(rad)
                        val halfLen = (minOf(size.width, size.height) * 0.42f)
                        val start = Offset(cx - dx * halfLen, cy - dy * halfLen)
                        val end = Offset(cx + dx * halfLen, cy + dy * halfLen)

                        // Direction line
                        drawLine(
                            color = Color.White,
                            start = start,
                            end = end,
                            strokeWidth = 2.5.dp.toPx(),
                            cap = StrokeCap.Round
                        )

                        // Center chevron indicator
                        val perpX = -dy
                        val perpY = dx
                        val chevSize = 8.dp.toPx()
                        val chevPath = Path().apply {
                            moveTo(cx - dx * chevSize * 0.6f + perpX * chevSize, cy - dy * chevSize * 0.6f + perpY * chevSize)
                            lineTo(cx + dx * chevSize * 0.8f, cy + dy * chevSize * 0.8f)
                            lineTo(cx - dx * chevSize * 0.6f - perpX * chevSize, cy - dy * chevSize * 0.6f - perpY * chevSize)
                        }
                        drawPath(
                            path = chevPath,
                            color = Color.White,
                            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                        )

                        // Start handle (ring) & End handle (filled dot with dark border)
                        drawCircle(
                            color = Color.Black.copy(alpha = 0.35f),
                            radius = 11.dp.toPx(),
                            center = start
                        )
                        drawCircle(
                            color = Color.White,
                            radius = 10.dp.toPx(),
                            center = start,
                            style = Stroke(width = 2.5.dp.toPx())
                        )

                        drawCircle(
                            color = Color.White,
                            radius = 11.dp.toPx(),
                            center = end
                        )
                        drawCircle(
                            color = Color(stops.last().colorArgb.toInt()),
                            radius = 7.dp.toPx(),
                            center = end
                        )
                    }
                }

                // Multi-stop draggable bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                val barWidth = size.width.toFloat().coerceAtLeast(1f)
                                val frac = (down.position.x / barWidth).coerceIn(0f, 1f)
                                val snapshot = currentStops
                                if (snapshot.isEmpty()) return@awaitEachGesture
                                val nearestIdx = snapshot.indices.minByOrNull { idx ->
                                    kotlin.math.abs(snapshot[idx].position - frac)
                                } ?: 0
                                selectedStopIndex = nearestIdx
                                drag(down.id) { change ->
                                    change.consume()
                                    val newPos = (change.position.x / barWidth).coerceIn(0f, 1f)
                                    stops = currentStops.mapIndexed { idx, s ->
                                        if (idx == nearestIdx) s.copy(position = newPos) else s
                                    }
                                }
                            }
                        }
                        .testTag("caption_gradient_stop_bar")
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val barTop = 6.dp.toPx()
                        val barHeight = 20.dp.toPx()
                        drawRoundRect(
                            brush = currentConfig.toHorizontalBarBrush(),
                            topLeft = Offset(0f, barTop),
                            size = Size(size.width, barHeight),
                            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                        )
                        drawRoundRect(
                            color = Color.White.copy(alpha = 0.25f),
                            topLeft = Offset(0f, barTop),
                            size = Size(size.width, barHeight),
                            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                            style = Stroke(width = 1.dp.toPx())
                        )

                        val edgeInset = 8.dp.toPx()
                        val maxX = (size.width - edgeInset).coerceAtLeast(edgeInset)
                        stops.forEachIndexed { idx, stop ->
                            val x = (stop.position.coerceIn(0f, 1f) * size.width)
                                .coerceIn(edgeInset, maxX)
                            val isSelected = idx == safeSelectedIndex
                            val markerTop = barTop + barHeight - 2.dp.toPx()
                            val markerPath = Path().apply {
                                moveTo(x, markerTop)
                                lineTo(x - 8.dp.toPx(), markerTop + 10.dp.toPx())
                                lineTo(x + 8.dp.toPx(), markerTop + 10.dp.toPx())
                                close()
                            }
                            drawPath(
                                path = markerPath,
                                color = Color(stop.colorArgb.toInt())
                            )
                            drawPath(
                                path = markerPath,
                                color = if (isSelected) Color.White else Color.Black.copy(alpha = 0.65f),
                                style = Stroke(width = if (isSelected) 2.2.dp.toPx() else 1.2.dp.toPx())
                            )
                        }
                    }
                }

                // Stop action toolbar: Add (+), Delete (-), Reverse (<->), Pick Color (UnifiedColorPickerDialog)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            if (stops.size < 6) {
                                val baseStop = stops[safeSelectedIndex]
                                val newPos = ((baseStop.position + 0.5f) % 1f).coerceIn(0.05f, 0.95f)
                                stops = (stops + CaptionGradientStop(baseStop.colorArgb, newPos))
                                    .sortedBy { it.position }
                                selectedStopIndex = stops.indexOfFirst {
                                    it.position == newPos && it.colorArgb == baseStop.colorArgb
                                }.coerceAtLeast(0)
                            }
                        },
                        enabled = stops.size < 6,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(palette.accentBlueSurface)
                            .testTag("caption_gradient_add_stop")
                    ) {
                        Icon(
                            imageVector = AppIcons.Common.add,
                            contentDescription = "Add gradient stop",
                            tint = if (stops.size < 6) palette.accentBlue else palette.textMuted
                        )
                    }

                    IconButton(
                        onClick = {
                            if (stops.size > 2) {
                                stops = stops.filterIndexed { idx, _ -> idx != safeSelectedIndex }
                                selectedStopIndex = safeSelectedIndex.coerceAtMost(stops.lastIndex)
                            }
                        },
                        enabled = stops.size > 2,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(palette.cardRecessed)
                            .testTag("caption_gradient_remove_stop")
                    ) {
                        Icon(
                            imageVector = AppIcons.Common.remove,
                            contentDescription = "Remove gradient stop",
                            tint = if (stops.size > 2) palette.textPrimary else palette.textMuted
                        )
                    }

                    IconButton(
                        onClick = {
                            stops = stops.map { it.copy(position = 1f - it.position) }
                                .sortedBy { it.position }
                        },
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(palette.cardRecessed)
                            .testTag("caption_gradient_reverse")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = "Reverse gradient stops",
                            tint = palette.textPrimary
                        )
                    }

                    // Opens existing UnifiedColorPickerDialog for the selected gradient stop!
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(palette.cardRecessed)
                            .border(2.dp, Color.White, CircleShape)
                            .clickable(role = Role.Button) { showStopColorPicker = true }
                            .semantics { contentDescription = "Pick color for selected gradient stop" }
                            .testTag("caption_gradient_stop_color"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(Color(stops[safeSelectedIndex].colorArgb.toInt()))
                        )
                    }
                }

                // Footer: Cancel / OK
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("caption_gradient_cancel")
                    ) {
                        Text(
                            text = stringResource(R.string.caption_gradient_cancel),
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { onApply(currentConfig.copy(stops = stops.sortedBy { it.position })) },
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accentBlue,
                            contentColor = palette.onPrimaryAction
                        ),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("caption_gradient_ok")
                    ) {
                        Text(
                            text = stringResource(R.string.caption_gradient_apply),
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }

    if (showStopColorPicker) {
        UnifiedColorPickerDialog(
            initialColorArgb = stops[safeSelectedIndex].colorArgb,
            onColorChange = { newArgb ->
                stops = stops.mapIndexed { idx, s ->
                    if (idx == safeSelectedIndex) s.copy(colorArgb = newArgb) else s
                }
            },
            onDismiss = { showStopColorPicker = false }
        )
    }
}
