package com.example.features.panels.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette

/**
 * Shared compact labeled slider control reused across individual Option Panel tool files.
 */
@Composable
fun CompactLabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    formatted: String,
    modifier: Modifier = Modifier,
    onChange: (Float) -> Unit
) {
    val palette = LocalS5Palette.current
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = palette.textSecondary, fontFamily = InterFont, fontWeight = FontWeight.Medium, fontSize = 12.sp)
            Text(formatted, color = palette.accentBlueBright, fontFamily = JetBrainsMonoFont, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = palette.onPrimaryAction,
                activeTrackColor = palette.accentBlue,
                inactiveTrackColor = palette.cardRecessed
            )
        )
    }
}
