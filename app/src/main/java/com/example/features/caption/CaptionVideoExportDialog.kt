package com.example.features.caption

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.core.export.ExportConfig
import com.example.core.export.ExportFrameRate
import com.example.core.export.ExportResolution
import com.example.core.export.ExportState
import com.example.core.export.Mp4ExportEngine
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.roundToInt

/**
 * Direct-to-Gallery export modal for the styled caption video:
 * - Resolution: 1080p / 720p
 * - Frame Rate: 30 / 60 FPS
 * - Video Bitrate: 7.5 – 25.0 Mbps
 * - Saves directly into Movies/S5 Editor as an HEVC (H.265) MP4 via MediaStore.
 */
@Composable
fun CaptionVideoExportDialog(
    config: ExportConfig,
    exportState: ExportState,
    durationMs: Long,
    onUpdateConfig: (ExportConfig) -> Unit,
    onStartExport: () -> Unit,
    onCancelExport: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalS5Palette.current
    val context = LocalContext.current
    val isRunning = exportState is ExportState.Running

    Dialog(
        onDismissRequest = { if (!isRunning) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = !isRunning,
            dismissOnBackPress = !isRunning
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(palette.cardSurface)
                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(20.dp))
                    .padding(20.dp)
                    .testTag("caption_export_dialog"),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Caption.save,
                            contentDescription = null,
                            tint = palette.accentBlue,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = stringResource(R.string.caption_export_dialog_title),
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp
                        )
                    }
                    if (!isRunning) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("caption_export_close_button")
                        ) {
                            Icon(
                                imageVector = AppIcons.Common.close,
                                contentDescription = stringResource(R.string.cd_close),
                                tint = palette.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                when (exportState) {
                    ExportState.Idle -> {
                        // Resolution: 1080p | 720p
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.export_resolution_label),
                                color = palette.textSecondary,
                                fontFamily = InterFont,
                                fontWeight = FontWeight.Medium,
                                fontSize = 12.sp
                            )
                            ExportSegmentRow(
                                options = listOf(
                                    ExportResolution.RES_1080P to "1080p",
                                    ExportResolution.RES_720P to "720p"
                                ),
                                selected = config.resolution,
                                onSelect = { onUpdateConfig(config.copy(resolution = it)) },
                                testTagPrefix = "caption_export_res"
                            )
                        }

                        // Frame Rate: 30 FPS | 60 FPS
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.export_fps_label),
                                color = palette.textSecondary,
                                fontFamily = InterFont,
                                fontWeight = FontWeight.Medium,
                                fontSize = 12.sp
                            )
                            ExportSegmentRow(
                                options = listOf(
                                    ExportFrameRate.FPS_30 to ExportFrameRate.FPS_30.label,
                                    ExportFrameRate.FPS_60 to ExportFrameRate.FPS_60.label
                                ),
                                selected = config.frameRate,
                                onSelect = { onUpdateConfig(config.copy(frameRate = it)) },
                                testTagPrefix = "caption_export_fps"
                            )
                        }

                        // Bitrate: 7.5 – 25 Mbps
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.caption_export_bitrate_label),
                                    color = palette.textSecondary,
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 12.sp
                                )
                                Text(
                                    text = config.videoBitrateLabel,
                                    color = palette.accentBlue,
                                    fontFamily = JetBrainsMonoFont,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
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
                                    thumbColor = palette.accentBlue,
                                    activeTrackColor = palette.accentBlue,
                                    inactiveTrackColor = palette.cardRecessed
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("caption_export_bitrate_slider")
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "7.5 Mbps",
                                    color = palette.textMuted,
                                    fontFamily = JetBrainsMonoFont,
                                    fontSize = 10.sp
                                )
                                Text(
                                    text = "25 Mbps",
                                    color = palette.textMuted,
                                    fontFamily = JetBrainsMonoFont,
                                    fontSize = 10.sp
                                )
                            }
                        }

                        // Output summary pill
                        val estimatedBytes = ((config.videoBitrateBps / 8.0) * (durationMs / 1000.0).coerceAtLeast(1.0) * 1.03).toLong()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.cardRecessed)
                                .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.caption_export_codec_summary),
                                color = palette.textSecondary,
                                fontFamily = InterFont,
                                fontSize = 11.sp
                            )
                            Text(
                                text = "~${Mp4ExportEngine.formatFileSize(estimatedBytes)}",
                                color = palette.textPrimary,
                                fontFamily = JetBrainsMonoFont,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp
                            )
                        }

                        // Actions
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = onDismiss,
                                modifier = Modifier.testTag("caption_export_cancel_button")
                            ) {
                                Text(
                                    text = stringResource(R.string.action_cancel),
                                    color = palette.textSecondary,
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 14.sp
                                )
                            }
                            Button(
                                onClick = onStartExport,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.accentBlue,
                                    contentColor = palette.onPrimaryAction
                                ),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("caption_export_start_button")
                            ) {
                                Icon(
                                    imageVector = AppIcons.Caption.save,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.caption_export_save_gallery),
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }

                    is ExportState.Running -> {
                        val pct = (exportState.progress * 100f).roundToInt().coerceIn(0, 100)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = exportState.stage,
                                    color = palette.textPrimary,
                                    fontFamily = InterFont,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "$pct%",
                                    color = palette.accentBlue,
                                    fontFamily = JetBrainsMonoFont,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                            }
                            LinearProgressIndicator(
                                progress = { exportState.progress.coerceIn(0f, 1f) },
                                color = palette.accentBlue,
                                trackColor = palette.cardRecessed,
                                strokeCap = StrokeCap.Round,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                            )
                            OutlinedButton(
                                onClick = onCancelExport,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("caption_export_abort_button")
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

                    is ExportState.Success -> {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(palette.successGreenSurface)
                                    .border(1.dp, palette.successGreen.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = AppIcons.Common.checkCircle,
                                    contentDescription = null,
                                    tint = palette.successGreen,
                                    modifier = Modifier.size(22.dp)
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = stringResource(R.string.export_complete_title),
                                        color = palette.successGreen,
                                        fontFamily = InterFont,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = "${exportState.widthPx}×${exportState.heightPx} • ${exportState.fps} FPS • ${Mp4ExportEngine.formatFileSize(exportState.fileSizeBytes)}",
                                        color = palette.textPrimary,
                                        fontFamily = JetBrainsMonoFont,
                                        fontSize = 11.sp
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (exportState.uri != null) {
                                    OutlinedButton(
                                        onClick = { Mp4ExportEngine.shareExportedVideo(context, exportState.uri) },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("caption_export_share_button")
                                    ) {
                                        Icon(
                                            imageVector = AppIcons.Common.share,
                                            contentDescription = null,
                                            modifier = Modifier.size(17.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = stringResource(R.string.export_share),
                                            fontFamily = InterFont,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                    Button(
                                        onClick = { Mp4ExportEngine.openExportedVideo(context, exportState.uri) },
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = palette.accentBlue,
                                            contentColor = palette.onPrimaryAction
                                        ),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("caption_export_open_button")
                                    ) {
                                        Icon(
                                            imageVector = AppIcons.Common.openInNew,
                                            contentDescription = null,
                                            modifier = Modifier.size(17.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = stringResource(R.string.export_open_gallery),
                                            fontFamily = InterFont,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }

                            TextButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .testTag("caption_export_done_button")
                            ) {
                                Text(
                                    text = stringResource(R.string.done_action),
                                    color = palette.textPrimary,
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    is ExportState.Error -> {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(palette.dangerRedSurface)
                                    .border(1.dp, palette.dangerRed.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                    .padding(12.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = AppIcons.Common.error,
                                    contentDescription = null,
                                    tint = palette.dangerRed,
                                    modifier = Modifier.size(18.dp)
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = stringResource(R.string.export_error_title),
                                        color = palette.dangerRed,
                                        fontFamily = InterFont,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = exportState.message,
                                        color = palette.textPrimary,
                                        fontFamily = InterFont,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                            ) {
                                TextButton(onClick = onDismiss) {
                                    Text(
                                        text = stringResource(R.string.cd_close),
                                        color = palette.textSecondary,
                                        fontFamily = InterFont
                                    )
                                }
                                Button(
                                    onClick = onStartExport,
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.accentBlue,
                                        contentColor = palette.onPrimaryAction
                                    ),
                                    modifier = Modifier.height(48.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.export_retry),
                                        fontFamily = InterFont,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> ExportSegmentRow(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    testTagPrefix: String
) {
    val palette = LocalS5Palette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.cardRecessed)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (isSelected) palette.accentBlue else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onSelect(value) }
                    .semantics { this.selected = isSelected }
                    .testTag("${testTagPrefix}_${label.lowercase().replace(" ", "_")}"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = if (isSelected) palette.onPrimaryAction else palette.textSecondary,
                    fontFamily = InterFont,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    fontSize = 13.sp,
                    maxLines = 1
                )
            }
        }
    }
}
