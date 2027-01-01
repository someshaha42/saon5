package com.example.features.panels

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.view.Display
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.core.export.ExportConfig
import com.example.core.export.ExportMediaUtils
import com.example.core.export.ExportSpec
import com.example.core.export.ExportState
import com.example.core.export.recording.EncodingSpec
import com.example.core.export.recording.EncodingTab
import com.example.core.export.recording.resolveProjectExportDimensions
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class EditableFrameScopeParam(
    val label: String,
    val unitSuffix: String,
    val minValue: Int,
    val testTag: String
) {
    I_FRAME("I-Frame Interval", "seconds", 1, "i_frame_interval"),
    KEYFRAME("Keyframe Interval", "seconds", 1, "keyframe_interval"),
    IDR("IDR Interval", "seconds", 1, "idr_interval"),
    B_FRAMES("B-Frames", "", 0, "b_frames")
}

private data class ExportDisplayMetrics(
    val widthPx: Int,
    val heightPx: Int,
    val maxRefreshRateHz: Int
)

private fun readExportDisplayMetrics(context: Context): ExportDisplayMetrics {
    val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    val bounds = wm?.maximumWindowMetrics?.bounds
    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    val defaultDisplay = dm?.getDisplay(Display.DEFAULT_DISPLAY)
    val maxFps = defaultDisplay?.supportedModes
        ?.maxOfOrNull { it.refreshRate }
        ?.roundToInt()
        ?.coerceAtLeast(1)
        ?: defaultDisplay?.refreshRate?.roundToInt()?.coerceAtLeast(1)
        ?: 60
    return ExportDisplayMetrics(
        widthPx = (bounds?.width() ?: 1080).coerceAtLeast(16),
        heightPx = (bounds?.height() ?: 1920).coerceAtLeast(16),
        maxRefreshRateHz = maxFps
    )
}

/**
 * Full-screen Export panel mirroring FrameScope's (Engines5) exact pre-recording options:
 * - Hero timer + Start/Stop pill button (+ Pause/Resume while active)
 * - Encoder & Audio fixed active cards: H.265 & Internal Audio
 * - Editable GOP/frame params: I-Frame, Keyframe, IDR, B-Frames
 * - Auto hardware params: Display-Driven FPS, Hardware Max Bitrate (CBR), Project Canvas Aspect Ratio
 *
 * Intentionally omits old 720p/1080p/4K, 30/60 FPS, bitrate slider, and Portrait/Landscape controls.
 */
@Composable
fun ExportPanel(
    config: ExportConfig,
    aspectRatio: Float,
    aspectRatioLabel: String,
    projectDurationUs: Long,
    exportState: ExportState,
    onUpdateConfig: (ExportConfig) -> Unit,
    onStartMediaProjectionExport: (resultCode: Int, data: Intent) -> Unit,
    onExportPermissionDenied: (String) -> Unit,
    onTogglePauseExport: () -> Unit,
    onCancelExport: () -> Unit,
    onResetState: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalS5Palette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var safSaveStatus by remember { mutableStateOf<String?>(null) }
    var editingParam by remember { mutableStateOf<EditableFrameScopeParam?>(null) }

    val permissionDeniedMessage = stringResource(R.string.export_permission_denied)
    val displayMetrics = remember(context) { readExportDisplayMetrics(context) }
    val projectExportDims = remember(displayMetrics, aspectRatio) {
        resolveProjectExportDimensions(
            displayWidthPx = displayMetrics.widthPx,
            displayHeightPx = displayMetrics.heightPx,
            aspectRatio = aspectRatio
        )
    }
    val maxHardwareBitrateMbps = remember {
        EncodingSpec.queryMaxHardwareBitrateBps(EncodingTab.H265.mimeType) / 1_000_000f
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            onStartMediaProjectionExport(result.resultCode, data)
        } else {
            onExportPermissionDenied(permissionDeniedMessage)
        }
    }

    fun launchMediaProjectionConsent() {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm != null) {
            mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
        } else {
            onExportPermissionDenied("MediaProjection service is unavailable on this device.")
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        launchMediaProjectionConsent()
    }

    fun requestStartExport() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchMediaProjectionConsent()
    }

    val pendingUri = (exportState as? ExportState.Success)?.uri
    val safLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(ExportSpec.OUTPUT_MIME_TYPE)
    ) { targetUri ->
        val src = pendingUri
        if (targetUri != null && src != null) {
            safSaveStatus = "Saving copy..."
            scope.launch {
                val ok = ExportMediaUtils.copyExportToSafUri(context, src, targetUri)
                safSaveStatus = if (ok) "Saved copy to chosen folder" else "Could not save copy"
            }
        }
    }

    val headerTitle = when (exportState) {
        is ExportState.Running -> stringResource(R.string.export_processing_title)
        is ExportState.Success -> stringResource(R.string.export_complete_title)
        is ExportState.Error -> stringResource(R.string.export_error_title)
        ExportState.Idle -> stringResource(R.string.export_title)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bgTop)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .clickable(enabled = true, onClick = {})
            .testTag("export_panel")
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar
            Surface(color = palette.barSurface, tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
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
                                when (exportState) {
                                    is ExportState.Running -> onCancelExport()
                                    is ExportState.Success, is ExportState.Error -> {
                                        safSaveStatus = null
                                        onResetState()
                                    }
                                    ExportState.Idle -> onDismiss()
                                }
                            },
                            modifier = Modifier.testTag("export_back_button")
                        ) {
                            Icon(
                                imageVector = if (exportState is ExportState.Idle) {
                                    AppIcons.Common.close
                                } else {
                                    AppIcons.Common.back
                                },
                                contentDescription = stringResource(R.string.cd_close),
                                tint = palette.textPrimary
                            )
                        }
                        Text(
                            text = headerTitle,
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 4.dp)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(palette.divider.copy(alpha = 0.7f))
                    )
                }
            }

            AnimatedContent(
                targetState = exportState,
                transitionSpec = {
                    fadeIn(tween(200)) togetherWith fadeOut(tween(160))
                },
                contentKey = { state ->
                    when (state) {
                        ExportState.Idle, is ExportState.Running -> "frame_scope_main"
                        is ExportState.Success -> "success"
                        is ExportState.Error -> "error"
                    }
                },
                label = "export_state_transition",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { state ->
                when (state) {
                    ExportState.Idle, is ExportState.Running -> {
                        val runningState = state as? ExportState.Running
                        val controlsEnabled = runningState == null
                        FrameScopeExportPanelContent(
                            config = config,
                            runningState = runningState,
                            projectDurationUs = projectDurationUs,
                            aspectRatioLabel = aspectRatioLabel,
                            outputWidth = projectExportDims.width,
                            outputHeight = projectExportDims.height,
                            maxDisplayFps = displayMetrics.maxRefreshRateHz,
                            maxHardwareBitrateMbps = maxHardwareBitrateMbps,
                            controlsEnabled = controlsEnabled,
                            onActionClick = {
                                if (runningState != null) {
                                    onCancelExport()
                                } else {
                                    requestStartExport()
                                }
                            },
                            onTogglePause = onTogglePauseExport,
                            onEditParam = { editingParam = it }
                        )
                    }
                    is ExportState.Success -> ExportSuccessContent(
                        state = state,
                        safSaveStatus = safSaveStatus,
                        onOpen = { state.uri?.let { ExportMediaUtils.openExportedVideo(context, it) } },
                        onShare = { state.uri?.let { ExportMediaUtils.shareExportedVideo(context, it) } },
                        onSaveToFolder = {
                            safSaveStatus = null
                            safLauncher.launch(state.displayName)
                        },
                        onDone = {
                            safSaveStatus = null
                            onResetState()
                            onDismiss()
                        }
                    )
                    is ExportState.Error -> ExportErrorContent(
                        state = state,
                        onBack = onResetState,
                        onRetry = ::requestStartExport
                    )
                }
            }
        }
    }

    editingParam?.let { param ->
        val currentValue = when (param) {
            EditableFrameScopeParam.I_FRAME -> config.iFrameIntervalSeconds
            EditableFrameScopeParam.KEYFRAME -> config.keyframeIntervalSeconds
            EditableFrameScopeParam.IDR -> config.idrIntervalSeconds
            EditableFrameScopeParam.B_FRAMES -> config.bFrames
        }
        FrameScopeParamEditDialog(
            param = param,
            initialValue = currentValue,
            onValueChange = { updated ->
                val next = when (param) {
                    EditableFrameScopeParam.I_FRAME -> config.copy(iFrameIntervalSeconds = updated)
                    EditableFrameScopeParam.KEYFRAME -> config.copy(keyframeIntervalSeconds = updated)
                    EditableFrameScopeParam.IDR -> config.copy(idrIntervalSeconds = updated)
                    EditableFrameScopeParam.B_FRAMES -> config.copy(bFrames = updated)
                }
                onUpdateConfig(next)
            },
            onDismiss = { editingParam = null }
        )
    }
}

@Composable
private fun FrameScopeExportPanelContent(
    config: ExportConfig,
    runningState: ExportState.Running?,
    projectDurationUs: Long,
    aspectRatioLabel: String,
    outputWidth: Int,
    outputHeight: Int,
    maxDisplayFps: Int,
    maxHardwareBitrateMbps: Float,
    controlsEnabled: Boolean,
    onActionClick: () -> Unit,
    onTogglePause: () -> Unit,
    onEditParam: (EditableFrameScopeParam) -> Unit
) {
    val palette = LocalS5Palette.current
    val isRunning = runningState != null
    val totalDurationSec = ((projectDurationUs.coerceAtLeast(1_000_000L) + 500_000L) / 1_000_000L)
    val bitrateLabel = "${EncodingSpec.formatBitrateMbps(maxHardwareBitrateMbps)} Mbps"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. FrameScope Hero Card (Timer + Start/Stop pill + Pause/Resume when active)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(palette.cardSurface)
                    .border(
                        width = if (isRunning) 1.5.dp else 1.dp,
                        color = if (isRunning) palette.dangerRed else palette.borderSubtle,
                        shape = RoundedCornerShape(20.dp)
                    )
                    .padding(horizontal = 16.dp, vertical = 16.dp)
                    .testTag(if (isRunning) "export_running_view" else "export_hero_card"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val timerText = if (runningState != null) {
                    val elapsed = ExportMediaUtils.formatElapsedTime(runningState.elapsedSeconds)
                    val total = ExportMediaUtils.formatElapsedTime(
                        runningState.totalDurationSeconds.takeIf { it > 0L } ?: totalDurationSec
                    )
                    "$elapsed / $total"
                } else {
                    ExportMediaUtils.formatElapsedTime(0L)
                }

                Text(
                    text = timerText,
                    color = palette.textPrimary,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 30.sp,
                    letterSpacing = 1.sp,
                    modifier = Modifier.testTag("export_elapsed_time")
                )

                if (runningState != null) {
                    val pct = (runningState.progress.coerceIn(0f, 1f) * 100f).roundToInt()
                    LinearProgressIndicator(
                        progress = { runningState.progress.coerceIn(0f, 1f) },
                        color = if (runningState.isPaused) palette.textSecondary else palette.accentBlueBright,
                        trackColor = palette.cardRecessed,
                        strokeCap = StrokeCap.Round,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                    )
                    Text(
                        text = "${runningState.stage} • $pct%",
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("export_progress_percent")
                    )
                } else {
                    Text(
                        text = "${stringResource(R.string.export_realtime_duration_label)}: ${ExportMediaUtils.formatElapsedTime(totalDurationSec)}",
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 12.sp
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (runningState != null) {
                        OutlinedButton(
                            onClick = onTogglePause,
                            shape = RoundedCornerShape(50),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("export_pause_resume_button")
                        ) {
                            Text(
                                text = stringResource(if (runningState.isPaused) R.string.export_resume else R.string.export_pause),
                                color = palette.accentBlue,
                                fontFamily = InterFont,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                        }
                    }

                    Button(
                        onClick = onActionClick,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRunning) palette.dangerRed else palette.successGreen,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp, horizontal = 20.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .minimumInteractiveComponentSize()
                            .testTag(if (isRunning) "export_cancel_button" else "export_start_button")
                    ) {
                        if (isRunning) {
                            Icon(
                                imageVector = Icons.Rounded.Stop,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.export_action_stop),
                                fontFamily = InterFont,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp,
                                color = Color.White
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFDC2626))
                                    .border(1.5.dp, Color.White, CircleShape)
                            )
                            Spacer(Modifier.width(9.dp))
                            Text(
                                text = stringResource(R.string.export_action_start),
                                fontFamily = InterFont,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp,
                                color = Color.White
                            )
                        }
                    }
                }
            }

            // 2. FrameScope Encoder & Audio Section (Fixed active: H.265 + Internal Audio)
            FrameScopeSectionCard(title = stringResource(R.string.export_section_encoder_audio)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FixedActiveBadgeCard(
                        title = EncodingTab.H265.shortName,
                        icon = Icons.Rounded.Videocam,
                        testTag = "encoder_card_h265",
                        modifier = Modifier.weight(1f)
                    )
                    FixedActiveBadgeCard(
                        title = stringResource(R.string.export_audio_internal),
                        icon = Icons.Rounded.GraphicEq,
                        testTag = "audio_internal_card",
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // 3. FrameScope Encoding Parameters Section (Editable GOP/B-Frames + Auto Hardware & Project Ratio)
            FrameScopeSectionCard(title = stringResource(R.string.export_section_encoding_params)) {
                EditableParamRow(
                    label = EditableFrameScopeParam.I_FRAME.label,
                    valueText = "${config.iFrameIntervalSeconds} s",
                    enabled = controlsEnabled,
                    testTag = "edit_i_frame_interval_button",
                    onEditClick = { onEditParam(EditableFrameScopeParam.I_FRAME) }
                )
                HorizontalDivider(thickness = 0.5.dp, color = palette.divider.copy(alpha = 0.6f))
                EditableParamRow(
                    label = EditableFrameScopeParam.KEYFRAME.label,
                    valueText = "${config.keyframeIntervalSeconds} s",
                    enabled = controlsEnabled,
                    testTag = "edit_keyframe_interval_button",
                    onEditClick = { onEditParam(EditableFrameScopeParam.KEYFRAME) }
                )
                HorizontalDivider(thickness = 0.5.dp, color = palette.divider.copy(alpha = 0.6f))
                EditableParamRow(
                    label = EditableFrameScopeParam.IDR.label,
                    valueText = "${config.idrIntervalSeconds} s",
                    enabled = controlsEnabled,
                    testTag = "edit_idr_interval_button",
                    onEditClick = { onEditParam(EditableFrameScopeParam.IDR) }
                )
                HorizontalDivider(thickness = 0.5.dp, color = palette.divider.copy(alpha = 0.6f))
                EditableParamRow(
                    label = EditableFrameScopeParam.B_FRAMES.label,
                    valueText = "${config.bFrames}",
                    enabled = controlsEnabled,
                    testTag = "edit_b_frames_button",
                    onEditClick = { onEditParam(EditableFrameScopeParam.B_FRAMES) }
                )
                HorizontalDivider(thickness = 0.5.dp, color = palette.divider.copy(alpha = 0.6f))
                StaticParamRow(
                    label = "FPS",
                    valueText = "Display-Driven • $maxDisplayFps FPS",
                    highlight = true,
                    testTag = "fps_display_driven_row"
                )
                HorizontalDivider(thickness = 0.5.dp, color = palette.divider.copy(alpha = 0.6f))
                StaticParamRow(
                    label = "Canvas Ratio",
                    valueText = "$aspectRatioLabel • ${outputWidth}×${outputHeight}",
                    highlight = true,
                    testTag = "canvas_aspect_ratio_row"
                )
                HorizontalDivider(thickness = 0.5.dp, color = palette.divider.copy(alpha = 0.6f))
                StaticParamRow(
                    label = "Bitrate",
                    valueText = "Max • $bitrateLabel",
                    highlight = true,
                    testTag = "bitrate_hw_max_row"
                )
                HorizontalDivider(thickness = 0.5.dp, color = palette.divider.copy(alpha = 0.6f))
                StaticParamRow(
                    label = "Bitrate Mode",
                    valueText = "CBR • Hardware Max",
                    highlight = true,
                    testTag = "bitrate_mode_row"
                )
            }

            // 4. FrameScope Fixed Output Specifications + Isolation Notice
            FrameScopeSectionCard(title = stringResource(R.string.export_section_specs)) {
                StaticParamRow("Container", "MediaMuxer — MPEG_4 (.mp4)")
                StaticParamRow("Color Depth", "8-bit YUV420")
                StaticParamRow("Color Standard", "BT.709 (SDR)")
                StaticParamRow("Color Range", "Limited 16–235")
                StaticParamRow("Chroma", "YUV 4:2:0")
                StaticParamRow("Audio Format", "AAC-LC, 48 kHz, Stereo")
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.export_background_notice),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )
            }

            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun FrameScopeSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.5.sp
        )
        content()
    }
}

@Composable
private fun FixedActiveBadgeCard(
    title: String,
    icon: ImageVector,
    testTag: String,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.cardElevated)
            .border(1.dp, palette.accentBlue.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag(testTag),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = palette.accentBlue,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "✓",
                color = palette.accentBlue,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }
        Text(
            text = title,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun EditableParamRow(
    label: String,
    valueText: String,
    enabled: Boolean,
    testTag: String,
    onEditClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(enabled = enabled, onClick = onEditClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = palette.textSecondary,
            fontFamily = InterFont,
            fontWeight = FontWeight.Medium,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = valueText,
            color = palette.textPrimary,
            fontFamily = JetBrainsMonoFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp
        )
        IconButton(
            onClick = onEditClick,
            enabled = enabled,
            modifier = Modifier.testTag(testTag)
        ) {
            Icon(
                imageVector = Icons.Rounded.Edit,
                contentDescription = "Edit $label",
                tint = if (enabled) palette.accentBlue else palette.textMuted,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun StaticParamRow(
    label: String,
    valueText: String,
    highlight: Boolean = false,
    testTag: String? = null
) {
    val palette = LocalS5Palette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .let { if (testTag != null) it.testTag(testTag) else it },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            color = palette.textSecondary,
            fontFamily = InterFont,
            fontWeight = FontWeight.Medium,
            fontSize = 12.5.sp
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = valueText,
            color = if (highlight) palette.accentBlue else palette.textPrimary,
            fontFamily = JetBrainsMonoFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun FrameScopeParamEditDialog(
    param: EditableFrameScopeParam,
    initialValue: Int,
    onValueChange: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalS5Palette.current
    var text by remember(param) { mutableStateOf(initialValue.toString()) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(param) {
        runCatching { focusRequester.requestFocus() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = param.label,
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp
            )
        },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { raw ->
                    val digitsOnly = raw.filter { it.isDigit() }
                    text = digitsOnly
                    val parsed = digitsOnly.toIntOrNull()
                    if (parsed != null && parsed >= param.minValue) {
                        onValueChange(parsed)
                    }
                },
                singleLine = true,
                suffix = if (param.unitSuffix.isNotEmpty()) {
                    { Text(param.unitSuffix, color = palette.textSecondary) }
                } else null,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(onDone = { onDismiss() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("edit_${param.testTag}_input")
            )
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("edit_${param.testTag}_done")
            ) {
                Text(
                    text = stringResource(R.string.done_action),
                    color = palette.accentBlue,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    )
}

@Composable
private fun ExportSuccessContent(
    state: ExportState.Success,
    safSaveStatus: String?,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onSaveToFolder: () -> Unit,
    onDone: () -> Unit
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .testTag("export_success_view"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(palette.successGreen.copy(alpha = 0.16f))
                .border(2.dp, palette.successGreen, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.Common.check,
                contentDescription = stringResource(R.string.export_complete_title),
                tint = palette.successGreen,
                modifier = Modifier.size(36.dp)
            )
        }

        Spacer(Modifier.height(16.dp))
        Text(
            text = state.displayName,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "${state.widthPx}×${state.heightPx} · ${state.fps} FPS · ${ExportMediaUtils.formatFileSize(state.fileSizeBytes)}",
            color = palette.textSecondary,
            fontFamily = JetBrainsMonoFont,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "${state.videoEncoderUsed} + ${state.audioEncoderUsed}",
            color = palette.textMuted,
            fontFamily = JetBrainsMonoFont,
            fontSize = 10.5.sp,
            textAlign = TextAlign.Center
        )

        if (!safSaveStatus.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = safSaveStatus,
                color = palette.accentBlue,
                fontFamily = InterFont,
                fontSize = 12.sp
            )
        }

        Spacer(Modifier.height(26.dp))
        Row(
            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onOpen,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("export_open_button")
            ) {
                Text(stringResource(R.string.export_open_gallery), color = palette.textPrimary, fontFamily = InterFont)
            }
            OutlinedButton(
                onClick = onShare,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("export_share_button")
            ) {
                Text(stringResource(R.string.export_share), color = palette.textPrimary, fontFamily = InterFont)
            }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onSaveToFolder,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .widthIn(max = 360.dp)
                .fillMaxWidth()
                .height(48.dp)
                .testTag("export_save_folder_button")
        ) {
            Text(stringResource(R.string.export_save_folder), color = palette.textPrimary, fontFamily = InterFont)
        }
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onDone,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlueBright,
                contentColor = palette.textPrimary
            ),
            modifier = Modifier
                .widthIn(max = 360.dp)
                .fillMaxWidth()
                .height(50.dp)
                .testTag("export_done_button")
        ) {
            Text(
                stringResource(R.string.done_action),
                fontFamily = InterFont,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        }
    }
}

@Composable
private fun ExportErrorContent(
    state: ExportState.Error,
    onBack: () -> Unit,
    onRetry: () -> Unit
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .testTag("export_error_view"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = AppIcons.Common.error,
            contentDescription = stringResource(R.string.export_error_title),
            tint = palette.dangerRed,
            modifier = Modifier.size(56.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = state.message,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontSize = 14.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Row(
            modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onBack,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Text(stringResource(R.string.action_cancel), color = palette.textPrimary)
            }
            Button(
                onClick = onRetry,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = palette.accentBlueBright),
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Text(stringResource(R.string.export_retry), color = palette.textPrimary)
            }
        }
    }
}
