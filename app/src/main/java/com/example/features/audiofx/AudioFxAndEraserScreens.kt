package com.example.features.audiofx

import androidx.activity.compose.BackHandler
import com.example.ui.icons.AppIcons
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.model.EraserMaskData
import com.example.core.model.MaskStroke
import com.example.core.model.MaskStrokePoint
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import com.example.ui.theme.S5Green
import com.example.ui.theme.S5Purple
import kotlin.math.roundToInt

@Composable
private fun FxSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    formatted: String,
    onChange: (Float) -> Unit
) {
    val palette = LocalS5Palette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, color = palette.textSecondary, fontSize = 12.sp, modifier = Modifier.weight(0.28f))
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = palette.textPrimary,
                activeTrackColor = palette.effectAccent,
                inactiveTrackColor = palette.borderSubtle
            ),
            modifier = Modifier.weight(0.50f)
        )
        Text(
            text = formatted,
            color = palette.textPrimary,
            fontFamily = JetBrainsMonoFont,
            fontSize = 11.sp,
            modifier = Modifier.weight(0.22f)
        )
    }
}

/**
 * Interactive Eraser & Masking Tool matching Screenshot_20261219_184657.jpg.
 */
@Composable
fun EraserMaskScreen(
    mask: EraserMaskData,
    onUpdateMask: (EraserMaskData) -> Unit,
    onApply: () -> Unit,
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)
    val palette = LocalS5Palette.current
    var brushSize by remember { mutableFloatStateOf(68f) }
    var brushOpacity by remember { mutableFloatStateOf(100f) }
    var brushHardness by remember { mutableFloatStateOf(53f) }
    var isRestoreMode by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.backgroundBrush)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.barSurface)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(AppIcons.Common.close, stringResource(R.string.cd_close), tint = palette.textPrimary)
            }
            Text(stringResource(R.string.tool_eraser), color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            IconButton(onClick = onApply) {
                Icon(AppIcons.Common.check, stringResource(R.string.action_apply), tint = S5Green)
            }
        }

        val latestMask by rememberUpdatedState(mask)
        val latestOnUpdateMask by rememberUpdatedState(onUpdateMask)
        val latestBrushSize by rememberUpdatedState(brushSize)
        val latestBrushOpacity by rememberUpdatedState(brushOpacity)
        val latestBrushHardness by rememberUpdatedState(brushHardness)
        val latestRestoreMode by rememberUpdatedState(isRestoreMode)

        // Checkerboard Canvas Preview with paintable strokes
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(16.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(palette.cardElevated)
                .pointerInput(Unit) {
                    var activePoints = mutableListOf<MaskStrokePoint>()
                    var strokeBaseList: List<MaskStroke> = emptyList()
                    detectDragGestures(
                        onDragStart = { start ->
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val h = size.height.toFloat().coerceAtLeast(1f)
                            strokeBaseList = latestMask.strokes
                            activePoints = mutableListOf(MaskStrokePoint(start.x / w, start.y / h))
                        },
                        onDragEnd = {
                            if (activePoints.size > 1) {
                                val nextStroke = MaskStroke(
                                    points = activePoints.toList(),
                                    brushSize = latestBrushSize,
                                    opacity = latestBrushOpacity / 100f,
                                    hardness = latestBrushHardness / 100f,
                                    isRestore = latestRestoreMode
                                )
                                latestOnUpdateMask(latestMask.copy(enabled = true, strokes = strokeBaseList + nextStroke))
                            }
                        },
                        onDragCancel = {
                            latestOnUpdateMask(latestMask.copy(strokes = strokeBaseList))
                        }
                    ) { change, _ ->
                        change.consume()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        activePoints.add(MaskStrokePoint(change.position.x / w, change.position.y / h))
                        val tempStroke = MaskStroke(
                            points = activePoints.toList(),
                            brushSize = latestBrushSize,
                            opacity = latestBrushOpacity / 100f,
                            hardness = latestBrushHardness / 100f,
                            isRestore = latestRestoreMode
                        )
                        latestOnUpdateMask(latestMask.copy(enabled = true, strokes = strokeBaseList + tempStroke))
                    }
                }
        ) {
            Image(
                painter = painterResource(R.drawable.img_demo_scene),
                contentDescription = "Eraser canvas",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Canvas(modifier = Modifier.fillMaxSize()) {
                mask.strokes.forEach { stroke ->
                    if (stroke.points.size < 2) return@forEach
                    val path = Path().apply {
                        val p0 = stroke.points.first()
                        moveTo(p0.x * size.width, p0.y * size.height)
                        stroke.points.drop(1).forEach { pt ->
                            lineTo(pt.x * size.width, pt.y * size.height)
                        }
                    }
                    drawPath(
                        path = path,
                        color = if (stroke.isRestore) Color.White.copy(alpha = stroke.opacity * 0.5f)
                        else S5Purple.copy(alpha = stroke.opacity * 0.72f),
                        style = Stroke(width = stroke.brushSize, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        blendMode = BlendMode.SrcOver
                    )
                }
            }
        }

        // Sliders + Erase / Restore / Invert bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.barSurface)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FxSlider("Size", brushSize, 10f..140f, "${brushSize.roundToInt()}") { brushSize = it }
            FxSlider("Opacity", brushOpacity, 10f..100f, "${brushOpacity.roundToInt()}%") { brushOpacity = it }
            FxSlider("Hardness", brushHardness, 0f..100f, "${brushHardness.roundToInt()}%") { brushHardness = it }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                FilterChip(
                    selected = isRestoreMode,
                    onClick = { isRestoreMode = true },
                    label = { Text("Restore") },
                    leadingIcon = { Icon(AppIcons.Common.restore, null, Modifier.size(16.dp)) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = palette.textClip, selectedLabelColor = palette.textPrimary)
                )
                FilterChip(
                    selected = !isRestoreMode,
                    onClick = { isRestoreMode = false },
                    label = { Text("Erase") },
                    leadingIcon = { Icon(AppIcons.DrawingAndMask.autoFixOn, null, Modifier.size(16.dp)) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = palette.textClip, selectedLabelColor = palette.textPrimary)
                )
                FilterChip(
                    selected = mask.inverted,
                    onClick = { onUpdateMask(mask.copy(inverted = !mask.inverted)) },
                    label = { Text("Invert") },
                    leadingIcon = { Icon(AppIcons.EffectsAndDepth.invertColors, null, Modifier.size(16.dp)) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = palette.textPrimary, selectedLabelColor = palette.onPrimaryAction)
                )
            }
        }
    }
}
