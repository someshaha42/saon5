package com.example.features.eraser

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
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
import java.io.File
import java.util.Locale
import kotlin.math.min

/**
 * Offline Object Eraser Tool powered by user-imported `Carve/LaMa-ONNX` (`lama_fp32.onnx`).
 *
 * - Picks images directly from the system Gallery (zero-permission Photo Picker).
 * - Imports `lama_fp32.onnx` offline from device storage inside this tab (never bundled in source).
 * - Interactive brush mask canvas with exact aspect-ratio coordinate mapping.
 * - Persistent foreground service execution & Gallery PNG export.
 */
@Composable
fun EraserScreen(
    showBottomTabBar: Boolean,
    onSelectHomeTab: () -> Unit,
    onSelectCaptionTab: () -> Unit,
    onSelectRemoverTab: () -> Unit,
    onSelectAudioTab: () -> Unit = {},
    onSelectUpscaleTab: () -> Unit = {},
    onSelectTtsTab: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalS5Palette.current

    LaunchedEffect(context) {
        EraserSessionManager.ensureInitialized(context)
    }

    val state by EraserSessionManager.state.collectAsStateWithLifecycle()

    val galleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) EraserSessionManager.selectGalleryImage(context, uri)
    }

    val modelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) EraserSessionManager.importModel(context, uri)
    }

    val importingJob = state.jobState as? EraserJobState.Importing
    val processingJob = state.jobState as? EraserJobState.Processing
    val errorJob = state.jobState as? EraserJobState.Error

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
                    modifier = Modifier.testTag("eraser_back_button")
                ) {
                    Icon(
                        imageVector = AppIcons.Common.back,
                        contentDescription = stringResource(R.string.cd_eraser_back),
                        tint = palette.textPrimary
                    )
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }

            Text(
                text = stringResource(R.string.eraser_title),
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
                    .background(if (state.modelInfo.isReady) palette.successGreenSurface else palette.cardElevated)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (state.modelInfo.isReady) palette.successGreen else palette.textMuted)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.eraser_badge_offline),
                    color = if (state.modelInfo.isReady) palette.successGreen else palette.textSecondary,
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
                                onClick = { EraserSessionManager.dismissStatusBanner() },
                                modifier = Modifier.testTag("eraser_status_dismiss")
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
                            IconButton(onClick = { EraserSessionManager.dismissError() }) {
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

                // Main Interactive Canvas Card
                item(key = "canvas_card") {
                    EraserCanvasCard(
                        selectedImage = state.selectedImage,
                        strokes = state.strokes,
                        brushSizeFraction = state.brushSizeFraction,
                        isBusy = state.isBusy,
                        canStartErase = state.canStartErase,
                        processingJob = processingJob,
                        onPickImage = {
                            galleryPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onBrushSizeChange = { EraserSessionManager.setBrushSizeFraction(it) },
                        onStrokeFinished = { EraserSessionManager.addStroke(it) },
                        onUndo = { EraserSessionManager.undoStroke() },
                        onClear = { EraserSessionManager.clearStrokes() },
                        onStartErase = { EraserSessionManager.startErase(context) }
                    )
                }

                // Offline LaMa Model Import Card (inside Eraser tab)
                item(key = "model_card") {
                    EraserModelCard(
                        modelInfo = state.modelInfo,
                        isImporting = importingJob != null,
                        isBusy = state.isBusy,
                        importProgress = importingJob?.progressPercent ?: 0,
                        importStage = importingJob?.stage,
                        onImportClick = { modelPicker.launch(arrayOf("*/*")) }
                    )
                }

                // Results Header
                item(key = "results_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.eraser_results_title),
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
                                text = stringResource(R.string.eraser_empty_results),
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
                        EraserResultCard(
                            item = resultItem,
                            onSaveClick = { EraserSessionManager.saveResultToGallery(context, resultItem.id) },
                            onUseAgainClick = { EraserSessionManager.useResultAsCanvas(resultItem) }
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
                activeTab = PrimaryTab.ERASER,
                onSelectHome = onSelectHomeTab,
                onSelectCaption = onSelectCaptionTab,
                onSelectRemover = onSelectRemoverTab,
                onSelectEraser = {},
                onSelectAudio = onSelectAudioTab,
                onSelectUpscale = onSelectUpscaleTab,
                onSelectTts = onSelectTtsTab
            )
        }
    }
}

@Composable
private fun EraserCanvasCard(
    selectedImage: EraserSelectedImage?,
    strokes: List<EraserStroke>,
    brushSizeFraction: Float,
    isBusy: Boolean,
    canStartErase: Boolean,
    processingJob: EraserJobState.Processing?,
    onPickImage: () -> Unit,
    onBrushSizeChange: (Float) -> Unit,
    onStrokeFinished: (EraserStroke) -> Unit,
    onUndo: () -> Unit,
    onClear: () -> Unit,
    onStartErase: () -> Unit
) {
    val palette = LocalS5Palette.current
    val activeStrokePoints = remember { mutableStateListOf<EraserStrokePoint>() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Pick Image + Undo / Clear row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onPickImage,
                enabled = !isBusy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("eraser_pick_image_button")
            ) {
                Icon(
                    imageVector = AppIcons.Eraser.photo,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = stringResource(R.string.eraser_pick_image),
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1
                )
            }

            IconButton(
                onClick = onUndo,
                enabled = strokes.isNotEmpty() && !isBusy,
                modifier = Modifier.testTag("eraser_undo_stroke_button")
            ) {
                Icon(
                    imageVector = AppIcons.Eraser.undo,
                    contentDescription = stringResource(R.string.eraser_undo),
                    tint = if (strokes.isNotEmpty() && !isBusy) palette.textPrimary else palette.textMuted,
                    modifier = Modifier.size(20.dp)
                )
            }

            IconButton(
                onClick = onClear,
                enabled = strokes.isNotEmpty() && !isBusy,
                modifier = Modifier.testTag("eraser_clear_mask_button")
            ) {
                Icon(
                    imageVector = AppIcons.Eraser.clear,
                    contentDescription = stringResource(R.string.eraser_clear_mask),
                    tint = if (strokes.isNotEmpty() && !isBusy) palette.dangerRed else palette.textMuted,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Interactive Brush Canvas Area
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .border(1.dp, palette.divider, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (selectedImage == null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Eraser.brush,
                        contentDescription = null,
                        tint = palette.textMuted,
                        modifier = Modifier.size(34.dp)
                    )
                    Text(
                        text = stringResource(R.string.eraser_empty_preview),
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                val imgW = selectedImage.width.coerceAtLeast(1).toFloat()
                val imgH = selectedImage.height.coerceAtLeast(1).toFloat()
                val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)

                val fitRect = remember(imgW, imgH, boxW, boxH) {
                    val scale = min(boxW / imgW, boxH / imgH)
                    val dw = imgW * scale
                    val dh = imgH * scale
                    val left = (boxW - dw) * 0.5f
                    val top = (boxH - dh) * 0.5f
                    Rect(left, top, left + dw, top + dh)
                }

                val modelObj: Any = if (selectedImage.isLocalFile) {
                    File(Uri.parse(selectedImage.uriString).path ?: selectedImage.uriString.removePrefix("file://"))
                } else {
                    Uri.parse(selectedImage.uriString)
                }

                AsyncImage(
                    model = modelObj,
                    contentDescription = selectedImage.displayName,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )

                val maskColor = palette.dangerRed.copy(alpha = 0.52f)
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(selectedImage.uriString, fitRect, brushSizeFraction, isBusy) {
                            if (isBusy) return@pointerInput
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val downNx = ((down.position.x - fitRect.left) / fitRect.width).coerceIn(0f, 1f)
                                val downNy = ((down.position.y - fitRect.top) / fitRect.height).coerceIn(0f, 1f)
                                if (down.position.x in fitRect.left..fitRect.right &&
                                    down.position.y in fitRect.top..fitRect.bottom
                                ) {
                                    down.consume()
                                    activeStrokePoints.clear()
                                    activeStrokePoints.add(EraserStrokePoint(downNx, downNy))

                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) {
                                            change.consume()
                                            break
                                        }
                                        val nx = ((change.position.x - fitRect.left) / fitRect.width).coerceIn(0f, 1f)
                                        val ny = ((change.position.y - fitRect.top) / fitRect.height).coerceIn(0f, 1f)
                                        activeStrokePoints.add(EraserStrokePoint(nx, ny))
                                        change.consume()
                                    }

                                    if (activeStrokePoints.isNotEmpty()) {
                                        onStrokeFinished(
                                            EraserStroke(
                                                points = activeStrokePoints.toList(),
                                                brushFraction = brushSizeFraction
                                            )
                                        )
                                        activeStrokePoints.clear()
                                    }
                                }
                            }
                        }
                        .testTag("eraser_brush_canvas")
                ) {
                    val shortFit = min(fitRect.width, fitRect.height)

                    fun drawSingleStroke(points: List<EraserStrokePoint>, fraction: Float) {
                        if (points.isEmpty()) return
                        val pxWidth = (fraction * shortFit).coerceAtLeast(4f)
                        if (points.size == 1) {
                            val p = points[0]
                            drawCircle(
                                color = maskColor,
                                radius = pxWidth * 0.5f,
                                center = Offset(
                                    fitRect.left + p.nx * fitRect.width,
                                    fitRect.top + p.ny * fitRect.height
                                )
                            )
                        } else {
                            val path = Path()
                            points.forEachIndexed { idx, p ->
                                val x = fitRect.left + p.nx * fitRect.width
                                val y = fitRect.top + p.ny * fitRect.height
                                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                            }
                            drawPath(
                                path = path,
                                color = maskColor,
                                style = Stroke(
                                    width = pxWidth,
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round
                                )
                            )
                        }
                    }

                    strokes.forEach { drawSingleStroke(it.points, it.brushFraction) }
                    if (activeStrokePoints.isNotEmpty()) {
                        drawSingleStroke(activeStrokePoints, brushSizeFraction)
                    }
                }
            }
        }

        // Brush size slider
        if (selectedImage != null) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.eraser_brush_size),
                        color = palette.textSecondary,
                        fontFamily = InterFont,
                        fontWeight = FontWeight.Medium,
                        fontSize = 12.sp
                    )
                    Text(
                        text = "${(brushSizeFraction * 100f).toInt()}% • ${strokes.size} strokes",
                        color = palette.textMuted,
                        fontFamily = JetBrainsMonoFont,
                        fontSize = 11.sp
                    )
                }
                Slider(
                    value = brushSizeFraction,
                    onValueChange = onBrushSizeChange,
                    valueRange = 0.02f..0.22f,
                    enabled = !isBusy,
                    colors = SliderDefaults.colors(
                        thumbColor = palette.accentBlue,
                        activeTrackColor = palette.accentBlue,
                        inactiveTrackColor = palette.cardElevated
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("eraser_brush_size_slider")
                )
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

        // Primary Start Erase button
        Button(
            onClick = onStartErase,
            enabled = canStartErase,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accentBlue,
                contentColor = palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .testTag("eraser_start_erase_button")
        ) {
            Icon(
                imageVector = AppIcons.Eraser.brush,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.eraser_start_erase),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
        }
    }
}

@Composable
private fun EraserModelCard(
    modelInfo: EraserModelInfo,
    isImporting: Boolean,
    isBusy: Boolean,
    importProgress: Int,
    importStage: String?,
    onImportClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    val badgeBg = if (modelInfo.isReady) palette.successGreenSurface else palette.accentBlueSurface
    val badgeFg = if (modelInfo.isReady) palette.successGreen else palette.accentBlue

    Column(
        modifier = Modifier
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
                    text = stringResource(R.string.eraser_model_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp
                )
                Text(
                    text = if (modelInfo.isReady) {
                        "${modelInfo.originalFileName ?: EraserSpec.MODEL_FILE_NAME} • ${EraserModelManager.formatSize(modelInfo.sizeBytes)}"
                    } else {
                        stringResource(R.string.eraser_model_missing_hint)
                    },
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(badgeBg)
                    .padding(horizontal = 9.dp, vertical = 4.dp)
            ) {
                Text(
                    text = if (modelInfo.isReady) "Ready" else "Missing",
                    color = badgeFg,
                    fontFamily = JetBrainsMonoFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp
                )
            }
        }

        if (modelInfo.isReady && !modelInfo.tensorSignature.isNullOrBlank()) {
            Text(
                text = modelInfo.tensorSignature,
                color = palette.textMuted,
                fontFamily = JetBrainsMonoFont,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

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
                    text = importStage ?: "Importing lama_fp32.onnx…",
                    color = palette.textSecondary,
                    fontFamily = InterFont,
                    fontSize = 12.sp
                )
            }
        }

        Button(
            onClick = onImportClick,
            enabled = !isBusy,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (modelInfo.isReady) palette.cardElevated else palette.accentBlue,
                contentColor = if (modelInfo.isReady) palette.textPrimary else palette.onPrimaryAction
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("eraser_import_model_button")
        ) {
            Icon(
                imageVector = AppIcons.Eraser.importModel,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(
                    if (modelInfo.isReady) R.string.eraser_replace_model else R.string.eraser_import_model
                ),
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun EraserResultCard(
    item: EraserResultItem,
    onSaveClick: () -> Unit,
    onUseAgainClick: () -> Unit
) {
    val palette = LocalS5Palette.current
    val aspect = (item.width.toFloat() / item.height.coerceAtLeast(1).toFloat()).coerceIn(0.6f, 2.0f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 320.dp)
                .aspectRatio(aspect)
                .clip(RoundedCornerShape(12.dp))
                .background(palette.cardRecessed)
                .border(1.dp, palette.divider, RoundedCornerShape(12.dp))
        ) {
            AsyncImage(
                model = File(item.outputPngPath),
                contentDescription = "Erased result for ${item.sourceLabel}",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "${item.width}×${item.height} PNG • ${EraserModelManager.formatSize(item.fileSizeBytes)}",
                    color = palette.textPrimary,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sec = item.elapsedMs / 1000f
                Text(
                    text = String.format(
                        Locale.US,
                        "%s • %.1fs • Peak RAM %.0f MB",
                        item.cropInfo,
                        sec,
                        item.memoryStats.peakPssMb
                    ),
                    color = palette.textMuted,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = onUseAgainClick,
                modifier = Modifier.testTag("eraser_use_again_${item.id}")
            ) {
                Icon(
                    imageVector = AppIcons.Eraser.useAgain,
                    contentDescription = stringResource(R.string.eraser_use_as_canvas),
                    tint = palette.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            IconButton(
                onClick = onSaveClick,
                modifier = Modifier.testTag("eraser_save_result_${item.id}")
            ) {
                Icon(
                    imageVector = if (item.savedToGallery) AppIcons.Eraser.savedCheck else AppIcons.Eraser.save,
                    contentDescription = if (item.savedToGallery) {
                        stringResource(R.string.cd_eraser_saved_result)
                    } else {
                        stringResource(R.string.cd_eraser_save_result)
                    },
                    tint = if (item.savedToGallery) palette.successGreen else palette.accentBlue,
                    modifier = Modifier.size(23.dp)
                )
            }
        }
    }
}
