package com.example.features.caption

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.core.export.ExportMediaUtils
import com.example.core.export.ExportState
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.roundToInt

/**
 * Direct-to-Gallery export status modal for styled caption video.
 *
 * Resolution (matched 1:1 to the preview panel) and frame rate (auto-selected from caption speed)
 * are resolved automatically, so tapping Save immediately starts encoding without a setup step.
 */
@Composable
fun CaptionVideoExportDialog(
    exportState: ExportState,
    onRetryExport: () -> Unit,
    onCancelExport: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalS5Palette.current
    val context = LocalContext.current
    val isRunning = exportState is ExportState.Running || exportState is ExportState.Idle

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
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = stringResource(R.string.caption_export_preparing),
                                color = palette.textPrimary,
                                fontFamily = InterFont,
                                fontSize = 13.sp
                            )
                            LinearProgressIndicator(
                                color = palette.accentBlue,
                                trackColor = palette.cardRecessed,
                                strokeCap = StrokeCap.Round,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                            )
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
                                Spacer(Modifier.width(8.dp))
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
                                        text = "${exportState.widthPx}×${exportState.heightPx} • ${exportState.fps} FPS • ${ExportMediaUtils.formatFileSize(exportState.fileSizeBytes)}",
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
                                        onClick = { ExportMediaUtils.shareExportedVideo(context, exportState.uri) },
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
                                        onClick = { ExportMediaUtils.openExportedVideo(context, exportState.uri) },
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
                                    onClick = onRetryExport,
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
