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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.export.ExportState
import com.example.core.model.LayerType
import com.example.ui.components.navyAmbientBackdrop
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Offline Caption Screen powered by the locally integrated official whisper.cpp + GGML CPU engine.
 * Extracts audio directly from the currently selected VIDEO or AUDIO layer in the editor timeline —
 * no separate audio import required. Transcribes directly in the spoken language with no translation.
 */
@Composable
fun CaptionScreen(
    state: CaptionUiState,
    showBottomTabBar: Boolean,
    onSelectHomeTab: () -> Unit,
    onSelectRemoverTab: () -> Unit = {},
    onSelectEraserTab: () -> Unit = {},
    onSelectAudioTab: () -> Unit = {},
    onSelectUpscaleTab: () -> Unit = {},
    onBack: () -> Unit,
    onSelectModel: (CaptionModelChoice) -> Unit = {},
    onImportModelUri: (android.net.Uri) -> Unit,
    onCancelModelImport: () -> Unit,
    onStartCaptioning: () -> Unit,
    onCancelCaptioning: () -> Unit,
    onSaveSrtUri: (android.net.Uri) -> Unit,
    onDismissStatusMessage: () -> Unit,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit,
    onImportFontUri: (android.net.Uri) -> Unit,
    onSelectFont: (String?) -> Unit,
    onDeleteFont: (String) -> Unit,
    onEditSegment: (Int, String) -> Unit,
    onPreviewStageMetricsChanged: (CaptionPreviewStageMetrics) -> Unit,
    onStartVideoExport: () -> Unit,
    onCancelVideoExport: () -> Unit,
    onResetVideoExportState: () -> Unit
) {
    val palette = LocalS5Palette.current

    val modelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onImportModelUri(uri)
    }

    val fontPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onImportFontUri(uri)
    }

    val srtSaveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-subrip")
    ) { uri ->
        if (uri != null) onSaveSrtUri(uri)
    }

    val successResult = (state.processingState as? CaptionProcessingState.Success)?.result
    val selectedFont = remember(state.styleSettings.selectedFontId, state.importedFonts) {
        state.styleSettings.selectedFontId?.let { id ->
            state.importedFonts.firstOrNull { it.id == id }
        }
    }
    val activeSampleText = remember(successResult?.segments, successResult?.isSample) {
        CaptionTimingEngine.buildTimeline(
            segments = successResult?.segments.orEmpty(),
            isSampleOverride = successResult?.isSample ?: true
        ).sentences.joinToString(" ") { it.text }
    }
    var editingSegment by remember { mutableStateOf<CaptionSegment?>(null) }
    var showExportDialog by remember { mutableStateOf(false) }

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
                if (state.selectedModel == CaptionModelChoice.WHISPER_SMALL && !state.engineAvailable) {
                    item(key = "engine_error") {
                        CaptionErrorBanner(
                            title = "Offline engine unavailable",
                            message = state.engineLoadError ?: "libwhisper_jni.so could not be loaded on this ABI."
                        )
                    }
                }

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

                // Card 1: Speech Model Selector (Built-in AuroraASR-1M + Imported Whisper Small)
                item(key = "model_card") {
                    WhisperModelCard(
                        selectedModel = state.selectedModel,
                        auroraReady = state.auroraReady,
                        auroraSizeBytes = state.auroraSizeBytes,
                        auroraError = state.auroraError,
                        modelState = state.modelState,
                        isProcessing = state.isProcessing,
                        onSelectModel = onSelectModel,
                        onImportClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
                        onCancelImport = onCancelModelImport
                    )
                }

                // Card 2: Selected Timeline Layer (No separate audio import)
                item(key = "layer_card") {
                    SelectedLayerCaptionCard(
                        state = state,
                        onGoToTimelineOrHome = {
                            if (showBottomTabBar) onSelectHomeTab() else onBack()
                        },
                        onStartClick = onStartCaptioning,
                        onCancelClick = onCancelCaptioning
                    )
                }

                // Card 3: Strict Single-Row Live Preview
                item(key = "style_preview_card") {
                    CaptionStylePreviewCard(
                        segments = successResult?.segments.orEmpty(),
                        styleSettings = state.styleSettings,
                        selectedFont = selectedFont,
                        onUpdateStyleSettings = onUpdateStyleSettings,
                        onStageMetricsChanged = onPreviewStageMetricsChanged,
                        isSample = successResult?.isSample ?: true
                    )
                }

                // Card 4: Style, Color & Font Tabs with Floating Panels
                item(key = "style_controls_card") {
                    CaptionStyleControlsCard(
                        styleSettings = state.styleSettings,
                        importedFonts = state.importedFonts,
                        activeCaptionSampleText = activeSampleText,
                        onUpdateStyleSettings = onUpdateStyleSettings,
                        onImportFontClick = { fontPickerLauncher.launch(arrayOf("*/*")) },
                        onSelectFont = onSelectFont,
                        onDeleteFont = onDeleteFont
                    )
                }

                // Card 3: Results & SRT Export
                if (successResult != null) {
                    item(key = "results_header") {
                        CaptionResultsHeaderCard(
                            result = successResult,
                            onDownloadSrt = {
                                srtSaveLauncher.launch(
                                    SrtFormatter.suggestedSrtFileName(
                                        audioFileName = successResult.sourceName,
                                        languageCode = successResult.detectedLanguageCode
                                    )
                                )
                            },
                            onSaveVideoClick = {
                                showExportDialog = true
                                onStartVideoExport()
                            }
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
                            CaptionSegmentRow(
                                segment = segment,
                                onEditClick = { editingSegment = segment }
                            )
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
                onSelectCaption = {},
                onSelectRemover = onSelectRemoverTab,
                onSelectEraser = onSelectEraserTab,
                onSelectAudio = onSelectAudioTab,
                onSelectUpscale = onSelectUpscaleTab
            )
        }
    }

    val activeEditSegment = editingSegment
    if (activeEditSegment != null) {
        CaptionEditDialog(
            segment = activeEditSegment,
            onDismiss = { editingSegment = null },
            onSave = { updatedText ->
                onEditSegment(activeEditSegment.index, updatedText)
                editingSegment = null
            }
        )
    }

    if (showExportDialog && successResult != null) {
        CaptionVideoExportDialog(
            exportState = state.videoExportState,
            onRetryExport = onStartVideoExport,
            onCancelExport = {
                onCancelVideoExport()
                showExportDialog = false
            },
            onDismiss = {
                if (state.videoExportState !is ExportState.Running) {
                    onResetVideoExportState()
                    showExportDialog = false
                }
            }
        )
    }
}

@Composable
private fun WhisperModelCard(
    selectedModel: CaptionModelChoice,
    auroraReady: Boolean,
    auroraSizeBytes: Long,
    auroraError: String?,
    modelState: CaptionModelState,
    isProcessing: Boolean,
    onSelectModel: (CaptionModelChoice) -> Unit,
    onImportClick: () -> Unit,
    onCancelImport: () -> Unit
) {
    val palette = LocalS5Palette.current
    val isImporting = modelState is CaptionModelState.Importing
    val activeReady = when (selectedModel) {
        CaptionModelChoice.AURORA_ASR_1M -> auroraReady
        CaptionModelChoice.WHISPER_SMALL -> modelState is CaptionModelState.Ready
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

            if (activeReady) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.successGreenSurface)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Common.checkCircle,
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

        // Model selector: Built-in AuroraASR-1M vs Imported Whisper Small
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CaptionModelSelectorChip(
                label = stringResource(R.string.caption_model_choice_aurora),
                subLabel = stringResource(R.string.caption_aurora_badge_builtin),
                selected = selectedModel == CaptionModelChoice.AURORA_ASR_1M,
                enabled = !isProcessing && !isImporting,
                onClick = { onSelectModel(CaptionModelChoice.AURORA_ASR_1M) },
                testTag = "caption_select_aurora_model",
                modifier = Modifier.weight(1f)
            )
            CaptionModelSelectorChip(
                label = stringResource(R.string.caption_model_choice_whisper),
                subLabel = if (modelState is CaptionModelState.Ready) {
                    stringResource(R.string.caption_model_ready_badge)
                } else {
                    stringResource(R.string.caption_import_model)
                },
                selected = selectedModel == CaptionModelChoice.WHISPER_SMALL,
                enabled = !isProcessing && !isImporting,
                onClick = { onSelectModel(CaptionModelChoice.WHISPER_SMALL) },
                testTag = "caption_select_whisper_model",
                modifier = Modifier.weight(1f)
            )
        }

        if (selectedModel == CaptionModelChoice.AURORA_ASR_1M) {
            if (auroraError != null && !auroraReady) {
                CaptionErrorBanner(
                    title = "AuroraASR-1M unavailable",
                    message = auroraError
                )
            } else {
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
                            text = stringResource(R.string.caption_model_choice_aurora),
                            color = palette.textPrimary,
                            fontFamily = JetBrainsMonoFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val sizeText = if (auroraSizeBytes > 0L) {
                            "${WhisperModelManager.formatSizeMb(auroraSizeBytes)} • "
                        } else {
                            ""
                        }
                        Text(
                            text = sizeText + stringResource(R.string.caption_aurora_subtitle),
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontSize = 11.sp
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.caption_aurora_limitations),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
            }
            return@Column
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
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${WhisperModelManager.formatSizeMb(modelState.sizeBytes)} • Saved offline",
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
private fun CaptionModelSelectorChip(
    label: String,
    subLabel: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(9.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) palette.accentBlue else palette.cardSurface,
            contentColor = if (selected) palette.onPrimaryAction else palette.textPrimary,
            disabledContainerColor = if (selected) palette.accentBlue.copy(alpha = 0.65f) else palette.cardSurface,
            disabledContentColor = if (selected) palette.onPrimaryAction else palette.textMuted
        ),
        elevation = null,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = modifier
            .height(48.dp)
            .testTag(testTag)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = label,
                fontFamily = InterFont,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subLabel,
                fontFamily = JetBrainsMonoFont,
                fontSize = 9.sp,
                color = if (selected) palette.onPrimaryAction.copy(alpha = 0.85f) else palette.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SelectedLayerCaptionCard(
    state: CaptionUiState,
    onGoToTimelineOrHome: () -> Unit,
    onStartClick: () -> Unit,
    onCancelClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    val running = state.processingState as? CaptionProcessingState.Running
    val errorState = state.processingState as? CaptionProcessingState.Error
    val cancelledState = state.processingState as? CaptionProcessingState.Cancelled
    val target = state.layerTarget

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
                imageVector = AppIcons.Editor.layers,
                contentDescription = null,
                tint = palette.accentBlue,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = stringResource(R.string.caption_layer_section_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
        }

        when (target) {
            is CaptionLayerTarget.NoProject -> {
                Text(
                    text = stringResource(R.string.caption_no_project_hint),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
                OutlinedButton(
                    onClick = onGoToTimelineOrHome,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("caption_open_projects_button")
                ) {
                    Text(
                        text = stringResource(R.string.caption_open_projects),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp
                    )
                }
            }
            is CaptionLayerTarget.NoLayerSelected -> {
                CaptionInfoBanner(
                    title = stringResource(R.string.caption_select_layer_title),
                    message = stringResource(R.string.caption_select_layer_body)
                )
                OutlinedButton(
                    onClick = onGoToTimelineOrHome,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("caption_go_timeline_button")
                ) {
                    Text(
                        text = stringResource(R.string.caption_go_to_timeline),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp
                    )
                }
            }
            is CaptionLayerTarget.NoAudioLayer -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.cardRecessed)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Media.imageOutlined,
                        contentDescription = null,
                        tint = palette.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = target.layerName,
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${target.layerType.name} • No audio track",
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontSize = 11.sp
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.caption_photo_no_audio_hint),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }
            is CaptionLayerTarget.MissingMediaSource -> {
                CaptionInfoBanner(
                    title = target.layerName,
                    message = stringResource(R.string.caption_missing_source_hint)
                )
            }
            is CaptionLayerTarget.Ready -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.cardRecessed)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (target.layerType == LayerType.VIDEO) {
                            AppIcons.Media.videoFile
                        } else {
                            AppIcons.Media.audioFile
                        },
                        contentDescription = null,
                        tint = palette.accentBlue,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = target.layerName,
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${target.layerType.name} • ${formatShortDuration(target.durationMs)}",
                            color = palette.textSecondary,
                            fontFamily = JetBrainsMonoFont,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        if (target is CaptionLayerTarget.Ready) {
            Text(
                text = if (state.selectedModel == CaptionModelChoice.AURORA_ASR_1M) {
                    stringResource(R.string.caption_aurora_policy)
                } else {
                    stringResource(R.string.caption_auto_policy)
                },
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
    onSaveVideoClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    val probPct = (result.languageProbability * 100f).roundToInt().coerceIn(0, 100)
    val modeLabel = stringResource(R.string.caption_mode_transcribed)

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
                    .background(
                        if (result.isSample) palette.cardRecessed else palette.accentBlueSurface
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = when {
                        result.isSample -> stringResource(R.string.caption_preview_sample_badge)
                        result.detectedLanguageName.contains("AuroraASR", ignoreCase = true) ->
                            result.detectedLanguageName
                        else -> "${result.detectedLanguageName} (${probPct}%) • $modeLabel"
                    },
                    color = if (result.isSample) palette.textSecondary else palette.accentBlue,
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
            val srtContentDesc = stringResource(R.string.caption_download_srt)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // SRT icon + Download icon button
                OutlinedButton(
                    onClick = onDownloadSrt,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .semantics { contentDescription = srtContentDesc }
                        .testTag("caption_download_srt_button")
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .border(1.4.dp, palette.accentBlue, RoundedCornerShape(5.dp))
                            .background(palette.accentBlueSurface)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "SRT",
                            color = palette.accentBlue,
                            fontFamily = JetBrainsMonoFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            maxLines = 1
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = AppIcons.Caption.download,
                        contentDescription = null,
                        tint = palette.accentBlue,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Direct Save-to-Gallery button (opens 1080p/720p, 30/60 FPS, 7.5–25 Mbps dialog)
                Button(
                    onClick = onSaveVideoClick,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accentBlue,
                        contentColor = palette.onPrimaryAction
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("caption_save_video_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Caption.save,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.caption_save_video),
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun CaptionSegmentRow(
    segment: CaptionSegment,
    onEditClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.divider, RoundedCornerShape(12.dp))
            .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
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
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "#${segment.index}",
                    color = palette.textMuted,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp
                )
                IconButton(
                    onClick = onEditClick,
                    modifier = Modifier.testTag("caption_edit_segment_${segment.index}")
                ) {
                    Icon(
                        imageVector = AppIcons.Common.editOutlined,
                        contentDescription = stringResource(R.string.cd_caption_edit_segment, segment.index),
                        tint = palette.accentBlue,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        Text(
            text = segment.text,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontSize = 14.sp,
            lineHeight = 20.sp,
            modifier = Modifier.padding(end = 10.dp)
        )
    }
}

@Composable
private fun CaptionEditDialog(
    segment: CaptionSegment,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    val palette = LocalS5Palette.current
    var draftText by remember(segment.index, segment.text) { mutableStateOf(segment.text) }
    val canSave = draftText.trim().isNotEmpty()

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(palette.cardSurface)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(20.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.caption_edit_dialog_title, segment.index),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.accentBlueSurface)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "${SrtFormatter.formatTimestampMs(segment.startMs)} → ${SrtFormatter.formatTimestampMs(segment.endMs)}",
                        color = palette.accentBlue,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            OutlinedTextField(
                value = draftText,
                onValueChange = { draftText = it },
                label = {
                    Text(
                        text = stringResource(R.string.caption_edit_text_label),
                        fontFamily = InterFont,
                        fontSize = 12.sp
                    )
                },
                minLines = 3,
                maxLines = 6,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = palette.accentBlue,
                    unfocusedBorderColor = palette.borderSubtle,
                    focusedLabelColor = palette.accentBlue,
                    unfocusedLabelColor = palette.textSecondary,
                    focusedTextColor = palette.textPrimary,
                    unfocusedTextColor = palette.textPrimary,
                    cursorColor = palette.accentBlue
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("caption_edit_text_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("caption_edit_cancel_button")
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
                    onClick = { onSave(draftText) },
                    enabled = canSave,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accentBlue,
                        contentColor = palette.onPrimaryAction,
                        disabledContainerColor = palette.cardElevated,
                        disabledContentColor = palette.textMuted
                    ),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("caption_edit_save_button")
                ) {
                    Text(
                        text = stringResource(R.string.caption_edit_save),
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
private fun CaptionInfoBanner(
    title: String,
    message: String
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.accentBlueSurface)
            .border(1.dp, palette.accentBlue.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = title,
            color = palette.accentBlue,
            fontFamily = InterFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp
        )
        Text(
            text = message,
            color = palette.textPrimary,
            fontFamily = InterFont,
            fontSize = 12.sp,
            lineHeight = 17.sp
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
