package com.example.features.editor.tools

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * Custom easing curve icon glyph used in the editor timeline controls.
 */

@Composable
fun CurveGraphGlyph(
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 2.2.dp.toPx()
        val pad = stroke

        // L-shaped axes
        val axisPath = Path().apply {
            moveTo(pad, pad)
            lineTo(pad, h - pad)
            lineTo(w - pad, h - pad)
        }
        drawPath(
            path = axisPath,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        // Smooth easing curve
        val curvePath = Path().apply {
            moveTo(pad + w * 0.14f, h - pad - h * 0.14f)
            cubicTo(
                w * 0.56f, h - pad - h * 0.16f,
                w * 0.64f, h * 0.36f,
                w - pad - w * 0.04f, pad + h * 0.08f
            )
        }
        drawPath(
            path = curvePath,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
    }
}
