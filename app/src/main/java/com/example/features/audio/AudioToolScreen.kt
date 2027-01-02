package com.example.features.audio

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.features.caption.PrimaryBottomTabBar
import com.example.features.caption.PrimaryTab
import com.example.ui.components.navyAmbientBackdrop
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioToolScreen(
    showBottomTabBar: Boolean,
    onSelectHomeTab: () -> Unit,
    onSelectCaptionTab: () -> Unit,
    onSelectRemoverTab: () -> Unit,
    onSelectEraserTab: () -> Unit,
    onSelectUpscaleTab: () -> Unit = {},
    onSelectTtsTab: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalS5Palette.current

    LaunchedEffect(context) {
        AudioToolSessionManager.ensureInitialized(context)
    }

    DisposableEffect(Unit) {
        onDispose {
            AudioToolSessionManager.stopPreviewPlayback()
        }
    }

    val state by AudioToolSessionManager.state.collectAsStateWithLifecycle()
    var showMusicSheet by remember { mutableStateOf(false) }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) AudioToolSessionManager.selectVideo(context, uri)
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            AudioToolSessionManager.refreshMusicList(context)
        } else {
            AudioToolSessionManager.refreshPermissionAndMusic(context)
        }
    }

    val modelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) AudioToolSessionManager.importModel(context, uri)
    }

    val importingJob = state.jobState as? AudioJobState.Importing
    val processingJob = state.jobState as? AudioJobState.Processing
    val errorJob = state.jobState as? AudioJobState.Error
    val anyModelReady = true // DeepFilterNet3 INT8 is built in and always ready offline

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navyAmbientBackdrop()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!showBottomTabBar) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("audio_back_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Common.back,
                        contentDescription = stringResource(R.string.cd_audio_back),
                        tint = palette.textPrimary
                    )
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }

            Text(
                text = stringResource(R.string.audio_title),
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
                    .background(if (anyModelReady) palette.successGreenSurface else palette.cardElevated)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (anyModelReady) palette.successGreen else palette.textMuted)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.audio_badge_offline),
                    color = if (anyModelReady) palette.successGreen else palette.textSecondary,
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
                // Status Banner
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
                                onClick = { AudioToolSessionManager.dismissStatusBanner() },
                                modifier = Modifier.testTag("audio_status_dismiss")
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

                // Error Banner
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
                            IconButton(onClick = { AudioToolSessionManager.dismissError() }) {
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

                // Input Selection & Generate Card (Video + Music + 2 Generate buttons)
                item(key = "input_and_actions_card") {
                    AudioInputAndGenerateCard(
                        selectedInput = state.selectedInput,
                        isBusy = state.isBusy,
                        canGenerateSeparation = state.canGenerateSeparation,
                        canGenerateNoiseRemove = state.canGenerateNoiseRemove,
                        canGenerateEnhanceSpeech = state.canGenerateEnhanceSpeech,
                        canGenerateMossformerSe = state.canGenerateMossformerSe,
                        processingJob = processingJob,
                        onPickVideo = {
                            videoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
                        },
                        onOpenMusic = {
                            AudioToolSessionManager.refreshPermissionAndMusic(context)
                            showMusicSheet = true
                            if (!state.hasMusicPermission) {
                                audioPermissionLauncher.launch(Manifest.permission.READ_MEDIA_AUDIO)
                            }
                        },
                        onGenerateSeparation = {
                            AudioToolSessionManager.startGenerate(context, AudioTaskType.SEPARATION)
                        },
                        onGenerateNoiseRemove = {
                            AudioToolSessionManager.startGenerate(context, AudioTaskType.NOISE_REMOVE)
                        },
                        onGenerateEnhanceSpeech = {
                            AudioToolSessionManager.startGenerate(context, AudioTaskType.ENHANCE_SPEECH)
                        },
                        onGenerateMossformerSe = {
                            AudioToolSessionManager.startGenerate(context, AudioTaskType.MOSSFORMER_SE)
                        }
                    )
                }

                // Offline Model Import Card (single button for ZIP or single .onnx)
                item(key = "models_card") {
                    AudioModelsCard(
                        manifest = state.manifest,
                        isImporting = importingJob != null,
                        isBusy = state.isBusy,
                        importProgress = importingJob?.progressPercent ?: 0,
                        importStage = importingJob?.stage,
                        onImportClick = { modelPicker.launch(arrayOf("*/*")) }
                    )
                }

                // Generated Audio Header
                item(key = "results_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.audio_results_title),
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        if (state.results.isNotEmpty()) {
                            Text(
                                text = "${state.results.size} WAV",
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
                                text = stringResource(R.string.audio_results_empty),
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
                    ) { item ->
                        AudioResultCard(
                            item = item,
                            isPlaying = state.activePlayingId == item.id,
                            onTogglePlay = { AudioToolSessionManager.togglePlayResult(item) },
                            onExportClick = { AudioToolSessionManager.exportResultDirect(context, item.id) }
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
                activeTab = PrimaryTab.AUDIO,
                onSelectHome = onSelectHomeTab,
                onSelectCaption = onSelectCaptionTab,
                onSelectRemover = onSelectRemoverTab,
                onSelectEraser = onSelectEraserTab,
                onSelectAudio = {},
                onSelectUpscale = onSelectUpscaleTab,
                onSelectTts = onSelectTtsTab
            )
        }
    }

    if (showMusicSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showMusicSheet = false },
            sheetState = sheetState,
            containerColor = palette.cardSurface
        ) {
            DeviceMusicSheetContent(
                hasPermission = state.hasMusicPermission,
                musicList = state.musicList,
                selectedUri = state.selectedInput?.uriString,
                onRequestPermission = {
                    audioPermissionLauncher.launch(Manifest.permission.READ_MEDIA_AUDIO)
                },
                onRefresh = { AudioToolSessionManager.refreshMusicList(context) },
                onSelectMusic = { item ->
                    AudioToolSessionManager.selectMusic(item)
                    showMusicSheet = false
                }
            )
        }
    }
}

@Composable
private fun AudioInputAndGenerateCard(
    selectedInput: AudioSelectedInput?,
    isBusy: Boolean,
    canGenerateSeparation: Boolean,
    canGenerateNoiseRemove: Boolean,
    canGenerateEnhanceSpeech: Boolean,
    canGenerateMossformerSe: Boolean,
    processingJob: AudioJobState.Processing?,
    onPickVideo: () -> Unit,
    onOpenMusic: () -> Unit,
    onGenerateSeparation: () -> Unit,
    onGenerateNoiseRemove: () -> Unit,
    onGenerateEnhanceSpeech: () -> Unit,
    onGenerateMossformerSe: () -> Unit
) {
    val palette = LocalS5Palette.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Direct Video + Music input buttons side by side
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onPickVideo,
                enabled = !isBusy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("audio_pick_video_button")
            ) {
                Icon(
                    imageVector = AppIcons.AudioTool.video,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = stringResource(R.string.audio_pick_video),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    maxLines = 1
                )
            }

            OutlinedButton(
                onClick = onOpenMusic,
                enabled = !isBusy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("audio_pick_music_button")
            ) {
                Icon(
                    imageVector = AppIcons.AudioTool.music,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = stringResource(R.string.audio_pick_music),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    maxLines = 1
                )
            }
        }

        // Selected input preview box
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .border(1.dp, palette.divider, RoundedCornerShape(12.dp))
                .padding(14.dp)
        ) {
            if (selectedInput == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.AudioTool.audioFile,
                        contentDescription = null,
                        tint = palette.textMuted,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = stringResource(R.string.audio_input_empty),
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.accentBlueSurface),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (selectedInput.sourceType == AudioInputSourceType.VIDEO) {
                                AppIcons.AudioTool.video
                            } else {
                                AppIcons.AudioTool.music
                            },
                            contentDescription = null,
                            tint = palette.accentBlue,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = selectedInput.displayName,
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = selectedInput.subtitle,
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Active processing progress bar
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
                    Text(
                        text = String.format(
                            Locale.US,
                            "RAM %.0f MB (Peak %.0f MB)",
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

        // Two Generate buttons right below Audio input
        Button(
            onClick = onGenerateSeparation,
            enabled = canGenerateSeparation,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlue,
                contentColor = palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .testTag("audio_generate_separation_button")
        ) {
            Icon(
                imageVector = AppIcons.AudioTool.separation,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.audio_generate_separation),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }

        Button(
            onClick = onGenerateNoiseRemove,
            enabled = canGenerateNoiseRemove,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlue,
                contentColor = palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .testTag("audio_generate_noise_button")
        ) {
            Icon(
                imageVector = AppIcons.AudioTool.noiseRemove,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.audio_generate_noise),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }

        Button(
            onClick = onGenerateEnhanceSpeech,
            enabled = canGenerateEnhanceSpeech,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlue,
                contentColor = palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .testTag("audio_generate_enhance_speech_button")
        ) {
            Icon(
                imageVector = AppIcons.AudioTool.enhanceSpeech,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.audio_generate_enhance_speech),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }

        Button(
            onClick = onGenerateMossformerSe,
            enabled = canGenerateMossformerSe,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlue,
                contentColor = palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .testTag("audio_generate_mossformer_button")
        ) {
            Icon(
                imageVector = AppIcons.AudioTool.tab,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.audio_generate_mossformer),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun AudioModelsCard(
    manifest: AudioToolManifest,
    isImporting: Boolean,
    isBusy: Boolean,
    importProgress: Int,
    importStage: String?,
    onImportClick: () -> Unit
) {
    val palette = LocalS5Palette.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.audio_models_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
            Text(
                text = stringResource(R.string.audio_models_hint),
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        }

        ModelStatusRow(
            title = stringResource(R.string.audio_model_separation),
            info = manifest.separation
        )
        HorizontalDivider(color = palette.divider)
        ModelStatusRow(
            title = stringResource(R.string.audio_model_noise),
            info = manifest.noiseRemover
        )
        HorizontalDivider(color = palette.divider)
        ModelStatusRow(
            title = stringResource(R.string.audio_model_mossformer),
            info = manifest.mossformerSe
        )

        if (isImporting) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinearProgressIndicator(
                    progress = { (importProgress / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = palette.accentBlue,
                    trackColor = palette.cardRecessed,
                    strokeCap = StrokeCap.Round
                )
                Text(
                    text = importStage ?: "Importing…",
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp
                )
            }
        }

        val allImported = manifest.separation.isReady && manifest.noiseRemover.isReady && manifest.mossformerSe.isReady
        Button(
            onClick = onImportClick,
            enabled = !isBusy,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (allImported) palette.cardElevated else palette.accentBlue,
                contentColor = if (allImported) palette.textPrimary else palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("audio_import_model_button")
        ) {
            Icon(
                imageVector = AppIcons.AudioTool.importModel,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.audio_import_model),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun ModelStatusRow(
    title: String,
    info: AudioModelInfo
) {
    val palette = LocalS5Palette.current
    val badgeBg = if (info.isReady) palette.successGreenSurface else palette.cardElevated
    val badgeFg = if (info.isReady) palette.successGreen else palette.textMuted

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp
            )
            Text(
                text = if (info.isReady) {
                    "${info.originalFileName ?: "model.onnx"} • ${AudioToolModelManager.formatSize(info.sizeBytes)}"
                } else {
                    "Not imported"
                },
                color = palette.textSecondary,
                fontFamily = JetBrainsMonoFont,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(badgeBg)
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Text(
                text = stringResource(
                    if (info.isReady) R.string.audio_model_ready else R.string.audio_model_missing
                ),
                color = badgeFg,
                fontFamily = JetBrainsMonoFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun AudioResultCard(
    item: AudioOutputItem,
    isPlaying: Boolean,
    onTogglePlay: () -> Unit,
    onExportClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    val channelLabel = if (item.channelCount == 2) "Stereo" else "Mono"
    val rateLabel = if (item.sampleRate % 1000 == 0) {
        "${item.sampleRate / 1000} kHz"
    } else {
        String.format(Locale.US, "%.1f kHz", item.sampleRate / 1000f)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = onTogglePlay,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(palette.accentBlueSurface)
                    .testTag("audio_play_${item.id}")
            ) {
                Icon(
                    imageVector = if (isPlaying) AppIcons.Editor.pause else AppIcons.Editor.play,
                    contentDescription = stringResource(
                        if (isPlaying) R.string.cd_audio_pause else R.string.cd_audio_play
                    ),
                    tint = palette.accentBlue,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = item.stemLabel,
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "$rateLabel $channelLabel WAV • ${AudioToolModelManager.formatSize(item.fileSizeBytes)}",
                    color = palette.textSecondary,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "%s • %.1fs • Peak RAM %.0f MB",
                        AudioToolModelManager.formatDuration(item.durationMs),
                        item.elapsedMs / 1000f,
                        item.memoryStats.peakPssMb
                    ),
                    color = palette.textMuted,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Button(
                onClick = onExportClick,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (item.exportedToGallery) palette.successGreenSurface else palette.accentBlue,
                    contentColor = if (item.exportedToGallery) palette.successGreen else palette.onPrimaryAction
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("audio_export_${item.id}")
            ) {
                Icon(
                    imageVector = if (item.exportedToGallery) AppIcons.AudioTool.exportedCheck else AppIcons.AudioTool.export,
                    contentDescription = stringResource(
                        if (item.exportedToGallery) R.string.cd_audio_exported else R.string.cd_audio_export
                    ),
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(
                        if (item.exportedToGallery) R.string.audio_exported else R.string.audio_export
                    ),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun DeviceMusicSheetContent(
    hasPermission: Boolean,
    musicList: List<DeviceMusicItem>,
    selectedUri: String?,
    onRequestPermission: () -> Unit,
    onRefresh: () -> Unit,
    onSelectMusic: (DeviceMusicItem) -> Unit
) {
    val palette = LocalS5Palette.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 520.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.audio_music_sheet_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
                Text(
                    text = stringResource(R.string.audio_music_sheet_subtitle),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp
                )
            }
            if (hasPermission) {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("audio_music_refresh_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Common.refresh,
                        contentDescription = stringResource(R.string.cd_audio_refresh_music),
                        tint = palette.accentBlue
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = palette.divider)
        Spacer(Modifier.height(10.dp))

        when {
            !hasPermission -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.AudioTool.music,
                        contentDescription = null,
                        tint = palette.accentBlue,
                        modifier = Modifier.size(34.dp)
                    )
                    Text(
                        text = stringResource(R.string.audio_music_permission_title),
                        color = palette.textPrimary,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                    Text(
                        text = stringResource(R.string.audio_music_permission_body),
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = onRequestPermission,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("audio_music_allow_button")
                    ) {
                        Text(
                            text = stringResource(R.string.audio_music_permission_allow),
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            musicList.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.audio_music_empty),
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(items = musicList, key = { it.id }) { item ->
                        val isSelected = item.contentUriString == selectedUri
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isSelected) palette.accentBlueSurface else palette.cardRecessed)
                                .border(
                                    width = 1.dp,
                                    color = if (isSelected) palette.accentBlue.copy(alpha = 0.45f) else palette.divider,
                                    shape = RoundedCornerShape(12.dp)
                                )
                                .clickable { onSelectMusic(item) }
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("audio_music_item_${item.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = AppIcons.AudioTool.music,
                                contentDescription = null,
                                tint = if (isSelected) palette.accentBlue else palette.textSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = item.title,
                                    color = palette.textPrimary,
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val durText = if (item.durationMs > 0L) {
                                    " • ${AudioToolModelManager.formatDuration(item.durationMs)}"
                                } else {
                                    ""
                                }
                                Text(
                                    text = "${item.artist}$durText • ${AudioToolModelManager.formatSize(item.sizeBytes)}",
                                    color = palette.textMuted,
                                    fontFamily = JetBrainsMonoFont,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = AppIcons.Common.checkCircle,
                                    contentDescription = "Selected",
                                    tint = palette.accentBlue,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
