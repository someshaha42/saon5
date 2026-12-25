package com.example.features.settings

import androidx.activity.compose.BackHandler
import com.example.ui.icons.AppIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.model.EditorSettings
import com.example.core.model.ThemeMode
import com.example.ui.components.NeumorphicIconCircleButton
import com.example.ui.components.NeumorphicStatusPill
import com.example.ui.components.navyAmbientBackdrop
import com.example.ui.components.neumorphicSurface
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: EditorSettings,
    onUpdateSettings: ((EditorSettings) -> EditorSettings) -> Unit,
    onResetSettings: () -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val palette = LocalS5Palette.current
    var showThemeMenu by remember { mutableStateOf(false) }
    val sliderColors = SliderDefaults.colors(
        thumbColor = palette.onPrimaryAction,
        activeTrackColor = palette.accentBlue,
        inactiveTrackColor = palette.cardRecessed
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navyAmbientBackdrop()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Glassmorphic Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NeumorphicIconCircleButton(
                    icon = AppIcons.Common.back,
                    contentDescription = stringResource(R.string.cd_close),
                    onClick = onBack,
                    visualSize = 38.dp,
                    iconSize = 20.dp
                )
                Text(
                    text = stringResource(R.string.settings_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 21.sp,
                    letterSpacing = (-0.2).sp
                )
            }
            NeumorphicIconCircleButton(
                icon = AppIcons.Common.refresh,
                contentDescription = stringResource(R.string.reset_setting),
                onClick = onResetSettings,
                visualSize = 38.dp,
                iconSize = 19.dp
            )
        }

        // Open clean settings list directly on the bright surface (no outer boxed card)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            HorizontalDivider(color = palette.divider)

            // Object duration slider
            SettingsSliderSection(
                title = stringResource(R.string.object_duration),
                formattedValue = "${"%.1f".format(settings.objectDurationSec)}s",
                value = settings.objectDurationSec.coerceIn(0.5f, 15f),
                valueRange = 0.5f..15f,
                sliderColors = sliderColors,
                onValueChange = { raw ->
                    val rounded = (raw * 10f).roundToInt() / 10f
                    onUpdateSettings { it.copy(objectDurationSec = rounded.coerceIn(0.5f, 15f)) }
                }
            )

            HorizontalDivider(color = palette.divider)

            // Timeline scroll & auto-scroll speed control
            SettingsSliderSection(
                title = stringResource(R.string.timeline_speed_label),
                formattedValue = "${"%.2f".format(settings.timelineSpeedScale.coerceIn(0.5f, 1.8f))}x",
                value = settings.timelineSpeedScale.coerceIn(0.5f, 1.8f),
                valueRange = 0.5f..1.8f,
                sliderColors = sliderColors,
                onValueChange = { raw ->
                    val rounded = (raw * 20f).roundToInt() / 20f
                    onUpdateSettings { it.copy(timelineSpeedScale = rounded.coerceIn(0.5f, 1.8f)) }
                }
            )

            // Timeline zoom, snap, and lane-switch sensitivity control
            SettingsSliderSection(
                title = stringResource(R.string.timeline_sensitivity_label),
                formattedValue = "${"%.2f".format(settings.timelineSensitivity.coerceIn(0.5f, 1.8f))}x",
                value = settings.timelineSensitivity.coerceIn(0.5f, 1.8f),
                valueRange = 0.5f..1.8f,
                sliderColors = sliderColors,
                onValueChange = { raw ->
                    val rounded = (raw * 20f).roundToInt() / 20f
                    onUpdateSettings { it.copy(timelineSensitivity = rounded.coerceIn(0.5f, 1.8f)) }
                }
            )

            // Clip grab / hold touch response time control
            SettingsSliderSection(
                title = stringResource(R.string.timeline_touch_response_label),
                formattedValue = "${settings.timelineTouchResponseMs.coerceIn(100, 300)}ms",
                value = settings.timelineTouchResponseMs.coerceIn(100, 300).toFloat(),
                valueRange = 100f..300f,
                sliderColors = sliderColors,
                onValueChange = { raw ->
                    val stepped = ((raw / 10f).roundToInt() * 10).coerceIn(100, 300)
                    onUpdateSettings { it.copy(timelineTouchResponseMs = stepped) }
                }
            )

            HorizontalDivider(color = palette.divider)

            // Theme dropdown
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { showThemeMenu = true }
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.theme_label),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 15.sp
                )
                Box {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        NeumorphicStatusPill(
                            text = settings.themeMode.label,
                            isAccent = true
                        )
                        Icon(
                            imageVector = AppIcons.Common.dropdownArrow,
                            contentDescription = "Select theme",
                            tint = palette.accentBlueBright
                        )
                    }
                    DropdownMenu(
                        expanded = showThemeMenu,
                        onDismissRequest = { showThemeMenu = false },
                        modifier = Modifier.background(palette.cardSurface)
                    ) {
                        ThemeMode.entries.forEach { mode ->
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (mode == settings.themeMode) {
                                            Icon(
                                                imageVector = AppIcons.Common.check,
                                                contentDescription = null,
                                                tint = palette.successGreen
                                            )
                                        }
                                        Text(
                                            mode.label,
                                            color = palette.textPrimary,
                                            fontFamily = InterFont
                                        )
                                    }
                                },
                                onClick = {
                                    onUpdateSettings { it.copy(themeMode = mode) }
                                    showThemeMenu = false
                                }
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun SettingsSliderSection(
    title: String,
    formattedValue: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    sliderColors: androidx.compose.material3.SliderColors,
    onValueChange: (Float) -> Unit
) {
    val palette = LocalS5Palette.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 15.sp
            )
            NeumorphicStatusPill(
                text = formattedValue,
                isAccent = true
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = sliderColors
        )
    }
}
