package com.example.features.caption

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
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
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import java.util.Locale

/**
 * Interactive single-row animated caption preview card.
 *
 * - Strictly enforces a single row in BOTH Sentence and Word Row View modes (never wraps).
 * - Highlight ONLY draws an animated background box behind the active unit (never alters text color).
 * - Renders Text Color (solid or gradient), Shadow + Outer Glow, and Stroke (solid or gradient).
 */
@Composable
fun CaptionStylePreviewCard(
    segments: List<CaptionSegment>,
    styleSettings: CaptionStyleSettings,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val timeline = remember(segments) { CaptionTimingEngine.buildTimeline(segments) }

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
        // Header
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
                    imageVector = AppIcons.Caption.closedCaption,
                    contentDescription = null,
                    tint = palette.accentBlue,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.caption_preview_title),
                    color = palette.textPrimary,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (timeline.isSample) palette.cardRecessed else palette.successGreenSurface
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = stringResource(
                        if (timeline.isSample) R.string.caption_preview_sample_badge
                        else R.string.caption_preview_live_badge
                    ),
                    color = if (timeline.isSample) palette.textSecondary else palette.successGreen,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp
                )
            }
        }

        // Fixed single-row cinema stage — NEVER wraps onto a second line
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(86.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black.copy(alpha = 0.88f))
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp)
                .testTag("caption_preview_stage"),
            contentAlignment = Alignment.Center
        ) {
            SingleRowAnimatedCaption(
                frame = frame,
                styleSettings = styleSettings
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
private fun SingleRowAnimatedCaption(
    frame: ActiveCaptionFrame,
    styleSettings: CaptionStyleSettings
) {
    val isSpan = styleSettings.animationMode == CaptionAnimationMode.SPAN

    when (styleSettings.rowView) {
        CaptionRowViewMode.SENTENCE -> {
            AnimatedContent(
                targetState = frame.sentence?.id ?: -1,
                transitionSpec = {
                    if (isSpan) {
                        (fadeIn(tween(150)) + scaleIn(initialScale = 0.92f, animationSpec = tween(180))) togetherWith
                            (fadeOut(tween(110)) + scaleOut(targetScale = 0.95f, animationSpec = tween(110)))
                    } else {
                        fadeIn(tween(110, easing = FastOutSlowInEasing)) togetherWith
                            fadeOut(tween(90, easing = FastOutSlowInEasing))
                    }
                },
                label = "sentence_row_transition"
            ) { sentenceId ->
                val sentence = if (sentenceId >= 0 && frame.sentence?.id == sentenceId) {
                    frame.sentence
                } else {
                    null
                }
                if (sentence == null) {
                    Spacer(Modifier.height(28.dp))
                } else {
                    SingleRowSentenceRenderer(
                        sentence = sentence,
                        activeWordIndex = frame.activeWordIndex,
                        activeLetterInWordIndex = frame.activeLetterInWordIndex,
                        styleSettings = styleSettings
                    )
                }
            }
        }

        CaptionRowViewMode.WORD -> {
            val wordKey = if (frame.sentence != null && frame.word != null) {
                "${frame.sentence.id}_${frame.word.wordIndex}"
            } else {
                "gap"
            }
            AnimatedContent(
                targetState = wordKey,
                transitionSpec = {
                    if (isSpan) {
                        (fadeIn(tween(100)) + scaleIn(initialScale = 0.84f, animationSpec = spring(stiffness = Spring.StiffnessMediumLow))) togetherWith
                            (fadeOut(tween(70)) + scaleOut(targetScale = 1.06f, animationSpec = tween(70)))
                    } else {
                        fadeIn(tween(70)) togetherWith fadeOut(tween(60))
                    }
                },
                label = "word_row_transition"
            ) { key ->
                val word = if (key != "gap" && frame.word != null &&
                    "${frame.sentence?.id}_${frame.word.wordIndex}" == key
                ) {
                    frame.word
                } else {
                    null
                }
                if (word == null) {
                    Spacer(Modifier.height(28.dp))
                } else {
                    SingleRowWordRenderer(
                        word = word,
                        activeLetterIndex = frame.activeLetterInWordIndex,
                        styleSettings = styleSettings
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
    activeLetterInWordIndex: Int,
    styleSettings: CaptionStyleSettings
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val isSpan = styleSettings.animationMode == CaptionAnimationMode.SPAN
    val highlightColor = remember(styleSettings.highlightColorArgb) {
        Color(styleSettings.highlightColorArgb.toInt())
    }
    val cornerRadius = (styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.24f).dp
    val padH = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.14f).dp
    val padV = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.08f).dp

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        val availableWidthPx = with(density) { (maxWidth - 16.dp).toPx().coerceAtLeast(1f) }
        val fittedFontSize = remember(sentence.text, availableWidthPx, isSpan, styleSettings.highlightSizePercent) {
            val extraPadReserve = (styleSettings.highlightSizePercent * 0.25f)
            computeSingleRowFontSize(
                text = sentence.text,
                maxWidthPx = (availableWidthPx - with(density) { extraPadReserve.dp.toPx() }).coerceAtLeast(40f),
                measureTextWidth = { candidateSp ->
                    textMeasurer.measure(
                        text = AnnotatedString(sentence.text),
                        style = TextStyle(
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = candidateSp,
                            letterSpacing = if (isSpan) 0.4.sp else 0.sp
                        ),
                        maxLines = 1,
                        softWrap = false
                    ).size.width.toFloat()
                },
                maxSp = 21f,
                minSp = 13f
            )
        }

        val scrollState = rememberScrollState()
        val sentenceProgress = if (sentence.words.size > 1 && activeWordIndex >= 0) {
            activeWordIndex.toFloat() / (sentence.words.size - 1).toFloat()
        } else {
            0f
        }
        LaunchedEffect(sentence.id, activeWordIndex, scrollState.maxValue) {
            if (scrollState.maxValue > 0) {
                val target = (scrollState.maxValue * sentenceProgress).toInt()
                    .coerceIn(0, scrollState.maxValue)
                scrollState.animateScrollTo(target, tween(180))
            }
        }

        val showSentenceBg = styleSettings.highlightEnabled &&
            styleSettings.highlightMode == CaptionHighlightMode.SENTENCE
        val sentenceBgAlpha by animateFloatAsState(
            targetValue = if (showSentenceBg) highlightColor.alpha else 0f,
            animationSpec = tween(130),
            label = "sentence_bg_alpha"
        )
        val sentenceScale by animateFloatAsState(
            targetValue = if (showSentenceBg && isSpan) 1.04f else 1f,
            animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow),
            label = "sentence_bg_scale"
        )
        val safeSentenceCorner = cornerRadius.coerceAtLeast(0.dp)
        val safeSentencePadH = if (showSentenceBg) padH.coerceAtLeast(0.dp) else 0.dp
        val safeSentencePadV = if (showSentenceBg) padV.coerceAtLeast(0.dp) else 0.dp

        Row(
            modifier = Modifier
                .horizontalScroll(scrollState, enabled = false)
                .graphicsLayer {
                    val safeScale = sentenceScale.coerceAtLeast(0.05f)
                    scaleX = safeScale
                    scaleY = safeScale
                }
                .clip(RoundedCornerShape(safeSentenceCorner))
                .background(
                    if (showSentenceBg) highlightColor.copy(alpha = sentenceBgAlpha.coerceIn(0f, 1f))
                    else Color.Transparent
                )
                .padding(
                    horizontal = safeSentencePadH,
                    vertical = safeSentencePadV
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isSpan) 6.dp else 5.dp)
        ) {
            sentence.words.forEach { word ->
                val isWordActive = word.wordIndex == activeWordIndex
                when (styleSettings.highlightMode) {
                    CaptionHighlightMode.SENTENCE -> {
                        StyledCaptionText(
                            text = word.text,
                            fontSize = fittedFontSize,
                            letterSpacing = if (isSpan) 0.4.sp else 0.sp,
                            styleSettings = styleSettings
                        )
                    }

                    CaptionHighlightMode.WORD -> {
                        HighlightBackgroundToken(
                            showHighlightBg = styleSettings.highlightEnabled && isWordActive,
                            highlightColor = highlightColor,
                            cornerRadius = cornerRadius,
                            padH = padH,
                            padV = padV,
                            isSpan = isSpan
                        ) {
                            StyledCaptionText(
                                text = word.text,
                                fontSize = fittedFontSize,
                                letterSpacing = if (isWordActive && isSpan && styleSettings.highlightEnabled) 0.4.sp else 0.sp,
                                styleSettings = styleSettings
                            )
                        }
                    }

                    CaptionHighlightMode.LETTER -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            word.letters.forEach { letter ->
                                val isLetterActive = isWordActive &&
                                    letter.indexInWord == activeLetterInWordIndex
                                HighlightBackgroundToken(
                                    showHighlightBg = styleSettings.highlightEnabled && isLetterActive,
                                    highlightColor = highlightColor,
                                    cornerRadius = cornerRadius.coerceAtMost(14.dp),
                                    padH = (padH * 0.4f).coerceAtLeast(if (styleSettings.highlightEnabled && isLetterActive) 1.dp else 0.dp),
                                    padV = (padV * 0.7f),
                                    isSpan = isSpan
                                ) {
                                    StyledCaptionText(
                                        text = letter.char.toString(),
                                        fontSize = fittedFontSize,
                                        letterSpacing = 0.sp,
                                        styleSettings = styleSettings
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

@Composable
private fun SingleRowWordRenderer(
    word: TimedWord,
    activeLetterIndex: Int,
    styleSettings: CaptionStyleSettings
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val isSpan = styleSettings.animationMode == CaptionAnimationMode.SPAN
    val highlightColor = remember(styleSettings.highlightColorArgb) {
        Color(styleSettings.highlightColorArgb.toInt())
    }
    val cornerRadius = (styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.28f).dp
    val padH = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.18f).dp
    val padV = (styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.10f).dp

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        val availableWidthPx = with(density) { (maxWidth - 20.dp).toPx().coerceAtLeast(1f) }
        val fittedFontSize = remember(word.text, availableWidthPx) {
            computeSingleRowFontSize(
                text = word.text,
                maxWidthPx = availableWidthPx,
                measureTextWidth = { candidateSp ->
                    textMeasurer.measure(
                        text = AnnotatedString(word.text),
                        style = TextStyle(
                            fontFamily = InterFont,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = candidateSp
                        ),
                        maxLines = 1,
                        softWrap = false
                    ).size.width.toFloat()
                },
                maxSp = 28f,
                minSp = 15f
            )
        }

        when (styleSettings.highlightMode) {
            CaptionHighlightMode.SENTENCE,
            CaptionHighlightMode.WORD -> {
                HighlightBackgroundToken(
                    showHighlightBg = styleSettings.highlightEnabled,
                    highlightColor = highlightColor,
                    cornerRadius = cornerRadius,
                    padH = padH,
                    padV = padV,
                    isSpan = isSpan
                ) {
                    StyledCaptionText(
                        text = word.text,
                        fontSize = fittedFontSize,
                        letterSpacing = if (isSpan && styleSettings.highlightEnabled) 0.5.sp else 0.sp,
                        styleSettings = styleSettings
                    )
                }
            }

            CaptionHighlightMode.LETTER -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    word.letters.forEach { letter ->
                        val isLetterActive = letter.indexInWord == activeLetterIndex
                        HighlightBackgroundToken(
                            showHighlightBg = styleSettings.highlightEnabled && isLetterActive,
                            highlightColor = highlightColor,
                            cornerRadius = cornerRadius.coerceAtMost(16.dp),
                            padH = (padH * 0.4f).coerceAtLeast(if (styleSettings.highlightEnabled && isLetterActive) 1.dp else 0.dp),
                            padV = (padV * 0.7f),
                            isSpan = isSpan
                        ) {
                            StyledCaptionText(
                                text = letter.char.toString(),
                                fontSize = fittedFontSize,
                                letterSpacing = 0.sp,
                                styleSettings = styleSettings
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Adds ONLY a background highlight box behind the active unit.
 * NEVER changes the child text's color.
 */
@Composable
private fun HighlightBackgroundToken(
    showHighlightBg: Boolean,
    highlightColor: Color,
    cornerRadius: Dp,
    padH: Dp,
    padV: Dp,
    isSpan: Boolean,
    content: @Composable () -> Unit
) {
    val bgAlpha by animateFloatAsState(
        targetValue = if (showHighlightBg) highlightColor.alpha.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(durationMillis = 75),
        label = "hl_bg_alpha"
    )
    val scale by animateFloatAsState(
        targetValue = if (showHighlightBg && isSpan) 1.09f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMedium),
        label = "hl_bg_scale"
    )
    // Use non-overshooting tween + coerceAtLeast(0.dp) so padding can NEVER become negative.
    // An underdamped spring animating toward 0.dp throws IllegalArgumentException: Padding must be non-negative.
    val animPadH by animateDpAsState(
        targetValue = if (showHighlightBg) padH.coerceAtLeast(0.dp) else 0.dp,
        animationSpec = tween(durationMillis = 90),
        label = "hl_pad_h"
    )
    val animPadV by animateDpAsState(
        targetValue = if (showHighlightBg) padV.coerceAtLeast(0.dp) else 0.dp,
        animationSpec = tween(durationMillis = 90),
        label = "hl_pad_v"
    )

    Box(
        modifier = Modifier
            .graphicsLayer {
                val safeScale = scale.coerceAtLeast(0.05f)
                scaleX = safeScale
                scaleY = safeScale
            }
            .clip(RoundedCornerShape(cornerRadius.coerceAtLeast(0.dp)))
            .background(highlightColor.copy(alpha = bgAlpha.coerceIn(0f, 1f)))
            .padding(
                horizontal = animPadH.coerceAtLeast(0.dp),
                vertical = animPadV.coerceAtLeast(0.dp)
            ),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

/**
 * Renders a single-row text unit with the user's Color Tab settings:
 * 1. Shadow + optional Outer Glow
 * 2. Stroke (Solid Color or Gradient) strictly behind fill
 * 3. Text Fill (Solid Color or Gradient, or neutral white if Text Color toggle is OFF)
 */
@Composable
private fun StyledCaptionText(
    text: String,
    fontSize: TextUnit,
    letterSpacing: TextUnit,
    styleSettings: CaptionStyleSettings
) {
    val density = LocalDensity.current
    val baseFontWeight = FontWeight.Bold

    // Approximate token bounds for crisp linear gradients matching the text box
    val textWidthPx = with(density) { (text.length.coerceAtLeast(1) * fontSize.toPx() * 0.62f).coerceAtLeast(12f) }
    val textHeightPx = with(density) { (fontSize.toPx() * 1.25f).coerceAtLeast(12f) }

    val fillStyle = remember(
        styleSettings.textColorEnabled,
        styleSettings.textColorPaintMode,
        styleSettings.textColorArgb,
        styleSettings.textGradient,
        fontSize,
        letterSpacing,
        textWidthPx,
        textHeightPx
    ) {
        val base = TextStyle(
            fontFamily = InterFont,
            fontWeight = baseFontWeight,
            fontSize = fontSize,
            letterSpacing = letterSpacing
        )
        when {
            !styleSettings.textColorEnabled -> base.copy(color = Color.White)
            styleSettings.textColorPaintMode == CaptionPaintMode.GRADIENT -> base.copy(
                brush = styleSettings.textGradient.toLinearBrush(textWidthPx, textHeightPx)
            )
            else -> base.copy(color = Color(styleSettings.textColorArgb.toInt()))
        }
    }

    val shadowObject = remember(
        styleSettings.shadowEnabled,
        styleSettings.shadowColorArgb,
        styleSettings.shadowOpacityPercent,
        styleSettings.shadowBlurRadius,
        styleSettings.shadowOffsetX,
        styleSettings.shadowOffsetY,
        density
    ) {
        if (!styleSettings.shadowEnabled) {
            null
        } else {
            val baseColor = Color(styleSettings.shadowColorArgb.toInt())
            val opacity = (styleSettings.shadowOpacityPercent.coerceIn(0, 100) / 100f)
            val shadowColor = baseColor.copy(alpha = (baseColor.alpha * opacity).coerceIn(0f, 1f))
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
        density
    ) {
        if (!styleSettings.shadowEnabled || !styleSettings.shadowOuterGlowEnabled) {
            null
        } else {
            val baseColor = Color(styleSettings.shadowColorArgb.toInt())
            val opacity = (styleSettings.shadowOpacityPercent.coerceIn(0, 100) / 100f)
            val glowColor = baseColor.copy(alpha = (baseColor.alpha * opacity).coerceIn(0f, 1f))
            val glowBlurPx = with(density) { ((styleSettings.shadowBlurRadius.coerceAtLeast(6)) * 1.15f).dp.toPx() }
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
        // Layer 1: Outer glow halo (drawn strictly behind when enabled)
        if (outerGlowShadow != null) {
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = InterFont,
                    fontWeight = baseFontWeight,
                    fontSize = fontSize,
                    letterSpacing = letterSpacing,
                    color = outerGlowShadow.color,
                    shadow = outerGlowShadow
                ),
                maxLines = 1,
                softWrap = false
            )
            // Second pass intensifies the halo to match Video 2's Outer Glow look
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = InterFont,
                    fontWeight = baseFontWeight,
                    fontSize = fontSize,
                    letterSpacing = letterSpacing,
                    color = Color.Transparent,
                    shadow = outerGlowShadow
                ),
                maxLines = 1,
                softWrap = false
            )
        }

        // Layer 2: Drop shadow (when shadow enabled)
        if (shadowObject != null) {
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = InterFont,
                    fontWeight = baseFontWeight,
                    fontSize = fontSize,
                    letterSpacing = letterSpacing,
                    color = shadowObject.color,
                    shadow = shadowObject
                ),
                maxLines = 1,
                softWrap = false
            )
        }

        // Layer 3: Stroke outline (strictly behind fill so letters stay crisp)
        if (strokeWidthPx > 0f) {
            val strokeStyle = if (styleSettings.strokePaintMode == CaptionPaintMode.GRADIENT) {
                TextStyle(
                    fontFamily = InterFont,
                    fontWeight = baseFontWeight,
                    fontSize = fontSize,
                    letterSpacing = letterSpacing,
                    brush = styleSettings.strokeGradient.toLinearBrush(textWidthPx, textHeightPx),
                    drawStyle = Stroke(
                        width = strokeWidthPx * 2f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
            } else {
                TextStyle(
                    fontFamily = InterFont,
                    fontWeight = baseFontWeight,
                    fontSize = fontSize,
                    letterSpacing = letterSpacing,
                    color = Color(styleSettings.strokeColorArgb.toInt()),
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
                softWrap = false
            )
        }

        // Layer 4: Foreground text fill (unaffected by Highlight!)
        Text(
            text = text,
            style = fillStyle,
            maxLines = 1,
            softWrap = false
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
