package com.example.features.caption

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.components.navyAmbientBackdrop
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Full-featured Offline English Caption Screen powered by the locally integrated
 * official whisper.cpp + GGML CPU engine and a manually imported `ggml-small.bin`.
 */
@Composable
fun CaptionScreen(
    state: CaptionUiState,
    showBottomTabBar: Boolean,
    onSelectHomeTab: () -> Unit,
    onBack: () -> Unit,
    onImportModelUri: (android.net.Uri) -> Unit,
    onCancelModelImport: () -> Unit,
    onSelectAudioUri: (android.net.Uri) -> Unit,
    onStartCaptioning: () -> Unit,
    onCancelCaptioning: () -> Unit,
    onSaveSrtUri: (android.net.Uri) -> Unit,
    onCopySrt: () -> Unit,
    onDismissStatusMessage: () -> Unit
) {
    val palette = LocalS5Palette.current

    val modelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onImportModelUri(uri)
    }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onSelectAudioUri(uri)
    }

    val srtSaveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-subrip")
    ) { uri ->
        if (uri != null) onSaveSrtUri(uri)
    }

    val successResult = (state.processingState as? CaptionProcessingState.Success)?.result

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
                    modifier = Modifier.testTag("caption_back_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Common.back,
                        contentDescription = stringResource(R.string.cd_caption_back),
                        tint = palette.textPrimary
                    )
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }

            Text(
                text = stringResource(R.string.caption_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Bold,
                fontSize = 24.sp,
                letterSpacing = (-0.3).sp,
                modifier = Modifier.weight(1f)
            )

            // Offline indicator pill
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.successGreenSurface)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(palette.successGreen)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.caption_offline_badge),
                    color = palette.successGreen,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp
                )
            }

            if (showBottomTabBar) {
                Spacer(Modifier.width(8.dp))
            }
        }

        // Scrollable body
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
                // Native engine warning if library failed to load
                if (!state.engineAvailable) {
                    item(key = "engine_error") {
                        CaptionErrorBanner(
                            title = "Offline engine unavailable",
                            message = state.engineLoadError ?: "libwhisper_jni.so could not be loaded on this ABI."
                        )
                    }
                }

                // Inline dismissible status message
                if (!state.statusMessage.isNullOrBlank()) {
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
                                text = state.statusMessage,
                                color = palette.textPrimary,
                                fontFamily = InterFont,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = onDismissStatusMessage,
                                modifier = Modifier.testTag("caption_status_dismiss")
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

                // Card 1: Whisper Small Model (Manual Import Only)
                item(key = "model_card") {
                    WhisperModelCard(
                        modelState = state.modelState,
                        isProcessing = state.isProcessing,
                        onImportClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
                        onCancelImport = onCancelModelImport
                    )
                }

                // Card 2: Audio File Selection & Processing
                item(key = "audio_card") {
                    AudioProcessingCard(
                        state = state,
                        onSelectAudioClick = {
                            audioPickerLauncher.launch(arrayOf("audio/*", "video/*"))
                        },
                        onStartClick = onStartCaptioning,
                        onCancelClick = onCancelCaptioning
                    )
                }

                // Card 3: Results & SRT Export
                if (successResult != null) {
                    item(key = "results_header") {
                        CaptionResultsHeaderCard(
                            result = successResult,
                            onDownloadSrt = {
                                srtSaveLauncher.launch(
                                    SrtFormatter.suggestedSrtFileName(successResult.audioFileName)
                                )
                            },
                            onCopySrt = onCopySrt
                        )
                    }

                    if (successResult.segments.isEmpty()) {
                        item(key = "no_speech") {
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
                                    text = stringResource(R.string.caption_no_speech),
                                    color = palette.textSecondary,
                                    fontFamily = InterFont,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    } else {
                        items(
                            items = successResult.segments,
                            key = { "${it.index}_${it.startMs}_${it.endMs}" }
                        ) { segment ->
                            CaptionSegmentRow(segment = segment)
                        }
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }

        if (showBottomTabBar) {
            PrimaryBottomTabBar(
                activeTab = PrimaryTab.CAPTION,
                onSelectHome = onSelectHomeTab,
                onSelectCaption = {}
            )
        }
    }
}

@Composable
private fun WhisperModelCard(
    modelState: CaptionModelState,
    isProcessing: Boolean,
    onImportClick: () -> Unit,
    onCancelImport: () -> Unit
) {
    val palette = LocalS5Palette.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Caption.modelChip,
                    contentDescription = null,
                    tint = palette.accentBlue,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.caption_model_section_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp
                )
            }

            if (modelState is CaptionModelState.Ready) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.successGreenSurface)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Caption.verified,
                        contentDescription = null,
                        tint = palette.successGreen,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = stringResource(R.string.caption_model_ready_badge),
                        color = palette.successGreen,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp
                    )
                }
            }
        }

        when (modelState) {
            is CaptionModelState.Checking -> {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = palette.accentBlue,
                    trackColor = palette.cardRecessed
                )
                Text(
                    text = "Checking local model storage…",
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp
                )
            }
            is CaptionModelState.Missing -> {
                Text(
                    text = stringResource(R.string.caption_model_missing_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp
                )
                Text(
                    text = stringResource(R.string.caption_model_missing_body),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                Text(
                    text = "SHA-256: ${WhisperModelSpec.EXPECTED_MODEL_SHA256.take(16)}…${WhisperModelSpec.EXPECTED_MODEL_SHA256.takeLast(8)}",
                    color = palette.textMuted,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 11.sp
                )
                Button(
                    onClick = onImportClick,
                    enabled = !isProcessing,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accentBlue,
                        contentColor = palette.onPrimaryAction
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("caption_import_model_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Home.folderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.caption_import_model),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                }
            }
            is CaptionModelState.Importing -> {
                LinearProgressIndicator(
                    progress = { (modelState.progress / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = palette.accentBlue,
                    trackColor = palette.cardRecessed,
                    strokeCap = StrokeCap.Round
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = modelState.stage,
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${modelState.progress}%",
                        color = palette.textPrimary,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                TextButton(
                    onClick = onCancelImport,
                    modifier = Modifier
                        .align(Alignment.End)
                        .testTag("caption_cancel_import_button")
                ) {
                    Text(
                        text = stringResource(R.string.caption_cancel),
                        color = palette.dangerRed,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            is CaptionModelState.Ready -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.cardRecessed)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = modelState.fileName,
                            color = palette.textPrimary,
                            fontFamily = JetBrainsMonoFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp
                        )
                        Text(
                            text = "${WhisperModelManager.formatSizeMb(modelState.sizeBytes)} • SHA-256 ${modelState.sha256.take(10)}…",
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontSize = 11.sp
                        )
                    }
                    OutlinedButton(
                        onClick = onImportClick,
                        enabled = !isProcessing,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("caption_replace_model_button")
                    ) {
                        Text(
                            text = stringResource(R.string.caption_replace_model),
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            color = if (isProcessing) palette.textMuted else palette.textPrimary
                        )
                    }
                }
            }
            is CaptionModelState.Error -> {
                CaptionErrorBanner(
                    title = modelState.message,
                    message = modelState.details
                )
                Button(
                    onClick = onImportClick,
                    enabled = !isProcessing,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accentBlue,
                        contentColor = palette.onPrimaryAction
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("caption_retry_import_button")
                ) {
                    Text(
                        text = stringResource(R.string.caption_import_model),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioProcessingCard(
    state: CaptionUiState,
    onSelectAudioClick: () -> Unit,
    onStartClick: () -> Unit,
    onCancelClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    val running = state.processingState as? CaptionProcessingState.Running
    val errorState = state.processingState as? CaptionProcessingState.Error
    val cancelledState = state.processingState as? CaptionProcessingState.Cancelled

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = AppIcons.Media.audioFile,
                contentDescription = null,
                tint = palette.accentBlue,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = stringResource(R.string.caption_audio_section_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
        }

        if (state.selectedAudioName != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.cardRecessed)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.selectedAudioName,
                        color = palette.textPrimary,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (state.selectedAudioSizeBytes > 0L) {
                        Text(
                            text = WhisperModelManager.formatSizeMb(state.selectedAudioSizeBytes),
                            color = palette.textSecondary,
                            fontFamily = JetBrainsMonoFont,
                            fontSize = 11.sp
                        )
                    }
                }
                TextButton(
                    onClick = onSelectAudioClick,
                    enabled = !state.isProcessing,
                    modifier = Modifier.testTag("caption_change_audio_button")
                ) {
                    Text(
                        text = stringResource(R.string.caption_change_audio),
                        fontFamily = InterFont,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        } else {
            OutlinedButton(
                onClick = onSelectAudioClick,
                enabled = !state.isProcessing,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("caption_select_audio_button")
            ) {
                Icon(
                    imageVector = AppIcons.Media.musicNote,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.caption_select_audio),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp
                )
            }
        }

        Text(
            text = stringResource(R.string.caption_auto_policy),
            color = palette.textSecondary,
            fontFamily = InterFont,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )

        AnimatedVisibility(visible = running != null) {
            if (running != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(
                        progress = { (running.progress / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = palette.accentBlue,
                        trackColor = palette.cardRecessed,
                        strokeCap = StrokeCap.Round
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = running.stage,
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${running.progress}%",
                            color = palette.accentBlue,
                            fontFamily = JetBrainsMonoFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp
                        )
                    }
                    OutlinedButton(
                        onClick = onCancelClick,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("caption_cancel_job_button")
                    ) {
                        Icon(
                            imageVector = AppIcons.Common.close,
                            contentDescription = null,
                            tint = palette.dangerRed,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.caption_cancel),
                            color = palette.dangerRed,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }

        if (running == null) {
            Button(
                onClick = onStartClick,
                enabled = state.canStartCaptioning,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accentBlue,
                    contentColor = palette.onPrimaryAction,
                    disabledContainerColor = palette.cardElevated,
                    disabledContentColor = palette.textMuted
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("caption_generate_button")
            ) {
                Icon(
                    imageVector = AppIcons.Caption.closedCaption,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.caption_generate),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
            }
        }

        if (errorState != null) {
            CaptionErrorBanner(
                title = "Captioning failed",
                message = errorState.message
            )
        } else if (cancelledState != null) {
            Text(
                text = cancelledState.message,
                color = palette.textSecondary,
                fontFamily = InterFont,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun CaptionResultsHeaderCard(
    result: CaptionJobResult,
    onDownloadSrt: () -> Unit,
    onCopySrt: () -> Unit
) {
    val palette = LocalS5Palette.current
    val probPct = (result.languageProbability * 100f).roundToInt().coerceIn(0, 100)
    val modeLabel = if (result.translatedToEnglish) {
        stringResource(R.string.caption_mode_translated)
    } else {
        stringResource(R.string.caption_mode_transcribed)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.caption_results_title),
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.accentBlueSurface)
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = "${result.detectedLanguageName} (${probPct}%) • $modeLabel",
                    color = palette.accentBlue,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp
                )
            }
            Text(
                text = "${result.segments.size} cues • ${formatShortDuration(result.durationMs)}",
                color = palette.textSecondary,
                fontFamily = JetBrainsMonoFont,
                fontSize = 11.sp
            )
        }

        if (result.srtContent.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onDownloadSrt,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accentBlue,
                        contentColor = palette.onPrimaryAction
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("caption_download_srt_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Caption.download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.caption_download_srt),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        maxLines = 1
                    )
                }

                OutlinedButton(
                    onClick = onCopySrt,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("caption_copy_srt_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Caption.copy,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.caption_copy_srt),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun CaptionSegmentRow(segment: CaptionSegment) {
    val palette = LocalS5Palette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.divider, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${SrtFormatter.formatTimestampMs(segment.startMs)} → ${SrtFormatter.formatTimestampMs(segment.endMs)}",
                color = palette.accentBlue,
                fontFamily = JetBrainsMonoFont,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "#${segment.index}",
                color = palette.textMuted,
                fontFamily = JetBrainsMonoFont,
                fontSize = 10.sp
            )
        }
        Text(
            text = segment.text,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontSize = 14.sp,
            lineHeight = 20.sp
        )
    }
}

@Composable
private fun CaptionErrorBanner(
    title: String,
    message: String?
) {
    val palette = LocalS5Palette.current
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
            modifier = Modifier
                .padding(top = 1.dp)
                .size(18.dp)
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = palette.dangerRed,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp
            )
            if (!message.isNullOrBlank()) {
                Text(
                    text = message,
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }
        }
    }
}

private fun formatShortDuration(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}
