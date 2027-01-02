package com.example

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.core.export.recording.RecordingSessionManager
import com.example.core.model.LayerType
import com.example.core.model.ProjectPanelMode
import com.example.features.caption.CaptionLayerTarget
import com.example.features.caption.CaptionScreen
import com.example.features.caption.CaptionViewModel
import com.example.features.editor.AppRoute
import com.example.features.editor.EditorScreen
import com.example.features.editor.EditorViewModel
import com.example.features.audio.AudioToolScreen
import com.example.features.home.HomeScreen
import com.example.features.eraser.EraserScreen
import com.example.features.panels.ProjectSettingsPanel
import com.example.features.remover.RemoverScreen
import com.example.features.settings.SettingsScreen
import com.example.features.tts.TtsScreen
import com.example.features.upscale.UpscaleScreen
import com.example.ui.theme.S5EditorTheme

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        RecordingSessionManager.setAppInForeground(true)
    }

    override fun onStop() {
        RecordingSessionManager.setAppInForeground(false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContent {
            val viewModel: EditorViewModel = viewModel()
            val captionViewModel: CaptionViewModel = viewModel()
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val captionState by captionViewModel.uiState.collectAsStateWithLifecycle()
            val captionFromEditor by viewModel.captionFromEditor.collectAsStateWithLifecycle()
            val removerFromEditor by viewModel.removerFromEditor.collectAsStateWithLifecycle()
            val eraserFromEditor by viewModel.eraserFromEditor.collectAsStateWithLifecycle()
            val audioFromEditor by viewModel.audioFromEditor.collectAsStateWithLifecycle()
            val upscaleFromEditor by viewModel.upscaleFromEditor.collectAsStateWithLifecycle()
            val ttsFromEditor by viewModel.ttsFromEditor.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, viewModel) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        viewModel.refreshSourceMediaAvailability()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }

            val systemDark = isSystemInDarkTheme()
            val isDarkTheme = when (state.settings.themeMode) {
                com.example.core.model.ThemeMode.DARK -> true
                com.example.core.model.ThemeMode.LIGHT -> false
                com.example.core.model.ThemeMode.SYSTEM -> systemDark
            }
            SideEffect {
                val barStyle = if (isDarkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle
                )
            }

            S5EditorTheme(themeMode = state.settings.themeMode) {
                when (state.route) {
                    AppRoute.HOME -> {
                        BackHandler(enabled = state.showCreateProjectSheet) {
                            viewModel.dismissCreateProjectPanel()
                        }
                        Box(modifier = Modifier.fillMaxSize()) {
                            HomeScreen(
                                state = state,
                                onCreateProject = { viewModel.openCreateProjectPanel() },
                                onOpenProject = { viewModel.openProject(it) },
                                onRenameProject = { id, name -> viewModel.renameProject(id, name) },
                                onDuplicateProject = { viewModel.duplicateProject(it) },
                                onDeleteProject = { viewModel.deleteProject(it) },
                                onOpenSettings = { viewModel.openSettings() },
                                onChangeSort = { viewModel.setSortOrder(it) },
                                onToggleSelectMode = { viewModel.toggleHomeSelectionMode() },
                                onToggleSelectProject = { viewModel.toggleHomeProjectSelection(it) },
                                onDeleteSelected = { viewModel.deleteSelectedHomeProjects() },
                                onOpenCaption = { viewModel.openCaption() },
                                onOpenRemover = { viewModel.openRemover() },
                                onOpenEraser = { viewModel.openEraser() },
                                onOpenAudio = { viewModel.openAudio() },
                                onOpenUpscale = { viewModel.openUpscale() },
                                onOpenTts = { viewModel.openTts() }
                            )
                            AnimatedVisibility(
                                visible = state.showCreateProjectSheet,
                                enter = slideInVertically(tween(260)) { it / 6 } + fadeIn(tween(220)),
                                exit = slideOutVertically(tween(220)) { it / 6 } + fadeOut(tween(180))
                            ) {
                                ProjectSettingsPanel(
                                    mode = ProjectPanelMode.CREATE_PROJECT,
                                    aspectRatio = state.createProjectAspectRatio,
                                    customWidth = state.createProjectCustomWidth,
                                    customHeight = state.createProjectCustomHeight,
                                    canvasBackground = state.createProjectBackground,
                                    onSelectAspectRatio = { viewModel.setCreateProjectAspectRatio(it) },
                                    onApplyCustomAspectRatio = { w, h -> viewModel.setCreateProjectCustomAspectRatio(w, h) },
                                    onUpdateCanvasBackground = { viewModel.updateCreateProjectBackground(it) },
                                    onCreateProjectClick = { viewModel.confirmCreateProject(includeDemoClip = true) },
                                    onDismiss = { viewModel.dismissCreateProjectPanel() }
                                )
                            }
                        }
                    }
                    AppRoute.EDITOR -> EditorScreen(
                        state = state,
                        viewModel = viewModel
                    )
                    AppRoute.SETTINGS -> SettingsScreen(
                        settings = state.settings,
                        onUpdateSettings = { viewModel.updateSettings(it) },
                        onResetSettings = { viewModel.resetSettings() },
                        onBack = { viewModel.closeSettings() }
                    )
                    AppRoute.CAPTION -> {
                        val layerTarget = remember(
                            captionFromEditor,
                            state.activeProject,
                            state.selectedLayerId,
                            state.resolvedMediaUris
                        ) {
                            val project = if (captionFromEditor) state.activeProject else null
                            when {
                                project == null -> CaptionLayerTarget.NoProject
                                state.selectedLayerId == null -> CaptionLayerTarget.NoLayerSelected
                                else -> {
                                    val layer = project.layers.firstOrNull { it.id == state.selectedLayerId }
                                    when {
                                        layer == null -> CaptionLayerTarget.NoLayerSelected
                                        layer.type != LayerType.VIDEO && layer.type != LayerType.AUDIO ->
                                            CaptionLayerTarget.NoAudioLayer(layer.name, layer.type)
                                        else -> {
                                            val uriString = state.resolvedMediaUris[layer.id] ?: layer.mediaUri
                                            if (uriString.isNullOrBlank()) {
                                                CaptionLayerTarget.MissingMediaSource(layer.name, layer.type)
                                            } else {
                                                CaptionLayerTarget.Ready(
                                                    layerId = layer.id,
                                                    layerName = layer.name,
                                                    layerType = layer.type,
                                                    mediaUri = Uri.parse(uriString),
                                                    durationMs = layer.durationUs / 1000L
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        LaunchedEffect(layerTarget) {
                            captionViewModel.bindLayerTarget(layerTarget)
                        }
                        BackHandler {
                            viewModel.closeCaption()
                        }
                        CaptionScreen(
                            state = captionState,
                            showBottomTabBar = !captionFromEditor,
                            onSelectHomeTab = { viewModel.goHome() },
                            onSelectRemoverTab = { viewModel.openRemover() },
                            onSelectEraserTab = { viewModel.openEraser() },
                            onSelectAudioTab = { viewModel.openAudio() },
                            onSelectUpscaleTab = { viewModel.openUpscale() },
                            onSelectTtsTab = { viewModel.openTts() },
                            onBack = { viewModel.closeCaption() },
                            onSelectLanguage = { captionViewModel.selectLanguage(it) },
                            onImportModelsZipUri = { captionViewModel.importModelsZip(it) },
                            onImportSingleModelUri = { uri, lang, part ->
                                captionViewModel.importSingleModel(uri, lang, part)
                            },
                            onCancelModelImport = { captionViewModel.cancelModelImport() },
                            onDismissImportError = { captionViewModel.dismissImportError() },
                            onStartCaptioning = { captionViewModel.startCaptioning() },
                            onCancelCaptioning = { captionViewModel.cancelCaptioning() },
                            onSaveSrtUri = { captionViewModel.saveSrtToUri(it) },
                            onDismissStatusMessage = { captionViewModel.clearStatusMessage() },
                            onUpdateStyleSettings = { captionViewModel.updateStyleSettings(it) },
                            onImportFontUri = { captionViewModel.importFont(it) },
                            onSelectFont = { captionViewModel.selectFont(it) },
                            onDeleteFont = { captionViewModel.deleteFont(it) },
                            onEditSegment = { index, text -> captionViewModel.updateSegmentText(index, text) },
                            onPreviewStageMetricsChanged = { captionViewModel.updatePreviewStageMetrics(it) },
                            onStartVideoExport = { captionViewModel.startCaptionVideoExport() },
                            onCancelVideoExport = { captionViewModel.cancelCaptionVideoExport() },
                            onResetVideoExportState = { captionViewModel.resetCaptionVideoExportState() }
                        )
                    }
                    AppRoute.REMOVER -> {
                        BackHandler {
                            viewModel.closeRemover()
                        }
                        RemoverScreen(
                            showBottomTabBar = !removerFromEditor,
                            onSelectHomeTab = { viewModel.goHome() },
                            onSelectCaptionTab = { viewModel.openCaption() },
                            onSelectEraserTab = { viewModel.openEraser() },
                            onSelectAudioTab = { viewModel.openAudio() },
                            onSelectUpscaleTab = { viewModel.openUpscale() },
                            onSelectTtsTab = { viewModel.openTts() },
                            onBack = { viewModel.closeRemover() }
                        )
                    }
                    AppRoute.ERASER -> {
                        BackHandler {
                            viewModel.closeEraser()
                        }
                        EraserScreen(
                            showBottomTabBar = !eraserFromEditor,
                            onSelectHomeTab = { viewModel.goHome() },
                            onSelectCaptionTab = { viewModel.openCaption() },
                            onSelectRemoverTab = { viewModel.openRemover() },
                            onSelectAudioTab = { viewModel.openAudio() },
                            onSelectUpscaleTab = { viewModel.openUpscale() },
                            onSelectTtsTab = { viewModel.openTts() },
                            onBack = { viewModel.closeEraser() }
                        )
                    }
                    AppRoute.AUDIO -> {
                        BackHandler {
                            viewModel.closeAudio()
                        }
                        AudioToolScreen(
                            showBottomTabBar = !audioFromEditor,
                            onSelectHomeTab = { viewModel.goHome() },
                            onSelectCaptionTab = { viewModel.openCaption() },
                            onSelectRemoverTab = { viewModel.openRemover() },
                            onSelectEraserTab = { viewModel.openEraser() },
                            onSelectUpscaleTab = { viewModel.openUpscale() },
                            onSelectTtsTab = { viewModel.openTts() },
                            onBack = { viewModel.closeAudio() }
                        )
                    }
                    AppRoute.UPSCALE -> {
                        BackHandler {
                            viewModel.closeUpscale()
                        }
                        UpscaleScreen(
                            showBottomTabBar = !upscaleFromEditor,
                            onSelectHomeTab = { viewModel.goHome() },
                            onSelectCaptionTab = { viewModel.openCaption() },
                            onSelectRemoverTab = { viewModel.openRemover() },
                            onSelectEraserTab = { viewModel.openEraser() },
                            onSelectAudioTab = { viewModel.openAudio() },
                            onSelectTtsTab = { viewModel.openTts() },
                            onBack = { viewModel.closeUpscale() }
                        )
                    }
                    AppRoute.TTS -> {
                        BackHandler {
                            viewModel.closeTts()
                        }
                        TtsScreen(
                            showBottomTabBar = !ttsFromEditor,
                            onSelectHomeTab = { viewModel.goHome() },
                            onSelectCaptionTab = { viewModel.openCaption() },
                            onSelectRemoverTab = { viewModel.openRemover() },
                            onSelectEraserTab = { viewModel.openEraser() },
                            onSelectAudioTab = { viewModel.openAudio() },
                            onSelectUpscaleTab = { viewModel.openUpscale() },
                            onBack = { viewModel.closeTts() }
                        )
                    }
                }
            }
        }
    }
}
