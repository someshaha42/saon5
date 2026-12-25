package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import com.example.ui.theme.S5AccentBlue
import kotlin.math.roundToInt

/**
 * Clean flat solid accent pill button (zero glossy gradient or shadow blob).
 */
@Composable
fun GlossyRedPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    height: Dp = 40.dp,
    fontSize: Float = 13.5f
) {
    val palette = LocalS5Palette.current
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(height / 2)
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .height(height)
            .clip(shape)
            .background(palette.accentBlue)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true),
                onClick = onClick
            )
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = palette.onPrimaryAction,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                text = text,
                color = palette.onPrimaryAction,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = fontSize.sp,
                maxLines = 1
            )
        }
    }
}

/**
 * Open borderless icon (no mini square box, border, or gradient!) for bottom toolbar & tool lists.
 */
@Composable
fun PuffyIconBadge(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") size: Dp = 32.dp,
    iconSize: Dp = 24.dp,
    isActive: Boolean = false
) {
    val palette = LocalS5Palette.current
    val iconTint by animateColorAsState(
        targetValue = if (isActive) palette.accentBlue else palette.textPrimary,
        animationSpec = tween(160),
        label = "clean_badge_tint"
    )
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = iconTint,
            modifier = Modifier.size(iconSize)
        )
    }
}

/**
 * Clean flat solid circular play/pause button (no gradient or shadow blob).
 */
@Composable
fun PuffyPlayButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(palette.accentBlue)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true),
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = palette.onPrimaryAction,
            modifier = Modifier.size(28.dp)
        )
    }
}

/**
 * Clean open flat graduated ruler slider (no heavy box border).
 */
@Composable
fun TickRulerSlider(
    value: Float,
    minValue: Float,
    maxValue: Float,
    labelFormatter: (Float) -> String,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    tickLabels: List<Int> = emptyList(),
    accentColor: Color = S5AccentBlue
) {
    val palette = LocalS5Palette.current
    val latestValue by rememberUpdatedState(value)
    val latestMinValue by rememberUpdatedState(minValue)
    val latestMaxValue by rememberUpdatedState(maxValue)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = labelFormatter(value),
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.Bold,
            fontSize = 22.sp
        )
        Spacer(Modifier.height(4.dp))
        Canvas(modifier = Modifier.size(10.dp, 7.dp)) {
            val path = androidx.compose.ui.graphics.Path().apply {
                moveTo(0f, 0f)
                lineTo(size.width, 0f)
                lineTo(size.width / 2f, size.height)
                close()
            }
            drawPath(path, color = accentColor)
        }
        if (tickLabels.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                tickLabels.forEach { t ->
                    Text(
                        text = t.toString(),
                        color = palette.textMuted,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 11.sp
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .padding(horizontal = 8.dp)
                .background(palette.cardRecessed.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, dragAmount ->
                        change.consume()
                        val minV = latestMinValue
                        val maxV = latestMaxValue.coerceAtLeast(minV)
                        val range = maxV - minV
                        val widthPx = size.width.toFloat().coerceAtLeast(1f)
                        val deltaValue = -(dragAmount / widthPx) * range
                        val next = (latestValue + deltaValue).coerceIn(minV, maxV)
                        latestOnValueChange(next)
                    }
                }
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val range = (maxValue - minValue).coerceAtLeast(0.001f)
                val centerX = size.width / 2f
                val step = (range / 70f).coerceAtLeast(0.1f)
                val pxPerUnit = size.width / range
                val midY = size.height / 2f

                var v = (value - range * 0.6f).coerceAtLeast(minValue)
                var tickIdx = ((v - minValue) / step).roundToInt()
                while (v <= (value + range * 0.6f).coerceAtMost(maxValue)) {
                    val x = centerX + (v - value) * pxPerUnit
                    if (x in 0f..size.width) {
                        val isMajor = tickIdx % 10 == 0
                        val halfH = if (isMajor) 15.dp.toPx() else 7.dp.toPx()
                        drawLine(
                            color = palette.textPrimary.copy(alpha = if (isMajor) 0.72f else 0.28f),
                            start = Offset(x, midY - halfH),
                            end = Offset(x, midY + halfH),
                            strokeWidth = if (isMajor) 2.dp.toPx() else 1.2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                    v += step
                    tickIdx++
                }

                // Clean crisp solid center needle
                drawLine(
                    color = accentColor,
                    start = Offset(centerX, 3.dp.toPx()),
                    end = Offset(centerX, size.height - 3.dp.toPx()),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}
