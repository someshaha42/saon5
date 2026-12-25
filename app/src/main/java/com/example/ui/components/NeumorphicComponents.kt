package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.InterFont
import com.example.ui.theme.LocalS5Palette

/**
 * Clean flat solid/translucent surface modifier — zero heavy dark shadows, gradients, or borders.
 */
fun Modifier.neumorphicSurface(
    shape: Shape = RoundedCornerShape(14.dp),
    @Suppress("UNUSED_PARAMETER") elevation: Dp = 0.dp,
    selected: Boolean = false,
    alpha: Float = 1f
): Modifier = composed {
    val palette = LocalS5Palette.current
    val fillColor = if (selected) {
        palette.accentBlueSurface.copy(alpha = alpha)
    } else {
        palette.cardSurface.copy(alpha = alpha)
    }
    this
        .clip(shape)
        .background(fillColor)
}

/**
 * Soft flat neutral inset fill — borderless to avoid nested box clutter.
 */
fun Modifier.neumorphicRecessed(
    shape: Shape = RoundedCornerShape(10.dp),
    @Suppress("UNUSED_PARAMETER") showBorder: Boolean = false
): Modifier = composed {
    val palette = LocalS5Palette.current
    this
        .clip(shape)
        .background(palette.cardRecessed)
}

/**
 * Clean flat solid accent fill — zero harsh drop shadows, gradients, or glowing rims.
 */
fun Modifier.neumorphicAccentSurface(
    shape: Shape = RoundedCornerShape(12.dp),
    @Suppress("UNUSED_PARAMETER") elevation: Dp = 0.dp
): Modifier = composed {
    val palette = LocalS5Palette.current
    this
        .clip(shape)
        .background(palette.accentBlue)
}

/**
 * Subtle crisp press scale micro-interaction.
 */
fun Modifier.neumorphicPressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.96f
): Modifier = composed {
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessHigh
        ),
        label = "clean_press_scale"
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Flat solid bright clean screen background — zero dark radial glow blobs or gradients.
 */
fun Modifier.navyAmbientBackdrop(): Modifier = composed {
    val palette = LocalS5Palette.current
    this.background(palette.bgTop)
}

/**
 * Open borderless icon (no enclosing square/circle box!).
 * Active state shows a soft translucent wash behind a crisp accent icon.
 */
@Composable
fun NeumorphicIconTile(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    iconSize: Dp = 24.dp,
    cornerRadius: Dp = 12.dp,
    isActive: Boolean = false,
    isCircle: Boolean = false,
    tintOverride: Color? = null
) {
    val palette = LocalS5Palette.current
    val shape = if (isCircle) CircleShape else RoundedCornerShape(cornerRadius)
    val iconTint by animateColorAsState(
        targetValue = tintOverride ?: if (isActive) palette.accentBlue else palette.textPrimary,
        animationSpec = tween(160),
        label = "clean_icon_tint"
    )
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(if (isActive) palette.accentBlueSurface else Color.Transparent),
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
 * Open flat status label with soft translucent wash (no 4-sided pill border).
 */
@Composable
fun NeumorphicStatusPill(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    isSuccess: Boolean = false,
    isAccent: Boolean = false,
    isDanger: Boolean = false
) {
    val palette = LocalS5Palette.current
    val bgColor = when {
        isSuccess -> palette.successGreenSurface
        isDanger -> palette.dangerRedSurface
        isAccent -> palette.accentBlueSurface
        else -> Color.Transparent
    }
    val fgColor = when {
        isSuccess -> palette.successGreen
        isDanger -> palette.dangerRed
        isAccent -> palette.accentBlue
        else -> palette.textSecondary
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bgColor)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fgColor,
                modifier = Modifier.size(14.dp)
            )
        }
        Text(
            text = text,
            color = fgColor,
            fontFamily = InterFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
            maxLines = 1
        )
    }
}

/**
 * Clean flat horizontal progress track (zero border, solid fill).
 */
@Composable
fun NeumorphicProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 6.dp
) {
    val palette = LocalS5Palette.current
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(palette.cardRecessed)
            .drawBehind {
                val fillW = (size.width * clamped).coerceAtLeast(0f)
                if (fillW > 0f) {
                    drawRoundRect(
                        color = palette.accentBlue,
                        size = size.copy(width = fillW),
                        cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                    )
                }
            }
            .size(width = 0.dp, height = height)
    )
}

/**
 * Open, borderless icon button with full 48.dp touch target and clean larger icon.
 */
@Composable
fun NeumorphicIconCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isActive: Boolean = false,
    visualSize: Dp = 40.dp,
    iconSize: Dp = 24.dp
) {
    val palette = LocalS5Palette.current
    val interactionSource = remember { MutableInteractionSource() }
    val resolvedIconSize = iconSize.coerceAtLeast(22.dp)
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(if (isActive) palette.accentBlueSurface else Color.Transparent)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true, radius = 24.dp),
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (isActive) palette.accentBlue else palette.textPrimary,
            modifier = Modifier.size(resolvedIconSize)
        )
    }
}
