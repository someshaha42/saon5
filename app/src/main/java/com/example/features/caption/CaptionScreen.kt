package com.example.features.caption

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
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
 * Offline Caption Screen powered by pure Kotlin + ONNX Runtime CPU models:
 * - English: Parakeet TDT 0.6B v2 INT8 (user-imported .tar.bz2 / .zip / direct files)
 * - Hindi: Whisper Small Hinglish (user-imported Encoder + Decoder)
 * Extracts audio directly from the currently selected VIDEO or AUDIO layer in the editor timeline.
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
    onSelectTtsTab: () -> Unit = {},
    onBack: () -> Unit,
    onSelectLanguage: (CaptionLanguage) -> Unit,
    onImportModelsUris: (List<android.net.Uri>) -> Unit,
    onImportSingleModelUri: (android.net.Uri, CaptionLanguage, WhisperOnnxPart) -> Unit,
    onCancelModelImport: () -> Unit,
    onDismissImportError: () -> Unit,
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
    var pendingSingleSlot by remember { mutableStateOf<Pair<CaptionLanguage, WhisperOnnxPart>?>(null) }

    val modelsPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) onImportModelsUris(uris)
    }

    val singleModelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val slot = pendingSingleSlot
        pendingSingleSlot = null
        if (uri != null && slot != null) {
            onImportSingleModelUri(uri, slot.first, slot.second)
        }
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

                // Card 1: Language Selector (Default: English; vertical list: English / Hindi / Bengali)
                item(key = "language_card") {
                    LanguageSelectorCard(
                        selectedLanguage = state.selectedLanguage,
                        manifest = state.manifest,
                        enabled = !state.isProcessing,
                        onSelectLanguage = onSelectLanguage
                    )
                }

                // Card 2: Offline Caption Models (Archive / multi-file import + individual slot import)
                item(key = "model_card") {
                    WhisperOnnxModelsCard(
                        selectedLanguage = state.selectedLanguage,
                        manifest = state.manifest,
                        isCheckingModels = state.isCheckingModels,
                        importState = state.importState,
                        isProcessing = state.isProcessing,
                        onImportModelsClick = { modelsPickerLauncher.launch(arrayOf("*/*")) },
                        onImportSingleSlotClick = { lang, part ->
                            pendingSingleSlot = lang to part
                            singleModelPickerLauncher.launch(arrayOf("*/*"))
                        },
                        onCancelImport = onCancelModelImport,
                        onDismissImportError = onDismissImportError
                    )
                }

                // Card 3: Selected Timeline Layer (No separate audio import)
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
                onSelectUpscale = onSelectUpscaleTab,
                onSelectTts = onSelectTtsTab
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
private fun LanguageSelectorCard(
    selectedLanguage: CaptionLanguage,
    manifest: WhisperOnnxManifest,
    enabled: Boolean,
    onSelectLanguage: (CaptionLanguage) -> Unit
) {
    val palette = LocalS5Palette.current
    var expanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.caption_language_label),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
            val engineHint = if (selectedLanguage == CaptionLanguage.ENGLISH) {
                "Parakeet TDT 0.6B v2"
            } else {
                selectedLanguage.nativeLabel
            }
            Text(
                text = if (manifest.isLanguageReady(selectedLanguage)) {
                    "$engineHint • Ready offline"
                } else {
                    "$engineHint • Model needed"
                },
                color = if (manifest.isLanguageReady(selectedLanguage)) {
                    palette.successGreen
                } else {
                    palette.textSecondary
                },
                fontFamily = InterFont,
                fontSize = 11.sp
            )
        }

        Box {
            Row(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .height(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.cardRecessed)
                    .border(
                        1.dp,
                        if (expanded) palette.accentBlue else palette.borderSubtle,
                        RoundedCornerShape(12.dp)
                    )
                    .clickable(enabled = enabled) { expanded = true }
                    .padding(horizontal = 14.dp)
                    .testTag("caption_language_selector"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = selectedLanguage.displayName,
                    color = if (enabled) palette.textPrimary else palette.textMuted,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Icon(
                    imageVector = AppIcons.Common.arrowDown,
                    contentDescription = stringResource(R.string.caption_language_label),
                    tint = palette.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }

            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier
                    .background(palette.cardElevated)
                    .testTag("caption_language_menu")
            ) {
                CaptionLanguage.entries.forEach { lang ->
                    val isSelected = lang == selectedLanguage
                    val isReady = manifest.isLanguageReady(lang)
                    DropdownMenuItem(
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (isReady) palette.successGreen else palette.textMuted.copy(alpha = 0.45f))
                                )
                                Text(
                                    text = lang.displayName,
                                    color = if (isSelected) palette.accentBlue else palette.textPrimary,
                                    fontFamily = InterFont,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    fontSize = 14.sp
                                )
                                if (lang != CaptionLanguage.ENGLISH) {
                                    Text(
                                        text = lang.nativeLabel,
                                        color = palette.textSecondary,
                                        fontFamily = InterFont,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = AppIcons.Common.check,
                                    contentDescription = null,
                                    tint = palette.accentBlue,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else null,
                        onClick = {
                            expanded = false
                            onSelectLanguage(lang)
                        },
                        modifier = Modifier.testTag("caption_lang_option_${lang.code}")
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhisperOnnxModelsCard(
    selectedLanguage: CaptionLanguage,
    manifest: WhisperOnnxManifest,
    isCheckingModels: Boolean,
    importState: WhisperImportState,
    isProcessing: Boolean,
    onImportModelsClick: () -> Unit,
    onImportSingleSlotClick: (CaptionLanguage, WhisperOnnxPart) -> Unit,
    onCancelImport: () -> Unit,
    onDismissImportError: () -> Unit
) {
    val palette = LocalS5Palette.current
    val readyCount = manifest.readyLanguageCount
    val allLanguagesReady = readyCount == CaptionLanguage.entries.size
    val isImporting = importState is WhisperImportState.Importing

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
                modifier = Modifier.weight(1f),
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
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.width(8.dp))

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (readyCount > 0) palette.successGreenSurface else palette.cardRecessed)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (allLanguagesReady) {
                    Icon(
                        imageVector = AppIcons.Common.checkCircle,
                        contentDescription = null,
                        tint = palette.successGreen,
                        modifier = Modifier.size(13.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.caption_model_ready_badge, readyCount),
                    color = if (readyCount > 0) palette.successGreen else palette.textSecondary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        if (isCheckingModels) {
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
        } else {
            if (readyCount == 0 && !isImporting) {
                Text(
                    text = stringResource(R.string.caption_model_missing_body),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }

            // Status & slot rows for English (Parakeet TDT 0.6B v2 INT8) and Hindi (Whisper Small Hinglish)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CaptionLanguage.entries.forEach { lang ->
                    val isSelected = lang == selectedLanguage
                    val requiredParts = manifest.requiredParts(lang)
                    val importedPartsCount = requiredParts.count { manifest.getSlot(lang, it) != null }
                    val langSize = manifest.totalSizeBytes(lang)
                    val langReady = manifest.isLanguageReady(lang)
                    val modelSubtitle = if (lang == CaptionLanguage.ENGLISH) {
                        "Parakeet TDT 0.6B v2 INT8"
                    } else {
                        "Whisper Small • ${lang.nativeLabel}"
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.cardRecessed)
                            .border(
                                width = 1.dp,
                                color = if (isSelected) palette.accentBlue.copy(alpha = 0.65f) else palette.divider,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = lang.displayName,
                                        color = palette.textPrimary,
                                        fontFamily = InterFont,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = modelSubtitle,
                                        color = palette.textSecondary,
                                        fontFamily = InterFont,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = when {
                                        langReady -> "${WhisperOnnxModelManager.formatSizeMb(langSize)} • Ready"
                                        importedPartsCount > 0 ->
                                            "${WhisperOnnxModelManager.formatSizeMb(langSize)} • $importedPartsCount/${requiredParts.size} files"
                                        else -> "Not imported"
                                    },
                                    color = if (langReady) palette.successGreen else palette.textMuted,
                                    fontFamily = JetBrainsMonoFont,
                                    fontSize = 10.sp
                                )
                            }
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            requiredParts.forEach { part ->
                                val slotReady = manifest.getSlot(lang, part) != null
                                val slotLabel = when (part) {
                                    WhisperOnnxPart.ENCODER -> stringResource(R.string.caption_slot_encoder)
                                    WhisperOnnxPart.ENCODER_WEIGHTS -> stringResource(R.string.caption_slot_weights)
                                    WhisperOnnxPart.DECODER -> stringResource(R.string.caption_slot_decoder)
                                    WhisperOnnxPart.JOINER -> stringResource(R.string.caption_slot_joiner)
                                    WhisperOnnxPart.TOKENS -> stringResource(R.string.caption_slot_tokens)
                                }
                                ModelPartChip(
                                    label = slotLabel,
                                    isReady = slotReady,
                                    enabled = !isProcessing && !isImporting,
                                    testTag = "caption_slot_${lang.code}_${part.shortLabel.lowercase(Locale.US)}",
                                    contentDesc = "Import ${lang.displayName} ${part.label}",
                                    onClick = { onImportSingleSlotClick(lang, part) }
                                )
                            }
                        }
                    }
                }
            }

            if (importState is WhisperImportState.Importing) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(
                        progress = { (importState.progress / 100f).coerceIn(0f, 1f) },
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
                            text = importState.stage,
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${importState.progress}%",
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
            } else {
                if (importState is WhisperImportState.Error) {
                    CaptionErrorBanner(
                        title = importState.message,
                        message = importState.details
                    )
                    TextButton(
                        onClick = onDismissImportError,
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text(
                            text = "Dismiss",
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontSize = 12.sp
                        )
                    }
                }

                if (readyCount == 0) {
                    Button(
                        onClick = onImportModelsClick,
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
                } else {
                    OutlinedButton(
                        onClick = onImportModelsClick,
                        enabled = !isProcessing,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("caption_replace_model_button")
                    ) {
                        Icon(
                            imageVector = AppIcons.Home.folderOpen,
                            contentDescription = null,
                            tint = if (isProcessing) palette.textMuted else palette.accentBlue,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (allLanguagesReady) {
                                "${stringResource(R.string.caption_replace_model)} • ${WhisperOnnxModelManager.formatSizeMb(manifest.totalSizeBytesAll)}"
                            } else {
                                stringResource(R.string.caption_import_model)
                            },
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            color = if (isProcessing) palette.textMuted else palette.textPrimary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelPartChip(
    label: String,
    isReady: Boolean,
    enabled: Boolean,
    testTag: String,
    contentDesc: String,
    onClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = contentDesc }
            .testTag(testTag)
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(if (isReady) palette.successGreenSurface else palette.cardSurface)
                .border(
                    1.dp,
                    if (isReady) palette.successGreen.copy(alpha = 0.5f) else palette.borderSubtle,
                    RoundedCornerShape(8.dp)
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (isReady) {
                Icon(
                    imageVector = AppIcons.Common.check,
                    contentDescription = null,
                    tint = palette.successGreen,
                    modifier = Modifier.size(12.dp)
                )
            }
            Text(
                text = label,
                color = if (isReady) palette.successGreen else palette.textSecondary,
                fontFamily = JetBrainsMonoFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp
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
                                maxLines = 2,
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
                    text = if (result.isSample) {
                        stringResource(R.string.caption_preview_sample_badge)
                    } else {
                        "${result.detectedLanguageName} (${probPct}%) • $modeLabel"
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
