package com.example.features.caption

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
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
 * Strictly enforces a single row in BOTH Sentence and Word Row View modes (never wraps to a
 * second line). Demonstrates sequential one-by-one highlighting for Sentence, Word, and Letter
 * modes with the chosen highlight color and either Simple or Span animation.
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
    val highlightColor = remember(styleSettings.highlightColorArgb) {
        Color(styleSettings.highlightColorArgb.toInt())
    }
    val baseTextColor = Color.White

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardSurface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Card header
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
                .height(78.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black.copy(alpha = 0.88f))
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp)
                .testTag("caption_preview_stage"),
            contentAlignment = Alignment.Center
        ) {
            SingleRowAnimatedCaption(
                frame = frame,
                styleSettings = styleSettings,
                highlightColor = highlightColor,
                baseTextColor = baseTextColor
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

        // Mode & single-row guarantee note
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.caption_preview_single_row_hint),
                color = palette.textMuted,
                fontFamily = InterFont,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun SingleRowAnimatedCaption(
    frame: ActiveCaptionFrame,
    styleSettings: CaptionStyleSettings,
    highlightColor: Color,
    baseTextColor: Color
) {
    val isSpan = styleSettings.animationMode == CaptionAnimationMode.SPAN

    when (styleSettings.rowView) {
        CaptionRowViewMode.SENTENCE -> {
            // Key by sentence id (or -1 during pause gap) so previous sentence clears on pause/end.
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
                    // Explicitly clear previous sentence during pause/silence gap
                    Spacer(Modifier.height(28.dp))
                } else {
                    SingleRowSentenceRenderer(
                        sentence = sentence,
                        activeWordIndex = frame.activeWordIndex,
                        activeLetterInWordIndex = frame.activeLetterInWordIndex,
                        highlightMode = styleSettings.highlightMode,
                        highlightColor = highlightColor,
                        baseTextColor = baseTextColor,
                        isSpanAnimation = isSpan
                    )
                }
            }
        }

        CaptionRowViewMode.WORD -> {
            // Key by sentence+word so each new word cleanly replaces the previous word in the SAME single row.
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
                        highlightMode = styleSettings.highlightMode,
                        highlightColor = highlightColor,
                        baseTextColor = baseTextColor,
                        isSpanAnimation = isSpan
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
    highlightMode: CaptionHighlightMode,
    highlightColor: Color,
    baseTextColor: Color,
    isSpanAnimation: Boolean
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        val availableWidthPx = with(density) { (maxWidth - 8.dp).toPx().coerceAtLeast(1f) }
        val fittedFontSize = remember(sentence.text, availableWidthPx, isSpanAnimation) {
            computeSingleRowFontSize(
                text = sentence.text,
                maxWidthPx = availableWidthPx,
                measureTextWidth = { candidateSp ->
                    val style = TextStyle(
                        fontFamily = InterFont,
                        fontWeight = FontWeight.Bold,
                        fontSize = candidateSp,
                        letterSpacing = if (isSpanAnimation) 0.5.sp else 0.sp
                    )
                    textMeasurer.measure(
                        text = AnnotatedString(sentence.text),
                        style = style,
                        maxLines = 1,
                        softWrap = false
                    ).size.width.toFloat()
                },
                maxSp = 21f,
                minSp = 13f
            )
        }

        // Fallback horizontal scroll only if a very long sentence still exceeds 13.sp on a narrow screen.
        // Because we use Row + maxLines=1 + softWrap=false, a second line or wrapping is IMPOSSIBLE.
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

        val wholeSentenceHighlighted = highlightMode == CaptionHighlightMode.SENTENCE
        val sentenceSpanScale by animateFloatAsState(
            targetValue = if (wholeSentenceHighlighted && isSpanAnimation) 1.04f else 1f,
            animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
            label = "sentence_span_scale"
        )
        val sentencePillAlpha by animateFloatAsState(
            targetValue = if (wholeSentenceHighlighted && isSpanAnimation) 0.20f else 0f,
            animationSpec = tween(160),
            label = "sentence_pill_alpha"
        )

        Row(
            modifier = Modifier
                .horizontalScroll(scrollState, enabled = false)
                .graphicsLayer {
                    scaleX = sentenceSpanScale
                    scaleY = sentenceSpanScale
                }
                .clip(RoundedCornerShape(8.dp))
                .background(highlightColor.copy(alpha = sentencePillAlpha))
                .padding(
                    horizontal = if (wholeSentenceHighlighted && isSpanAnimation) 8.dp else 0.dp,
                    vertical = if (wholeSentenceHighlighted && isSpanAnimation) 3.dp else 0.dp
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isSpanAnimation) 5.dp else 4.dp)
        ) {
            sentence.words.forEach { word ->
                val isWordActive = word.wordIndex == activeWordIndex
                when (highlightMode) {
                    CaptionHighlightMode.SENTENCE -> {
                        Text(
                            text = word.text,
                            color = highlightColor,
                            fontFamily = InterFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = fittedFontSize,
                            letterSpacing = if (isSpanAnimation) 0.5.sp else 0.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    CaptionHighlightMode.WORD -> {
                        AnimatedWordToken(
                            text = word.text,
                            isActive = isWordActive,
                            highlightColor = highlightColor,
                            baseTextColor = baseTextColor,
                            fontSize = fittedFontSize,
                            isSpanAnimation = isSpanAnimation
                        )
                    }

                    CaptionHighlightMode.LETTER -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            word.letters.forEach { letter ->
                                val isLetterActive = isWordActive &&
                                    letter.indexInWord == activeLetterInWordIndex
                                AnimatedLetterToken(
                                    char = letter.char,
                                    isActive = isLetterActive,
                                    highlightColor = highlightColor,
                                    baseTextColor = baseTextColor,
                                    fontSize = fittedFontSize,
                                    isSpanAnimation = isSpanAnimation
                                )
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
    highlightMode: CaptionHighlightMode,
    highlightColor: Color,
    baseTextColor: Color,
    isSpanAnimation: Boolean
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        val availableWidthPx = with(density) { (maxWidth - 16.dp).toPx().coerceAtLeast(1f) }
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

        when (highlightMode) {
            CaptionHighlightMode.SENTENCE,
            CaptionHighlightMode.WORD -> {
                AnimatedWordToken(
                    text = word.text,
                    isActive = true,
                    highlightColor = highlightColor,
                    baseTextColor = baseTextColor,
                    fontSize = fittedFontSize,
                    isSpanAnimation = isSpanAnimation
                )
            }

            CaptionHighlightMode.LETTER -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    word.letters.forEach { letter ->
                        AnimatedLetterToken(
                            char = letter.char,
                            isActive = letter.indexInWord == activeLetterIndex,
                            highlightColor = highlightColor,
                            baseTextColor = baseTextColor,
                            fontSize = fittedFontSize,
                            isSpanAnimation = isSpanAnimation
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AnimatedWordToken(
    text: String,
    isActive: Boolean,
    highlightColor: Color,
    baseTextColor: Color,
    fontSize: TextUnit,
    isSpanAnimation: Boolean
) {
    val textColor by animateColorAsState(
        targetValue = if (isActive) highlightColor else baseTextColor,
        animationSpec = tween(durationMillis = 80),
        label = "word_color"
    )
    val scale by animateFloatAsState(
        targetValue = if (isActive && isSpanAnimation) 1.12f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "word_scale"
    )
    val bgAlpha by animateFloatAsState(
        targetValue = if (isActive && isSpanAnimation) 0.24f else 0f,
        animationSpec = tween(durationMillis = 100),
        label = "word_bg_alpha"
    )
    val padHorizontal by animateDpAsState(
        targetValue = if (isActive && isSpanAnimation) 6.dp else 0.dp,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMedium),
        label = "word_pad_h"
    )

    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(6.dp))
            .background(highlightColor.copy(alpha = bgAlpha))
            .padding(horizontal = padHorizontal, vertical = if (isActive && isSpanAnimation) 2.dp else 0.dp)
    ) {
        Text(
            text = text,
            color = textColor,
            fontFamily = InterFont,
            fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.SemiBold,
            fontSize = fontSize,
            letterSpacing = if (isActive && isSpanAnimation) 0.6.sp else 0.sp,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun AnimatedLetterToken(
    char: Char,
    isActive: Boolean,
    highlightColor: Color,
    baseTextColor: Color,
    fontSize: TextUnit,
    isSpanAnimation: Boolean
) {
    val textColor by animateColorAsState(
        targetValue = if (isActive) highlightColor else baseTextColor,
        animationSpec = tween(durationMillis = 55),
        label = "letter_color"
    )
    val scale by animateFloatAsState(
        targetValue = if (isActive && isSpanAnimation) 1.24f else 1f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMedium),
        label = "letter_scale"
    )
    val bgAlpha by animateFloatAsState(
        targetValue = if (isActive && isSpanAnimation) 0.28f else 0f,
        animationSpec = tween(durationMillis = 70),
        label = "letter_bg_alpha"
    )
    val padHorizontal by animateDpAsState(
        targetValue = if (isActive && isSpanAnimation) 2.dp else 0.dp,
        animationSpec = tween(durationMillis = 70),
        label = "letter_pad_h"
    )

    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(4.dp))
            .background(highlightColor.copy(alpha = bgAlpha))
            .padding(horizontal = padHorizontal)
    ) {
        Text(
            text = char.toString(),
            color = textColor,
            fontFamily = InterFont,
            fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.SemiBold,
            fontSize = fontSize,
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
