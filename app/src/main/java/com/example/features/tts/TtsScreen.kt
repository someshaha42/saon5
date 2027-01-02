package com.example.features.tts

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import kotlin.math.abs

private const val SAMPLE_TTS_TEXT =
    "Hello! Welcome to S5 Editor. This offline text to speech tool runs Kokoro with the built-in Sarah voice, and you can play or save it as an MP3 file anytime."

@Composable
fun TtsScreen(
    showBottomTabBar: Boolean,
    onSelectHomeTab: () -> Unit,
    onSelectCaptionTab: () -> Unit,
    onSelectRemoverTab: () -> Unit,
    onSelectEraserTab: () -> Unit,
    onSelectAudioTab: () -> Unit,
    onSelectUpscaleTab: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalS5Palette.current

    LaunchedEffect(context) {
        TtsSessionManager.ensureInitialized(context)
    }

    val state by TtsSessionManager.state.collectAsStateWithLifecycle()
    var pendingSlotVariant by remember { mutableStateOf<KokoroModelVariant?>(null) }

    val modelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val slot = pendingSlotVariant
        pendingSlotVariant = null
        if (uri != null) {
            TtsSessionManager.importModel(context, uri, explicitVariant = slot)
        }
    }

    val importingJob = state.jobState as? TtsJobState.Importing
    val synthJob = state.jobState as? TtsJobState.Synthesizing
    val savingJob = state.jobState as? TtsJobState.SavingMp3
    val errorJob = state.jobState as? TtsJobState.Error
    val activeProgressPct = importingJob?.progressPercent ?: synthJob?.progressPercent ?: savingJob?.progressPercent
    val activeProgressMsg = importingJob?.message ?: synthJob?.message ?: savingJob?.message

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navyAmbientBackdrop()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Header bar matching Caption / Remover / Upscale screens
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!showBottomTabBar) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("tts_back_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Common.back,
                        contentDescription = stringResource(R.string.cd_tts_back),
                        tint = palette.textPrimary
                    )
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }

            Text(
                text = stringResource(R.string.tts_title),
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
                    .background(if (state.hasAnyModel) palette.successGreenSurface else palette.cardElevated)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (state.hasAnyModel) palette.successGreen else palette.textMuted)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (state.hasAnyModel) {
                        stringResource(R.string.tts_badge_ready)
                    } else {
                        "Import 1 Model"
                    },
                    color = if (state.hasAnyModel) palette.successGreen else palette.textSecondary,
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
                    item(key = "tts_status_banner") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.accentBlueSurface)
                                .border(1.dp, palette.accentBlue.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                                .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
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
                                onClick = { TtsSessionManager.dismissStatusBanner() },
                                modifier = Modifier.testTag("tts_status_dismiss")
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
                    item(key = "tts_error_banner") {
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
                                    fontSize = 12.sp
                                )
                                if (!errorJob.details.isNullOrBlank()) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = errorJob.details,
                                        color = palette.textMuted,
                                        fontFamily = JetBrainsMonoFont,
                                        fontSize = 10.sp,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            IconButton(
                                onClick = { TtsSessionManager.dismissError() },
                                modifier = Modifier.testTag("tts_error_dismiss")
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

                // Active progress card (importing / synthesizing / saving MP3)
                if (activeProgressPct != null && activeProgressMsg != null) {
                    item(key = "tts_progress_card") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(palette.cardSurface)
                                .border(1.dp, palette.accentBlue.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = activeProgressMsg,
                                    color = palette.textPrimary,
                                    fontFamily = InterFont,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "$activeProgressPct%",
                                    color = palette.accentBlue,
                                    fontFamily = JetBrainsMonoFont,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                            }
                            LinearProgressIndicator(
                                progress = { (activeProgressPct / 100f).coerceIn(0f, 1f) },
                                color = palette.accentBlue,
                                trackColor = palette.cardRecessed,
                                strokeCap = StrokeCap.Round,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                OutlinedButton(
                                    onClick = { TtsSessionManager.cancelActiveJob() },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("tts_cancel_job")
                                ) {
                                    Text(
                                        text = stringResource(R.string.tts_cancel),
                                        fontFamily = InterFont,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                }

                // Built-in Voice + Imported Models + Linked Speed Lock Card
                item(key = "tts_voice_and_models_card") {
                    TtsVoiceAndModelsCard(
                        state = state,
                        onSmartImport = {
                            pendingSlotVariant = null
                            modelPicker.launch(arrayOf("*/*"))
                        },
                        onTapSlot = { variant ->
                            if (state.manifest.isReady(variant)) {
                                TtsSessionManager.selectModelVariant(context, variant)
                            } else {
                                pendingSlotVariant = variant
                                modelPicker.launch(arrayOf("*/*"))
                            }
                        },
                        onRemoveSlot = { variant ->
                            TtsSessionManager.removeModelVariant(context, variant)
                        },
                        onSelectSpeedPreset = { preset ->
                            TtsSessionManager.selectSpeedPreset(preset)
                        }
                    )
                }

                // Text Input + Speaking Style + Quality + Generate Card
                item(key = "tts_script_card") {
                    TtsScriptInputCard(
                        state = state,
                        onTextChange = { TtsSessionManager.updateInputText(it) },
                        onUseSample = { TtsSessionManager.updateInputText(SAMPLE_TTS_TEXT) },
                        onClear = { TtsSessionManager.updateInputText("") },
                        onSelectStyle = { TtsSessionManager.selectSpeakingStyle(it) },
                        onSelectQuality = { TtsSessionManager.selectQualityMode(it) },
                        onGenerate = { TtsSessionManager.generateSpeech(context) }
                    )
                }

                // Generated Audio Player + Save MP3 Card
                item(key = "tts_player_card") {
                    androidx.compose.animation.AnimatedVisibility(visible = state.generatedAudio != null) {
                        val audio = state.generatedAudio
                        if (audio != null) {
                            TtsAudioPlayerCard(
                                audio = audio,
                                isPlaying = state.isPlaying,
                                positionMs = state.playbackPositionMs,
                                isBusy = state.isBusy,
                                onTogglePlayPause = { TtsSessionManager.togglePlayPause() },
                                onStop = { TtsSessionManager.stopPlayback() },
                                onSeek = { TtsSessionManager.seekToMs(it) },
                                onSaveMp3 = { TtsSessionManager.saveAsMp3(context) }
                            )
                        }
                    }
                }

                item(key = "tts_bottom_spacer") {
                    Spacer(Modifier.height(12.dp))
                }
            }
        }

        if (showBottomTabBar) {
            PrimaryBottomTabBar(
                activeTab = PrimaryTab.TTS,
                onSelectHome = onSelectHomeTab,
                onSelectCaption = onSelectCaptionTab,
                onSelectRemover = onSelectRemoverTab,
                onSelectEraser = onSelectEraserTab,
                onSelectAudio = onSelectAudioTab,
                onSelectUpscale = onSelectUpscaleTab,
                onSelectTts = {}
            )
        }
    }
}

@Composable
private fun TtsVoiceAndModelsCard(
    state: TtsUiState,
    onSmartImport: () -> Unit,
    onTapSlot: (KokoroModelVariant) -> Unit,
    onRemoveSlot: (KokoroModelVariant) -> Unit,
    onSelectSpeedPreset: (TtsSpeedPreset) -> Unit
) {
    val palette = LocalS5Palette.current
    val activeVariant = state.activeVariant

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Built-in Sarah voice banner row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(palette.accentBlueSurface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = AppIcons.Tts.voice,
                    contentDescription = null,
                    tint = palette.accentBlue,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.tts_voice_name),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Text(
                    text = stringResource(R.string.tts_voice_sub),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 11.sp
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.successGreenSurface)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = stringResource(R.string.tts_badge_voice),
                    color = palette.successGreen,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 10.sp
                )
            }
        }

        // Models Header + Import Button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.tts_models_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
                Text(
                    text = stringResource(R.string.tts_models_hint),
                    color = palette.textMuted,
                    fontFamily = InterFont,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            KokoroModelVariant.entries.forEach { variant ->
                val slot = state.manifest.getSlot(variant)
                val isReady = slot != null
                val isActive = isReady && variant == activeVariant

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isActive) palette.accentBlueSurface else palette.cardRecessed)
                        .border(
                            width = if (isActive) 1.5.dp else 1.dp,
                            color = when {
                                isActive -> palette.accentBlue
                                isReady -> palette.successGreen.copy(alpha = 0.45f)
                                else -> palette.borderSubtle
                            },
                            shape = RoundedCornerShape(12.dp)
                        )
                        .clickable(enabled = !state.isBusy) { onTapSlot(variant) }
                        .padding(start = 10.dp, end = 4.dp, top = 10.dp, bottom = 4.dp)
                        .testTag("tts_model_slot_${variant.id}"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isReady) AppIcons.Common.checkCircle else AppIcons.Tts.modelChip,
                            contentDescription = null,
                            tint = when {
                                isActive -> palette.accentBlue
                                isReady -> palette.successGreen
                                else -> palette.textMuted
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = variant.shortName,
                            color = palette.textPrimary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Text(
                        text = slot?.let { TtsModelManager.formatSizeMb(it.sizeBytes) } ?: variant.fileNameHint,
                        color = palette.textSecondary,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 6.dp)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = when {
                                isActive -> stringResource(R.string.tts_model_active)
                                isReady -> stringResource(R.string.tts_model_ready)
                                else -> stringResource(R.string.tts_model_empty)
                            },
                            color = when {
                                isActive -> palette.accentBlue
                                isReady -> palette.successGreen
                                else -> palette.textMuted
                            },
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 10.sp,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        if (isReady) {
                            IconButton(
                                onClick = { onRemoveSlot(variant) },
                                enabled = !state.isBusy,
                                modifier = Modifier.testTag("tts_remove_${variant.id}")
                            ) {
                                Icon(
                                    imageVector = AppIcons.Common.deleteOutlined,
                                    contentDescription = stringResource(R.string.cd_tts_remove_model),
                                    tint = palette.textMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else {
                            Spacer(Modifier.height(48.dp))
                        }
                    }
                }
            }
        }

        OutlinedButton(
            onClick = onSmartImport,
            enabled = !state.isBusy,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("tts_import_model_button")
        ) {
            Icon(
                imageVector = AppIcons.Tts.importModel,
                contentDescription = null,
                tint = palette.accentBlue,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.tts_import_model),
                color = palette.accentBlue,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp
            )
        }

        // Model-Linked Speed Constraint (0.5x / 1x / 2.5x / 5x)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = AppIcons.Common.lock,
                    contentDescription = null,
                    tint = palette.accentBlue,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.tts_speed_label),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.accentBlueSurface)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = AppIcons.Common.link,
                        contentDescription = null,
                        tint = palette.accentBlue,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "${activeVariant?.shortName ?: "Sarah"} • ${state.speedPreset.lockBadge}",
                        color = palette.accentBlue,
                        fontFamily = JetBrainsMonoFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 10.sp
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TtsSpeedPreset.entries.forEach { preset ->
                    val selected = preset == state.speedPreset
                    Surface(
                        onClick = { onSelectSpeedPreset(preset) },
                        enabled = !state.isBusy,
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) palette.accentBlue else palette.cardSurface,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .border(
                                width = 1.dp,
                                color = if (selected) palette.accentBlue else palette.borderSubtle,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .testTag("tts_speed_${preset.label}")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = preset.label,
                                color = if (selected) palette.textPrimary else palette.textSecondary,
                                fontFamily = JetBrainsMonoFont,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }

            Text(
                text = stringResource(R.string.tts_speed_lock_hint),
                color = palette.textMuted,
                fontFamily = InterFont,
                fontSize = 10.sp,
                lineHeight = 14.sp
            )
        }
    }
}

@Composable
private fun TtsScriptInputCard(
    state: TtsUiState,
    onTextChange: (String) -> Unit,
    onUseSample: () -> Unit,
    onClear: () -> Unit,
    onSelectStyle: (TtsSpeakingStyle) -> Unit,
    onSelectQuality: (TtsQualityMode) -> Unit,
    onGenerate: () -> Unit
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.tts_input_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
            Surface(
                onClick = onUseSample,
                shape = RoundedCornerShape(10.dp),
                color = palette.cardRecessed,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("tts_sample_button")
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.tts_sample_chip),
                        color = palette.accentBlue,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp
                    )
                }
            }
            if (state.inputText.isNotEmpty()) {
                Spacer(Modifier.width(6.dp))
                Surface(
                    onClick = onClear,
                    shape = RoundedCornerShape(10.dp),
                    color = palette.cardRecessed,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("tts_clear_button")
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.tts_clear_chip),
                            color = palette.textSecondary,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = state.inputText,
            onValueChange = onTextChange,
            placeholder = {
                Text(
                    text = stringResource(R.string.tts_input_placeholder),
                    color = palette.textMuted,
                    fontFamily = InterFont,
                    fontSize = 13.sp
                )
            },
            minLines = 4,
            maxLines = 8,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = palette.cardRecessed,
                unfocusedContainerColor = palette.cardRecessed,
                focusedBorderColor = palette.accentBlue,
                unfocusedBorderColor = palette.borderSubtle,
                focusedTextColor = palette.textPrimary,
                unfocusedTextColor = palette.textPrimary,
                cursorColor = palette.accentBlue
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("tts_text_input")
        )

        // Speaking Style Selector (Normal default + Story / Poetry / News / Calm)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.tts_style_label),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${state.speakingStyle.hint} • ${state.inputText.length} chars",
                    color = palette.textMuted,
                    fontFamily = InterFont,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(TtsSpeakingStyle.entries, key = { it.id }) { style ->
                    val selected = style == state.speakingStyle
                    Surface(
                        onClick = { onSelectStyle(style) },
                        enabled = !state.isBusy,
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) palette.accentBlueSurface else palette.cardRecessed,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) palette.accentBlue else palette.borderSubtle,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .testTag("tts_style_${style.id}")
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(horizontal = 14.dp)
                        ) {
                            Text(
                                text = style.label,
                                color = if (selected) palette.accentBlue else palette.textSecondary,
                                fontFamily = InterFont,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }

        // Audio Processing Quality Modes (1x / 3x / 5x)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.tts_quality_label),
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = state.qualityMode.hint,
                    color = palette.textMuted,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TtsQualityMode.entries.forEach { mode ->
                    val selected = mode == state.qualityMode
                    Surface(
                        onClick = { onSelectQuality(mode) },
                        enabled = !state.isBusy,
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) palette.accentBlueSurface else palette.cardRecessed,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) palette.accentBlue else palette.borderSubtle,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .testTag("tts_quality_${mode.id}")
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = mode.title,
                                color = if (selected) palette.accentBlue else palette.textPrimary,
                                fontFamily = InterFont,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${mode.mp3BitrateKbps}k MP3",
                                color = palette.textMuted,
                                fontFamily = JetBrainsMonoFont,
                                fontSize = 10.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        Button(
            onClick = onGenerate,
            enabled = !state.isBusy && state.hasAnyModel && state.inputText.isNotBlank(),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlue,
                contentColor = palette.textPrimary,
                disabledContainerColor = palette.cardRecessed,
                disabledContentColor = palette.textMuted
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .testTag("tts_generate_button")
        ) {
            Icon(
                imageVector = AppIcons.Tts.voice,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (!state.hasAnyModel) {
                    "Import a Kokoro Model First"
                } else {
                    stringResource(R.string.tts_generate_button)
                },
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun TtsAudioPlayerCard(
    audio: GeneratedSpeechAudio,
    isPlaying: Boolean,
    positionMs: Long,
    isBusy: Boolean,
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    onSeek: (Long) -> Unit,
    onSaveMp3: () -> Unit
) {
    val palette = LocalS5Palette.current
    val peaks = remember(audio.createdAtMillis, audio.pcmFloat.size) {
        computeWaveformPeaks(audio.pcmFloat, barCount = 52)
    }
    val progressFraction = if (audio.durationMs > 0L) {
        (positionMs.toFloat() / audio.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.accentBlue.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.tts_player_title),
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${audio.modelVariantUsed.shortName} • ${audio.speakingStyle.label} • ${audio.speedPreset.label} • ${audio.qualityMode.shortLabel}",
                color = palette.textMuted,
                fontFamily = JetBrainsMonoFont,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // Waveform bars visualizer
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.cardRecessed)
                .padding(horizontal = 8.dp, vertical = 6.dp)
        ) {
            if (peaks.isEmpty()) return@Canvas
            val barCount = peaks.size
            val gap = 3.dp.toPx()
            val barW = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(2f)
            val centerY = size.height * 0.5f

            for (i in 0 until barCount) {
                val p = peaks[i].coerceIn(0.08f, 1f)
                val barH = (size.height * p).coerceAtLeast(4f)
                val x = i * (barW + gap)
                val played = (i.toFloat() / barCount.toFloat()) <= progressFraction
                drawRoundRect(
                    color = if (played) palette.accentBlue else palette.textMuted.copy(alpha = 0.38f),
                    topLeft = Offset(x, centerY - barH * 0.5f),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(barW * 0.5f, barW * 0.5f)
                )
            }
        }

        // Seek scrubber + timestamps
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = TtsSessionManager.formatDuration(positionMs),
                color = palette.textSecondary,
                fontFamily = JetBrainsMonoFont,
                fontSize = 11.sp
            )
            Slider(
                value = progressFraction,
                onValueChange = { frac ->
                    onSeek((frac * audio.durationMs).toLong().coerceIn(0L, audio.durationMs))
                },
                colors = SliderDefaults.colors(
                    thumbColor = palette.accentBlue,
                    activeTrackColor = palette.accentBlue,
                    inactiveTrackColor = palette.cardRecessed
                ),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp)
                    .testTag("tts_seek_slider")
            )
            Text(
                text = TtsSessionManager.formatDuration(audio.durationMs),
                color = palette.textSecondary,
                fontFamily = JetBrainsMonoFont,
                fontSize = 11.sp
            )
        }

        // Playback controls + Save MP3 button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onTogglePlayPause,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accentBlueSurface,
                    contentColor = palette.accentBlue
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("tts_play_pause_button")
            ) {
                Icon(
                    imageVector = if (isPlaying) AppIcons.Editor.pause else AppIcons.Editor.play,
                    contentDescription = stringResource(
                        if (isPlaying) R.string.cd_tts_pause else R.string.cd_tts_play
                    ),
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (isPlaying) "Pause" else "Play",
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
            }

            IconButton(
                onClick = onStop,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.cardRecessed)
                    .testTag("tts_stop_button")
            ) {
                Icon(
                    imageVector = AppIcons.Tts.stop,
                    contentDescription = stringResource(R.string.cd_tts_stop),
                    tint = palette.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(Modifier.weight(1f))

            Button(
                onClick = onSaveMp3,
                enabled = !isBusy,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (audio.savedMp3Uri != null) palette.successGreenSurface else palette.accentBlue,
                    contentColor = if (audio.savedMp3Uri != null) palette.successGreen else palette.textPrimary
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("tts_save_mp3_button")
            ) {
                Icon(
                    imageVector = if (audio.savedMp3Uri != null) AppIcons.Tts.savedCheck else AppIcons.Tts.saveMp3,
                    contentDescription = stringResource(R.string.cd_tts_save_mp3),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.tts_save_mp3),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
            }
        }

        if (!audio.savedMp3DisplayName.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.successGreenSurface)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = AppIcons.Tts.savedCheck,
                    contentDescription = null,
                    tint = palette.successGreen,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${stringResource(R.string.tts_saved_mp3)} • ${audio.savedMp3DisplayName} (${TtsSessionManager.formatKbMb(audio.savedMp3SizeBytes)})",
                    color = palette.successGreen,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun computeWaveformPeaks(pcm: FloatArray, barCount: Int): FloatArray {
    if (pcm.isEmpty() || barCount <= 0) return FloatArray(0)
    val out = FloatArray(barCount)
    val step = (pcm.size.toFloat() / barCount.toFloat()).coerceAtLeast(1f)
    var maxPeak = 0.001f
    for (i in 0 until barCount) {
        val start = (i * step).toInt().coerceIn(0, pcm.lastIndex)
        val end = ((i + 1) * step).toInt().coerceIn(start + 1, pcm.size)
        var peak = 0f
        var j = start
        val stride = maxOf(1, (end - start) / 16)
        while (j < end) {
            val a = abs(pcm[j])
            if (a > peak) peak = a
            j += stride
        }
        out[i] = peak
        if (peak > maxPeak) maxPeak = peak
    }
    for (i in out.indices) {
        out[i] = (out[i] / maxPeak).coerceIn(0.08f, 1f)
    }
    return out
}
