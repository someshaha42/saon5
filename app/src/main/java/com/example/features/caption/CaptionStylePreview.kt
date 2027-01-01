package com.example.features.caption

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.features.panels.tools.UnifiedColorButton
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import java.util.Locale

/**
 * Strict single-row caption preview card with optional motion presets driven by [CaptionAnimationEngine].
 *
 * - Highlight is locked strictly to WORD level in the backend (background-only via drawBehind).
 * - Never displays punctuation, symbols, or emojis.
 * - Uses the selected custom font or falls back cleanly to System Font preserving weight/slant.
 * - Renders Text Color (solid or gradient), Shadow + Outer Glow, and Stroke (solid or gradient).
 */
@Composable
fun CaptionStylePreviewCard(
    segments: List<CaptionSegment>,
    styleSettings: CaptionStyleSettings,
    selectedFont: ImportedCaptionFont? = null,
    onUpdateStyleSettings: ((CaptionStyleSettings) -> CaptionStyleSettings) -> Unit,
    onStageMetricsChanged: (CaptionPreviewStageMetrics) -> Unit = {},
    modifier: Modifier = Modifier,
    isSample: Boolean = false
) {
    val palette = LocalS5Palette.current
    val density = LocalDensity.current
    val timeline = remember(segments, isSample) {
        CaptionTimingEngine.buildTimeline(segments, isSampleOverride = isSample)
    }
    val allSampleText = remember(timeline.sentences) {
        timeline.sentences.joinToString(" ") { it.text }
    }
    val resolvedFont = remember(selectedFont, allSampleText) {
        CaptionFontManager.resolveCaptionFont(selectedFont, allSampleText)
    }

    var isPlaying by remember(timeline) { mutableStateOf(true) }
    var currentMs by remember(timeline) { mutableLongStateOf(0L) }
    var isScrubbing by remember { mutableStateOf(false) }

    LaunchedEffect(isPlaying, isScrubbing, timeline) {
        if (!isPlaying || isScrubbing) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val deltaMs = ((now - lastFrameNanos) / 1_000_000L).coerceIn(0L, 100L)
            lastFrameNanos = now
            val next = currentMs + deltaMs
            currentMs = if (next >= timeline.totalDurationMs) 0L else next
        }
    }

    val frame = remember(timeline, currentMs) {
        CaptionTimingEngine.resolveFrame(timeline, currentMs)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header: Color picker for preview background (same style as Color tab) + Sample/Live badge
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            UnifiedColorButton(
                colorArgb = styleSettings.previewBackgroundColorArgb,
                onColorChange = { argb ->
                    onUpdateStyleSettings { it.copy(previewBackgroundColorArgb = argb) }
                },
                label = stringResource(R.string.caption_paint_mode_color),
                testTag = "caption_preview_bg_color_button",
                modifier = Modifier.weight(1f)
            )

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (timeline.isSample) palette.cardRecessed else palette.successGreenSurface
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Text(
                    text = stringResource(
                        if (timeline.isSample) R.string.caption_preview_sample_badge
                        else R.string.caption_preview_live_badge
                    ),
                    color = if (timeline.isSample) palette.textSecondary else palette.successGreen,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    maxLines = 1
                )
            }
        }

        // Fixed single-row cinema stage — NEVER wraps onto a second line or clips highlight edges
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(94.dp)
                .onSizeChanged { size ->
                    if (size.width > 0 && size.height > 0) {
                        onStageMetricsChanged(
                            CaptionPreviewStageMetrics(
                                widthPx = size.width,
                                heightPx = size.height,
                                density = density.density,
                                fontScale = density.fontScale
                            )
                        )
                    }
                }
                .clip(RoundedCornerShape(12.dp))
                .background(Color(styleSettings.previewBackgroundColorArgb.toInt()))
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .testTag("caption_preview_stage"),
            contentAlignment = Alignment.Center
        ) {
            SingleRowCaption(
                timeline = timeline,
                frame = frame,
                currentMs = currentMs,
                styleSettings = styleSettings,
                resolvedFont = resolvedFont
            )
        }

        // Playback controls & scrubber
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(
                onClick = { isPlaying = !isPlaying },
                modifier = Modifier.testTag("caption_preview_play_pause")
            ) {
                Icon(
                    imageVector = if (isPlaying) AppIcons.Editor.pause else AppIcons.Editor.play,
                    contentDescription = stringResource(
                        if (isPlaying) R.string.cd_caption_preview_pause
                        else R.string.cd_caption_preview_play
                    ),
                    tint = palette.accentBlue,
                    modifier = Modifier.size(22.dp)
                )
            }

            IconButton(
                onClick = {
                    currentMs = 0L
                    isPlaying = true
                },
                modifier = Modifier.testTag("caption_preview_restart")
            ) {
                Icon(
                    imageVector = AppIcons.Common.reset,
                    contentDescription = stringResource(R.string.cd_caption_preview_restart),
                    tint = palette.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Slider(
                value = if (timeline.totalDurationMs > 0L) {
                    (currentMs.toFloat() / timeline.totalDurationMs.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                },
                onValueChange = { fraction ->
                    isScrubbing = true
                    currentMs = (fraction * timeline.totalDurationMs).toLong()
                        .coerceIn(0L, timeline.totalDurationMs)
                },
                onValueChangeFinished = {
                    isScrubbing = false
                },
                colors = SliderDefaults.colors(
                    thumbColor = palette.accentBlue,
                    activeTrackColor = palette.accentBlue,
                    inactiveTrackColor = palette.cardRecessed
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("caption_preview_slider")
            )

            Spacer(Modifier.width(4.dp))

            Text(
                text = formatPreviewMs(currentMs),
                color = palette.textSecondary,
                fontFamily = JetBrainsMonoFont,
                fontSize = 11.sp
            )
        }

        Text(
            text = stringResource(R.string.caption_preview_single_row_hint),
            color = palette.textMuted,
            fontFamily = InterFont,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SingleRowCaption(
    timeline: CaptionTimeline,
    frame: ActiveCaptionFrame,
    currentMs: Long,
    styleSettings: CaptionStyleSettings,
    resolvedFont: ResolvedCaptionFont
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val effectiveRowMode = if (styleSettings.animationStyle.forcesSingleWordInPreview) {
        CaptionRowViewMode.WORD
    } else {
        styleSettings.rowView
    }

    when (effectiveRowMode) {
        CaptionRowViewMode.SENTENCE -> {
            val padH = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.14f).dp
            val padV = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.08f).dp
            val wordGapDp = 6.dp
            val outerSafePadH = if (styleSettings.highlightEnabled) padH + 6.dp else 6.dp
            val outerSafePadV = if (styleSettings.highlightEnabled) padV + 2.dp else 2.dp

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = outerSafePadH, vertical = outerSafePadV),
                contentAlignment = Alignment.Center
            ) {
                val uniformFontSize = remember(
                    timeline.sentences,
                    maxWidth,
                    resolvedFont,
                    styleSettings.strokeEnabled,
                    styleSettings.strokeWidth,
                    density
                ) {
                    val containerWidthPx = with(density) { maxWidth.toPx() }
                    val strokeReservePx = with(density) {
                        if (styleSettings.strokeEnabled) (styleSettings.strokeWidth * 0.85f).dp.toPx() else 0f
                    }
                    var minSpAcrossAll = 21f
                    for (s in timeline.sentences) {
                        val lineText = s.words.joinToString(" ") { it.text }
                        if (lineText.isEmpty()) continue
                        val spacingReservePx = with(density) {
                            val wordGaps = (s.words.size - 1).coerceAtLeast(0) * wordGapDp.toPx()
                            wordGaps + strokeReservePx + 8.dp.toPx()
                        }
                        val availableWidthPx = (containerWidthPx - spacingReservePx).coerceAtLeast(40f)
                        val fitSp = computeSingleRowFontSize(
                            text = lineText,
                            maxWidthPx = availableWidthPx,
                            measureTextWidth = { candidateSp ->
                                textMeasurer.measure(
                                    text = AnnotatedString(lineText),
                                    style = TextStyle(
                                        fontFamily = resolvedFont.fontFamily,
                                        fontWeight = resolvedFont.fontWeight,
                                        fontStyle = resolvedFont.fontStyle,
                                        fontSize = candidateSp
                                    ),
                                    maxLines = 1,
                                    softWrap = false
                                ).size.width.toFloat()
                            },
                            maxSp = minSpAcrossAll,
                            minSp = 8f
                        ).value
                        if (fitSp < minSpAcrossAll) {
                            minSpAcrossAll = fitSp
                        }
                    }
                    minSpAcrossAll.sp
                }

                val sentence = frame.sentence
                if (sentence == null) {
                    Spacer(Modifier.height(28.dp))
                } else {
                    SingleRowSentenceRenderer(
                        sentence = sentence,
                        activeWordIndex = frame.activeWordIndex,
                        currentMs = currentMs,
                        fontSize = uniformFontSize,
                        styleSettings = styleSettings,
                        resolvedFont = resolvedFont,
                        wordGapDp = wordGapDp
                    )
                }
            }
        }

        CaptionRowViewMode.WORD -> {
            val padH = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.18f).dp
            val padV = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.10f).dp
            val outerSafePadH = if (styleSettings.highlightEnabled) padH + 6.dp else 6.dp
            val outerSafePadV = if (styleSettings.highlightEnabled) padV + 2.dp else 2.dp

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = outerSafePadH, vertical = outerSafePadV),
                contentAlignment = Alignment.Center
            ) {
                val uniformFontSize = remember(
                    timeline.sentences,
                    maxWidth,
                    resolvedFont,
                    styleSettings.strokeEnabled,
                    styleSettings.strokeWidth,
                    density
                ) {
                    val strokeReservePx = with(density) {
                        if (styleSettings.strokeEnabled) (styleSettings.strokeWidth * 0.9f).dp.toPx() else 0f
                    }
                    val availableWidthPx = with(density) {
                        maxWidth.toPx() - strokeReservePx - 8.dp.toPx()
                    }.coerceAtLeast(40f)
                    var minSpAcrossAll = 28f
                    for (s in timeline.sentences) {
                        for (w in s.words) {
                            val measureText = w.text
                            if (measureText.isEmpty()) continue
                            val fitSp = computeSingleRowFontSize(
                                text = measureText,
                                maxWidthPx = availableWidthPx,
                                measureTextWidth = { candidateSp ->
                                    textMeasurer.measure(
                                        text = AnnotatedString(measureText),
                                        style = TextStyle(
                                            fontFamily = resolvedFont.fontFamily,
                                            fontWeight = resolvedFont.fontWeight,
                                            fontStyle = resolvedFont.fontStyle,
                                            fontSize = candidateSp
                                        ),
                                        maxLines = 1,
                                        softWrap = false
                                    ).size.width.toFloat()
                                },
                                maxSp = minSpAcrossAll,
                                minSp = 10f
                            ).value
                            if (fitSp < minSpAcrossAll) {
                                minSpAcrossAll = fitSp
                            }
                        }
                    }
                    minSpAcrossAll.sp
                }

                val word = if (frame.sentence != null && !frame.isInPauseGap) frame.word else null
                if (word == null) {
                    Spacer(Modifier.height(28.dp))
                } else {
                    SingleRowWordRenderer(
                        word = word,
                        currentMs = currentMs,
                        fontSize = uniformFontSize,
                        styleSettings = styleSettings,
                        resolvedFont = resolvedFont
                    )
                }
            }
        }
    }
}

@Composable
private fun SingleRowSentenceRenderer(
    sentence: TimedSentence,
    activeWordIndex: Int,
    currentMs: Long,
    fontSize: TextUnit,
    styleSettings: CaptionStyleSettings,
    resolvedFont: ResolvedCaptionFont,
    wordGapDp: Dp
) {
    val highlightColor = remember(styleSettings.highlightColorArgb) {
        Color(styleSettings.highlightColorArgb.toInt())
    }
    val cornerRadius = (styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.24f).dp
    val padH = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.14f).dp
    val padV = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.08f).dp
    val density = LocalDensity.current

    val animStyle = styleSettings.animationStyle
    val sentenceAnim = remember(
        animStyle,
        sentence.id,
        activeWordIndex,
        currentMs,
        styleSettings.highlightEnabled,
        styleSettings.animDimOpacityPercent,
        styleSettings.animGlowEnabled,
        styleSettings.animGlowIntensityPercent
    ) {
        CaptionAnimationEngine.computeSentenceState(
            style = animStyle,
            sentence = sentence,
            activeWordIndex = activeWordIndex,
            timeMs = currentMs,
            highlightEnabled = styleSettings.highlightEnabled,
            dimOpacityPercent = styleSettings.animDimOpacityPercent,
            glowEnabled = styleSettings.animGlowEnabled,
            glowIntensityPercent = styleSettings.animGlowIntensityPercent
        )
    }

    // Track exact measured bounds of each word inside the Row so SLIDING_BOX glides seamlessly
    val wordBounds = remember(sentence.id, sentence.words.size) { mutableStateMapOf<Int, Rect>() }

    Row(
        modifier = Modifier
            .graphicsLayer {
                scaleX = sentenceAnim.scale
                scaleY = sentenceAnim.scale
                translationY = sentenceAnim.offsetYDp * density.density
                clip = false
            }
            .drawBehind {
                val sAlpha = sentenceAnim.alpha.coerceIn(0f, 1f)
                if (sAlpha > 0.01f && sentenceAnim.hasSlidingBox && styleSettings.highlightEnabled) {
                    val fromRect = wordBounds[sentenceAnim.boxFromWordIndex]
                    val toRect = wordBounds[sentenceAnim.boxToWordIndex]
                    if (toRect != null) {
                        val t = sentenceAnim.boxSlideProgress
                        val startRect = fromRect ?: toRect
                        val hPx = padH.coerceAtLeast(0.dp).toPx()
                        val vPx = padV.coerceAtLeast(0.dp).toPx()
                        val rPx = cornerRadius.coerceAtLeast(0.dp).toPx()
                        val left = CaptionAnimationEngine.lerp(startRect.left, toRect.left, t) - hPx
                        val top = CaptionAnimationEngine.lerp(startRect.top, toRect.top, t) - vPx
                        val right = CaptionAnimationEngine.lerp(startRect.right, toRect.right, t) + hPx
                        val bottom = CaptionAnimationEngine.lerp(startRect.bottom, toRect.bottom, t) + vPx

                        // Dynamic glow halo behind the gliding pill driven by Glow toggle & Intensity
                        if (sentenceAnim.boxGlowAlpha > 0.01f) {
                            val glowPad = (2.5f + sentenceAnim.boxGlowAlpha * 5.5f).dp.toPx()
                            drawRoundRect(
                                color = highlightColor.copy(alpha = (sentenceAnim.boxGlowAlpha * sAlpha).coerceIn(0f, 0.7f)),
                                topLeft = Offset(left - glowPad, top - glowPad),
                                size = Size((right - left) + glowPad * 2f, (bottom - top) + glowPad * 2f),
                                cornerRadius = CornerRadius(rPx + glowPad, rPx + glowPad)
                            )
                        }
                        drawRoundRect(
                            color = highlightColor.copy(alpha = (highlightColor.alpha * sAlpha).coerceIn(0f, 1f)),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            cornerRadius = CornerRadius(rPx, rPx)
                        )
                    }
                }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(wordGapDp, Alignment.CenterHorizontally)
    ) {
        sentence.words.forEachIndexed { idx, word ->
            val wordAnim = sentenceAnim.wordStates.getOrNull(idx) ?: CaptionAnimWordState()
            val combinedAlpha = (sentenceAnim.alpha * wordAnim.alpha).coerceIn(0f, 1f)
            val isWordActive = word.wordIndex == activeWordIndex
            val showStaticWordBox = styleSettings.highlightEnabled &&
                isWordActive &&
                !sentenceAnim.hasSlidingBox &&
                !animStyle.usesActiveColorShift

            Box(
                modifier = Modifier
                    .onGloballyPositioned { coords ->
                        wordBounds[idx] = coords.boundsInParent()
                    }
                    .graphicsLayer {
                        scaleX = wordAnim.scale
                        scaleY = wordAnim.scale
                        translationY = wordAnim.offsetYDp * density.density
                        clip = false
                    }
                    .animatedHighlightBackground(
                        visible = showStaticWordBox,
                        color = highlightColor,
                        cornerRadius = cornerRadius,
                        padH = padH,
                        padV = padV,
                        boxScale = wordAnim.highlightBoxScale,
                        boxAlpha = (wordAnim.highlightBoxAlpha * sentenceAnim.alpha).coerceIn(0f, 1f),
                        glowAlpha = wordAnim.glowAlpha
                    ),
                contentAlignment = Alignment.Center
            ) {
                AnimatedCaptionWordText(
                    text = word.text,
                    fontSize = fontSize,
                    styleSettings = styleSettings,
                    resolvedFont = resolvedFont,
                    wordAnim = wordAnim,
                    highlightColor = highlightColor,
                    alphaFactor = combinedAlpha
                )
            }
        }
    }
}

@Composable
private fun SingleRowWordRenderer(
    word: TimedWord,
    currentMs: Long,
    fontSize: TextUnit,
    styleSettings: CaptionStyleSettings,
    resolvedFont: ResolvedCaptionFont
) {
    val highlightColor = remember(styleSettings.highlightColorArgb) {
        Color(styleSettings.highlightColorArgb.toInt())
    }
    val cornerRadius = (styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.28f).dp
    val padH = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.18f).dp
    val padV = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.10f).dp
    val density = LocalDensity.current

    val animStyle = styleSettings.animationStyle
    val wordAnim = remember(
        animStyle,
        word.wordIndex,
        word.startMs,
        currentMs,
        styleSettings.animDimOpacityPercent,
        styleSettings.animGlowEnabled,
        styleSettings.animGlowIntensityPercent
    ) {
        CaptionAnimationEngine.computeSingleWordState(
            style = animStyle,
            word = word,
            timeMs = currentMs,
            dimOpacityPercent = styleSettings.animDimOpacityPercent,
            glowEnabled = styleSettings.animGlowEnabled,
            glowIntensityPercent = styleSettings.animGlowIntensityPercent
        )
    }

    val showBox = styleSettings.highlightEnabled && !animStyle.usesActiveColorShift

    val combinedAlpha = wordAnim.alpha.coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = wordAnim.scale
                scaleY = wordAnim.scale
                translationY = wordAnim.offsetYDp * density.density
                clip = false
            }
            .animatedHighlightBackground(
                visible = showBox,
                color = highlightColor,
                cornerRadius = cornerRadius,
                padH = padH,
                padV = padV,
                boxScale = wordAnim.highlightBoxScale,
                boxAlpha = wordAnim.highlightBoxAlpha,
                glowAlpha = wordAnim.glowAlpha
            ),
        contentAlignment = Alignment.Center
    ) {
        AnimatedCaptionWordText(
            text = word.text,
            fontSize = fontSize,
            styleSettings = styleSettings,
            resolvedFont = resolvedFont,
            wordAnim = wordAnim,
            highlightColor = highlightColor,
            alphaFactor = combinedAlpha
        )
    }
}

@Composable
private fun AnimatedCaptionWordText(
    text: String,
    fontSize: TextUnit,
    styleSettings: CaptionStyleSettings,
    resolvedFont: ResolvedCaptionFont,
    wordAnim: CaptionAnimWordState,
    highlightColor: Color,
    alphaFactor: Float
) {
    val effectiveAlpha = alphaFactor.coerceIn(0f, 1f)
    if (effectiveAlpha <= 0.01f) {
        // Reserve layout width/height cleanly while hidden
        Text(
            text = text,
            style = TextStyle(
                fontFamily = resolvedFont.fontFamily,
                fontWeight = resolvedFont.fontWeight,
                fontStyle = resolvedFont.fontStyle,
                fontSize = fontSize,
                color = Color.Transparent
            ),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible
        )
        return
    }

    val overrideFillColor = if (wordAnim.useHighlightColor) highlightColor else null
    val hasPartialReveal = wordAnim.revealFraction < 0.99f

    Box(contentAlignment = Alignment.Center) {
        if (hasPartialReveal && wordAnim.unrevealedAlpha > 0.01f) {
            // Karaoke upcoming/unrevealed base layer — native alpha (no offscreen clip layer)
            StyledCaptionText(
                text = text,
                fontSize = fontSize,
                styleSettings = styleSettings,
                resolvedFont = resolvedFont,
                overrideFillColor = overrideFillColor,
                alphaFactor = (effectiveAlpha * wordAnim.unrevealedAlpha).coerceIn(0f, 1f)
            )
        }

        if (wordAnim.glowAlpha > 0.05f && wordAnim.useHighlightColor) {
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = resolvedFont.fontFamily,
                    fontWeight = resolvedFont.fontWeight,
                    fontStyle = resolvedFont.fontStyle,
                    fontSize = fontSize,
                    color = Color.Transparent,
                    shadow = Shadow(
                        color = highlightColor.copy(alpha = (wordAnim.glowAlpha * effectiveAlpha).coerceIn(0f, 1f)),
                        offset = Offset.Zero,
                        blurRadius = 22f
                    )
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible
            )
        }

        Box(
            modifier = if (hasPartialReveal) {
                Modifier.drawWithContent {
                    val rightPx = (size.width * wordAnim.revealFraction.coerceIn(0f, 1f))
                    if (rightPx > 0.5f) {
                        val bleedPx = 96.dp.toPx()
                        clipRect(
                            left = -bleedPx,
                            top = -bleedPx,
                            right = rightPx,
                            bottom = size.height + bleedPx
                        ) {
                            this@drawWithContent.drawContent()
                        }
                    }
                }
            } else {
                Modifier
            }
        ) {
            StyledCaptionText(
                text = text,
                fontSize = fontSize,
                styleSettings = styleSettings,
                resolvedFont = resolvedFont,
                overrideFillColor = overrideFillColor,
                alphaFactor = effectiveAlpha
            )
        }
    }
}

/**
 * Draws the highlight background strictly behind the word without altering its layout size.
 */
private fun Modifier.animatedHighlightBackground(
    visible: Boolean,
    color: Color,
    cornerRadius: Dp,
    padH: Dp,
    padV: Dp,
    boxScale: Float = 1f,
    boxAlpha: Float = 1f,
    glowAlpha: Float = 0f
): Modifier = if (!visible || boxAlpha <= 0.01f) {
    this
} else {
    this.drawBehind {
        val hPx = padH.coerceAtLeast(0.dp).toPx()
        val vPx = padV.coerceAtLeast(0.dp).toPx()
        val rPx = cornerRadius.coerceAtLeast(0.dp).toPx()
        val fullW = size.width + hPx * 2f
        val fullH = size.height + vPx * 2f
        val scaledW = fullW * boxScale
        val scaledH = fullH * boxScale
        val left = (size.width - scaledW) * 0.5f
        val top = (size.height - scaledH) * 0.5f

        if (glowAlpha > 0.01f) {
            val gPad = 3.5.dp.toPx()
            drawRoundRect(
                color = color.copy(alpha = (glowAlpha * boxAlpha * 0.45f).coerceIn(0f, 1f)),
                topLeft = Offset(left - gPad, top - gPad),
                size = Size(scaledW + gPad * 2f, scaledH + gPad * 2f),
                cornerRadius = CornerRadius(rPx + gPad, rPx + gPad)
            )
        }

        drawRoundRect(
            color = color.copy(alpha = (color.alpha * boxAlpha).coerceIn(0f, 1f)),
            topLeft = Offset(left, top),
            size = Size(scaledW, scaledH),
            cornerRadius = CornerRadius(rPx, rPx)
        )
    }
}

/**
 * Renders a single-row word with the user's Color Tab settings:
 * 1. Shadow + optional Outer Glow
 * 2. Stroke (Solid Color or Gradient) strictly behind fill
 * 3. Text Fill (Solid Color or Gradient, optional animation override color, or neutral white if OFF)
 */
@Composable
private fun StyledCaptionText(
    text: String,
    fontSize: TextUnit,
    styleSettings: CaptionStyleSettings,
    resolvedFont: ResolvedCaptionFont,
    overrideFillColor: Color? = null,
    alphaFactor: Float = 1f
) {
    val density = LocalDensity.current
    val safeAlpha = alphaFactor.coerceIn(0f, 1f)

    val textWidthPx = with(density) { (text.length.coerceAtLeast(1) * fontSize.toPx() * 0.62f).coerceAtLeast(12f) }
    val textHeightPx = with(density) { (fontSize.toPx() * 1.25f).coerceAtLeast(12f) }

    val fillStyle = remember(
        styleSettings.textColorEnabled,
        styleSettings.textColorPaintMode,
        styleSettings.textColorArgb,
        styleSettings.textGradient,
        overrideFillColor,
        resolvedFont,
        fontSize,
        textWidthPx,
        textHeightPx,
        safeAlpha
    ) {
        val base = TextStyle(
            fontFamily = resolvedFont.fontFamily,
            fontWeight = resolvedFont.fontWeight,
            fontStyle = resolvedFont.fontStyle,
            fontSize = fontSize
        )
        when {
            overrideFillColor != null -> base.copy(
                color = overrideFillColor.copy(alpha = (overrideFillColor.alpha * safeAlpha).coerceIn(0f, 1f))
            )
            !styleSettings.textColorEnabled -> base.copy(
                color = Color.White.copy(alpha = safeAlpha)
            )
            styleSettings.textColorPaintMode == CaptionPaintMode.GRADIENT -> base.copy(
                brush = styleSettings.textGradient.toLinearBrush(textWidthPx, textHeightPx, safeAlpha)
            )
            else -> {
                val c = Color(styleSettings.textColorArgb.toInt())
                base.copy(color = c.copy(alpha = (c.alpha * safeAlpha).coerceIn(0f, 1f)))
            }
        }
    }

    val shadowObject = remember(
        styleSettings.shadowEnabled,
        styleSettings.shadowColorArgb,
        styleSettings.shadowOpacityPercent,
        styleSettings.shadowBlurRadius,
        styleSettings.shadowOffsetX,
        styleSettings.shadowOffsetY,
        density,
        safeAlpha
    ) {
        if (!styleSettings.shadowEnabled || safeAlpha <= 0.01f) {
            null
        } else {
            val baseColor = Color(styleSettings.shadowColorArgb.toInt())
            val opacity = styleSettings.shadowOpacityPercent.coerceIn(0, 100) / 100f
            val shadowColor = baseColor.copy(alpha = (baseColor.alpha * opacity * safeAlpha).coerceIn(0f, 1f))
            val blurPx = with(density) { (styleSettings.shadowBlurRadius * 0.6f).dp.toPx() }
            val ox = with(density) { (styleSettings.shadowOffsetX * 0.35f).dp.toPx() }
            val oy = with(density) { (styleSettings.shadowOffsetY * 0.35f).dp.toPx() }
            Shadow(
                color = shadowColor,
                offset = Offset(ox, oy),
                blurRadius = blurPx.coerceAtLeast(0.5f)
            )
        }
    }

    val outerGlowShadow = remember(
        styleSettings.shadowEnabled,
        styleSettings.shadowOuterGlowEnabled,
        styleSettings.shadowColorArgb,
        styleSettings.shadowOpacityPercent,
        styleSettings.shadowBlurRadius,
        density,
        safeAlpha
    ) {
        if (!styleSettings.shadowEnabled || !styleSettings.shadowOuterGlowEnabled || safeAlpha <= 0.01f) {
            null
        } else {
            val baseColor = Color(styleSettings.shadowColorArgb.toInt())
            val opacity = styleSettings.shadowOpacityPercent.coerceIn(0, 100) / 100f
            val glowColor = baseColor.copy(alpha = (baseColor.alpha * opacity * safeAlpha).coerceIn(0f, 1f))
            val glowBlurPx = with(density) { (styleSettings.shadowBlurRadius.coerceAtLeast(6) * 1.15f).dp.toPx() }
            Shadow(
                color = glowColor,
                offset = Offset.Zero,
                blurRadius = glowBlurPx
            )
        }
    }

    val strokeWidthPx = remember(styleSettings.strokeEnabled, styleSettings.strokeWidth, density) {
        if (!styleSettings.strokeEnabled || styleSettings.strokeWidth <= 0) 0f
        else with(density) { (styleSettings.strokeWidth * 0.42f).dp.toPx() }
    }

    Box(contentAlignment = Alignment.Center) {
        if (outerGlowShadow != null) {
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = resolvedFont.fontFamily,
                    fontWeight = resolvedFont.fontWeight,
                    fontStyle = resolvedFont.fontStyle,
                    fontSize = fontSize,
                    color = outerGlowShadow.color,
                    shadow = outerGlowShadow
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible
            )
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = resolvedFont.fontFamily,
                    fontWeight = resolvedFont.fontWeight,
                    fontStyle = resolvedFont.fontStyle,
                    fontSize = fontSize,
                    color = Color.Transparent,
                    shadow = outerGlowShadow
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible
            )
        }

        if (shadowObject != null) {
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = resolvedFont.fontFamily,
                    fontWeight = resolvedFont.fontWeight,
                    fontStyle = resolvedFont.fontStyle,
                    fontSize = fontSize,
                    color = shadowObject.color,
                    shadow = shadowObject
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible
            )
        }

        if (strokeWidthPx > 0f && safeAlpha > 0.01f) {
            val strokeStyle = if (styleSettings.strokePaintMode == CaptionPaintMode.GRADIENT) {
                TextStyle(
                    fontFamily = resolvedFont.fontFamily,
                    fontWeight = resolvedFont.fontWeight,
                    fontStyle = resolvedFont.fontStyle,
                    fontSize = fontSize,
                    brush = styleSettings.strokeGradient.toLinearBrush(textWidthPx, textHeightPx, safeAlpha),
                    drawStyle = Stroke(
                        width = strokeWidthPx * 2f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
            } else {
                val baseStroke = Color(styleSettings.strokeColorArgb.toInt())
                TextStyle(
                    fontFamily = resolvedFont.fontFamily,
                    fontWeight = resolvedFont.fontWeight,
                    fontStyle = resolvedFont.fontStyle,
                    fontSize = fontSize,
                    color = baseStroke.copy(alpha = (baseStroke.alpha * safeAlpha).coerceIn(0f, 1f)),
                    drawStyle = Stroke(
                        width = strokeWidthPx * 2f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
            }
            Text(
                text = text,
                style = strokeStyle,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible
            )
        }

        Text(
            text = text,
            style = fillStyle,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible
        )
    }
}

private fun computeSingleRowFontSize(
    text: String,
    maxWidthPx: Float,
    measureTextWidth: (TextUnit) -> Float,
    maxSp: Float,
    minSp: Float
): TextUnit {
    if (text.isEmpty()) return maxSp.sp
    var sp = maxSp
    while (sp > minSp) {
        val measured = measureTextWidth(sp.sp)
        if (measured <= maxWidthPx) {
            return sp.sp
        }
        sp -= 1f
    }
    return minSp.sp
}

private fun formatPreviewMs(ms: Long): String {
    val totalSec = ms / 1000f
    return String.format(Locale.US, "%.1fs", totalSec)
}
