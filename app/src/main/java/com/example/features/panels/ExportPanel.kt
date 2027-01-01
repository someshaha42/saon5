package com.example.features.panels

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.export.CodecCapabilityProbe
import com.example.core.export.CodecProbeStatus
import com.example.core.export.ExportConfig
import com.example.core.export.ExportFrameRate
import com.example.core.export.ExportMediaUtils
import com.example.core.export.ExportResolution
import com.example.core.export.ExportSpec
import com.example.core.export.ExportState
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Full-screen MP4 export modal powered by the integrated FrameScope (Engines5)
 * background `mediaProjection` Foreground Service (`EncodingForegroundService`).
 */
@Composable
fun ExportPanel(
    config: ExportConfig,
    aspectRatio: Float,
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
    var probeStatus by remember { mutableStateOf<CodecProbeStatus?>(null) }
    var safSaveStatus by remember { mutableStateOf<String?>(null) }
    val permissionDeniedMessage = stringResource(R.string.export_permission_denied)

    LaunchedEffect(Unit) {
        probeStatus = withContext(Dispatchers.Default) { CodecCapabilityProbe.probe() }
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
        // Proceed with MediaProjection consent regardless of notification grant.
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
                    (fadeIn(tween(220)) + slideInHorizontally(tween(240)) { it / 14 }) togetherWith
                        (fadeOut(tween(170)) + slideOutHorizontally(tween(200)) { -it / 14 })
                },
                contentKey = { it::class },
                label = "export_state_transition",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { state ->
                when (state) {
                    ExportState.Idle -> ExportSetupContent(
                        config = config,
                        aspectRatio = aspectRatio,
                        projectDurationUs = projectDurationUs,
                        probeStatus = probeStatus,
                        onUpdateConfig = onUpdateConfig,
                        onStartExport = ::requestStartExport
                    )
                    is ExportState.Running -> ExportRunningContent(
                        state = state,
                        onTogglePause = onTogglePauseExport,
                        onCancel = onCancelExport
                    )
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
}

@Composable
private fun ExportSetupContent(
    config: ExportConfig,
    aspectRatio: Float,
    projectDurationUs: Long,
    probeStatus: CodecProbeStatus?,
    onUpdateConfig: (ExportConfig) -> Unit,
    onStartExport: () -> Unit
) {
    val palette = LocalS5Palette.current
    val (outW, outH) = config.resolution.resolveDimensions(aspectRatio)
    val estimatedBytes = config.estimateFileSizeBytes(projectDurationUs)

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Output Controls: Resolution, FPS, Bitrate
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.cardSurface)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        text = stringResource(R.string.export_output_settings),
                        color = palette.textPrimary,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )

                    // Resolution (720p / 1080p)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.export_resolution_label),
                                color = palette.textSecondary,
                                fontFamily = InterFont,
                                fontSize = 12.5.sp
                            )
                            Text(
                                text = "$outW × $outH",
                                color = palette.accentBlue,
                                fontFamily = JetBrainsMonoFont,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ExportResolution.entries.forEach { res ->
                                SelectableChip(
                                    label = res.shortLabel,
                                    selected = config.resolution == res,
                                    onClick = { onUpdateConfig(config.copy(resolution = res)) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("export_res_${res.shortLabel}")
                                )
                            }
                        }
                    }

                    // Frame Rate (30 / 60 FPS)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.export_fps_label),
                                color = palette.textSecondary,
                                fontFamily = InterFont,
                                fontSize = 12.5.sp
                            )
                            Text(
                                text = config.frameRate.frameIntervalMs,
                                color = palette.textMuted,
                                fontFamily = JetBrainsMonoFont,
                                fontSize = 11.5.sp
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ExportFrameRate.entries.forEach { rate ->
                                SelectableChip(
                                    label = rate.label,
                                    selected = config.frameRate == rate,
                                    onClick = { onUpdateConfig(config.copy(frameRate = rate)) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("export_fps_${rate.fps}")
                                )
                            }
                        }
                    }

                    // Bitrate (7.5 Mbps to 25 Mbps)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.export_bitrate_label),
                                color = palette.textSecondary,
                                fontFamily = InterFont,
                                fontSize = 12.5.sp
                            )
                            Text(
                                text = config.videoBitrateLabel,
                                color = palette.accentBlue,
                                fontFamily = JetBrainsMonoFont,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.5.sp
                            )
                        }
                        Slider(
                            value = config.clampedBitrateMbps,
                            onValueChange = { raw ->
                                val snapped = (raw * 2f).roundToInt() / 2f
                                onUpdateConfig(
                                    config.copy(
                                        videoBitrateMbps = snapped.coerceIn(
                                            ExportConfig.MIN_VIDEO_BITRATE_MBPS,
                                            ExportConfig.MAX_VIDEO_BITRATE_MBPS
                                        )
                                    )
                                )
                            },
                            valueRange = ExportConfig.MIN_VIDEO_BITRATE_MBPS..ExportConfig.MAX_VIDEO_BITRATE_MBPS,
                            colors = SliderDefaults.colors(
                                thumbColor = palette.accentBlueBright,
                                activeTrackColor = palette.accentBlue,
                                inactiveTrackColor = palette.cardRecessed
                            ),
                            modifier = Modifier.testTag("export_bitrate_slider")
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "7.5 Mbps",
                                color = palette.textMuted,
                                fontFamily = JetBrainsMonoFont,
                                fontSize = 10.5.sp
                            )
                            Text(
                                text = "Est. ${ExportMediaUtils.formatFileSize(estimatedBytes)}",
                                color = palette.textSecondary,
                                fontFamily = JetBrainsMonoFont,
                                fontSize = 10.5.sp
                            )
                            Text(
                                text = "25 Mbps",
                                color = palette.textMuted,
                                fontFamily = JetBrainsMonoFont,
                                fontSize = 10.5.sp
                            )
                        }
                    }
                }

                // FrameScope Background Capture Engine Card
                val realtimeDurationSec = ((projectDurationUs.coerceAtLeast(1_000_000L) + 500_000L) / 1_000_000L)
                SpecCard(title = stringResource(R.string.export_service_card_title), badge = "Background") {
                    SpecRow("Service", "EncodingForegroundService", highlight = true)
                    SpecRow("Mode", "MediaProjection + Isolated Offscreen")
                    SpecRow(
                        stringResource(R.string.export_realtime_duration_label),
                        ExportMediaUtils.formatElapsedTime(realtimeDurationSec)
                    )
                    Text(
                        text = stringResource(R.string.export_background_notice),
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp
                    )
                }

                // Media Muxer Container
                SpecCard(title = stringResource(R.string.export_muxer_title), badge = "MP4") {
                    SpecRow("Container", "MP4 + HEVC + AAC")
                    SpecRow("Muxer", "NativeMuxer (Keyframe-Aligned)")
                }

                // Video Encoder Spec
                SpecCard(
                    title = stringResource(R.string.export_video_encoder_title),
                    badge = if (probeStatus?.isVideoHardware == true) "Hardware" else "HEVC"
                ) {
                    SpecRow("Preferred", ExportSpec.PREFERRED_VIDEO_ENCODER)
                    SpecRow("Codec", ExportSpec.VIDEO_CODEC_LABEL)
                    SpecRow("Profile", ExportSpec.VIDEO_PROFILE_LABEL)
                    SpecRow("Level", ExportSpec.VIDEO_LEVEL_LABEL)
                    SpecRow("Color Format", ExportSpec.VIDEO_COLOR_FORMAT_LABEL)
                    SpecRow("Max Support", ExportSpec.VIDEO_MAX_RESOLUTION_LABEL)
                    if (probeStatus != null) {
                        SpecRow(
                            "Device Codec",
                            probeStatus.videoEncoderName,
                            highlight = probeStatus.isPreferredVideoEncoder
                        )
                    }
                }

                // Audio Encoder Spec
                SpecCard(
                    title = stringResource(R.string.export_audio_encoder_title),
                    badge = "Software"
                ) {
                    SpecRow("Name", ExportSpec.PREFERRED_AUDIO_ENCODER)
                    SpecRow("Type", ExportSpec.AUDIO_MIME_TYPE)
                    SpecRow("Codec", ExportSpec.AUDIO_CODEC_LABEL)
                    SpecRow("Sample Rate", ExportSpec.AUDIO_SAMPLE_RATE_LABEL)
                    SpecRow("Channels", ExportSpec.AUDIO_CHANNELS_LABEL)
                    SpecRow("Bitrate", ExportSpec.AUDIO_BITRATE_LABEL)
                    if (probeStatus != null) {
                        SpecRow(
                            "Device Codec",
                            probeStatus.audioEncoderName,
                            highlight = probeStatus.isPreferredAudioEncoder
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))
            }
        }

        // Fixed bottom Export button
        Surface(color = palette.barSurface, shadowElevation = 8.dp, modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(palette.divider)
                )
                Column(
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Button(
                        onClick = onStartExport,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accentBlueBright,
                            contentColor = palette.textPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .testTag("export_start_button")
                    ) {
                        Icon(
                            imageVector = AppIcons.Media.upload,
                            contentDescription = null,
                            tint = palette.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Export MP4 · HEVC + AAC",
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = palette.textPrimary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportRunningContent(
    state: ExportState.Running,
    onTogglePause: () -> Unit,
    onCancel: () -> Unit
) {
    val palette = LocalS5Palette.current
    val animatedProgress by animateFloatAsState(
        targetValue = state.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "export_progress_ring"
    )
    val percent = (animatedProgress * 100f).roundToInt().coerceIn(0, 100)
    val elapsedLabel = ExportMediaUtils.formatElapsedTime(state.elapsedSeconds)
    val totalLabel = if (state.totalDurationSeconds > 0L) {
        ExportMediaUtils.formatElapsedTime(state.totalDurationSeconds)
    } else {
        "--:--"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .testTag("export_running_view"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier.size(168.dp),
            contentAlignment = Alignment.Center
        ) {
            val trackColor = palette.cardRecessed
            val arcColor = if (state.isPaused) palette.textSecondary else palette.accentBlueBright
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeWidth = 12.dp.toPx()
                val inset = strokeWidth / 2f
                val diameter = size.minDimension - strokeWidth
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(diameter, diameter),
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                )
                drawArc(
                    color = arcColor,
                    startAngle = -90f,
                    sweepAngle = 360f * animatedProgress,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(diameter, diameter),
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                )
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "$percent%",
                    color = palette.textPrimary,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 30.sp,
                    modifier = Modifier.testTag("export_progress_percent")
                )
                Text(
                    text = "$elapsedLabel / $totalLabel",
                    color = palette.textSecondary,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 11.5.sp,
                    modifier = Modifier.testTag("export_elapsed_time")
                )
            }
        }

        Spacer(Modifier.height(22.dp))
        Text(
            text = state.stage,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "${state.videoEncoderUsed} · ${state.audioEncoderUsed}",
            color = palette.textMuted,
            fontFamily = JetBrainsMonoFont,
            fontSize = 11.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.export_background_notice),
            color = palette.textSecondary,
            fontFamily = InterFont,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp)
        )

        Spacer(Modifier.height(28.dp))
        Row(
            modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onTogglePause,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("export_pause_resume_button")
            ) {
                Text(
                    text = stringResource(if (state.isPaused) R.string.export_resume else R.string.export_pause),
                    color = palette.accentBlue,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold
                )
            }
            OutlinedButton(
                onClick = onCancel,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("export_cancel_button")
            ) {
                Text(
                    text = stringResource(R.string.export_cancel),
                    color = palette.dangerRed,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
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

@Composable
private fun SpecCard(
    title: String,
    badge: String,
    content: @Composable () -> Unit
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.cardSurface)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.5.sp
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(palette.accentBlue.copy(alpha = 0.16f))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = badge,
                    color = palette.accentBlue,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(palette.divider.copy(alpha = 0.6f))
        )
        content()
    }
}

@Composable
private fun SpecRow(
    label: String,
    value: String,
    highlight: Boolean = false
) {
    val palette = LocalS5Palette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = palette.textSecondary,
            fontFamily = InterFont,
            fontSize = 12.sp
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            color = if (highlight) palette.successGreen else palette.textPrimary,
            fontFamily = JetBrainsMonoFont,
            fontWeight = FontWeight.Medium,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun SelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val bg = if (selected) palette.accentBlue else palette.cardElevated
    val fg = if (selected) palette.onPrimaryAction else palette.textPrimary
    val border = if (selected) palette.accentBlue else palette.borderSubtle
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.2.dp, border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = fg,
            fontFamily = InterFont,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.5.sp
        )
    }
}
