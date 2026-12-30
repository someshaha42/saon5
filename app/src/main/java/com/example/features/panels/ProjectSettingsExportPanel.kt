package com.example.features.panels

import androidx.compose.animation.AnimatedContent
import com.example.ui.icons.AppIcons
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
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
import com.example.core.export.ExportState
import com.example.core.export.GlEs32ExportBridge
import com.example.core.export.ProjectMediaExporter
import com.example.core.model.AspectRatioPreset
import com.example.core.model.CanvasBackgroundMode
import com.example.core.model.CanvasBackgroundSettings
import com.example.core.model.ExportFormatOption
import com.example.core.model.ProjectExportConfig
import com.example.core.model.ProjectPanelMode
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

private val ScreenBgTop: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.bgTop
private val ScreenBgBottom: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.bgBottom
private val TopBarBg: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.barSurface
private val BottomBarBg: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.barSurface
private val SectionCardBg: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.cardSurface
private val RowDivider: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.divider
private val InlineEditorBg: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.cardRecessed
private val ControlBg: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.cardElevated
private val CardBorder: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.borderSubtle
private val AccentYellow: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.accentBlue
private val AccentOrange: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.accentBlueBright
private val AccentGreen: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.successGreen
private val AccentRed: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.dangerRed
private val TextLight: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.textPrimary
private val TextDim: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.textSecondary
private val TextMutedHex: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.textMuted
private val DarkOnYellow: Color @Composable get() = com.example.ui.theme.LocalS5Palette.current.onPrimaryAction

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
 * Full-screen native studio modal for Project Settings & Real Export.
 *
 * - In [ProjectPanelMode.CREATE_PROJECT]: hides export formats & Export button, shows Create Project.
 * - In [ProjectPanelMode.EDITOR_EXPORT]: live-updates canvas aspect ratio & background immediately,
 *   and transitions the ENTIRE screen into a dedicated Export Processing (0%–100%), Complete (with
 *   Gallery Open/Share actions), or Error view when Export is tapped.
 */
@Composable
fun ProjectSettingsExportPanel(
    mode: ProjectPanelMode,
    config: ProjectExportConfig,
    aspectRatio: AspectRatioPreset,
    customWidth: Int,
    customHeight: Int,
    canvasBackground: CanvasBackgroundSettings,
    projectDurationUs: Long = 5_000_000L,
    exportState: ExportState = ExportState.Idle,
    onUpdateConfig: (ProjectExportConfig) -> Unit,
    onSelectAspectRatio: (AspectRatioPreset) -> Unit,
    onApplyCustomAspectRatio: (Int, Int) -> Unit,
    onUpdateCanvasBackground: (CanvasBackgroundSettings) -> Unit,
    onExportClick: () -> Unit = {},
    onCancelExport: () -> Unit = {},
    onResetExportState: () -> Unit = {},
    onCreateProjectClick: () -> Unit = {},
    onExitToHome: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var safSaveStatus by remember { mutableStateOf<String?>(null) }
    val activeScreenState = if (mode == ProjectPanelMode.EDITOR_EXPORT) exportState else ExportState.Idle
    val pendingSafSourceUri = (activeScreenState as? ExportState.Success)?.uri
    val safLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/mp4")
    ) { targetUri ->
        val src = pendingSafSourceUri
        if (targetUri != null && src != null) {
            safSaveStatus = "Saving copy…"
            scope.launch {
                val ok = ProjectMediaExporter.copyExportToSafUri(context, src, targetUri)
                safSaveStatus = if (ok) "Saved copy to chosen folder" else "Could not save to chosen folder"
            }
        }
    }

    val headerTitle = when (activeScreenState) {
        is ExportState.Running -> stringResource(R.string.export_processing_title)
        is ExportState.Success -> stringResource(R.string.export_complete_title)
        is ExportState.Error -> stringResource(R.string.export_error_title)
        ExportState.Idle -> {
            if (mode == ProjectPanelMode.CREATE_PROJECT) {
                stringResource(R.string.new_project)
            } else {
                stringResource(R.string.panel_settings_export_title)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ScreenBgTop)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .imePadding()
            // Absorb taps so underlying editor canvas never receives stray events
            .clickable(enabled = true, onClick = {})
            .testTag("project_settings_export_panel")
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Native Top App Bar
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
                            onClick = {
                                when (activeScreenState) {
                                    is ExportState.Running -> onDismiss()
                                    is ExportState.Success, is ExportState.Error -> onResetExportState()
                                    ExportState.Idle -> onDismiss()
                                }
                            },
                            modifier = Modifier.testTag("panel_back_button")
                        ) {
                            Icon(
                                imageVector = if (activeScreenState is ExportState.Idle) {
                                    AppIcons.Common.close
                                } else {
                                    AppIcons.Common.back
                                },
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

                        if (mode == ProjectPanelMode.EDITOR_EXPORT &&
                            activeScreenState is ExportState.Idle &&
                            onExitToHome != null
                        ) {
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

            // Full-screen smooth view switching: Setup <-> Processing (0%–100%) <-> Saved <-> Error
            AnimatedContent(
                targetState = activeScreenState,
                transitionSpec = {
                    (fadeIn(tween(240)) + slideInHorizontally(tween(260)) { it / 12 }) togetherWith
                        (fadeOut(tween(180)) + slideOutHorizontally(tween(220)) { -it / 12 })
                },
                contentKey = { it::class },
                label = "export_screen_transition",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { currentState ->
                when (currentState) {
                    ExportState.Idle -> {
                        SettingsAndExportSetupContent(
                            mode = mode,
                            config = config,
                            aspectRatio = aspectRatio,
                            customWidth = customWidth,
                            customHeight = customHeight,
                            canvasBackground = canvasBackground,
                            projectDurationUs = projectDurationUs,
                            onUpdateConfig = onUpdateConfig,
                            onSelectAspectRatio = onSelectAspectRatio,
                            onApplyCustomAspectRatio = onApplyCustomAspectRatio,
                            onUpdateCanvasBackground = onUpdateCanvasBackground,
                            onExportClick = onExportClick,
                            onCreateProjectClick = onCreateProjectClick
                        )
                    }
                    is ExportState.Running -> {
                        ExportProcessingScreen(
                            state = currentState,
                            codecLabel = config.codecShortLabel,
                            fps = config.frameRate,
                            onCancel = onCancelExport
                        )
                    }
                    is ExportState.Success -> {
                        ExportCompleteScreen(
                            state = currentState,
                            safSaveStatus = safSaveStatus,
                            onOpenGallery = {
                                currentState.uri?.let { uri ->
                                    ProjectMediaExporter.openExportedMedia(context, uri, currentState.mimeType)
                                }
                            },
                            onShare = {
                                currentState.uri?.let { uri ->
                                    ProjectMediaExporter.shareExportedMedia(context, uri, currentState.mimeType)
                                }
                            },
                            onSaveToFolder = {
                                safSaveStatus = null
                                safLauncher.launch(currentState.displayName)
                            },
                            onBackToSettings = {
                                safSaveStatus = null
                                onResetExportState()
                            },
                            onDone = {
                                safSaveStatus = null
                                onResetExportState()
                                onDismiss()
                            }
                        )
                    }
                    is ExportState.Error -> {
                        ExportErrorScreen(
                            state = currentState,
                            onBackToSettings = onResetExportState,
                            onRetry = onExportClick
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsAndExportSetupContent(
    mode: ProjectPanelMode,
    config: ProjectExportConfig,
    aspectRatio: AspectRatioPreset,
    customWidth: Int,
    customHeight: Int,
    canvasBackground: CanvasBackgroundSettings,
    projectDurationUs: Long = 5_000_000L,
    onUpdateConfig: (ProjectExportConfig) -> Unit,
    onSelectAspectRatio: (AspectRatioPreset) -> Unit,
    onApplyCustomAspectRatio: (Int, Int) -> Unit,
    onUpdateCanvasBackground: (CanvasBackgroundSettings) -> Unit,
    onExportClick: () -> Unit,
    onCreateProjectClick: () -> Unit
) {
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

    Column(modifier = Modifier.fillMaxSize()) {
        // Scrollable Settings Body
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
                // SECTION 1: ASPECT RATIO (Default: 9:16)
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

                // SECTION 2: CANVAS BACKGROUND (Default: Light Grey #D9D9D9)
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

                if (mode == ProjectPanelMode.EDITOR_EXPORT) {
                    val panelContext = LocalContext.current
                    var hardwareStatus by remember {
                        mutableStateOf<GlEs32ExportBridge.HardwareStatus?>(null)
                    }
                    LaunchedEffect(Unit) {
                        hardwareStatus = GlEs32ExportBridge.probeHardwareStatus(panelContext)
                    }
                    GpuExportEngineCard(
                        config = config,
                        projectDurationUs = projectDurationUs,
                        hardwareStatus = hardwareStatus,
                        onUpdateConfig = onUpdateConfig
                    )
                }

                Spacer(Modifier.height(6.dp))
            }
        }

        // Fixed Bottom Action Bar (clean native separation!)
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
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (mode == ProjectPanelMode.EDITOR_EXPORT) {
                        Button(
                            onClick = onExportClick,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentOrange,
                                contentColor = TextLight
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("panel_export_submit_button")
                        ) {
                            Icon(
                                imageVector = AppIcons.Media.upload,
                                contentDescription = null,
                                tint = TextLight,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Export MP4 · HEVC + AAC",
                                fontFamily = InterFont,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = TextLight
                            )
                        }
                    } else {
                        // CREATE_PROJECT mode: hides format pills & Export button!
                        Button(
                            onClick = onCreateProjectClick,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentOrange,
                                contentColor = TextLight
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("panel_create_project_submit_button")
                        ) {
                            Text(
                                text = stringResource(R.string.panel_create_project),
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
private fun ExportProcessingScreen(
    state: ExportState.Running,
    codecLabel: String = "HEVC",
    fps: Int = 30,
    onCancel: () -> Unit
) {
    val animatedProgress by animateFloatAsState(
        targetValue = state.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
        label = "export_ring_progress"
    )
    var elapsedSeconds by remember(state.startedAtMillis) { mutableLongStateOf(0L) }
    LaunchedEffect(state.startedAtMillis) {
        while (true) {
            elapsedSeconds = ((System.currentTimeMillis() - state.startedAtMillis) / 1000L).coerceAtLeast(0L)
            delay(500L)
        }
    }
    val percentInt = (animatedProgress * 100f).roundToInt().coerceIn(0, 100)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 20.dp)
            .testTag("export_processing_screen"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Format badge chip
        Surface(
            shape = RoundedCornerShape(50),
            color = SectionCardBg,
            modifier = Modifier.border(1.dp, CardBorder, RoundedCornerShape(50))
        ) {
            Text(
                text = "MP4 · $codecLabel + AAC · GRAPHICS: VULKAN",
                color = AccentYellow,
                fontFamily = JetBrainsMonoFont,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
            )
        }

        // Giant circular 0% -> 100% progress ring
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            val arcTrackColor = ControlBg
            val arcOrange = AccentOrange
            val arcYellow = AccentYellow
            Box(
                modifier = Modifier.size(216.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeW = 14.dp.toPx()
                    val inset = strokeW * 0.5f
                    val arcSize = Size(size.width - strokeW, size.height - strokeW)
                    val topLeft = Offset(inset, inset)
                    drawArc(
                        color = arcTrackColor,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round)
                    )
                    drawArc(
                        brush = Brush.sweepGradient(
                            0.0f to arcOrange,
                            0.55f to arcYellow,
                            1.0f to arcOrange
                        ),
                        startAngle = -90f,
                        sweepAngle = animatedProgress * 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round)
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "$percentInt%",
                        color = TextLight,
                        fontFamily = JetBrainsMonoFont,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 44.sp,
                        modifier = Modifier.testTag("export_progress_percent")
                    )
                    Text(
                        text = String.format(Locale.US, "%02d:%02d elapsed", elapsedSeconds / 60L, elapsedSeconds % 60L),
                        color = TextMutedHex,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 12.sp
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = state.stageLabel,
                    color = TextLight,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = state.detailLabel,
                    color = TextDim,
                    fontFamily = InterFont,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }

            Column(
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    color = AccentYellow,
                    trackColor = ControlBg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(7.dp)
                        .clip(RoundedCornerShape(4.dp))
                )
                if (state.totalFrames > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Frame ${state.currentFrame} / ${state.totalFrames}",
                            color = TextMutedHex,
                            fontFamily = JetBrainsMonoFont,
                            fontSize = 11.sp
                        )
                        Text(
                            text = "${ProjectMediaExporter.formatFrameIntervalMs(fps)}/frame · $percentInt%",
                            color = AccentYellow,
                            fontFamily = JetBrainsMonoFont,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            // Live Export Pipeline Stage Strip matching PDF architecture diagram
            ExportPipelineStageStrip(
                progress = animatedProgress,
                stageLabel = state.stageLabel
            )
        }

        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Exporting in background. Tap Export anytime to view progress.",
                color = TextMutedHex,
                fontFamily = InterFont,
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
            OutlinedButton(
                onClick = onCancel,
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextLight),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("export_cancel_button")
            ) {
                Text(
                    text = stringResource(R.string.export_cancel),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
            }
        }
    }
}

@Composable
private fun ExportPipelineStageStrip(
    progress: Float,
    stageLabel: String
) {
    val stages = listOf("Config", "Decode", "GPU", "Encode", "Mux", "Save")
    val activeIdx = when {
        stageLabel.contains("Remux", ignoreCase = true) -> 4
        stageLabel.contains("Saving", ignoreCase = true) || progress >= 0.94f -> 5
        stageLabel.contains("Mux", ignoreCase = true) || stageLabel.contains("Audio", ignoreCase = true) || progress >= 0.88f -> 4
        stageLabel.contains("Encoding", ignoreCase = true) || progress >= 0.14f -> 3
        stageLabel.contains("Initializing", ignoreCase = true) || progress >= 0.04f -> 1
        else -> 0
    }
    Row(
        modifier = Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SectionCardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        stages.forEachIndexed { idx, label ->
            val isDone = idx < activeIdx
            val isActive = idx == activeIdx
            val dotColor = when {
                isDone -> AccentGreen
                isActive -> AccentYellow
                else -> CardBorder
            }
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(if (isActive) 10.dp else 8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = label,
                    color = when {
                        isDone -> AccentGreen
                        isActive -> TextLight
                        else -> TextMutedHex
                    },
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                    fontSize = 9.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun ExportCompleteScreen(
    state: ExportState.Success,
    safSaveStatus: String? = null,
    onOpenGallery: () -> Unit,
    onShare: () -> Unit,
    onSaveToFolder: () -> Unit,
    onBackToSettings: () -> Unit,
    onDone: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp)
            .testTag("export_complete_screen"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // Preview card (real PNG/MP4 frame or rich audio icon)
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.68f)
                    .height(210.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(SectionCardBg)
                    .border(1.5.dp, AccentGreen.copy(alpha = 0.65f), RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center
            ) {
                val bmp = state.previewBitmap
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = state.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Media.audioFile,
                            contentDescription = null,
                            tint = AccentYellow,
                            modifier = Modifier.size(56.dp)
                        )
                        Text(
                            text = "AAC-LC Audio Ready",
                            color = TextDim,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clip(CircleShape)
                        .background(ScreenBgTop.copy(alpha = 0.85f))
                        .padding(3.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Common.checkCircle,
                        contentDescription = "Saved",
                        tint = AccentGreen,
                        modifier = Modifier.size(26.dp)
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (state.isAlreadyExported) {
                        "Already Exported"
                    } else {
                        stringResource(R.string.export_complete_title)
                    },
                    color = TextLight,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 22.sp
                )
                if (state.isAlreadyExported) {
                    Text(
                        text = "No edits detected — showing your existing Gallery video",
                        color = TextDim,
                        fontFamily = InterFont,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = AccentGreen.copy(alpha = 0.14f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Home.folderOpen,
                            contentDescription = null,
                            tint = AccentGreen,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = state.galleryFolder,
                            color = AccentGreen,
                            fontFamily = JetBrainsMonoFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }
            }

            // Summary table
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SectionCardBg)
                    .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SummaryKeyValue(
                    "Complete Task",
                    ProjectMediaExporter.formatElapsedMinutes(state.elapsedMillis ?: 0L)
                )
                HorizontalHairline()
                SummaryKeyValue("File Size", state.fileSizeLabel)
                HorizontalHairline()
                SummaryKeyValue("Total Duration", state.durationLabel ?: "00:00")
            }
        }

        Spacer(Modifier.height(18.dp))

        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (state.uri != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onOpenGallery,
                        shape = RoundedCornerShape(14.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextLight),
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("export_open_gallery_button")
                    ) {
                        Icon(AppIcons.Common.openInNew, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.export_open_gallery), fontFamily = InterFont, fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = onShare,
                        shape = RoundedCornerShape(14.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextLight),
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("export_share_button")
                    ) {
                        Icon(AppIcons.Common.share, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.export_share), fontFamily = InterFont, fontWeight = FontWeight.SemiBold)
                    }
                }

                // Storage Access Framework (SAF) custom folder save button (PDF Pages 14 & 18)
                OutlinedButton(
                    onClick = onSaveToFolder,
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextLight),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("export_saf_save_button")
                ) {
                    Icon(AppIcons.Home.folderOpen, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.export_save_folder),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp
                    )
                }

                if (!safSaveStatus.isNullOrBlank()) {
                    Text(
                        text = safSaveStatus,
                        color = if (safSaveStatus.startsWith("Saved")) AccentGreen else TextDim,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Button(
                onClick = onDone,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AccentOrange,
                    contentColor = TextLight
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("export_done_button")
            ) {
                Text(
                    text = stringResource(R.string.done_action),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onBackToSettings)
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Edit Export Settings",
                    color = TextDim,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )
            }
        }
    }
}

@Composable
private fun ExportErrorScreen(
    state: ExportState.Error,
    onBackToSettings: () -> Unit,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 32.dp)
            .testTag("export_error_screen"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(AccentRed.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.Common.error,
                contentDescription = null,
                tint = AccentRed,
                modifier = Modifier.size(44.dp)
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = stringResource(R.string.export_error_title),
            color = TextLight,
            fontFamily = InterFont,
            fontWeight = FontWeight.Bold,
            fontSize = 21.sp
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = state.message,
            color = TextDim,
            fontFamily = InterFont,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 380.dp)
        )
        Spacer(Modifier.height(28.dp))
        Column(
            modifier = Modifier
                .widthIn(max = 380.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onRetry,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentOrange, contentColor = TextLight),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("export_retry_button")
            ) {
                Text(stringResource(R.string.export_retry), fontFamily = InterFont, fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = onBackToSettings,
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextLight),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("export_back_settings_button")
            ) {
                Text(stringResource(R.string.export_back_settings), fontFamily = InterFont, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SummaryKeyValue(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = label,
            color = TextMutedHex,
            fontFamily = InterFont,
            fontWeight = FontWeight.Medium,
            fontSize = 12.5.sp
        )
        Text(
            text = value,
            color = TextLight,
            fontFamily = JetBrainsMonoFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.5.sp,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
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
private fun SpecRow(
    leadingIcon: @Composable () -> Unit,
    label: String,
    value: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(26.dp),
            contentAlignment = Alignment.Center
        ) {
            leadingIcon()
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            color = TextDim,
            fontFamily = InterFont,
            fontWeight = FontWeight.Medium,
            fontSize = 13.5.sp,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            color = TextLight,
            fontFamily = InterFont,
            fontWeight = FontWeight.Bold,
            fontSize = 14.5.sp,
            maxLines = 1
        )
        Spacer(Modifier.width(10.dp))
        Icon(
            imageVector = AppIcons.Common.lock,
            contentDescription = "$label is fixed",
            tint = TextMutedHex,
            modifier = Modifier.size(15.dp)
        )
    }
}

@Composable
private fun FpsBadgeIcon() {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .border(1.3.dp, TextLight, RoundedCornerShape(4.dp))
            .padding(horizontal = 3.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "FPS",
            color = TextLight,
            fontFamily = JetBrainsMonoFont,
            fontWeight = FontWeight.Bold,
            fontSize = 7.sp,
            lineHeight = 8.sp
        )
    }
}

@Composable
private fun HorizontalHairline() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(RowDivider)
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

            // Checkered track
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
            // Active subtle tint on left
            drawRoundRect(
                color = activeTintColor.copy(alpha = 0.25f),
                topLeft = Offset(0f, trackTop),
                size = Size((size.width * clamped).coerceAtLeast(0f), trackH),
                cornerRadius = CornerRadius(r, r)
            )
            // Outer border
            drawRoundRect(
                color = sliderBorderColor,
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackH),
                cornerRadius = CornerRadius(r, r),
                style = Stroke(width = 1.dp.toPx())
            )
            // White circular thumb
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

@Composable
private fun GpuExportEngineCard(
    config: ProjectExportConfig,
    projectDurationUs: Long = 5_000_000L,
    hardwareStatus: GlEs32ExportBridge.HardwareStatus?,
    onUpdateConfig: (ProjectExportConfig) -> Unit
) {
    val palette = com.example.ui.theme.LocalS5Palette.current
    val context = LocalContext.current
    val freeBytes = remember { ProjectMediaExporter.queryFreeStorageBytes(context) }
    val estimatedBytes = remember(projectDurationUs, config.videoBitrateMbps, config.audioBitrateKbps) {
        ProjectMediaExporter.estimateFileSizeBytes(projectDurationUs, config.videoBitrateMbps, config.audioBitrateKbps)
    }
    var hasCustomBitrate by remember {
        val expectedMbps = config.withQualityPreset(config.qualityPreset).videoBitrateMbps
        mutableStateOf(kotlin.math.abs(config.videoBitrateMbps - expectedMbps) > 0.25f)
    }
    val applyWithOptionalPreset: (ProjectExportConfig) -> Unit = { updated ->
        if (hasCustomBitrate) {
            onUpdateConfig(updated)
        } else {
            onUpdateConfig(updated.withQualityPreset(updated.qualityPreset))
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SectionCardBg)
            .padding(14.dp)
            .testTag("gpu_export_engine_card"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionHeaderLabel(stringResource(R.string.panel_gpu_engine))
            Surface(
                shape = RoundedCornerShape(50),
                color = ControlBg,
                modifier = Modifier.border(1.dp, CardBorder, RoundedCornerShape(50))
            ) {
                Text(
                    text = stringResource(R.string.export_engine_badge),
                    color = AccentYellow,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }

        // SoC & Graphics: Vulkan status banner
        if (hardwareStatus != null) {
            val badgeAccent = when {
                hardwareStatus.vulkanSupported || hardwareStatus.isOptimized -> AccentGreen
                else -> palette.accentBlueBright
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = InlineEditorBg,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, badgeAccent.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .testTag("soc_compatibility_banner")
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = "${hardwareStatus.graphicsApiLabel} (${hardwareStatus.vulkanVersion}) · ${hardwareStatus.vulkanStrictPassed}/${hardwareStatus.vulkanStrictTotal} Checks PASS",
                        color = badgeAccent,
                        fontFamily = JetBrainsMonoFont,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                    Text(
                        text = "ARM Mali-G615 MC2 · Driver 44.1.0 · MediaTek · ARM64 · Android 16",
                        color = TextLight,
                        fontFamily = InterFont,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "DynamicRendering · Sync2 · FP16 · AHB Zero-Copy · No push_descriptor / fillModeNonSolid",
                        color = TextDim,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 9.5.sp,
                        lineHeight = 13.sp
                    )
                    val note = hardwareStatus.warningMessage
                    if (!note.isNullOrBlank()) {
                        Text(
                            text = note,
                            color = TextMutedHex,
                            fontFamily = InterFont,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            }
        }

        // Locked Media Pipeline Cards: Muxer + Audio Encoder + Video Encoder + Graphics: Vulkan
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = stringResource(R.string.export_codec_label),
                color = TextDim,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp
            )
            ExportSpecRowCard(
                badge = "MUXER",
                title = "Container .MP4 (MP4 + HEVC + AAC)",
                details = "Separate HEVC video track & AAC audio track muxed into single MP4",
                testTag = "export_spec_muxer"
            )
            ExportSpecRowCard(
                badge = "VIDEO",
                title = "MediaTek c2.mtk.hevc.encoder (Hardware)",
                details = "HEVC (H.265) · Main · High Tier Level 5 · COLOR_FormatSurface · Max 4K",
                testTag = "export_spec_video"
            )
            ExportSpecRowCard(
                badge = "AUDIO",
                title = "c2.android.aac.encoder (Software)",
                details = "audio/mp4a-latm · AAC · 48 kHz · Stereo · 192 kbps",
                testTag = "export_spec_audio"
            )
            ExportSpecRowCard(
                badge = "GPU",
                title = "Graphics: Vulkan 1.3.247",
                details = "Mali-G615 MC2 · Driver 44.1.0 · DynamicRendering · Sync2 · UpdateTemplate",
                testTag = "export_spec_vulkan"
            )
        }

        // Resolution (Strictly 720p / 1080p / 4K)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.export_resolution_label),
                color = TextDim,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp
            )
            val currentShort = minOf(config.widthPx, config.heightPx)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    Triple("720p", 1280 to 720, currentShort <= 880),
                    Triple("1080p", 1920 to 1080, currentShort in 881..1440),
                    Triple("4K", 3840 to 2160, currentShort > 1440)
                ).forEach { (label, dims, selected) ->
                    ExportOptionChip(
                        label = label,
                        selected = selected,
                        modifier = Modifier.weight(1f),
                        testTag = "export_res_${label.lowercase(Locale.US)}",
                        onClick = {
                            applyWithOptionalPreset(
                                config.copy(widthPx = dims.first, heightPx = dims.second).normalizedAudio()
                            )
                        }
                    )
                }
            }
        }

        // Frame Rate (Strictly 30 / 60 FPS)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.export_fps_label),
                    color = TextDim,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.sp
                )
                Text(
                    text = "Interval: ${ProjectMediaExporter.formatFrameIntervalMs(config.normalizedFrameRate)}",
                    color = AccentYellow,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(30, 60).forEach { fps ->
                    ExportOptionChip(
                        label = "$fps FPS",
                        selected = config.normalizedFrameRate == fps,
                        modifier = Modifier.weight(1f),
                        testTag = "export_fps_$fps",
                        onClick = {
                            applyWithOptionalPreset(
                                config.copy(frameRate = fps).normalizedAudio()
                            )
                        }
                    )
                }
            }
        }

        // Quality Preset
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.export_quality_label),
                color = TextDim,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    ProjectExportConfig.PRESET_BALANCED to "Balanced",
                    ProjectExportConfig.PRESET_HIGH to "High",
                    ProjectExportConfig.PRESET_STUDIO to "Studio"
                ).forEach { (presetKey, label) ->
                    ExportOptionChip(
                        label = label,
                        selected = !hasCustomBitrate && config.qualityPreset.equals(presetKey, ignoreCase = true),
                        modifier = Modifier.weight(1f),
                        testTag = "export_quality_$presetKey",
                        onClick = {
                            hasCustomBitrate = false
                            onUpdateConfig(config.withQualityPreset(presetKey))
                        }
                    )
                }
            }
        }

        // Quality / Bitrate Slider (Strictly 7.5 Mbps to 50 Mbps) + Estimated Size & Free Storage
        val clampedMbps = config.normalizedVideoBitrateMbps
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(InlineEditorBg)
                .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.export_bitrate_slider_label),
                    color = TextDim,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.5.sp
                )
                Text(
                    text = if (hasCustomBitrate) "Bitrate: ${config.videoBitrateLabel} (Custom)" else "Bitrate: ${config.videoBitrateLabel}",
                    color = AccentYellow,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp
                )
            }
            Slider(
                value = clampedMbps,
                onValueChange = { mbps ->
                    hasCustomBitrate = true
                    val snapped = ((mbps * 2f).roundToInt() / 2f)
                        .coerceIn(ProjectExportConfig.MIN_VIDEO_BITRATE_MBPS, ProjectExportConfig.MAX_VIDEO_BITRATE_MBPS)
                    onUpdateConfig(config.copy(videoBitrateMbps = snapped).normalizedAudio())
                },
                valueRange = ProjectExportConfig.MIN_VIDEO_BITRATE_MBPS..ProjectExportConfig.MAX_VIDEO_BITRATE_MBPS,
                colors = SliderDefaults.colors(
                    thumbColor = AccentYellow,
                    activeTrackColor = AccentYellow,
                    inactiveTrackColor = ControlBg
                ),
                modifier = Modifier.testTag("export_bitrate_slider")
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "7.5 Mbps",
                    color = TextMutedHex,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp
                )
                Text(
                    text = "about ${ProjectMediaExporter.formatFileSize(estimatedBytes)} · ${ProjectMediaExporter.formatStorageSize(freeBytes)}",
                    color = TextDim,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp
                )
                Text(
                    text = "50 Mbps",
                    color = TextMutedHex,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp
                )
            }
        }

        // Read-only JSON export specification summary
        Text(
            text = "MP4 · HEVC (Main/L5) · AAC 48kHz 192kbps · ${config.resolutionLabel} · ${config.frameRateLabel} · ${config.videoBitrateLabel} · Graphics: Vulkan 1.3.247",
            color = TextMutedHex,
            fontFamily = JetBrainsMonoFont,
            fontSize = 10.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("export_json_spec_summary")
        )
    }
}

@Composable
private fun ExportSpecRowCard(
    badge: String,
    title: String,
    details: String,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(InlineEditorBg)
            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = AccentYellow.copy(alpha = 0.16f),
            modifier = Modifier.border(1.dp, AccentYellow.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
        ) {
            Text(
                text = badge,
                color = AccentYellow,
                fontFamily = JetBrainsMonoFont,
                fontWeight = FontWeight.Bold,
                fontSize = 9.5.sp,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                color = TextLight,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = details,
                color = TextDim,
                fontFamily = JetBrainsMonoFont,
                fontSize = 9.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ExportOptionChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) AccentYellow.copy(alpha = 0.16f) else InlineEditorBg,
        modifier = modifier
            .height(48.dp)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) AccentYellow else CardBorder,
                shape = RoundedCornerShape(10.dp)
            )
            .testTag(testTag)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(
                text = label,
                color = if (selected) AccentYellow else TextLight,
                fontFamily = JetBrainsMonoFont,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

