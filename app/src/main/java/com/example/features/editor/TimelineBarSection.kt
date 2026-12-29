package com.example.features.editor

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import com.example.ui.icons.AppIcons
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.LayerType
import com.example.core.model.formatFrameTimeUs
import com.example.core.model.formatRulerTickSec
import com.example.core.service.TimelineTrackingService
import com.example.features.editor.tools.CurveGraphGlyph
import com.example.features.editor.tools.KeyframeDiamondMarker
import com.example.features.editor.tools.KeyframePlusGlyph
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.tanh

private const val MIN_LAYER_DURATION_US = 250_000L
private const val DEFAULT_TOUCH_RESPONSE_MS = 160
private const val MAX_TIMELINE_ZOOM = 240f
private const val MAX_FLING_VELOCITY_PX_PER_SEC = 5200f

// Measured proportions matching pure black reference video timeline
private val RULER_HEIGHT_DP = 32.dp
private val RULER_TO_TRACKS_GAP_DP = 8.dp
private val TRACK_HEIGHT_DP = 46.dp
private val TRACK_SPACING_DP = 10.dp
private val CLIP_CORNER_RADIUS_DP = 8.dp
private val TRIM_HANDLE_WIDTH_DP = 13.dp
private val PLAYHEAD_LINE_WIDTH_DP = 1.75.dp

/**
 * Multi-Layer Timeline — solid, rigid, zero-wobble physical editing controls:
 * - Zero scaling/ballooning on touch, zero shadow lift, zero elastic wobble, zero blinking guides.
 * - Split halves stay side-by-side on the EXACT same track row (grouped by trackIndex).
 * - Continuous edge auto-scroll when dragging or trimming a clip near left/right viewport edges.
 * - Grounded track-locked vertical drag (28.dp dead-zone; discrete lane snapping, never free-floating).
 * - Crisp hard stops at 00:00 (left) and endingPointUs (right) with steady white boundary line.
 * - Reference video palette (#131313 bg, #262626 slots, #FFFFFF selection/trim/playhead, #E6B83E gap line).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TimelineBarSection(
    project: EditorProject,
    selectedLayerId: String?,
    currentTimeUs: Long,
    pxPerSec: Float,
    isPlaying: Boolean,
    onScrubTo: (Long) -> Unit,
    onZoomTimeline: (Float) -> Unit,
    onToggleSelectLayer: (String) -> Unit,
    onSelectLayer: (String) -> Unit,
    onDeselectAll: () -> Unit,
    onBeginLayerDrag: () -> Unit,
    onSetLayerStart: (String, Long) -> Unit,
    onSetLayerRange: (String, Long, Long) -> Unit,
    onDropLayerOnTrackOrGap: (String, Int, Boolean, Long, Long?) -> Unit,
    onEndLayerDrag: () -> Unit,
    onPausePlayback: () -> Unit,
    onThumbnailClick: () -> Unit,
    onToggleRowHidden: (Int) -> Unit = {},
    onToggleRowLocked: (Int) -> Unit = {},
    onToggleRowMuted: (Int) -> Unit = {},
    onBeginKeyframeDrag: () -> Unit = {},
    onMoveKeyframe: (String, String, Long) -> Unit = { _, _, _ -> },
    onEndKeyframeDrag: () -> Unit = {},
    onZoomTimelineBounded: ((Float, Float, Float) -> Unit)? = null,
    speedScale: Float = 1.0f,
    sensitivity: Float = 1.0f,
    touchResponseMs: Int = DEFAULT_TOUCH_RESPONSE_MS,
    isFocusedSingleLayer: Boolean = false,
    isCurveGraphActive: Boolean = false,
    onAddOrRemoveKeyframe: () -> Unit = {},
    onOpenCurveGraph: () -> Unit = {},
    onCancelOptionPanel: () -> Unit = {},
    onApplyOptionPanel: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val hScroll = rememberScrollState()
    val vScroll = rememberScrollState()
    val textMeasurer = rememberTextMeasurer()
    val coroutineScope = rememberCoroutineScope()

    val endingUs = project.endingPointUs.coerceAtLeast(1_000_000L)
    val durationSec = endingUs / 1_000_000f
    val latestDurationSec by rememberUpdatedState(durationSec)
    val pxPerSecPx = with(density) { pxPerSec.dp.toPx() }.coerceAtLeast(0.5f)

    val latestEndingUs by rememberUpdatedState(endingUs)
    val latestPxPerSecPx by rememberUpdatedState(pxPerSecPx)
    val latestPxPerSec by rememberUpdatedState(pxPerSec)
    val latestIsPlaying by rememberUpdatedState(isPlaying)
    val latestOnScrubTo by rememberUpdatedState(onScrubTo)
    val latestCurrentTimeUs by rememberUpdatedState(currentTimeUs)
    val latestProject by rememberUpdatedState(project)
    val latestOnToggleSelectLayer by rememberUpdatedState(onToggleSelectLayer)
    val latestOnSelectLayer by rememberUpdatedState(onSelectLayer)
    val latestOnBeginLayerDrag by rememberUpdatedState(onBeginLayerDrag)
    val latestOnSetLayerRange by rememberUpdatedState(onSetLayerRange)
    val latestOnDropLayerOnTrackOrGap by rememberUpdatedState(onDropLayerOnTrackOrGap)
    val latestOnEndLayerDrag by rememberUpdatedState(onEndLayerDrag)
    val latestOnPausePlayback by rememberUpdatedState(onPausePlayback)
    val latestOnBeginKeyframeDrag by rememberUpdatedState(onBeginKeyframeDrag)
    val latestOnMoveKeyframe by rememberUpdatedState(onMoveKeyframe)
    val latestOnEndKeyframeDrag by rememberUpdatedState(onEndKeyframeDrag)
    val latestOnZoomBounded by rememberUpdatedState(onZoomTimelineBounded)
    val latestOnZoom by rememberUpdatedState(onZoomTimeline)
    val clampedSpeedScale = speedScale.coerceIn(0.5f, 1.8f)
    val clampedSensitivity = sensitivity.coerceIn(0.5f, 1.8f)
    val clampedTouchResponseMs = touchResponseMs.coerceIn(100, 300)
    val latestSpeedScale by rememberUpdatedState(clampedSpeedScale)
    val latestSensitivity by rememberUpdatedState(clampedSensitivity)
    val latestTouchResponseMs by rememberUpdatedState(clampedTouchResponseMs)
    val timelineFlingBehavior = remember(clampedSpeedScale) {
        ControlledTimelineFlingBehavior(
            speedScale = clampedSpeedScale,
            maxVelocityPxPerSec = MAX_FLING_VELOCITY_PX_PER_SEC * clampedSpeedScale
        )
    }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

    // Elastic rubber-band overscroll state (pulls timeline gently past 0:00 / end and springs back)
    val maxOverscrollPx = with(density) { 46.dp.toPx() }
    val overscrollOffsetPx = remember { Animatable(0f) }
    var rawOverscrollAccumPx by remember { mutableFloatStateOf(0f) }
    var boundaryHapticFired by remember { mutableStateOf(false) }
    var isEdgeOverscrolling by remember { mutableStateOf(false) }
    val overscrollNestedConnection = remember(maxOverscrollPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && rawOverscrollAccumPx != 0f && available.x != 0f) {
                    val sameDir = (rawOverscrollAccumPx > 0f && available.x > 0f) ||
                        (rawOverscrollAccumPx < 0f && available.x < 0f)
                    if (!sameDir) {
                        val nextRaw = if (abs(available.x) >= abs(rawOverscrollAccumPx)) {
                            0f
                        } else {
                            rawOverscrollAccumPx + available.x
                        }
                        val consumedX = nextRaw - rawOverscrollAccumPx
                        rawOverscrollAccumPx = nextRaw
                        val visualOffset = maxOverscrollPx * tanh(rawOverscrollAccumPx / (maxOverscrollPx * 2.2f))
                        isEdgeOverscrolling = abs(visualOffset) > 0.5f
                        coroutineScope.launch { overscrollOffsetPx.snapTo(visualOffset) }
                        return Offset(consumedX, 0f)
                    }
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && abs(available.x) > 0.5f) {
                    if (!boundaryHapticFired && abs(rawOverscrollAccumPx) < 1f) {
                        boundaryHapticFired = true
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    rawOverscrollAccumPx = (rawOverscrollAccumPx + available.x * 0.82f)
                        .coerceIn(-maxOverscrollPx * 3.5f, maxOverscrollPx * 3.5f)
                    val visualOffset = maxOverscrollPx * tanh(rawOverscrollAccumPx / (maxOverscrollPx * 2.2f))
                    isEdgeOverscrolling = true
                    coroutineScope.launch { overscrollOffsetPx.snapTo(visualOffset) }
                    return Offset(available.x, 0f)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (rawOverscrollAccumPx != 0f || overscrollOffsetPx.value != 0f) {
                    rawOverscrollAccumPx = 0f
                    boundaryHapticFired = false
                    isEdgeOverscrolling = false
                    overscrollOffsetPx.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium
                        )
                    )
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (abs(available.x) > 220f) {
                    val kick = (available.x * 0.032f).coerceIn(-maxOverscrollPx * 0.55f, maxOverscrollPx * 0.55f)
                    if (!boundaryHapticFired) {
                        boundaryHapticFired = true
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    isEdgeOverscrolling = true
                    overscrollOffsetPx.animateTo(
                        targetValue = kick,
                        animationSpec = tween(durationMillis = 85, easing = FastOutSlowInEasing)
                    )
                }
                rawOverscrollAccumPx = 0f
                boundaryHapticFired = false
                if (overscrollOffsetPx.value != 0f) {
                    overscrollOffsetPx.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    )
                }
                isEdgeOverscrolling = false
                return available
            }
        }
    }

    // Playhead magnetic targets: 0:00, project end, every clip start/end cut, and every keyframe
    val playheadSnapTargets = remember(project.layers, project.keyframeTracks, endingUs) {
        buildList {
            add(0L)
            add(endingUs)
            project.layers.forEach { layer ->
                add(layer.startTimeUs.coerceAtLeast(0L))
                add(layer.endTimeUs.coerceIn(0L, endingUs))
            }
            project.keyframeTracks.values.forEach { track ->
                track.keyframes.forEach { kf ->
                    add(kf.timestampUs.coerceIn(0L, endingUs))
                }
            }
        }.distinct().sorted()
    }
    val latestPlayheadSnapTargets by rememberUpdatedState(playheadSnapTargets)

    // Container root bounds for edge auto-scroll math
    var rootLeftPx by remember { mutableFloatStateOf(0f) }
    var rootRightPx by remember { mutableFloatStateOf(0f) }

    // Active drag/trim state (strictly deterministic, zero wobble/scaling)
    var draggingLayerId by remember { mutableStateOf<String?>(null) }
    var dragCurrentStartUs by remember { mutableStateOf<Long?>(null) }
    var dragStartAnchorRootX by remember { mutableFloatStateOf(0f) }
    var dragStartScrollPx by remember { mutableFloatStateOf(0f) }
    var dragInitialStartUs by remember { mutableStateOf(0L) }
    var dragCurrentFingerRootX by remember { mutableFloatStateOf(0f) }
    var dragSnappedOffsetY by remember { mutableFloatStateOf(0f) }
    var dragInsertGapIndex by remember { mutableStateOf<Int?>(null) }

    var activeTrimLayerId by remember { mutableStateOf<String?>(null) }
    var activeTrimIsLeft by remember { mutableStateOf(false) }
    var activeTrimStartUs by remember { mutableStateOf(0L) }
    var activeTrimDurationUs by remember { mutableStateOf(0L) }
    var trimFixedEdgeUs by remember { mutableStateOf(0L) }
    var trimInitialEdgeUs by remember { mutableStateOf(0L) }
    var trimStartAnchorRootX by remember { mutableFloatStateOf(0f) }
    var trimStartScrollPx by remember { mutableFloatStateOf(0f) }
    var trimCurrentFingerRootX by remember { mutableFloatStateOf(0f) }

    var draggingKfLayerId by remember { mutableStateOf<String?>(null) }
    var draggingKfId by remember { mutableStateOf<String?>(null) }
    var draggingKfTimeUs by remember { mutableStateOf<Long?>(null) }
    var snapGuideTimeUs by remember { mutableStateOf<Long?>(null) }
    var isPinchZooming by remember { mutableStateOf(false) }
    var blockScrubUntilRelease by remember { mutableStateOf(false) }

    // Micro-haptic tick tracking when the playhead crosses clip cuts, keyframes, or boundaries
    var lastCrossedSnapTargetUs by remember { mutableLongStateOf(-1L) }
    var lastHapticTickNanos by remember { mutableLongStateOf(0L) }
    var prevScrollTimeUs by remember { mutableLongStateOf(currentTimeUs) }
    var wasUserScrolling by remember { mutableStateOf(false) }
    val playheadSnapMagnetPx = with(density) { (6.5f * clampedSensitivity.coerceIn(0.7f, 1.3f)).dp.toPx() }
    val frameStepUs = 33_333L // Clean 30fps frame stepping for stable M:SS FF readout

    // Scroll -> Playhead time (1:1 scrubbing with frame quantization + magnetic crossing haptics)
    LaunchedEffect(hScroll) {
        snapshotFlow { hScroll.value }
            .distinctUntilChanged()
            .collect { scrollPx ->
                if (!isProgrammaticScroll &&
                    !latestIsPlaying &&
                    !blockScrubUntilRelease &&
                    !isPinchZooming &&
                    draggingLayerId == null &&
                    activeTrimLayerId == null &&
                    draggingKfId == null &&
                    hScroll.isScrollInProgress
                ) {
                    val rawTimeUs = ((scrollPx / latestPxPerSecPx) * 1_000_000f)
                        .toLong()
                        .coerceIn(0L, latestEndingUs)
                    val frameSnappedUs = if (rawTimeUs == 0L || rawTimeUs >= latestEndingUs) {
                        rawTimeUs
                    } else {
                        ((rawTimeUs.toDouble() / frameStepUs).roundToLong() * frameStepUs)
                            .coerceIn(0L, latestEndingUs)
                    }

                    // Fire subtle micro-haptic tick when crossing a clip cut, keyframe, 0:00, or end
                    val lo = minOf(prevScrollTimeUs, rawTimeUs)
                    val hi = maxOf(prevScrollTimeUs, rawTimeUs)
                    if (hi > lo) {
                        val crossed = latestPlayheadSnapTargets.firstOrNull { target ->
                            target != lastCrossedSnapTargetUs && target in lo..hi
                        }
                        if (crossed != null) {
                            val nowNanos = System.nanoTime()
                            if (nowNanos - lastHapticTickNanos >= 55_000_000L) {
                                lastHapticTickNanos = nowNanos
                                lastCrossedSnapTargetUs = crossed
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        } else if (lastCrossedSnapTargetUs >= 0L && abs(rawTimeUs - lastCrossedSnapTargetUs) > frameStepUs * 2L) {
                            lastCrossedSnapTargetUs = -1L
                        }
                    }
                    prevScrollTimeUs = rawTimeUs
                    latestOnScrubTo(frameSnappedUs)
                }
            }
    }

    // Magnetic settle-snap when a user drag/fling stops right next to a cut, keyframe, 0:00, or end
    LaunchedEffect(hScroll) {
        snapshotFlow { hScroll.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling) {
                    if (!isProgrammaticScroll) wasUserScrolling = true
                } else if (wasUserScrolling) {
                    wasUserScrolling = false
                    if (!latestIsPlaying &&
                        !isPinchZooming &&
                        draggingLayerId == null &&
                        activeTrimLayerId == null &&
                        draggingKfId == null
                    ) {
                        val secPx = latestPxPerSecPx.coerceAtLeast(0.5f)
                        val curUs = ((hScroll.value / secPx) * 1_000_000f)
                            .toLong()
                            .coerceIn(0L, latestEndingUs)
                        val magnetUs = ((playheadSnapMagnetPx / secPx) * 1_000_000f)
                            .toLong()
                            .coerceIn(frameStepUs, 220_000L)
                        val nearest = latestPlayheadSnapTargets.minByOrNull { abs(it - curUs) }
                        if (nearest != null && abs(nearest - curUs) in 1L..magnetUs) {
                            val targetPx = ((nearest / 1_000_000f) * secPx)
                                .roundToInt()
                                .coerceIn(0, hScroll.maxValue.coerceAtLeast(0))
                            isProgrammaticScroll = true
                            try {
                                hScroll.animateScrollTo(
                                    value = targetPx,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                        stiffness = Spring.StiffnessHigh
                                    )
                                )
                            } finally {
                                isProgrammaticScroll = false
                            }
                            latestOnScrubTo(nearest)
                            prevScrollTimeUs = nearest
                        }
                    }
                    if (rawOverscrollAccumPx != 0f || overscrollOffsetPx.value != 0f) {
                        rawOverscrollAccumPx = 0f
                        boundaryHapticFired = false
                        overscrollOffsetPx.animateTo(
                            targetValue = 0f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        )
                        isEdgeOverscrolling = false
                    }
                }
            }
    }

    // Playback / Zoom / Project switch / External time jump -> Scroll position
    LaunchedEffect(hScroll, project.id) {
        snapshotFlow {
            Triple(latestCurrentTimeUs, latestPxPerSecPx, hScroll.maxValue)
        }
            .distinctUntilChanged()
            .collect { (timeUs, secPx, maxScroll) ->
                if (!hScroll.isScrollInProgress && draggingLayerId == null && activeTrimLayerId == null) {
                    val targetPx = ((timeUs / 1_000_000f) * secPx)
                        .roundToInt()
                        .coerceIn(0, maxScroll.coerceAtLeast(0))
                    if (abs(hScroll.value - targetPx) > 1) {
                        isProgrammaticScroll = true
                        try {
                            hScroll.scrollTo(targetPx)
                        } finally {
                            isProgrammaticScroll = false
                        }
                    }
                    prevScrollTimeUs = timeUs
                }
            }
    }

    // Continuous edge auto-scroll with smooth quadratic ease-in velocity curve & fractional accumulator
    val edgeZonePx = with(density) { 42.dp.toPx() }
    val snapEnterPx = with(density) { (8f * clampedSensitivity.coerceIn(0.75f, 1.35f)).coerceIn(5.5f, 11.5f).dp.toPx() }
    val snapExitPx = snapEnterPx * 1.6f
    val minAutoScrollPxPerSec = with(density) { (24f * clampedSpeedScale).dp.toPx() }
    val maxAutoScrollPxPerSec = with(density) { (400f * clampedSpeedScale).dp.toPx() }

    LaunchedEffect(draggingLayerId, activeTrimLayerId) {
        val activeDragId = draggingLayerId
        val activeTrimId = activeTrimLayerId
        if (activeDragId == null && activeTrimId == null) return@LaunchedEffect

        var lastFrameNanos = 0L
        var autoScrollAccumPx = 0f
        while (isActive) {
            withFrameNanos { frameNanos ->
                val dtSec = if (lastFrameNanos == 0L) 0f else ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastFrameNanos = frameNanos
                val widthPx = (rootRightPx - rootLeftPx).coerceAtLeast(1f)
                if (dtSec <= 0f || widthPx <= edgeZonePx * 2f) return@withFrameNanos

                val fingerX = if (activeDragId != null) dragCurrentFingerRootX else trimCurrentFingerRootX
                val localX = fingerX - rootLeftPx
                val scrollSpeedPxPerSec = when {
                    localX < edgeZonePx -> {
                        val t = ((edgeZonePx - localX) / edgeZonePx).coerceIn(0f, 1f)
                        val eased = t * t
                        -(minAutoScrollPxPerSec + (maxAutoScrollPxPerSec - minAutoScrollPxPerSec) * eased)
                    }
                    localX > widthPx - edgeZonePx -> {
                        val t = ((localX - (widthPx - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                        val eased = t * t
                        minAutoScrollPxPerSec + (maxAutoScrollPxPerSec - minAutoScrollPxPerSec) * eased
                    }
                    else -> {
                        autoScrollAccumPx = 0f
                        0f
                    }
                }

                if (scrollSpeedPxPerSec != 0f) {
                    val curScroll = hScroll.value
                    val maxScroll = hScroll.maxValue.coerceAtLeast(0)
                    autoScrollAccumPx += scrollSpeedPxPerSec * dtSec
                    val deltaPx = autoScrollAccumPx.toInt()
                    if (deltaPx != 0) {
                        autoScrollAccumPx -= deltaPx
                        val targetScroll = (curScroll + deltaPx).coerceIn(0, maxScroll)
                        if (targetScroll != curScroll) {
                            isProgrammaticScroll = true
                            try {
                                hScroll.dispatchRawDelta((targetScroll - curScroll).toFloat())
                            } finally {
                                isProgrammaticScroll = false
                            }
                            val secPx = latestPxPerSecPx.coerceAtLeast(0.5f)
                            val syncedTimeUs = ((targetScroll / secPx) * 1_000_000f)
                                .toLong()
                                .coerceIn(0L, latestEndingUs)
                            latestOnScrubTo(syncedTimeUs)

                            // Re-anchor dragged clip or trim edge seamlessly against the scrolled position
                            if (activeDragId != null) {
                                val totalDxPx = (dragCurrentFingerRootX - dragStartAnchorRootX) + (targetScroll - dragStartScrollPx)
                                val dxUs = ((totalDxPx / secPx) * 1_000_000f).toLong()
                                val nextStart = (dragInitialStartUs + dxUs).coerceAtLeast(0L)
                                dragCurrentStartUs = nextStart
                                snapGuideTimeUs = null
                            } else if (activeTrimId != null) {
                                val totalDxPx = (trimCurrentFingerRootX - trimStartAnchorRootX) + (targetScroll - trimStartScrollPx)
                                val dxUs = ((totalDxPx / secPx) * 1_000_000f).toLong()
                                if (activeTrimIsLeft) {
                                    val nextStart = (trimInitialEdgeUs + dxUs).coerceIn(0L, trimFixedEdgeUs - MIN_LAYER_DURATION_US)
                                    activeTrimStartUs = nextStart
                                    activeTrimDurationUs = trimFixedEdgeUs - nextStart
                                    snapGuideTimeUs = nextStart
                                } else {
                                    val minEnd = trimFixedEdgeUs + MIN_LAYER_DURATION_US
                                    val nextEnd = (trimInitialEdgeUs + dxUs).coerceAtLeast(minEnd)
                                    activeTrimStartUs = trimFixedEdgeUs
                                    activeTrimDurationUs = nextEnd - trimFixedEdgeUs
                                    snapGuideTimeUs = nextEnd
                                }
                            }
                        } else {
                            autoScrollAccumPx = 0f
                        }
                    }
                }
            }
        }
    }

    // Group non-overlapping clips sharing the same trackIndex onto the SAME visual row.
    // In focused option-panel mode, isolate ONLY the selected layer pinned at the top!
    val trackRows = remember(project.layers, isFocusedSingleLayer, selectedLayerId) {
        if (isFocusedSingleLayer) {
            val focused = selectedLayerId?.let { id -> project.layers.firstOrNull { it.id == id } }
                ?: project.layers.maxByOrNull { it.trackIndex }
            if (focused != null) listOf(listOf(focused)) else emptyList()
        } else {
            groupLayersIntoRows(project.layers)
        }
    }

    val rulerLabelStyle = remember(palette.timelineRulerText) {
        TextStyle(
            fontFamily = InterFont,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            color = palette.timelineRulerText,
            fontFeatureSettings = "tnum"
        )
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.timelineBg)
            .onGloballyPositioned { coords ->
                val bounds = coords.boundsInRoot()
                rootLeftPx = bounds.left
                rootRightPx = bounds.right
            }
            // Two-finger horizontal pinch-to-zoom around fixed center playhead (damped sensitivity)
            .pointerInput(Unit) {
                val minHorizontalSpanPx = with(density) { 24.dp.toPx() }
                awaitEachGesture {
                    var lastSpanX: Float? = null
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (draggingKfId != null || draggingLayerId != null || activeTrimLayerId != null) continue
                            if (pressed.size >= 2) {
                                if (latestIsPlaying) {
                                    latestOnPausePlayback()
                                    blockScrubUntilRelease = true
                                }
                                isPinchZooming = true
                                val dx = abs(pressed[0].position.x - pressed[1].position.x)
                                if (dx >= minHorizontalSpanPx) {
                                    val prev = lastSpanX
                                    if (prev == null) {
                                        lastSpanX = dx
                                    } else {
                                        val rawRatio = dx / prev
                                        val damped = 1f + (rawRatio - 1f) * (0.72f * latestSensitivity)
                                        val factor = damped.coerceIn(0.84f, 1.18f)
                                        if (abs(factor - 1f) > 0.012f) {
                                            val viewportDp = with(density) { size.width.toDp().value }.coerceAtLeast(180f)
                                            val minFitZoom = (viewportDp / latestDurationSec.coerceAtLeast(1f)).coerceIn(0.05f, 12f)
                                            val bounded = latestOnZoomBounded
                                            if (bounded != null) {
                                                bounded(factor, minFitZoom, MAX_TIMELINE_ZOOM)
                                            } else {
                                                latestOnZoom(factor)
                                            }
                                            lastSpanX = dx
                                        }
                                    }
                                } else {
                                    lastSpanX = null
                                }
                                pressed.forEach { it.consume() }
                            } else {
                                isPinchZooming = false
                                lastSpanX = null
                                // Touching during playback pauses immediately and lets this exact drag scrub seamlessly
                                if (latestIsPlaying && !pressed.first().isConsumed) {
                                    latestOnPausePlayback()
                                }
                            }
                        }
                    } finally {
                        isPinchZooming = false
                        blockScrubUntilRelease = false
                    }
                }
            }
    ) {
        val viewportWidth = maxWidth
        val halfViewport = viewportWidth / 2
        val timelineContentWidth = (durationSec * pxPerSec).dp
        val trackHeight = TRACK_HEIGHT_DP
        val trackSpacing = TRACK_SPACING_DP
        val rowStepDp = trackHeight + trackSpacing
        val rulerHeight = if (isFocusedSingleLayer) 0.dp else RULER_HEIGHT_DP
        val rulerToTracksGap = if (isFocusedSingleLayer) 6.dp else RULER_TO_TRACKS_GAP_DP
        val tracksInnerBottomPad = if (isFocusedSingleLayer) 6.dp else 72.dp

        val rowStepPx = with(density) { rowStepDp.toPx() }
        val trackHeightPx = with(density) { trackHeight.toPx() }
        // Calibrated vertical dead-zone keeps horizontal drags strictly flat on their row
        val verticalUnlockPx = with(density) { (28f / clampedSensitivity).coerceIn(18f, 44f).dp.toPx() }
        val horizontalDominancePx = with(density) { 18.dp.toPx() }

        val totalTracksHeight = if (trackRows.isEmpty()) {
            trackHeight
        } else {
            trackHeight * trackRows.size + trackSpacing * (trackRows.size - 1)
        }

        // Scrollable Timeline Content (smooth glass-like inertia + elastic rubber-band overscroll around fixed center Playhead)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(overscrollNestedConnection)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { onDeselectAll() })
                }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(
                        state = hScroll,
                        enabled = draggingLayerId == null && activeTrimLayerId == null && !isPinchZooming,
                        flingBehavior = timelineFlingBehavior,
                        overscrollEffect = null
                    )
                    .graphicsLayer {
                        translationX = overscrollOffsetPx.value
                    }
            ) {
                Row(
                    modifier = Modifier.fillMaxHeight(),
                    verticalAlignment = Alignment.Top
                ) {
                    // Seamless left spacer so 00:00 sits flush at the center playhead
                    Spacer(
                        modifier = Modifier
                            .width(halfViewport)
                            .fillMaxHeight()
                            .background(palette.timelineBg)
                    )

                    // Main Timeline Region (origin x = 0 is 00:00; right edge stops flush at endingPointUs)
                    Box(
                        modifier = Modifier
                            .width(timelineContentWidth + halfViewport)
                            .fillMaxHeight()
                    ) {
                        Column(modifier = Modifier.fillMaxSize()) {
                            if (!isFocusedSingleLayer) {
                                // Virtualized Time Ruler Row (draws ONLY visible ticks & midpoint dots)
                                val scrollPxSnapshot = hScroll.value
                                val viewportWidthPx = with(density) { viewportWidth.toPx() }
                                val rulerHeightPx = with(density) { rulerHeight.toPx() }
                                val stepSec = chooseRulerStepSeconds(pxPerSec)
                                val contentWidthPx = with(density) { timelineContentWidth.toPx() }

                                Canvas(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(rulerHeight)
                                        .pointerInput(endingUs, pxPerSecPx) {
                                            detectTapGestures { tapOffset ->
                                                if (draggingLayerId != null || activeTrimLayerId != null) return@detectTapGestures
                                                if (latestIsPlaying) latestOnPausePlayback()
                                                val secPx = latestPxPerSecPx.coerceAtLeast(0.5f)
                                                val rawUs = ((tapOffset.x / secPx) * 1_000_000f)
                                                    .toLong()
                                                    .coerceIn(0L, latestEndingUs)
                                                val frameUs = ((rawUs.toDouble() / frameStepUs).roundToLong() * frameStepUs)
                                                    .coerceIn(0L, latestEndingUs)
                                                val targetPx = ((frameUs / 1_000_000f) * secPx)
                                                    .roundToInt()
                                                    .coerceIn(0, hScroll.maxValue.coerceAtLeast(0))
                                                coroutineScope.launch {
                                                    isProgrammaticScroll = true
                                                    try {
                                                        hScroll.animateScrollTo(
                                                            value = targetPx,
                                                            animationSpec = spring(
                                                                dampingRatio = Spring.DampingRatioNoBouncy,
                                                                stiffness = Spring.StiffnessMedium
                                                            )
                                                        )
                                                    } finally {
                                                        isProgrammaticScroll = false
                                                    }
                                                    latestOnScrubTo(frameUs)
                                                    prevScrollTimeUs = frameUs
                                                }
                                            }
                                        }
                                ) {
                                    val visStartPx = (scrollPxSnapshot - viewportWidthPx).coerceAtLeast(0f)
                                    val visEndPx = (scrollPxSnapshot + viewportWidthPx * 1.6f)
                                        .coerceAtMost(contentWidthPx + stepSec * pxPerSecPx)
                                    val firstIdx = floor(visStartPx / (stepSec * pxPerSecPx)).toInt().coerceAtLeast(0)
                                    val lastIdx = ceil(visEndPx / (stepSec * pxPerSecPx)).toInt().coerceAtLeast(firstIdx)
                                    val dotRadiusPx = 1.25.dp.toPx()
                                    val centerY = rulerHeightPx * 0.50f

                                    for (idx in firstIdx..lastIdx) {
                                        val sec = idx.toLong() * stepSec
                                        val x = sec * pxPerSecPx
                                        if (x <= contentWidthPx + pxPerSecPx * stepSec * 0.5f) {
                                            val label = formatRulerTickSec(sec)
                                            val measured = textMeasurer.measure(
                                                text = label,
                                                style = rulerLabelStyle
                                            )
                                            drawText(
                                                textLayoutResult = measured,
                                                topLeft = Offset(
                                                    x = x - measured.size.width / 2f,
                                                    y = centerY - measured.size.height / 2f
                                                )
                                            )
                                            val halfX = x + (stepSec * 0.5f) * pxPerSecPx
                                            if (halfX <= contentWidthPx + 2f) {
                                                drawCircle(
                                                    color = palette.timelineRulerDot,
                                                    radius = dotRadiusPx,
                                                    center = Offset(halfX, centerY)
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(rulerToTracksGap))

                            // Uniform 36.dp multi-clip track lanes with exact 12.dp #131313 gaps
                            BoxWithConstraints(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                            ) {
                                val needsVerticalScroll = !isFocusedSingleLayer && (totalTracksHeight + tracksInnerBottomPad) > maxHeight
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(
                                            state = vScroll,
                                            enabled = needsVerticalScroll && draggingLayerId == null && activeTrimLayerId == null && !isPinchZooming,
                                            overscrollEffect = null
                                        )
                                        .padding(bottom = tracksInnerBottomPad)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(totalTracksHeight)
                                    ) {
                                        if (trackRows.isEmpty()) {
                                            Box(
                                                modifier = Modifier
                                                    .width(timelineContentWidth.coerceAtLeast(180.dp))
                                                    .height(trackHeight)
                                                    .clip(RoundedCornerShape(CLIP_CORNER_RADIUS_DP))
                                                    .background(palette.timelineSlot)
                                                    .clickable { onThumbnailClick() }
                                                    .testTag("timeline_empty_add_clip"),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = "Add media clip",
                                                    color = palette.timelineRulerText,
                                                    fontFamily = InterFont,
                                                    fontWeight = FontWeight.Medium,
                                                    fontSize = 11.5.sp
                                                )
                                            }
                                        } else {
                                            // Pure black backdrop so clips float cleanly without grey lane bars (matching video)

                                            // Steady, solid warm amber-gold (#E6B83E) gap insertion bar (NO blinking!)
                                            val gapIdx = dragInsertGapIndex
                                            if (draggingLayerId != null && gapIdx != null) {
                                                val lineCenterY = when {
                                                    gapIdx <= 0 -> -(trackSpacing / 2)
                                                    gapIdx >= trackRows.size -> totalTracksHeight + (trackSpacing / 2)
                                                    else -> (rowStepDp * gapIdx) - (trackSpacing / 2)
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .offset(y = lineCenterY - 1.dp)
                                                        .fillMaxWidth()
                                                        .height(2.dp)
                                                        .zIndex(14f)
                                                        .background(palette.timelineReorderGold)
                                                )
                                            }

                                            // Render every uniform-height clip strip (ZERO scaling, ZERO shadow lift, ZERO overshoot!)
                                            trackRows.forEachIndexed { rowIndex, rowClips ->
                                                rowClips.forEach { layer ->
                                                    key(layer.id) {
                                                        val keyframes = project.keyframeTracks[layer.id]?.keyframes.orEmpty()
                                                        val isSelected = layer.id == selectedLayerId
                                                        val isDraggingThis = draggingLayerId == layer.id
                                                        val isTrimmingThis = activeTrimLayerId == layer.id

                                                        // Crisp zero-overshoot row transition (NOT an underdamped spring!)
                                                        val animatedRowY by animateDpAsState(
                                                            targetValue = rowStepDp * rowIndex,
                                                            animationSpec = tween(durationMillis = 100, easing = FastOutSlowInEasing),
                                                            label = "timeline_row_y"
                                                        )
                                                        val clipAlpha = when {
                                                            layer.isHidden -> 0.35f
                                                            layer.type == LayerType.AUDIO && layer.audio.isMuted -> 0.45f
                                                            else -> 1f
                                                        }

                                                        val effectiveStartUs = when {
                                                            isDraggingThis -> (dragCurrentStartUs ?: layer.startTimeUs).coerceAtLeast(0L)
                                                            isTrimmingThis -> activeTrimStartUs.coerceAtLeast(0L)
                                                            else -> layer.startTimeUs.coerceAtLeast(0L)
                                                        }
                                                        val effectiveDurationUs = if (isTrimmingThis) activeTrimDurationUs else layer.durationUs
                                                        val startDp = ((effectiveStartUs / 1_000_000f) * pxPerSec).dp
                                                        val widthDp = ((effectiveDurationUs / 1_000_000f) * pxPerSec).dp.coerceAtLeast(18.dp)
                                                        val clipShape = RoundedCornerShape(CLIP_CORNER_RADIUS_DP)

                                                        val isAudio = layer.type == LayerType.AUDIO
                                                        val isText = layer.type == LayerType.TEXT
                                                        val isVideo = layer.type == LayerType.VIDEO
                                                        val isImage = layer.type == LayerType.PHOTO || layer.type == LayerType.PNG

                                                        val latestLayer by rememberUpdatedState(layer)
                                                        var layerCoords by remember(layer.id) { mutableStateOf<LayoutCoordinates?>(null) }

                                                        val showHandles = isSelected && !layer.isLocked && !isDraggingThis && widthDp >= 34.dp
                                                        val handleVisualW = if (widthDp >= 64.dp) TRIM_HANDLE_WIDTH_DP else 10.dp
                                                        val handleTouchW = if (widthDp >= 82.dp) 22.dp else handleVisualW

                                                        val barBackgroundColor = when {
                                                            isAudio -> palette.audioClip
                                                            isText -> palette.textClip
                                                            else -> palette.timelineSlot
                                                        }

                                                        val snappedRowOffsetDp = if (isDraggingThis) {
                                                            with(density) { dragSnappedOffsetY.toDp() }
                                                        } else 0.dp

                                                        Box(
                                                            modifier = Modifier
                                                                .offset(y = animatedRowY + snappedRowOffsetDp)
                                                                .fillMaxWidth()
                                                                .height(trackHeight)
                                                                .zIndex(
                                                                    when {
                                                                        isDraggingThis -> 12f
                                                                        isTrimmingThis -> 10f
                                                                        isSelected -> 5f
                                                                        else -> 2f
                                                                    }
                                                                )
                                                        ) {
                                                            Box(
                                                                modifier = Modifier
                                                                    .offset(x = startDp)
                                                                    .width(widthDp)
                                                                    .height(trackHeight)
                                                                    .clip(clipShape)
                                                                    .background(barBackgroundColor.copy(alpha = clipAlpha))
                                                                    .onGloballyPositioned { layerCoords = it }
                                                                    .drawWithContent {
                                                                        drawContent()
                                                                        if (isSelected || isDraggingThis) {
                                                                            val borderW = 2.dp.toPx()
                                                                            val half = borderW / 2f
                                                                            val cr = CLIP_CORNER_RADIUS_DP.toPx()
                                                                                .coerceAtMost(minOf(size.width, size.height) / 2f)
                                                                            drawRoundRect(
                                                                                color = palette.timelineSelection,
                                                                                topLeft = Offset(half, half),
                                                                                size = Size(
                                                                                    (size.width - borderW).coerceAtLeast(0f),
                                                                                    (size.height - borderW).coerceAtLeast(0f)
                                                                                ),
                                                                                cornerRadius = CornerRadius(cr, cr),
                                                                                style = Stroke(width = borderW)
                                                                            )
                                                                        } else {
                                                                            val cr = CLIP_CORNER_RADIUS_DP.toPx()
                                                                            drawRoundRect(
                                                                                color = palette.timelineClipBorder,
                                                                                topLeft = Offset(0.5.dp.toPx(), 0.5.dp.toPx()),
                                                                                size = Size(
                                                                                    (size.width - 1.dp.toPx()).coerceAtLeast(0f),
                                                                                    (size.height - 1.dp.toPx()).coerceAtLeast(0f)
                                                                                ),
                                                                                cornerRadius = CornerRadius(cr, cr),
                                                                                style = Stroke(width = 0.8.dp.toPx())
                                                                            )
                                                                        }
                                                                    }
                                                                    // Solid, deterministic gesture controller:
                                                                    // - Quick tap -> select/deselect (NO scaling, NO wobble!)
                                                                    // - Quick swipe -> scrubs timeline normally
                                                                    // - Hold (~220ms) -> rigid horizontal slide with edge auto-scroll & exact snapping;
                                                                    //   moving vertically past 28.dp snaps discretely onto track lanes (NO floating/flying!)
                                                                    .pointerInput(layer.id) {
                                                                        awaitEachGesture {
                                                                            val down = awaitFirstDown(requireUnconsumed = false)
                                                                            if (down.isConsumed || draggingKfId != null || draggingLayerId != null || activeTrimLayerId != null) return@awaitEachGesture

                                                                            val slop = viewConfiguration.touchSlop
                                                                            val downLocalPos = down.position
                                                                            var movedPastSlop = false
                                                                            var releasedEarly = false

                                                                            val finishedEarly = withTimeoutOrNull(latestTouchResponseMs.toLong()) {
                                                                                while (true) {
                                                                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                                                                    val change = event.changes.firstOrNull { it.id == down.id }
                                                                                        ?: return@withTimeoutOrNull true
                                                                                    if (change.isConsumed) {
                                                                                        movedPastSlop = true
                                                                                        return@withTimeoutOrNull true
                                                                                    }
                                                                                    if (!change.pressed) {
                                                                                        change.consume()
                                                                                        releasedEarly = true
                                                                                        return@withTimeoutOrNull true
                                                                                    }
                                                                                    if ((change.position - downLocalPos).getDistance() > slop) {
                                                                                        movedPastSlop = true
                                                                                        return@withTimeoutOrNull true
                                                                                    }
                                                                                }
                                                                                @Suppress("UNREACHABLE_CODE")
                                                                                true
                                                                            }

                                                                            if (releasedEarly) {
                                                                                latestOnToggleSelectLayer(latestLayer.id)
                                                                                return@awaitEachGesture
                                                                            }
                                                                            if (finishedEarly != null || movedPastSlop) {
                                                                                return@awaitEachGesture
                                                                            }

                                                                            val grabbedLayer = latestLayer
                                                                            if (grabbedLayer.isLocked) return@awaitEachGesture

                                                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                                            latestOnSelectLayer(grabbedLayer.id)
                                                                            latestOnBeginLayerDrag()

                                                                            val rowsAtStart = groupLayersIntoRows(latestProject.layers)
                                                                            val startRowIdx = rowsAtStart.indexOfFirst { row ->
                                                                                row.any { it.id == grabbedLayer.id }
                                                                            }.coerceAtLeast(0)

                                                                            val initialStartUs = grabbedLayer.startTimeUs.coerceAtLeast(0L)
                                                                            val durationUs = grabbedLayer.durationUs
                                                                            val startRoot = layerCoords?.localToRoot(downLocalPos) ?: downLocalPos
                                                                            val startScroll = hScroll.value.toFloat()

                                                                            var pendingDropStartUs = initialStartUs
                                                                            var hoveredTargetIdx = startRowIdx
                                                                            var hoveredInsertAsNewRow = false
                                                                            var verticalUnlocked = false
                                                                            var horizontalLocked = false
                                                                            var lastReportedGap: Int? = null
                                                                            var lastSnapUs: Long? = null
                                                                            var snappedSideIsRight = false

                                                                            draggingLayerId = grabbedLayer.id
                                                                            dragInitialStartUs = initialStartUs
                                                                            dragCurrentStartUs = initialStartUs
                                                                            dragStartAnchorRootX = startRoot.x
                                                                            dragStartScrollPx = startScroll
                                                                            dragCurrentFingerRootX = startRoot.x
                                                                            dragSnappedOffsetY = 0f
                                                                            dragInsertGapIndex = null
                                                                            snapGuideTimeUs = null

                                                                            try {
                                                                                while (true) {
                                                                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                                                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                                                    change.consume()
                                                                                    if (!change.pressed) break

                                                                                    val curRoot = layerCoords?.localToRoot(change.position) ?: change.position
                                                                                    dragCurrentFingerRootX = curRoot.x
                                                                                    val totalDxPx = (curRoot.x - startRoot.x) + (hScroll.value - startScroll)
                                                                                    val rawDyPx = curRoot.y - startRoot.y
                                                                                    val secPx = latestPxPerSecPx.coerceAtLeast(0.5f)
                                                                                    val dxUs = ((totalDxPx / secPx) * 1_000_000f).toLong()
                                                                                    val rawStartUs = (initialStartUs + dxUs).coerceAtLeast(0L)

                                                                                    // Magnetic snapping with hysteresis (zero tremor/flicker on clip boundaries)
                                                                                    val enterThresholdUs = ((snapEnterPx / secPx) * 1_000_000f)
                                                                                        .toLong()
                                                                                        .coerceAtLeast(30_000L)
                                                                                    val exitThresholdUs = ((snapExitPx / secPx) * 1_000_000f)
                                                                                        .toLong()
                                                                                        .coerceAtLeast(50_000L)
                                                                                    val candidates = buildList {
                                                                                        add(0L)
                                                                                        add(latestCurrentTimeUs)
                                                                                        latestProject.layers.forEach { other ->
                                                                                            if (other.id != grabbedLayer.id) {
                                                                                                add(other.startTimeUs)
                                                                                                add(other.endTimeUs)
                                                                                            }
                                                                                        }
                                                                                    }
                                                                                    val snappedStartUs: Long
                                                                                    val guideUs: Long?
                                                                                    if (rawStartUs == 0L) {
                                                                                        snappedStartUs = 0L
                                                                                        guideUs = 0L
                                                                                        snappedSideIsRight = false
                                                                                    } else {
                                                                                        val prevLeft = if (!snappedSideIsRight) lastSnapUs else null
                                                                                        val prevRight = if (snappedSideIsRight) lastSnapUs else null
                                                                                        val leftSnap = resolveSnapWithHysteresis(
                                                                                            rawUs = rawStartUs,
                                                                                            candidates = candidates,
                                                                                            currentSnapUs = prevLeft,
                                                                                            enterThresholdUs = enterThresholdUs,
                                                                                            exitThresholdUs = exitThresholdUs
                                                                                        )
                                                                                        val rightSnap = resolveSnapWithHysteresis(
                                                                                            rawUs = rawStartUs + durationUs,
                                                                                            candidates = candidates,
                                                                                            currentSnapUs = prevRight,
                                                                                            enterThresholdUs = enterThresholdUs,
                                                                                            exitThresholdUs = exitThresholdUs
                                                                                        )
                                                                                        when {
                                                                                            leftSnap != null && (rightSnap == null || abs(rawStartUs - leftSnap) <= abs((rawStartUs + durationUs) - rightSnap)) -> {
                                                                                                snappedStartUs = leftSnap.coerceAtLeast(0L)
                                                                                                guideUs = snappedStartUs
                                                                                                snappedSideIsRight = false
                                                                                            }
                                                                                            rightSnap != null -> {
                                                                                                snappedStartUs = (rightSnap - durationUs).coerceAtLeast(0L)
                                                                                                guideUs = rightSnap
                                                                                                snappedSideIsRight = true
                                                                                            }
                                                                                            else -> {
                                                                                                snappedStartUs = rawStartUs
                                                                                                guideUs = null
                                                                                            }
                                                                                        }
                                                                                    }

                                                                                    if (guideUs != lastSnapUs) {
                                                                                        lastSnapUs = guideUs
                                                                                        if (guideUs != null) {
                                                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                                                        }
                                                                                    }

                                                                                    // Grounded discrete lane-locking with horizontal dominance lock & gap hysteresis
                                                                                    val rowsNow = if (isFocusedSingleLayer) {
                                                                                        trackRows
                                                                                    } else {
                                                                                        groupLayersIntoRows(latestProject.layers)
                                                                                    }
                                                                                    val rowCount = rowsNow.size.coerceAtLeast(1)
                                                                                    if (!isFocusedSingleLayer) {
                                                                                        if (!verticalUnlocked && !horizontalLocked && abs(totalDxPx) >= horizontalDominancePx && abs(rawDyPx) < verticalUnlockPx * 0.45f) {
                                                                                            horizontalLocked = true
                                                                                        }
                                                                                        val effectiveUnlockPx = if (horizontalLocked) verticalUnlockPx * 1.35f else verticalUnlockPx
                                                                                        if (!verticalUnlocked && abs(rawDyPx) >= effectiveUnlockPx) {
                                                                                            verticalUnlocked = true
                                                                                        }
                                                                                    }
                                                                                    val nextSnappedOffsetY: Float
                                                                                    val newGapIdx: Int?
                                                                                    if (!verticalUnlocked) {
                                                                                        hoveredTargetIdx = startRowIdx.coerceIn(0, rowCount - 1)
                                                                                        hoveredInsertAsNewRow = false
                                                                                        newGapIdx = null
                                                                                        nextSnappedOffsetY = 0f
                                                                                    } else {
                                                                                        val centerY = startRowIdx * rowStepPx + trackHeightPx / 2f + rawDyPx
                                                                                        val targetRowFloat = (centerY - trackHeightPx / 2f) / rowStepPx
                                                                                        val nearestRow = targetRowFloat.roundToInt().coerceIn(0, rowCount - 1)
                                                                                        val frac = abs(targetRowFloat - nearestRow)
                                                                                        val enterGap = if (hoveredInsertAsNewRow) frac > 0.27f else frac > 0.37f
                                                                                        if (enterGap) {
                                                                                            val matchedGap = (centerY / rowStepPx).roundToInt().coerceIn(0, rowCount)
                                                                                            hoveredTargetIdx = matchedGap
                                                                                            hoveredInsertAsNewRow = true
                                                                                            newGapIdx = matchedGap
                                                                                            nextSnappedOffsetY = ((nearestRow - startRowIdx) * rowStepPx)
                                                                                        } else {
                                                                                            hoveredTargetIdx = nearestRow
                                                                                            hoveredInsertAsNewRow = false
                                                                                            newGapIdx = null
                                                                                            nextSnappedOffsetY = ((nearestRow - startRowIdx) * rowStepPx)
                                                                                        }
                                                                                    }

                                                                                    if (newGapIdx != lastReportedGap) {
                                                                                        lastReportedGap = newGapIdx
                                                                                        if (newGapIdx != null) {
                                                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                                                        }
                                                                                    }

                                                                                    snapGuideTimeUs = guideUs
                                                                                    dragInsertGapIndex = newGapIdx
                                                                                    pendingDropStartUs = snappedStartUs
                                                                                    dragCurrentStartUs = snappedStartUs
                                                                                    dragSnappedOffsetY = nextSnappedOffsetY
                                                                                }
                                                                            } finally {
                                                                                val finalDropStart = (dragCurrentStartUs ?: pendingDropStartUs).coerceAtLeast(0L)
                                                                                latestOnDropLayerOnTrackOrGap(
                                                                                    grabbedLayer.id,
                                                                                    hoveredTargetIdx,
                                                                                    hoveredInsertAsNewRow,
                                                                                    finalDropStart,
                                                                                    null
                                                                                )
                                                                                draggingLayerId = null
                                                                                dragCurrentStartUs = null
                                                                                dragSnappedOffsetY = 0f
                                                                                dragInsertGapIndex = null
                                                                                snapGuideTimeUs = null
                                                                                latestOnEndLayerDrag()
                                                                            }
                                                                        }
                                                                    }
                                                                    .testTag("timeline_layer_${layer.id}")
                                                            ) {
                                                                val contentStartPad = if (showHandles) handleVisualW + 6.dp else 8.dp
                                                                val contentEndPad = if (showHandles) handleVisualW + 6.dp else 8.dp

                                                                when {
                                                                    isAudio -> TimelineAudioClipContent(
                                                                        layer = layer,
                                                                        waveColor = palette.audioWave,
                                                                        labelColor = palette.timelineTimerCurrent,
                                                                        widthDp = widthDp,
                                                                        startPad = contentStartPad,
                                                                        endPad = contentEndPad,
                                                                        modifier = Modifier.fillMaxSize()
                                                                    )
                                                                    isVideo -> TimelineVideoFilmstrip(
                                                                        layer = layer,
                                                                        widthDp = widthDp,
                                                                        modifier = Modifier.fillMaxSize()
                                                                    )
                                                                    isImage -> TimelinePanoramicImageStrip(
                                                                        layer = layer,
                                                                        modifier = Modifier.fillMaxSize()
                                                                    )
                                                                    isText -> {
                                                                        val displayText = layer.textStyle?.text
                                                                            ?.takeIf { it.isNotBlank() }
                                                                            ?: layer.name
                                                                        Text(
                                                                            text = displayText,
                                                                            color = palette.timelineTimerCurrent,
                                                                            fontFamily = InterFont,
                                                                            fontWeight = FontWeight.SemiBold,
                                                                            fontSize = 11.5.sp,
                                                                            maxLines = 1,
                                                                            overflow = TextOverflow.Ellipsis,
                                                                            modifier = Modifier
                                                                                .align(Alignment.CenterStart)
                                                                                .padding(start = contentStartPad, end = contentEndPad)
                                                                        )
                                                                    }
                                                                }

                                                                if (layer.isLocked || layer.isHidden) {
                                                                    Row(
                                                                        modifier = Modifier
                                                                            .align(Alignment.TopEnd)
                                                                            .padding(top = 3.dp, end = contentEndPad)
                                                                            .clip(RoundedCornerShape(4.dp))
                                                                            .background(Color.Black.copy(alpha = 0.56f))
                                                                            .padding(horizontal = 3.dp, vertical = 2.dp),
                                                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                                                        verticalAlignment = Alignment.CenterVertically
                                                                    ) {
                                                                        if (layer.isLocked) {
                                                                            Icon(AppIcons.Common.lock, null, tint = Color.White, modifier = Modifier.size(9.dp))
                                                                        }
                                                                        if (layer.isHidden) {
                                                                            Icon(AppIcons.Common.hidden, null, tint = Color.White, modifier = Modifier.size(9.dp))
                                                                        }
                                                                    }
                                                                }

                                                                if ((isSelected && widthDp >= 94.dp) || (isTrimmingThis && widthDp >= 62.dp)) {
                                                                    TimelineClipDurationBadge(
                                                                        durationUs = effectiveDurationUs,
                                                                        modifier = Modifier
                                                                            .align(Alignment.CenterEnd)
                                                                            .padding(end = if (showHandles) handleVisualW + 4.dp else 5.dp)
                                                                    )
                                                                }

                                                                // Crisp pure-white rounded trim caps with dark vertical grip notch
                                                                if (showHandles) {
                                                                    var leftHandleCoords by remember(layer.id) { mutableStateOf<LayoutCoordinates?>(null) }
                                                                    var rightHandleCoords by remember(layer.id) { mutableStateOf<LayoutCoordinates?>(null) }

                                                                    // Left Trim Handle
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .align(Alignment.CenterStart)
                                                                            .width(handleTouchW)
                                                                            .fillMaxHeight()
                                                                            .zIndex(8f)
                                                                            .onGloballyPositioned { leftHandleCoords = it }
                                                                            .pointerInput(layer.id) {
                                                                                awaitEachGesture {
                                                                                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                                                                    if (down.isConsumed || draggingKfId != null || draggingLayerId != null || activeTrimLayerId != null) return@awaitEachGesture
                                                                                    val curLayer = latestLayer
                                                                                    if (curLayer.isLocked) return@awaitEachGesture
                                                                                    down.consume()

                                                                                    val fixedEndUs = curLayer.endTimeUs
                                                                                    val initStartUs = curLayer.startTimeUs.coerceAtLeast(0L)
                                                                                    val startRootX = leftHandleCoords?.localToRoot(down.position)?.x ?: down.position.x
                                                                                    val startScroll = hScroll.value.toFloat()

                                                                                    activeTrimLayerId = curLayer.id
                                                                                    activeTrimIsLeft = true
                                                                                    trimFixedEdgeUs = fixedEndUs
                                                                                    trimInitialEdgeUs = initStartUs
                                                                                    trimStartAnchorRootX = startRootX
                                                                                    trimStartScrollPx = startScroll
                                                                                    trimCurrentFingerRootX = startRootX
                                                                                    activeTrimStartUs = initStartUs
                                                                                    activeTrimDurationUs = curLayer.durationUs
                                                                                    snapGuideTimeUs = initStartUs
                                                                                    latestOnBeginLayerDrag()

                                                                                    var nextStart = initStartUs
                                                                                    var lastSnapUs: Long? = null
                                                                                    try {
                                                                                        while (true) {
                                                                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                                                                            if (event.changes.count { it.pressed } >= 2) break
                                                                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                                                            change.consume()
                                                                                            if (!change.pressed) break

                                                                                            val curRootX = leftHandleCoords?.localToRoot(change.position)?.x ?: change.position.x
                                                                                            trimCurrentFingerRootX = curRootX
                                                                                            val secPx = latestPxPerSecPx.coerceAtLeast(0.5f)
                                                                                            val totalDxPx = (curRootX - startRootX) + (hScroll.value - startScroll)
                                                                                            val maxLeftStartUs = (fixedEndUs - MIN_LAYER_DURATION_US).coerceAtLeast(0L)
                                                                                            val rawStart = (initStartUs + (totalDxPx / secPx) * 1_000_000f)
                                                                                                .toLong()
                                                                                                .coerceIn(0L, maxLeftStartUs)

                                                                                            val enterThresholdUs = ((snapEnterPx / secPx) * 1_000_000f).toLong().coerceAtLeast(30_000L)
                                                                                            val exitThresholdUs = ((snapExitPx / secPx) * 1_000_000f).toLong().coerceAtLeast(50_000L)
                                                                                            val candidates = buildList {
                                                                                                add(0L)
                                                                                                add(latestCurrentTimeUs)
                                                                                                latestProject.layers.forEach { other ->
                                                                                                    if (other.id != curLayer.id) {
                                                                                                        add(other.startTimeUs)
                                                                                                        add(other.endTimeUs)
                                                                                                    }
                                                                                                }
                                                                                            }
                                                                                            val snapped = resolveSnapWithHysteresis(
                                                                                                rawUs = rawStart,
                                                                                                candidates = candidates,
                                                                                                currentSnapUs = lastSnapUs,
                                                                                                enterThresholdUs = enterThresholdUs,
                                                                                                exitThresholdUs = exitThresholdUs
                                                                                            )
                                                                                            nextStart = if (snapped != null && snapped in 0L..maxLeftStartUs) {
                                                                                                if (snapped != lastSnapUs) {
                                                                                                    lastSnapUs = snapped
                                                                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                                                                }
                                                                                                snapped
                                                                                            } else {
                                                                                                lastSnapUs = null
                                                                                                rawStart
                                                                                            }
                                                                                            snapGuideTimeUs = nextStart
                                                                                            activeTrimStartUs = nextStart
                                                                                            activeTrimDurationUs = (fixedEndUs - nextStart).coerceAtLeast(0L)
                                                                                        }
                                                                                    } finally {
                                                                                        val maxLeftStartUs = (fixedEndUs - MIN_LAYER_DURATION_US).coerceAtLeast(0L)
                                                                                        val finalStart = activeTrimStartUs.coerceIn(0L, maxLeftStartUs)
                                                                                        latestOnSetLayerRange(curLayer.id, finalStart, (fixedEndUs - finalStart).coerceAtLeast(MIN_LAYER_DURATION_US.coerceAtMost(fixedEndUs)))
                                                                                        activeTrimLayerId = null
                                                                                        snapGuideTimeUs = null
                                                                                        latestOnEndLayerDrag()
                                                                                    }
                                                                                }
                                                                            }
                                                                            .testTag("trim_left_${layer.id}"),
                                                                        contentAlignment = Alignment.CenterStart
                                                                    ) {
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .width(handleVisualW)
                                                                                .fillMaxHeight()
                                                                                .clip(
                                                                                    RoundedCornerShape(
                                                                                        topStart = CLIP_CORNER_RADIUS_DP,
                                                                                        bottomStart = CLIP_CORNER_RADIUS_DP
                                                                                    )
                                                                                )
                                                                                .background(palette.timelineSelection),
                                                                            contentAlignment = Alignment.Center
                                                                        ) {
                                                                            Box(
                                                                                modifier = Modifier
                                                                                    .width(2.dp)
                                                                                    .height(16.dp)
                                                                                    .clip(RoundedCornerShape(1.dp))
                                                                                    .background(palette.timelineHandleNotch)
                                                                            )
                                                                        }
                                                                    }

                                                                    // Right Trim Handle
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .align(Alignment.CenterEnd)
                                                                            .width(handleTouchW)
                                                                            .fillMaxHeight()
                                                                            .zIndex(8f)
                                                                            .onGloballyPositioned { rightHandleCoords = it }
                                                                            .pointerInput(layer.id) {
                                                                                awaitEachGesture {
                                                                                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                                                                    if (down.isConsumed || draggingKfId != null || draggingLayerId != null || activeTrimLayerId != null) return@awaitEachGesture
                                                                                    val curLayer = latestLayer
                                                                                    if (curLayer.isLocked) return@awaitEachGesture
                                                                                    down.consume()

                                                                                    val fixedStartUs = curLayer.startTimeUs.coerceAtLeast(0L)
                                                                                    val initEndUs = curLayer.endTimeUs
                                                                                    val startRootX = rightHandleCoords?.localToRoot(down.position)?.x ?: down.position.x
                                                                                    val startScroll = hScroll.value.toFloat()

                                                                                    activeTrimLayerId = curLayer.id
                                                                                    activeTrimIsLeft = false
                                                                                    trimFixedEdgeUs = fixedStartUs
                                                                                    trimInitialEdgeUs = initEndUs
                                                                                    trimStartAnchorRootX = startRootX
                                                                                    trimStartScrollPx = startScroll
                                                                                    trimCurrentFingerRootX = startRootX
                                                                                    activeTrimStartUs = fixedStartUs
                                                                                    activeTrimDurationUs = curLayer.durationUs
                                                                                    snapGuideTimeUs = initEndUs
                                                                                    latestOnBeginLayerDrag()

                                                                                    var nextDur = curLayer.durationUs
                                                                                    var lastSnapUs: Long? = null
                                                                                    try {
                                                                                        while (true) {
                                                                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                                                                            if (event.changes.count { it.pressed } >= 2) break
                                                                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                                                            change.consume()
                                                                                            if (!change.pressed) break

                                                                                            val curRootX = rightHandleCoords?.localToRoot(change.position)?.x ?: change.position.x
                                                                                            trimCurrentFingerRootX = curRootX
                                                                                            val secPx = latestPxPerSecPx.coerceAtLeast(0.5f)
                                                                                            val totalDxPx = (curRootX - startRootX) + (hScroll.value - startScroll)
                                                                                            val minEndUs = fixedStartUs + MIN_LAYER_DURATION_US
                                                                                            val rawEnd = (initEndUs + (totalDxPx / secPx) * 1_000_000f)
                                                                                                .toLong()
                                                                                                .coerceAtLeast(minEndUs)

                                                                                            val enterThresholdUs = ((snapEnterPx / secPx) * 1_000_000f).toLong().coerceAtLeast(30_000L)
                                                                                            val exitThresholdUs = ((snapExitPx / secPx) * 1_000_000f).toLong().coerceAtLeast(50_000L)
                                                                                            val candidates = buildList {
                                                                                                add(latestCurrentTimeUs)
                                                                                                latestProject.layers.forEach { other ->
                                                                                                    if (other.id != curLayer.id) {
                                                                                                        add(other.startTimeUs)
                                                                                                        add(other.endTimeUs)
                                                                                                    }
                                                                                                }
                                                                                            }
                                                                                            val snapped = resolveSnapWithHysteresis(
                                                                                                rawUs = rawEnd,
                                                                                                candidates = candidates,
                                                                                                currentSnapUs = lastSnapUs,
                                                                                                enterThresholdUs = enterThresholdUs,
                                                                                                exitThresholdUs = exitThresholdUs
                                                                                            )
                                                                                            val finalEnd = if (snapped != null && snapped >= minEndUs) {
                                                                                                if (snapped != lastSnapUs) {
                                                                                                    lastSnapUs = snapped
                                                                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                                                                }
                                                                                                snapped
                                                                                            } else {
                                                                                                lastSnapUs = null
                                                                                                rawEnd
                                                                                            }
                                                                                            snapGuideTimeUs = finalEnd
                                                                                            nextDur = finalEnd - fixedStartUs
                                                                                            activeTrimStartUs = fixedStartUs
                                                                                            activeTrimDurationUs = nextDur
                                                                                        }
                                                                                    } finally {
                                                                                        val finalDur = activeTrimDurationUs.coerceAtLeast(MIN_LAYER_DURATION_US)
                                                                                        latestOnSetLayerRange(curLayer.id, fixedStartUs, finalDur)
                                                                                        activeTrimLayerId = null
                                                                                        snapGuideTimeUs = null
                                                                                        latestOnEndLayerDrag()
                                                                                    }
                                                                                }
                                                                            }
                                                                            .testTag("trim_right_${layer.id}"),
                                                                        contentAlignment = Alignment.CenterEnd
                                                                    ) {
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .width(handleVisualW)
                                                                                .fillMaxHeight()
                                                                                .clip(
                                                                                    RoundedCornerShape(
                                                                                        topEnd = CLIP_CORNER_RADIUS_DP,
                                                                                        bottomEnd = CLIP_CORNER_RADIUS_DP
                                                                                    )
                                                                                )
                                                                                .background(palette.timelineSelection),
                                                                            contentAlignment = Alignment.Center
                                                                        ) {
                                                                            Box(
                                                                                modifier = Modifier
                                                                                    .width(2.dp)
                                                                                    .height(16.dp)
                                                                                    .clip(RoundedCornerShape(1.dp))
                                                                                    .background(palette.timelineHandleNotch)
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }

                                                            // Keyframe vertical diamond markers (strictly welded to clip during drag/trim/zoom)
                                                            val kfTouchToleranceUs = TimelineTrackingService.playheadTouchToleranceUs(pxPerSec)
                                                            val markerHitWidth = 36.dp
                                                            val liveClipDragDeltaUs = if (isDraggingThis) (effectiveStartUs - layer.startTimeUs) else 0L
                                                            val clipEndUs = effectiveStartUs + effectiveDurationUs
                                                            keyframes.forEach { kf ->
                                                                key(kf.id) {
                                                                    val isDraggingThisKf = draggingKfId == kf.id && draggingKfLayerId == layer.id
                                                                    val dragTimeUs = draggingKfTimeUs
                                                                    val displayTimestampUs = if (isDraggingThisKf && dragTimeUs != null) {
                                                                        dragTimeUs
                                                                    } else {
                                                                        (kf.timestampUs + liveClipDragDeltaUs).coerceAtLeast(0L)
                                                                    }
                                                                    val isInsideClip = isDraggingThisKf || (displayTimestampUs >= effectiveStartUs - 2_000L && displayTimestampUs <= clipEndUs + 2_000L)
                                                                    if (isInsideClip) {
                                                                        val relUs = (displayTimestampUs - effectiveStartUs).coerceIn(0L, effectiveDurationUs.coerceAtLeast(0L))
                                                                        val kfOffsetDp = ((relUs / 1_000_000f) * pxPerSec).dp
                                                                        val isActiveAtPlayhead = abs(displayTimestampUs - currentTimeUs) <= kfTouchToleranceUs
                                                                        val kfW = if (isActiveAtPlayhead) TimelineTrackingService.KEYFRAME_ACTIVE_WIDTH_DP.dp else TimelineTrackingService.KEYFRAME_INACTIVE_WIDTH_DP.dp
                                                                        val kfH = if (isActiveAtPlayhead) TimelineTrackingService.KEYFRAME_ACTIVE_HEIGHT_DP.dp else TimelineTrackingService.KEYFRAME_INACTIVE_HEIGHT_DP.dp
                                                                        val latestKf by rememberUpdatedState(kf)
                                                                        var markerCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

                                                                        Box(
                                                                            modifier = Modifier
                                                                                .align(Alignment.CenterStart)
                                                                                .offset(x = kfOffsetDp - (markerHitWidth / 2f))
                                                                                .width(markerHitWidth)
                                                                                .height(trackHeight)
                                                                                .zIndex(if (isDraggingThisKf) 16f else if (isActiveAtPlayhead) 14f else 10f)
                                                                                .onGloballyPositioned { markerCoords = it }
                                                                                .pointerInput(layer.id, kf.id) {
                                                                                    awaitEachGesture {
                                                                                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                                                                        val curLayer = latestLayer
                                                                                        if (down.isConsumed || curLayer.isLocked || activeTrimLayerId != null || draggingLayerId != null) {
                                                                                            return@awaitEachGesture
                                                                                        }
                                                                                        val slop = viewConfiguration.touchSlop
                                                                                        val downPos = down.position
                                                                                        var cancelledEarly = false
                                                                                        val kfHoldMs = (latestTouchResponseMs.toLong() - 20L).coerceIn(90L, 260L)
                                                                                        val finishedEarly = withTimeoutOrNull(kfHoldMs) {
                                                                                            while (true) {
                                                                                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                                                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                                                                    ?: return@withTimeoutOrNull true
                                                                                                if (change.isConsumed || !change.pressed || (change.position - downPos).getDistance() > slop) {
                                                                                                    cancelledEarly = true
                                                                                                    return@withTimeoutOrNull true
                                                                                                }
                                                                                            }
                                                                                            @Suppress("UNREACHABLE_CODE")
                                                                                            true
                                                                                        }
                                                                                        if (finishedEarly != null || cancelledEarly) return@awaitEachGesture

                                                                                        down.consume()
                                                                                        val grabbedKf = latestKf
                                                                                        val initTimeUs = grabbedKf.timestampUs
                                                                                        val startRootX = markerCoords?.localToRoot(downPos)?.x ?: downPos.x
                                                                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                                                        draggingKfLayerId = curLayer.id
                                                                                        draggingKfId = grabbedKf.id
                                                                                        draggingKfTimeUs = initTimeUs
                                                                                        latestOnBeginKeyframeDrag()
                                                                                        try {
                                                                                            while (true) {
                                                                                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                                                                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                                                                event.changes.forEach { it.consume() }
                                                                                                if (!change.pressed) break
                                                                                                val curRootX = markerCoords?.localToRoot(change.position)?.x ?: change.position.x
                                                                                                val deltaUs = (((curRootX - startRootX) / latestPxPerSecPx) * 1_000_000f).toLong()
                                                                                                val clamped = (initTimeUs + deltaUs).coerceIn(curLayer.startTimeUs, curLayer.endTimeUs)
                                                                                                draggingKfTimeUs = clamped
                                                                                                latestOnMoveKeyframe(curLayer.id, grabbedKf.id, clamped)
                                                                                            }
                                                                                        } finally {
                                                                                            draggingKfLayerId = null
                                                                                            draggingKfId = null
                                                                                            draggingKfTimeUs = null
                                                                                            latestOnEndKeyframeDrag()
                                                                                        }
                                                                                    }
                                                                                }
                                                                                .testTag("keyframe_marker_${layer.id}_${kf.id}"),
                                                                            contentAlignment = Alignment.Center
                                                                        ) {
                                                                            KeyframeDiamondMarker(
                                                                                isActive = isActiveAtPlayhead,
                                                                                modifier = Modifier.size(width = kfW, height = kfH)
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
                                    }
                                }

                                // Steady, solid white vertical snap guide line (NO blinking!)
                                snapGuideTimeUs?.let { guideUs ->
                                    val guideX = ((guideUs / 1_000_000f) * latestPxPerSec).dp
                                    Box(
                                        modifier = Modifier
                                            .offset(x = guideX - 0.75.dp)
                                            .width(1.5.dp)
                                            .fillMaxHeight()
                                            .zIndex(15f)
                                            .background(palette.timelinePlayhead)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Left side in normal edit mode is completely empty pure black (no eye/hide, no volume, no top-left timer).
        // Option Panel mode (focused single layer) retains [ ✕  ✓ ] controls.
        val railScrollOffsetDp = if (isFocusedSingleLayer) 0.dp else with(density) { vScroll.value.toDp() }
        if (isFocusedSingleLayer) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset(y = rulerToTracksGap)
                    .height(trackHeight)
                    .zIndex(26f)
                    .background(palette.timelineBg.copy(alpha = 0.92f))
                    .padding(start = 6.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start
            ) {
                // Close / Cancel without saving (keeps unsaved draft for next open)
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(width = 36.dp, height = trackHeight)
                        .clickable {
                            latestOnPausePlayback()
                            onCancelOptionPanel()
                        }
                        .testTag("option_panel_cancel_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = AppIcons.Common.close,
                        contentDescription = "Close without saving",
                        tint = palette.timelineTimerCurrent,
                        modifier = Modifier.size(22.dp)
                    )
                }

                // Apply / Save draft settings onto layer
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(width = 36.dp, height = trackHeight)
                        .clickable {
                            latestOnPausePlayback()
                            onApplyOptionPanel()
                        }
                        .testTag("option_panel_apply_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = AppIcons.Common.check,
                        contentDescription = "Apply changes",
                        tint = palette.timelineSelection,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        } else {
            val (curMain, curFrames) = formatFrameTimeUs(currentTimeUs, fps = 30)
            val (totMain, totFrames) = formatFrameTimeUs(endingUs, fps = 30)

            // Inline center current timestamp pinned right ON the ruler row above the vertical playhead line
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .height(rulerHeight)
                    .background(
                        Brush.horizontalGradient(
                            0.0f to Color.Transparent,
                            0.18f to palette.timelineBg,
                            0.82f to palette.timelineBg,
                            1.0f to Color.Transparent
                        )
                    )
                    .padding(horizontal = 24.dp)
                    .zIndex(26f)
                    .testTag("timeline_duration_readout"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = palette.timelineTimerCurrent,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.5.sp
                            )
                        ) {
                            append(curMain)
                        }
                        append(" ")
                        withStyle(
                            SpanStyle(
                                color = palette.timelineTimerTotal,
                                fontWeight = FontWeight.Medium,
                                fontSize = 10.sp
                            )
                        ) {
                            append(curFrames)
                        }
                    },
                    fontFamily = InterFont,
                    maxLines = 1,
                    softWrap = false,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
            }

            // Pinned total duration at far right of the ruler row with black fade mask
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .height(rulerHeight)
                    .background(
                        Brush.horizontalGradient(
                            0.0f to Color.Transparent,
                            0.28f to palette.timelineBg,
                            1.0f to palette.timelineBg
                        )
                    )
                    .padding(start = 26.dp, end = 14.dp)
                    .zIndex(25f),
                contentAlignment = Alignment.CenterEnd
            ) {
                Text(
                    text = buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = palette.timelineTimerCurrent.copy(alpha = 0.85f),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 11.5.sp
                            )
                        ) {
                            append(totMain)
                        }
                        append(" ")
                        withStyle(
                            SpanStyle(
                                color = palette.timelineTimerTotal,
                                fontWeight = FontWeight.Normal,
                                fontSize = 9.5.sp
                            )
                        ) {
                            append(totFrames)
                        }
                    },
                    fontFamily = InterFont,
                    maxLines = 1,
                    softWrap = false,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
            }
        }

        // FIXED CENTER PLAYHEAD (CTI) — stays locked dead-center while tracks glide underneath;
        // subtly thickens when magnetically aligned onto a cut, keyframe, 0:00, or end.
        val isPlayheadOnSnapTarget = remember(currentTimeUs, playheadSnapTargets, isEdgeOverscrolling) {
            isEdgeOverscrolling || playheadSnapTargets.any { abs(it - currentTimeUs) <= 18_000L }
        }
        val playheadWidth by animateDpAsState(
            targetValue = if (isPlayheadOnSnapTarget) 2.4.dp else PLAYHEAD_LINE_WIDTH_DP,
            animationSpec = tween(durationMillis = 90, easing = FastOutSlowInEasing),
            label = "playhead_snap_width"
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = if (isFocusedSingleLayer) 0.dp else rulerHeight - 1.dp)
                .width(playheadWidth)
                .fillMaxHeight()
                .zIndex(22f)
                .clip(RoundedCornerShape(topStart = 1.25.dp, topEnd = 1.25.dp))
                .background(palette.timelinePlayhead)
                .testTag("fixed_center_playhead")
        )

        // ACTIVE RED KEYFRAME PLAYHEAD OVERLAY (non-interactive)
        val overlayTouchToleranceUs = TimelineTrackingService.playheadTouchToleranceUs(pxPerSec)
        val overlayScrollOffsetDp = with(density) { vScroll.value.toDp() }
        val activeDiamondW = TimelineTrackingService.KEYFRAME_ACTIVE_WIDTH_DP.dp
        val activeDiamondH = TimelineTrackingService.KEYFRAME_ACTIVE_HEIGHT_DP.dp
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .width(76.dp)
                .fillMaxHeight()
                .padding(top = rulerHeight + rulerToTracksGap)
                .zIndex(23f)
                .clipToBounds()
        ) {
            trackRows.forEachIndexed { rowIndex, rowClips ->
                val baseRowY = (rowStepDp * rowIndex) - overlayScrollOffsetDp
                rowClips.forEach { layer ->
                    val isDraggingClip = draggingLayerId == layer.id
                    val isTrimmingClip = activeTrimLayerId == layer.id
                    val effStartUs = when {
                        isDraggingClip -> (dragCurrentStartUs ?: layer.startTimeUs).coerceAtLeast(0L)
                        isTrimmingClip -> activeTrimStartUs.coerceAtLeast(0L)
                        else -> layer.startTimeUs.coerceAtLeast(0L)
                    }
                    val effDurUs = if (isTrimmingClip) activeTrimDurationUs else layer.durationUs
                    val clipDragDeltaUs = if (isDraggingClip) (effStartUs - layer.startTimeUs) else 0L
                    val rowY = if (isDraggingClip) baseRowY + with(density) { dragSnappedOffsetY.toDp() } else baseRowY
                    val kfs = project.keyframeTracks[layer.id]?.keyframes.orEmpty()
                    kfs.forEach { activeKf ->
                        val isDraggingActive = draggingKfId == activeKf.id && draggingKfLayerId == layer.id
                        val activeDragTimeUs = draggingKfTimeUs
                        val activeTimestampUs = if (isDraggingActive && activeDragTimeUs != null) {
                            activeDragTimeUs
                        } else {
                            (activeKf.timestampUs + clipDragDeltaUs).coerceAtLeast(0L)
                        }
                        val isInsideClip = isDraggingActive || (activeTimestampUs >= effStartUs - 2_000L && activeTimestampUs <= effStartUs + effDurUs + 2_000L)
                        if (isInsideClip && abs(activeTimestampUs - currentTimeUs) <= overlayTouchToleranceUs) {
                            val activeOffsetXDp = (((activeTimestampUs - currentTimeUs) / 1_000_000f) * pxPerSec).dp
                            KeyframeDiamondMarker(
                                isActive = true,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .offset(x = activeOffsetXDp, y = rowY + (trackHeight - activeDiamondH) / 2f)
                                    .size(width = activeDiamondW, height = activeDiamondH)
                            )
                        }
                    }
                }
            }
        }

        // FIXED FLOATING KEYFRAME + CURVE GRAPH PILL — anchored stationary right beside the selected layer row
        val activeSelectedLayerId = if (isFocusedSingleLayer) {
            selectedLayerId ?: trackRows.firstOrNull()?.firstOrNull()?.id
        } else {
            selectedLayerId
        }
        val selectedRowIdx = if (activeSelectedLayerId != null) {
            trackRows.indexOfFirst { row -> row.any { it.id == activeSelectedLayerId } }
        } else -1

        if (selectedRowIdx >= 0 && activeSelectedLayerId != null) {
            val selectedKfTrack = project.keyframeTracks[activeSelectedLayerId]
            val isAtExistingKf = TimelineTrackingService.findKeyframeAt(
                selectedKfTrack,
                currentTimeUs,
                overlayTouchToleranceUs
            ) != null
            val floatingRowY = rulerHeight + rulerToTracksGap + (rowStepDp * selectedRowIdx) - railScrollOffsetDp
            val pillHeight = trackHeight

            if (floatingRowY >= rulerHeight - 2.dp && floatingRowY <= maxHeight) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(y = floatingRowY)
                        .height(pillHeight)
                        .zIndex(26f)
                        .background(palette.timelineBg.copy(alpha = 0.88f))
                        .padding(start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End
                ) {
                    // Floating Add / Remove Keyframe Diamond
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(width = 32.dp, height = pillHeight)
                            .clickable {
                                latestOnPausePlayback()
                                onAddOrRemoveKeyframe()
                            }
                            .testTag("floating_keyframe_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        KeyframePlusGlyph(
                            color = palette.timelineTimerCurrent,
                            isRemoveMode = isAtExistingKf,
                            modifier = if (isAtExistingKf) {
                                Modifier.size(width = 21.dp, height = 21.dp)
                            } else {
                                Modifier.size(width = 19.dp, height = 21.dp)
                            }
                        )
                    }

                    // Floating Keyframe Curve / Graph Easing toggle
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(width = 32.dp, height = pillHeight)
                            .clickable {
                                latestOnPausePlayback()
                                onOpenCurveGraph()
                            }
                            .testTag("floating_curve_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        CurveGraphGlyph(
                            color = if (isCurveGraphActive) palette.timelineSelection else palette.timelineTimerCurrent,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }
        }

        // Trailing circular blue "+" add-media button pinned at right edge of the primary track (matching reference video)
        if (!isFocusedSingleLayer && selectedRowIdx != 0) {
            val addBtnRowY = rulerHeight + rulerToTracksGap - railScrollOffsetDp
            if (addBtnRowY >= rulerHeight - 4.dp && addBtnRowY <= maxHeight) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(y = addBtnRowY + (trackHeight - 48.dp) / 2f)
                        .padding(end = 4.dp)
                        .size(48.dp)
                        .zIndex(27f)
                        .clip(CircleShape)
                        .clickable {
                            latestOnPausePlayback()
                            onThumbnailClick()
                        }
                        .testTag("timeline_add_media_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(palette.accentBlue)
                            .border(1.5.dp, Color.Black.copy(alpha = 0.25f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = AppIcons.Common.add,
                            contentDescription = "Add media clip",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Groups clips sharing the same trackIndex onto the SAME visual row (so split clips stay side-by-side).
 * Rows are ordered top (highest trackIndex / front layer) to bottom (lowest trackIndex / back layer).
 */
private fun groupLayersIntoRows(layers: List<EditorLayer>): List<List<EditorLayer>> {
    if (layers.isEmpty()) return emptyList()
    return layers
        .groupBy { it.trackIndex }
        .entries
        .sortedByDescending { it.key }
        .map { entry -> entry.value.sortedBy { it.startTimeUs } }
}

private fun resolveSnapWithHysteresis(
    rawUs: Long,
    candidates: List<Long>,
    currentSnapUs: Long?,
    enterThresholdUs: Long,
    exitThresholdUs: Long
): Long? {
    if (currentSnapUs != null && abs(rawUs - currentSnapUs) <= exitThresholdUs) {
        return currentSnapUs
    }
    var best: Long? = null
    var bestDist = enterThresholdUs
    for (candidate in candidates) {
        val dist = abs(rawUs - candidate)
        if (dist <= bestDist) {
            bestDist = dist
            best = candidate
        }
    }
    return best
}

/**
 * Silky glass-like horizontal momentum physics modeled after CapCut / Instagram Edits
 * fixed-playhead timeline scrubbing.
 */
private class ControlledTimelineFlingBehavior(
    private val speedScale: Float,
    private val maxVelocityPxPerSec: Float
) : FlingBehavior {
    private val frictionMultiplier = (0.98f / speedScale.coerceIn(0.5f, 1.8f)).coerceIn(0.62f, 1.95f)
    private val decaySpec = exponentialDecay<Float>(frictionMultiplier = frictionMultiplier)

    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        val scaledVelocity = (initialVelocity * speedScale)
            .coerceIn(-maxVelocityPxPerSec, maxVelocityPxPerSec)
        if (abs(scaledVelocity) < 42f) return 0f

        var velocityLeft = scaledVelocity
        var lastValue = 0f
        androidx.compose.animation.core.AnimationState(
            initialValue = 0f,
            initialVelocity = scaledVelocity
        ).animateDecay(decaySpec) {
            val delta = value - lastValue
            val consumed = scrollBy(delta)
            lastValue = value
            velocityLeft = this.velocity
            if (abs(delta - consumed) > 0.5f) {
                cancelAnimation()
            }
        }
        return velocityLeft
    }
}
