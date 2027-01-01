package com.example.features.remover

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.example.R
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import java.io.File
import java.util.Locale

@Composable
fun RemoverComponentsCard(
    manifest: RemoverManifest,
    isBuiltInReady: Boolean,
    isImporting: Boolean,
    isBusy: Boolean,
    importProgressPercent: Int,
    importStage: String?,
    onImportClick: () -> Unit,
    onViewNoticesClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val ready = manifest.allRequiredReady || isBuiltInReady
    val badgeBg = if (ready) palette.successGreenSurface else palette.accentBlueSurface
    val badgeFg = if (ready) palette.successGreen else palette.accentBlue

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.remover_components_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp
                )
                val subtitle = when {
                    manifest.sourceArchiveName.isNotBlank() ->
                        "v${manifest.version.ifBlank { RemoverSpec.EXPECTED_VERSION }} • ${manifest.sourceArchiveName}"
                    isBuiltInReady ->
                        "U²-NetP built-in active • Optional: import v4 ZIP"
                    else ->
                        "withoutBG Open Weights v4 (10.12.4) • 1 ZIP"
                }
                Text(
                    text = subtitle,
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(badgeBg)
                    .padding(horizontal = 9.dp, vertical = 4.dp)
            ) {
                val badgeText = if (manifest.allRequiredReady || !isBuiltInReady) {
                    "${manifest.importedCount}/6 Ready"
                } else {
                    "Built-in Ready"
                }
                Text(
                    text = badgeText,
                    color = badgeFg,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp
                )
            }
        }

        if (isImporting) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinearProgressIndicator(
                    progress = { (importProgressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = palette.accentBlue,
                    trackColor = palette.cardRecessed,
                    strokeCap = StrokeCap.Round
                )
                Text(
                    text = importStage ?: "Importing archive…",
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp
                )
            }
        }

        // Independent status rows for all 6 required components
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RemoverComponentRole.entries.forEach { role ->
                val info = manifest.component(role)
                ComponentStatusRow(info = info)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onImportClick,
                enabled = !isBusy,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accentBlue,
                    contentColor = palette.onPrimaryAction
                ),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("remover_import_model_button")
            ) {
                Icon(
                    imageVector = AppIcons.Remover.importZip,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.remover_import_model),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
            }

            if (manifest.component(RemoverComponentRole.THIRD_PARTY_NOTICES).status == ComponentImportStatus.IMPORTED) {
                OutlinedButton(
                    onClick = onViewNoticesClick,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("remover_view_notices_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Remover.notice,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.remover_view_notices),
                        fontFamily = InterFont,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun ComponentStatusRow(info: ImportedComponentInfo) {
    val palette = LocalS5Palette.current
    val isReady = info.status == ComponentImportStatus.IMPORTED
    val dotColor = if (isReady) palette.successGreen else palette.textMuted
    val statusText = if (isReady) {
        RemoverModelManager.formatSize(info.sizeBytes)
    } else {
        "Missing"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.cardRecessed)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = info.role.displayTitle,
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val detail = info.summary ?: info.errorDetail ?: info.role.shortHint
            Text(
                text = detail,
                color = palette.textMuted,
                fontFamily = InterFont,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = statusText,
            color = if (isReady) palette.successGreen else palette.textMuted,
            fontFamily = JetBrainsMonoFont,
            fontWeight = FontWeight.Medium,
            fontSize = 10.sp
        )
    }
}

@Composable
fun RemoverResultCard(
    item: RemoverResultItem,
    onSaveClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val branchColor = when (item.branch) {
        RemoverRouteBranch.MATTING -> palette.accentBlue
        RemoverRouteBranch.BIREFNET -> palette.effectAccent
        RemoverRouteBranch.U2NETP -> palette.successGreen
    }
    val aspect = (item.width.toFloat() / item.height.coerceAtLeast(1).toFloat()).coerceIn(0.6f, 2.0f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Transparent cutout preview over checkerboard
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 340.dp)
                .aspectRatio(aspect)
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, palette.divider, RoundedCornerShape(12.dp))
        ) {
            CheckerboardBackground(modifier = Modifier.fillMaxSize())
            AsyncImage(
                model = File(item.outputPngPath),
                contentDescription = "Generated cutout for ${item.sourceLabel}",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Metadata + Individual Save icon
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(branchColor.copy(alpha = 0.16f))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = item.branch.label,
                            color = branchColor,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.sp
                        )
                    }
                    Text(
                        text = item.routedCategory,
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                val frameNote = item.frameTimestampMs?.let { " • Frame ${formatTimestampMs(it)}" } ?: ""
                Text(
                    text = "${item.width}×${item.height} PNG • ${RemoverModelManager.formatSize(item.fileSizeBytes)}$frameNote",
                    color = palette.textPrimary,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                val sec = item.elapsedMs / 1000f
                val confPct = (item.routeConfidence * 100f).toInt()
                Text(
                    text = String.format(
                        Locale.US,
                        "%.1fs • Route %d%% • Peak RAM %.0f MB (Native %.0f MB)",
                        sec,
                        confPct,
                        item.memoryStats.peakPssMb,
                        item.memoryStats.peakNativeHeapMb
                    ),
                    color = palette.textMuted,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = onSaveClick,
                modifier = Modifier.testTag("remover_save_result_${item.id}")
            ) {
                Icon(
                    imageVector = if (item.savedToGallery) AppIcons.Remover.savedCheck else AppIcons.Remover.savePng,
                    contentDescription = if (item.savedToGallery) {
                        stringResource(R.string.cd_remover_saved_result)
                    } else {
                        stringResource(R.string.cd_remover_save_result)
                    },
                    tint = if (item.savedToGallery) palette.successGreen else palette.accentBlue,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
fun CheckerboardBackground(modifier: Modifier = Modifier) {
    val palette = LocalS5Palette.current
    val cDark = palette.canvasCheckerDark
    val cLight = palette.canvasCheckerLight
    Canvas(modifier = modifier) {
        val cell = 12.dp.toPx()
        val cols = (size.width / cell).toInt() + 1
        val rows = (size.height / cell).toInt() + 1
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val color = if ((r + c) % 2 == 0) cLight else cDark
                drawRect(
                    color = color,
                    topLeft = Offset(c * cell, r * cell),
                    size = Size(cell, cell)
                )
            }
        }
    }
}

@Composable
fun ThirdPartyNoticesDialog(
    noticesText: String,
    onDismiss: () -> Unit
) {
    val palette = LocalS5Palette.current
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(palette.cardSurface)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(18.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Third-party Notices",
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 380.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.cardRecessed)
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp)
            ) {
                Text(
                    text = noticesText,
                    color = palette.textSecondary,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = stringResource(R.string.done_action),
                        color = palette.accentBlue,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

fun formatTimestampMs(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val totalSec = safe / 1000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    val tenths = (safe % 1000L) / 100L
    return String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
}
