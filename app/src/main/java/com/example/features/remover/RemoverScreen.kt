package com.example.features.remover

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.features.caption.PrimaryBottomTabBar
import com.example.features.caption.PrimaryTab
import com.example.ui.components.navyAmbientBackdrop
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Remover Tool Screen powered by the official withoutBG Open Weights v4 (10.12.4)
 * routed ONNX pipeline.
 *
 * Includes strictly the required controls:
 * - All Photos (native Photo Picker)
 * - Videos (native Video Picker with exactly ONE horizontal timeline slider)
 * - Import Model (single ZIP document picker with content-based identification)
 * - Start Generate (single active persistent background job)
 *
 * No Smart Brush interface or unrelated settings.
 */
@Composable
fun RemoverScreen(
    showBottomTabBar: Boolean,
    onSelectHomeTab: () -> Unit,
    onSelectCaptionTab: () -> Unit,
    onSelectEraserTab: () -> Unit = {},
    onSelectAudioTab: () -> Unit = {},
    onSelectUpscaleTab: () -> Unit = {},
    onSelectTtsTab: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalS5Palette.current

    LaunchedEffect(context) {
        RemoverSessionManager.ensureInitialized(context)
    }

    val state by RemoverSessionManager.state.collectAsStateWithLifecycle()
    var showNoticesDialog by remember { mutableStateOf(false) }

    // Native Photo Picker (zero-permission)
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) RemoverSessionManager.selectPhoto(context, uri)
    }

    // Native Video Picker (zero-permission)
    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) RemoverSessionManager.selectVideo(context, uri)
    }

    // Native Document Picker for single ZIP archive import
    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) RemoverSessionManager.importZipArchive(context, uri)
    }

    // Live frame preview strictly for the currently selected video timestamp
    val selectedMedia = state.selectedMedia
    var videoPreviewBitmap by remember(selectedMedia?.uriString, selectedMedia?.mode) {
        mutableStateOf<Bitmap?>(null)
    }
    var isExtractingPreview by remember { mutableStateOf(false) }

    LaunchedEffect(selectedMedia?.uriString, selectedMedia?.mode, selectedMedia?.videoFramePositionMs) {
        if (selectedMedia?.mode == RemoverMediaMode.VIDEO) {
            isExtractingPreview = true
            delay(50) // light debounce while scrubbing timeline slider
            val uri = Uri.parse(selectedMedia.uriString)
            val ts = selectedMedia.videoFramePositionMs
            val frame = withContext(Dispatchers.IO) {
                WithoutBgOnnxEngine.extractVideoFrameAt(context, uri, ts)
            }
            if (frame != null) {
                videoPreviewBitmap = frame
            }
            isExtractingPreview = false
        } else {
            videoPreviewBitmap = null
        }
    }

    val importingJob = state.jobState as? RemoverJobState.Importing
    val processingJob = state.jobState as? RemoverJobState.Processing
    val errorJob = state.jobState as? RemoverJobState.Error

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navyAmbientBackdrop()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Header bar (matches CaptionScreen / HomeScreen design system)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!showBottomTabBar) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("remover_back_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Common.back,
                        contentDescription = stringResource(R.string.cd_remover_back),
                        tint = palette.textPrimary
                    )
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }

            Text(
                text = stringResource(R.string.remover_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Bold,
                fontSize = 24.sp,
                letterSpacing = (-0.3).sp,
                modifier = Modifier.weight(1f)
            )

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (state.isPipelineReady) palette.successGreenSurface else palette.cardElevated)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (state.isPipelineReady) palette.successGreen else palette.textMuted)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (state.manifest.allRequiredReady || !state.isBuiltInReady) {
                        stringResource(R.string.remover_badge_offline)
                    } else {
                        stringResource(R.string.remover_badge_builtin)
                    },
                    color = if (state.isPipelineReady) palette.successGreen else palette.textSecondary,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp
                )
            }
            Spacer(Modifier.width(8.dp))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Status banner
                if (!state.statusBanner.isNullOrBlank()) {
                    item(key = "status_banner") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.accentBlueSurface)
                                .border(1.dp, palette.accentBlue.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                                .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = state.statusBanner!!,
                                color = palette.textPrimary,
                                fontFamily = InterFont,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { RemoverSessionManager.dismissStatusBanner() },
                                modifier = Modifier.testTag("remover_status_dismiss")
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
                }

                // Error banner
                if (errorJob != null) {
                    item(key = "error_banner") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.dangerRedSurface)
                                .border(1.dp, palette.dangerRed.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = AppIcons.Common.error,
                                contentDescription = null,
                                tint = palette.dangerRed,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = errorJob.title,
                                    color = palette.dangerRed,
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = errorJob.message,
                                    color = palette.textPrimary,
                                    fontFamily = InterFont,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                )
                            }
                            IconButton(onClick = { RemoverSessionManager.dismissError() }) {
                                Icon(
                                    imageVector = AppIcons.Common.close,
                                    contentDescription = stringResource(R.string.cd_close),
                                    tint = palette.dangerRed,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                // Processing Area: All Photos / Videos + Preview + Single Video Timeline Slider + Start Generate
                item(key = "processing_card") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(palette.cardSurface)
                            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Media picker controls: All Photos / Videos
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    photoPicker.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                },
                                enabled = !state.isBusy,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("remover_all_photos_button")
                            ) {
                                Icon(
                                    imageVector = AppIcons.Remover.photo,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(7.dp))
                                Text(
                                    text = stringResource(R.string.remover_all_photos),
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    maxLines = 1
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    videoPicker.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                                    )
                                },
                                enabled = !state.isBusy,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("remover_videos_button")
                            ) {
                                Icon(
                                    imageVector = AppIcons.Remover.video,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(7.dp))
                                Text(
                                    text = stringResource(R.string.remover_videos),
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    maxLines = 1
                                )
                            }
                        }

                        // Selected Photo / Video Frame Preview Area
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 210.dp, max = 300.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.cardRecessed)
                                .border(1.dp, palette.divider, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                selectedMedia == null -> {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(20.dp)
                                    ) {
                                        Icon(
                                            imageVector = AppIcons.Remover.cutout,
                                            contentDescription = null,
                                            tint = palette.textMuted,
                                            modifier = Modifier.size(34.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.remover_empty_preview),
                                            color = palette.textSecondary,
                                            fontFamily = InterFont,
                                            fontSize = 13.sp,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                                selectedMedia.mode == RemoverMediaMode.PHOTO -> {
                                    AsyncImage(
                                        model = Uri.parse(selectedMedia.uriString),
                                        contentDescription = selectedMedia.displayName,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                                selectedMedia.mode == RemoverMediaMode.VIDEO -> {
                                    val bmp = videoPreviewBitmap
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = "Selected video frame at ${formatTimestampMs(selectedMedia.videoFramePositionMs)}",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                    if (isExtractingPreview && bmp == null) {
                                        CircularProgressIndicator(
                                            color = palette.accentBlue,
                                            strokeWidth = 2.5.dp,
                                            modifier = Modifier.size(28.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Selected media label & dimensions
                        if (selectedMedia != null) {
                            val metaText = if (selectedMedia.mode == RemoverMediaMode.PHOTO) {
                                if (selectedMedia.photoWidth > 0 && selectedMedia.photoHeight > 0) {
                                    "${selectedMedia.displayName} • ${selectedMedia.photoWidth}×${selectedMedia.photoHeight}"
                                } else {
                                    selectedMedia.displayName
                                }
                            } else {
                                "${selectedMedia.displayName} • Selected frame ${formatTimestampMs(selectedMedia.videoFramePositionMs)} / ${formatTimestampMs(selectedMedia.videoDurationMs)}"
                            }
                            Text(
                                text = metaText,
                                color = palette.textSecondary,
                                fontFamily = JetBrainsMonoFont,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        // EXACTLY ONE horizontal timeline slider for Video mode
                        if (selectedMedia?.mode == RemoverMediaMode.VIDEO && selectedMedia.videoDurationMs > 0L) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Slider(
                                    value = selectedMedia.videoFramePositionMs.toFloat(),
                                    onValueChange = { newValue ->
                                        RemoverSessionManager.updateVideoFramePosition(newValue.toLong())
                                    },
                                    valueRange = 0f..selectedMedia.videoDurationMs.toFloat().coerceAtLeast(1f),
                                    enabled = !state.isBusy,
                                    colors = SliderDefaults.colors(
                                        thumbColor = palette.accentBlue,
                                        activeTrackColor = palette.accentBlue,
                                        inactiveTrackColor = palette.cardElevated
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("remover_video_timeline_slider")
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "00:00.0",
                                        color = palette.textMuted,
                                        fontFamily = JetBrainsMonoFont,
                                        fontSize = 10.sp
                                    )
                                    Text(
                                        text = formatTimestampMs(selectedMedia.videoFramePositionMs),
                                        color = palette.accentBlue,
                                        fontFamily = JetBrainsMonoFont,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 10.sp
                                    )
                                    Text(
                                        text = formatTimestampMs(selectedMedia.videoDurationMs),
                                        color = palette.textMuted,
                                        fontFamily = JetBrainsMonoFont,
                                        fontSize = 10.sp
                                    )
                                }
                            }
                        }

                        // Active job progress panel (persists across Back navigation!)
                        if (processingJob != null) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(palette.accentBlueSurface)
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = processingJob.stage,
                                        color = palette.textPrimary,
                                        fontFamily = InterFont,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${processingJob.progressPercent}%",
                                        color = palette.accentBlue,
                                        fontFamily = JetBrainsMonoFont,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { (processingJob.progressPercent / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = palette.accentBlue,
                                    trackColor = palette.cardSurface,
                                    strokeCap = StrokeCap.Round
                                )
                                if (processingJob.peakPssMb > 0f) {
                                    val branchLabel = processingJob.activeBranch?.label ?: "Routing…"
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "%s • RAM %.0f MB (Peak %.0f MB)",
                                            branchLabel,
                                            processingJob.currentPssMb,
                                            processingJob.peakPssMb
                                        ),
                                        color = palette.textSecondary,
                                        fontFamily = JetBrainsMonoFont,
                                        fontSize = 10.sp
                                    )
                                }
                            }
                        }

                        // Primary Start Generate button (enabled ONLY when all 6 files imported & media selected & idle)
                        Button(
                            onClick = { RemoverSessionManager.startGenerate(context) },
                            enabled = state.canStartGenerate,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.accentBlue,
                                contentColor = palette.onPrimaryAction
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .testTag("remover_start_generate_button")
                        ) {
                            Icon(
                                imageVector = AppIcons.Remover.cutout,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.remover_start_generate),
                                fontFamily = InterFont,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp
                            )
                        }
                    }
                }

                // Single ZIP Import & Independent 6-Component Status Card
                item(key = "components_card") {
                    RemoverComponentsCard(
                        manifest = state.manifest,
                        isBuiltInReady = state.isBuiltInReady,
                        isImporting = importingJob != null,
                        isBusy = state.isBusy,
                        importProgressPercent = importingJob?.progressPercent ?: 0,
                        importStage = importingJob?.stage,
                        onImportClick = {
                            zipPicker.launch(arrayOf("*/*"))
                        },
                        onViewNoticesClick = { showNoticesDialog = true }
                    )
                }

                // Sequential Generated Results section
                item(key = "results_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.remover_results_title),
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        if (state.results.isNotEmpty()) {
                            Text(
                                text = "${state.results.size} PNG",
                                color = palette.textMuted,
                                fontFamily = JetBrainsMonoFont,
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                if (state.results.isEmpty()) {
                    item(key = "results_empty") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.cardSurface)
                                .border(1.dp, palette.borderSubtle, RoundedCornerShape(14.dp))
                                .padding(20.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.remover_empty_results),
                                color = palette.textSecondary,
                                fontFamily = InterFont,
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                } else {
                    items(
                        items = state.results,
                        key = { it.id }
                    ) { resultItem ->
                        RemoverResultCard(
                            item = resultItem,
                            onSaveClick = {
                                RemoverSessionManager.saveResultToGallery(context, resultItem.id)
                            }
                        )
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }

        if (showBottomTabBar) {
            PrimaryBottomTabBar(
                activeTab = PrimaryTab.REMOVER,
                onSelectHome = onSelectHomeTab,
                onSelectCaption = onSelectCaptionTab,
                onSelectRemover = {},
                onSelectEraser = onSelectEraserTab,
                onSelectAudio = onSelectAudioTab,
                onSelectUpscale = onSelectUpscaleTab,
                onSelectTts = onSelectTtsTab
            )
        }
    }

    if (showNoticesDialog && !state.noticesText.isNullOrBlank()) {
        ThirdPartyNoticesDialog(
            noticesText = state.noticesText!!,
            onDismiss = { showNoticesDialog = false }
        )
    }
}
