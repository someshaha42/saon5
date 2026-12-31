package com.example.features.panels

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.model.AspectRatioPreset
import com.example.core.model.CanvasBackgroundMode
import com.example.core.model.CanvasBackgroundSettings
import com.example.core.model.ProjectPanelMode
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.ceil
import kotlin.math.roundToInt

private val ScreenBgTop: Color @Composable get() = LocalS5Palette.current.bgTop
private val TopBarBg: Color @Composable get() = LocalS5Palette.current.barSurface
private val BottomBarBg: Color @Composable get() = LocalS5Palette.current.barSurface
private val SectionCardBg: Color @Composable get() = LocalS5Palette.current.cardSurface
private val RowDivider: Color @Composable get() = LocalS5Palette.current.divider
private val InlineEditorBg: Color @Composable get() = LocalS5Palette.current.cardRecessed
private val ControlBg: Color @Composable get() = LocalS5Palette.current.cardElevated
private val CardBorder: Color @Composable get() = LocalS5Palette.current.borderSubtle
private val AccentYellow: Color @Composable get() = LocalS5Palette.current.accentBlue
private val AccentOrange: Color @Composable get() = LocalS5Palette.current.accentBlueBright
private val TextLight: Color @Composable get() = LocalS5Palette.current.textPrimary
private val TextMutedHex: Color @Composable get() = LocalS5Palette.current.textMuted
private val DarkOnYellow: Color @Composable get() = LocalS5Palette.current.onPrimaryAction

private data class BackgroundSwatchSpec(
    val id: String,
    val label: String,
    val hexText: String?,
    val mode: CanvasBackgroundMode,
    val colorArgb: Long?
)

private val BACKGROUND_SWATCHES = listOf(
    BackgroundSwatchSpec("black", "Pure Black", "#000000", CanvasBackgroundMode.SOLID_COLOR, CanvasBackgroundSettings.PURE_BLACK_ARGB),
    BackgroundSwatchSpec("white", "Pure White", "#FFFFFF", CanvasBackgroundMode.SOLID_COLOR, CanvasBackgroundSettings.PURE_WHITE_ARGB),
    BackgroundSwatchSpec("grey", "Light Grey", "#D9D9D9", CanvasBackgroundMode.SOLID_COLOR, CanvasBackgroundSettings.LIGHT_GREY_ARGB),
    BackgroundSwatchSpec("green", "Green", "#00B13E", CanvasBackgroundMode.SOLID_COLOR, CanvasBackgroundSettings.GREEN_ARGB),
    BackgroundSwatchSpec("blur", "Blur", null, CanvasBackgroundMode.BLUR, null)
)

/**
 * Full-screen modal for configuring project aspect ratio and canvas background.
 */
@Composable
fun ProjectSettingsPanel(
    mode: ProjectPanelMode,
    aspectRatio: AspectRatioPreset,
    customWidth: Int,
    customHeight: Int,
    canvasBackground: CanvasBackgroundSettings,
    onSelectAspectRatio: (AspectRatioPreset) -> Unit,
    onApplyCustomAspectRatio: (Int, Int) -> Unit,
    onUpdateCanvasBackground: (CanvasBackgroundSettings) -> Unit,
    onCreateProjectClick: () -> Unit = {},
    onExitToHome: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val headerTitle = if (mode == ProjectPanelMode.CREATE_PROJECT) {
        stringResource(R.string.new_project)
    } else {
        stringResource(R.string.panel_project_settings_title)
    }

    var customWidthText by remember {
        mutableStateOf(if (aspectRatio == AspectRatioPreset.CUSTOM) customWidth.toString() else "")
    }
    var customHeightText by remember {
        mutableStateOf(if (aspectRatio == AspectRatioPreset.CUSTOM) customHeight.toString() else "")
    }

    LaunchedEffect(aspectRatio) {
        if (aspectRatio == AspectRatioPreset.CUSTOM && customWidthText.isBlank() && customHeightText.isBlank()) {
            customWidthText = customWidth.toString()
            customHeightText = customHeight.toString()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ScreenBgTop)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .imePadding()
            .clickable(enabled = true, onClick = {})
            .testTag("project_settings_panel")
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Surface(
                color = TopBarBg,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("panel_back_button")
                        ) {
                            Icon(
                                imageVector = AppIcons.Common.close,
                                contentDescription = stringResource(R.string.cd_close),
                                tint = TextLight
                            )
                        }

                        Text(
                            text = headerTitle,
                            color = TextLight,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 4.dp)
                        )

                        if (mode == ProjectPanelMode.PROJECT_SETTINGS && onExitToHome != null) {
                            Surface(
                                onClick = onExitToHome,
                                shape = RoundedCornerShape(10.dp),
                                color = ControlBg,
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .minimumInteractiveComponentSize()
                                    .testTag("panel_home_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        imageVector = AppIcons.Home.home,
                                        contentDescription = stringResource(R.string.panel_home),
                                        tint = TextLight,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.panel_home),
                                        color = TextLight,
                                        fontFamily = InterFont,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(RowDivider.copy(alpha = 0.7f))
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Aspect Ratio
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(SectionCardBg)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SectionHeaderLabel(stringResource(R.string.panel_aspect_ratio))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val presets = listOf(
                                AspectRatioPreset.RATIO_9_16 to "9:16",
                                AspectRatioPreset.RATIO_16_9 to "16:9",
                                AspectRatioPreset.RATIO_4_5 to "4:5",
                                AspectRatioPreset.CUSTOM to "Custom"
                            )
                            presets.forEach { (preset, label) ->
                                AspectRatioCard(
                                    preset = preset,
                                    label = label,
                                    selected = aspectRatio == preset,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onSelectAspectRatio(preset)
                                        if (preset == AspectRatioPreset.CUSTOM &&
                                            customWidthText.isBlank() &&
                                            customHeightText.isBlank()
                                        ) {
                                            customWidthText = customWidth.toString()
                                            customHeightText = customHeight.toString()
                                        }
                                    }
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = aspectRatio == AspectRatioPreset.CUSTOM,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                CustomRatioBox(
                                    value = customWidthText,
                                    onValueChange = { raw ->
                                        val digits = raw.filter(Char::isDigit).take(5)
                                        customWidthText = digits
                                        val w = digits.toIntOrNull()
                                        val h = customHeightText.toIntOrNull()
                                        if (w != null && w > 0 && h != null && h > 0) {
                                            onApplyCustomAspectRatio(w, h)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    testTag = "custom_aspect_width_input"
                                )
                                Text(
                                    text = "×",
                                    color = TextLight,
                                    fontFamily = InterFont,
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                CustomRatioBox(
                                    value = customHeightText,
                                    onValueChange = { raw ->
                                        val digits = raw.filter(Char::isDigit).take(5)
                                        customHeightText = digits
                                        val w = customWidthText.toIntOrNull()
                                        val h = digits.toIntOrNull()
                                        if (w != null && w > 0 && h != null && h > 0) {
                                            onApplyCustomAspectRatio(w, h)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    testTag = "custom_aspect_height_input"
                                )
                            }
                        }
                    }

                    // Canvas Background
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(SectionCardBg)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SectionHeaderLabel(stringResource(R.string.panel_canvas_background))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            BACKGROUND_SWATCHES.forEach { swatch ->
                                val isSelected = when (swatch.mode) {
                                    CanvasBackgroundMode.BLUR -> canvasBackground.mode == CanvasBackgroundMode.BLUR
                                    CanvasBackgroundMode.SOLID_COLOR ->
                                        canvasBackground.mode == CanvasBackgroundMode.SOLID_COLOR &&
                                            (canvasBackground.colorArgb and 0xFFFFFFFFL) == ((swatch.colorArgb ?: 0L) and 0xFFFFFFFFL)
                                    else -> false
                                }
                                BackgroundSwatchItem(
                                    swatch = swatch,
                                    selected = isSelected,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        if (swatch.mode == CanvasBackgroundMode.BLUR) {
                                            onUpdateCanvasBackground(
                                                canvasBackground.copy(
                                                    mode = CanvasBackgroundMode.BLUR,
                                                    blurIntensity = canvasBackground.blurIntensity.coerceIn(0f, 1f)
                                                )
                                            )
                                        } else {
                                            onUpdateCanvasBackground(
                                                canvasBackground.copy(
                                                    mode = CanvasBackgroundMode.SOLID_COLOR,
                                                    colorArgb = swatch.colorArgb ?: CanvasBackgroundSettings.LIGHT_GREY_ARGB
                                                )
                                            )
                                        }
                                    }
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = canvasBackground.mode == CanvasBackgroundMode.BLUR,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.panel_intensity),
                                        color = TextLight,
                                        fontFamily = InterFont,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = "${(canvasBackground.blurIntensity.coerceIn(0f, 1f) * 100f).roundToInt()}%",
                                        color = AccentYellow,
                                        fontFamily = JetBrainsMonoFont,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp
                                    )
                                }
                                CheckeredIntensitySlider(
                                    value = canvasBackground.blurIntensity.coerceIn(0f, 1f),
                                    onValueChange = { next ->
                                        val level = (next * 4f).roundToInt().coerceIn(0, 4)
                                        onUpdateCanvasBackground(
                                            canvasBackground.copy(
                                                mode = CanvasBackgroundMode.BLUR,
                                                blurIntensity = next,
                                                blurLevel = level
                                            )
                                        )
                                    }
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                }
            }

            Surface(
                color = BottomBarBg,
                shadowElevation = 8.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(RowDivider)
                    )
                    Column(
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Button(
                            onClick = if (mode == ProjectPanelMode.CREATE_PROJECT) onCreateProjectClick else onDismiss,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentOrange,
                                contentColor = TextLight
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag(
                                    if (mode == ProjectPanelMode.CREATE_PROJECT) {
                                        "panel_create_project_submit_button"
                                    } else {
                                        "panel_done_button"
                                    }
                                )
                        ) {
                            Text(
                                text = stringResource(
                                    if (mode == ProjectPanelMode.CREATE_PROJECT) {
                                        R.string.panel_create_project
                                    } else {
                                        R.string.done_action
                                    }
                                ),
                                fontFamily = InterFont,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = TextLight
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeaderLabel(text: String) {
    Text(
        text = text,
        color = TextLight,
        fontFamily = InterFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp
    )
}

@Composable
private fun CustomRatioBox(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    testTag: String
) {
    Box(
        modifier = modifier
            .height(52.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(InlineEditorBg)
            .border(1.4.dp, CardBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(
                color = TextLight,
                fontFamily = JetBrainsMonoFont,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                textAlign = TextAlign.Center
            ),
            cursorBrush = SolidColor(AccentYellow),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag)
        )
    }
}

@Composable
private fun AspectRatioCard(
    preset: AspectRatioPreset,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg = if (selected) AccentYellow else ControlBg.copy(alpha = 0.72f)
    val fg = if (selected) DarkOnYellow else TextLight
    val border = if (selected) AccentYellow else CardBorder
    Column(
        modifier = modifier
            .height(66.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.2.dp, border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 2.dp)
            .testTag("aspect_card_${preset.name.lowercase()}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            when (preset) {
                AspectRatioPreset.ORIGINAL -> Icon(
                    imageVector = AppIcons.Media.imageOutlined,
                    contentDescription = label,
                    tint = fg,
                    modifier = Modifier.size(22.dp)
                )
                AspectRatioPreset.RATIO_9_16 -> Box(
                    modifier = Modifier
                        .size(width = 13.dp, height = 22.dp)
                        .border(1.7.dp, fg, RoundedCornerShape(2.dp))
                )
                AspectRatioPreset.RATIO_16_9 -> Box(
                    modifier = Modifier
                        .size(width = 24.dp, height = 14.dp)
                        .border(1.7.dp, fg, RoundedCornerShape(2.dp))
                )
                AspectRatioPreset.RATIO_4_5 -> Box(
                    modifier = Modifier
                        .size(width = 17.dp, height = 21.dp)
                        .border(1.7.dp, fg, RoundedCornerShape(2.dp))
                )
                AspectRatioPreset.CUSTOM -> Icon(
                    imageVector = AppIcons.Common.editOutlined,
                    contentDescription = label,
                    tint = fg,
                    modifier = Modifier.size(20.dp)
                )
                else -> Unit
            }
        }
        Text(
            text = label,
            color = fg,
            fontFamily = InterFont,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 11.sp,
            maxLines = 1
        )
    }
}

@Composable
private fun BackgroundSwatchItem(
    swatch: BackgroundSwatchSpec,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp)
            .testTag("bg_swatch_${swatch.id}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .then(
                    if (selected) {
                        Modifier
                            .border(2.2.dp, AccentYellow, RoundedCornerShape(12.dp))
                            .padding(3.dp)
                    } else {
                        Modifier.border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                    }
                )
                .clip(RoundedCornerShape(9.dp))
        ) {
            if (swatch.mode == CanvasBackgroundMode.BLUR) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0xFFFFFFFF), Color(0xFF9EA6B3)),
                            center = Offset(size.width * 0.25f, size.height * 0.25f),
                            radius = size.width * 0.9f
                        )
                    )
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0xFF1E88E5), Color.Transparent),
                            center = Offset(size.width * 0.2f, size.height * 0.85f),
                            radius = size.width * 0.7f
                        )
                    )
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0xFF66BB6A), Color.Transparent),
                            center = Offset(size.width * 0.5f, size.height * 0.8f),
                            radius = size.width * 0.65f
                        )
                    )
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0xFFFFEE58), Color.Transparent),
                            center = Offset(size.width * 0.85f, size.height * 0.85f),
                            radius = size.width * 0.6f
                        )
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(swatch.colorArgb ?: CanvasBackgroundSettings.LIGHT_GREY_ARGB))
                )
            }
        }
        Text(
            text = swatch.label,
            color = if (selected) AccentYellow else TextLight,
            fontFamily = InterFont,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = swatch.hexText ?: " ",
            color = TextMutedHex,
            fontFamily = JetBrainsMonoFont,
            fontSize = 8.5.sp,
            maxLines = 1
        )
    }
}

@Composable
private fun CheckeredIntensitySlider(
    value: Float,
    onValueChange: (Float) -> Unit
) {
    val clamped = value.coerceIn(0f, 1f)
    var widthPx by remember { mutableStateOf(1f) }
    val thumbRadiusDp = 12.dp
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val frac = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                    onValueChange(frac)
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    val frac = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                    onValueChange(frac)
                }
            }
            .testTag("blur_intensity_slider"),
        contentAlignment = Alignment.Center
    ) {
        val activeTintColor = AccentYellow
        val sliderBorderColor = CardBorder
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
        ) {
            val trackH = 14.dp.toPx()
            val trackTop = (size.height - trackH) / 2f
            val r = trackH / 2f

            val tile = trackH / 2f
            val cols = ceil(size.width / tile).toInt()
            for (row in 0..1) {
                for (col in 0 until cols) {
                    val isDark = (row + col) % 2 == 0
                    val x = col * tile
                    val y = trackTop + row * tile
                    val w = (size.width - x).coerceAtMost(tile)
                    if (w > 0f) {
                        drawRect(
                            color = if (isDark) Color(0xFF5D6777) else Color(0xFFC8CFD8),
                            topLeft = Offset(x, y),
                            size = Size(w, tile)
                        )
                    }
                }
            }
            drawRoundRect(
                color = activeTintColor.copy(alpha = 0.25f),
                topLeft = Offset(0f, trackTop),
                size = Size((size.width * clamped).coerceAtLeast(0f), trackH),
                cornerRadius = CornerRadius(r, r)
            )
            drawRoundRect(
                color = sliderBorderColor,
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackH),
                cornerRadius = CornerRadius(r, r),
                style = Stroke(width = 1.dp.toPx())
            )
            val thumbR = thumbRadiusDp.toPx()
            val usableW = (size.width - thumbR * 2f).coerceAtLeast(1f)
            val cx = thumbR + clamped * usableW
            val cy = size.height / 2f
            drawCircle(
                color = Color.Black.copy(alpha = 0.35f),
                radius = thumbR + 1.5.dp.toPx(),
                center = Offset(cx, cy + 1.dp.toPx())
            )
            drawCircle(
                color = Color.White,
                radius = thumbR,
                center = Offset(cx, cy)
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp)
                .align(Alignment.BottomCenter),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("0%", color = TextMutedHex, fontFamily = JetBrainsMonoFont, fontSize = 10.sp)
            Text("100%", color = TextMutedHex, fontFamily = JetBrainsMonoFont, fontSize = 10.sp)
        }
    }
}
