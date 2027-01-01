package com.example.features.caption

import java.text.BreakIterator
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Per-word visual transform computed deterministically from (style, sentence, activeWord, timeMs).
 * Shared by both Compose live preview (`CaptionStylePreview.kt`) and Android Canvas MP4 export
 * (`CaptionVideoExportEngine.kt`) so exported frames match the preview exactly.
 */
data class CaptionAnimWordState(
    val alpha: Float = 1f,
    val scale: Float = 1f,
    val offsetYDp: Float = 0f,
    /** Fraction of the word's rendered width to show cleanly from left to right (0f..1f). */
    val revealFraction: Float = 1f,
    /** Opacity of the unrevealed tail (used by KARAOKE_SWEEP so upcoming text remains faintly visible). */
    val unrevealedAlpha: Float = 0f,
    /** Whether to draw this word in the user's highlight color (e.g. COLOR_GLOW, KARAOKE_SWEEP). */
    val useHighlightColor: Boolean = false,
    /** Subtle glow alpha (0f..1f) rendered behind the active word (COLOR_GLOW / SLIDING_BOX / ZOOM_BOX). */
    val glowAlpha: Float = 0f,
    /** Scale factor applied to this word's individual highlight box (ZOOM_BOX). */
    val highlightBoxScale: Float = 1f,
    /** Alpha applied to this word's individual highlight box (0f..1f). */
    val highlightBoxAlpha: Float = 1f
)

/**
 * Sentence-level transform + sliding highlight box interpolation state.
 */
data class CaptionAnimSentenceState(
    val alpha: Float = 1f,
    val scale: Float = 1f,
    val offsetYDp: Float = 0f,
    /** For SLIDING_BOX: previous word index (in sentence.words) that the pill glides from. */
    val boxFromWordIndex: Int = -1,
    /** For SLIDING_BOX: target word index (in sentence.words) that the pill glides to. */
    val boxToWordIndex: Int = -1,
    /** For SLIDING_BOX: eased interpolation factor (0f..1f) from `boxFrom` -> `boxTo`. */
    val boxSlideProgress: Float = 1f,
    /** For SLIDING_BOX: soft glow halo alpha (0f..1f) around the gliding pill. */
    val boxGlowAlpha: Float = 0f,
    /** True when the animation draws a continuous sliding pill behind the row. */
    val hasSlidingBox: Boolean = false,
    /** True when a single-word pop animation should override sentence row to focus the active word. */
    val focusSingleWord: Boolean = false,
    val wordStates: List<CaptionAnimWordState> = emptyList()
)

/**
 * Declares which visual controllers belong to a given [CaptionAnimationStyle] so the Motion tab
 * displays ONLY the relevant color pickers, toggles, and sliders for the selected animation.
 */
data class CaptionAnimationCapabilities(
    val showTextColor: Boolean = false,
    val showHighlightBox: Boolean = false,
    val showActiveTintColor: Boolean = false,
    val isKaraokeTint: Boolean = false,
    val showGlow: Boolean = false,
    val showDimOpacity: Boolean = false,
    val showStroke: Boolean = false,
    val showShadow: Boolean = false,
    val showShadowOffsetY: Boolean = false
) {
    val hasAnyControls: Boolean
        get() = showTextColor || showHighlightBox || showActiveTintColor ||
            showGlow || showDimOpacity || showStroke || showShadow
}

object CaptionAnimationEngine {

    private const val FADE_IN_MS = 220f
    private const val FADE_OUT_MS = 220f
    private const val SLIDE_BOX_DURATION_MS = 180f
    private const val WORD_POP_DURATION_MS = 210f
    private const val WORD_BUILD_DURATION_MS = 190f
    private const val CLEAN_RISE_DURATION_MS = 220f
    private const val ZOOM_BOX_ENTRY_MS = 240f
    private const val COLOR_GLOW_PULSE_MS = 260f

    fun capabilitiesFor(style: CaptionAnimationStyle): CaptionAnimationCapabilities = when (style) {
        CaptionAnimationStyle.NONE -> CaptionAnimationCapabilities()

        CaptionAnimationStyle.TYPEWRITER -> CaptionAnimationCapabilities(
            showTextColor = true,
            showShadow = true,
            showShadowOffsetY = true
        )

        CaptionAnimationStyle.WORD_BUILD -> CaptionAnimationCapabilities(
            showTextColor = true,
            showStroke = true,
            showShadow = true
        )

        CaptionAnimationStyle.SPOTLIGHT_DIM -> CaptionAnimationCapabilities(
            showTextColor = true,
            showDimOpacity = true,
            showStroke = true,
            showShadow = true
        )

        CaptionAnimationStyle.WORD_POP -> CaptionAnimationCapabilities(
            showTextColor = true,
            showStroke = true,
            showShadow = true
        )

        CaptionAnimationStyle.SLIDING_BOX -> CaptionAnimationCapabilities(
            showHighlightBox = true,
            showGlow = true,
            showTextColor = true,
            showShadow = true
        )

        CaptionAnimationStyle.FADE -> CaptionAnimationCapabilities(
            showTextColor = true,
            showShadow = true,
            showShadowOffsetY = true
        )

        CaptionAnimationStyle.KARAOKE_SWEEP -> CaptionAnimationCapabilities(
            showActiveTintColor = true,
            isKaraokeTint = true,
            showDimOpacity = true,
            showShadow = true
        )

        CaptionAnimationStyle.CLEAN_RISE -> CaptionAnimationCapabilities(
            showTextColor = true,
            showStroke = true,
            showShadow = true
        )

        CaptionAnimationStyle.COLOR_GLOW -> CaptionAnimationCapabilities(
            showActiveTintColor = true,
            isKaraokeTint = false,
            showGlow = true,
            showTextColor = true,
            showShadow = true
        )

        CaptionAnimationStyle.ZOOM_BOX -> CaptionAnimationCapabilities(
            showHighlightBox = true,
            showGlow = true,
            showTextColor = true,
            showStroke = true,
            showShadow = true
        )
    }

    /**
     * Applies each reference video's complete authentic visual styling (text color, shadow,
     * border/stroke, highlight pill color/radius/size, glow, and dim opacity) along with its
     * motion style.
     */
    fun applyAnimationPreset(
        style: CaptionAnimationStyle,
        current: CaptionStyleSettings
    ): CaptionStyleSettings = when (style) {
        CaptionAnimationStyle.NONE -> current.copy(animationStyle = CaptionAnimationStyle.NONE)

        // Video 1 (WA0012): Bold crisp white text + rich dark drop shadow, no box, no heavy stroke
        CaptionAnimationStyle.TYPEWRITER -> current.copy(
            animationStyle = style,
            highlightEnabled = false,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = false,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 85,
            shadowBlurRadius = 12,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 4,
            animGlowEnabled = false
        )

        // Video 2 (WA0013): Crisp white text + sharp black outline stroke + soft drop shadow
        CaptionAnimationStyle.WORD_BUILD -> current.copy(
            animationStyle = style,
            highlightEnabled = false,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = true,
            strokePaintMode = CaptionPaintMode.COLOR,
            strokeColorArgb = 0xFF000000L,
            strokeWidth = 6,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 65,
            shadowBlurRadius = 8,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 3,
            animGlowEnabled = false
        )

        // Video 3 (WA0016): Bright white active/spoken + dimmed upcoming + black outline + soft shadow
        CaptionAnimationStyle.SPOTLIGHT_DIM -> current.copy(
            animationStyle = style,
            highlightEnabled = false,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = true,
            strokePaintMode = CaptionPaintMode.COLOR,
            strokeColorArgb = 0xFF000000L,
            strokeWidth = 5,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 70,
            shadowBlurRadius = 10,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 3,
            animDimOpacityPercent = 30,
            animGlowEnabled = false
        )

        // Video 4 (WA0015): Centered bold single white word + thin edge stroke + strong dark shadow
        CaptionAnimationStyle.WORD_POP -> current.copy(
            animationStyle = style,
            highlightEnabled = false,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = true,
            strokePaintMode = CaptionPaintMode.COLOR,
            strokeColorArgb = 0xFF000000L,
            strokeWidth = 4,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 85,
            shadowBlurRadius = 12,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 4,
            animGlowEnabled = false
        )

        // Video 5 (WA0018): Crisp white text + glowing purple sliding pill highlight + soft shadow
        CaptionAnimationStyle.SLIDING_BOX -> current.copy(
            animationStyle = style,
            highlightEnabled = true,
            highlightColorArgb = 0xFF9B26FFL,
            highlightRadiusPercent = 34,
            highlightSizePercent = 28,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = false,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 70,
            shadowBlurRadius = 8,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 3,
            animGlowEnabled = true,
            animGlowIntensityPercent = 65
        )

        // Video 6 (WA0017): Clean bold white text + smooth soft ambient dark shadow
        CaptionAnimationStyle.FADE -> current.copy(
            animationStyle = style,
            highlightEnabled = false,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = false,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 80,
            shadowBlurRadius = 11,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 3,
            animGlowEnabled = false
        )

        // Video 7 (WA0019): Vibrant yellow karaoke sweep over translucent upcoming + soft shadow
        CaptionAnimationStyle.KARAOKE_SWEEP -> current.copy(
            animationStyle = style,
            highlightEnabled = true,
            highlightColorArgb = 0xFFFFE135L,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = false,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 72,
            shadowBlurRadius = 9,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 3,
            animDimOpacityPercent = 30,
            animGlowEnabled = false
        )

        // Video 8 (WA0022): Clean white text + light crisp outline + gentle drop shadow
        CaptionAnimationStyle.CLEAN_RISE -> current.copy(
            animationStyle = style,
            highlightEnabled = false,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = true,
            strokePaintMode = CaptionPaintMode.COLOR,
            strokeColorArgb = 0xFF000000L,
            strokeWidth = 4,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 60,
            shadowBlurRadius = 8,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 2,
            animGlowEnabled = false
        )

        // Video 9 (WA0020): Crisp white sentence + glowing amber active word tint + dark shadow
        CaptionAnimationStyle.COLOR_GLOW -> current.copy(
            animationStyle = style,
            highlightEnabled = true,
            highlightColorArgb = 0xFFFFB800L,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = false,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 75,
            shadowBlurRadius = 10,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 3,
            animGlowEnabled = true,
            animGlowIntensityPercent = 80
        )

        // Video 10 (WA0021): Bold white text + crisp black stroke + glowing rounded word box + shadow
        CaptionAnimationStyle.ZOOM_BOX -> current.copy(
            animationStyle = style,
            highlightEnabled = true,
            highlightColorArgb = 0xFFFFD60AL,
            highlightRadiusPercent = 30,
            highlightSizePercent = 24,
            textColorEnabled = true,
            textColorPaintMode = CaptionPaintMode.COLOR,
            textColorArgb = 0xFFFFFFFFL,
            strokeEnabled = true,
            strokePaintMode = CaptionPaintMode.COLOR,
            strokeColorArgb = 0xFF000000L,
            strokeWidth = 5,
            shadowEnabled = true,
            shadowColorArgb = 0xFF000000L,
            shadowOpacityPercent = 70,
            shadowBlurRadius = 9,
            shadowOuterGlowEnabled = false,
            shadowOffsetX = 0,
            shadowOffsetY = 3,
            animGlowEnabled = true,
            animGlowIntensityPercent = 45
        )
    }

    fun easeOutCubic(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return 1f - (1f - x).pow(3)
    }

    fun easeInOutCubic(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) {
            4f * x * x * x
        } else {
            1f - (-2f * x + 2f).pow(3) / 2f
        }
    }

    fun easeOutBack(t: Float, overshoot: Float = 1.45f): Float {
        val x = t.coerceIn(0f, 1f)
        val c3 = overshoot + 1f
        return 1f + c3 * (x - 1f).pow(3) + overshoot * (x - 1f).pow(2)
    }

    fun lerp(start: Float, end: Float, t: Float): Float = start + (end - start) * t

    /**
     * Splits text into Unicode grapheme clusters so Devanagari/Bengali combining matras
     * never split mid-glyph during typewriter character stepping.
     */
    fun countGraphemes(text: String): Int {
        if (text.isEmpty()) return 0
        val iterator = BreakIterator.getCharacterInstance(Locale.getDefault())
        iterator.setText(text)
        var count = 0
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            if (end > start) count++
            start = end
            end = iterator.next()
        }
        return max(1, count)
    }

    fun computeSentenceState(
        style: CaptionAnimationStyle,
        sentence: TimedSentence,
        activeWordIndex: Int,
        timeMs: Long,
        highlightEnabled: Boolean,
        dimOpacityPercent: Int = 30,
        glowEnabled: Boolean = true,
        glowIntensityPercent: Int = 65
    ): CaptionAnimSentenceState {
        val wordCount = sentence.words.size
        if (wordCount == 0) {
            return CaptionAnimSentenceState()
        }

        val sentenceDur = max(120f, (sentence.endMs - sentence.startMs).toFloat())
        val elapsedSentence = (timeMs - sentence.startMs).coerceAtLeast(0L).toFloat()
        val remainingSentence = (sentence.endMs - timeMs).coerceAtLeast(0L).toFloat()
        val clampedActiveIdx = activeWordIndex.coerceIn(0, wordCount - 1)
        val dimAlpha = (dimOpacityPercent.coerceIn(5, 85) / 100f)
        val glowFactor = if (glowEnabled) (glowIntensityPercent.coerceIn(0, 100) / 100f) else 0f

        return when (style) {
            CaptionAnimationStyle.NONE -> {
                CaptionAnimSentenceState(
                    wordStates = List(wordCount) { CaptionAnimWordState() }
                )
            }

            CaptionAnimationStyle.TYPEWRITER -> {
                val wordStates = sentence.words.mapIndexed { idx, w ->
                    when {
                        idx < clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 1f,
                            revealFraction = 1f
                        )
                        idx > clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 0f,
                            revealFraction = 0f
                        )
                        else -> {
                            val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                            val revealWindow = (wDur * 0.82f).coerceAtLeast(40f)
                            val rawProg = ((timeMs - w.startMs).coerceAtLeast(0L) / revealWindow)
                                .coerceIn(0f, 1f)
                            val totalGraphemes = countGraphemes(w.text)
                            val shownGraphemes = max(1, (rawProg * totalGraphemes + 0.35f).toInt())
                                .coerceAtMost(totalGraphemes)
                            val stepped = shownGraphemes.toFloat() / totalGraphemes.toFloat()
                            CaptionAnimWordState(
                                alpha = 1f,
                                revealFraction = stepped
                            )
                        }
                    }
                }
                CaptionAnimSentenceState(wordStates = wordStates)
            }

            CaptionAnimationStyle.WORD_BUILD -> {
                val wordStates = sentence.words.mapIndexed { idx, w ->
                    when {
                        idx < clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 1f,
                            scale = 1f
                        )
                        idx > clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 0f,
                            scale = 0.94f
                        )
                        else -> {
                            val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                            val window = min(WORD_BUILD_DURATION_MS, wDur * 0.7f).coerceAtLeast(45f)
                            val p = easeOutCubic(((timeMs - w.startMs).coerceAtLeast(0L) / window).coerceIn(0f, 1f))
                            CaptionAnimWordState(
                                alpha = lerp(0.28f, 1f, p),
                                scale = lerp(0.92f, 1f, p),
                                highlightBoxAlpha = p
                            )
                        }
                    }
                }
                CaptionAnimSentenceState(wordStates = wordStates)
            }

            CaptionAnimationStyle.SPOTLIGHT_DIM -> {
                val wordStates = sentence.words.mapIndexed { idx, w ->
                    when {
                        idx < clampedActiveIdx -> CaptionAnimWordState(alpha = 1f)
                        idx > clampedActiveIdx -> CaptionAnimWordState(alpha = dimAlpha)
                        else -> {
                            val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                            val window = min(140f, wDur * 0.45f).coerceAtLeast(35f)
                            val p = easeOutCubic(((timeMs - w.startMs).coerceAtLeast(0L) / window).coerceIn(0f, 1f))
                            CaptionAnimWordState(
                                alpha = lerp(max(dimAlpha, 0.45f), 1f, p),
                                highlightBoxAlpha = p
                            )
                        }
                    }
                }
                CaptionAnimSentenceState(wordStates = wordStates)
            }

            CaptionAnimationStyle.WORD_POP -> {
                val activeW = sentence.words[clampedActiveIdx]
                val wDur = max(80f, (activeW.endMs - activeW.startMs).toFloat())
                val popWin = min(WORD_POP_DURATION_MS, wDur * 0.6f).coerceAtLeast(45f)
                val p = ((timeMs - activeW.startMs).coerceAtLeast(0L) / popWin).coerceIn(0f, 1f)
                val scale = lerp(0.72f, 1f, easeOutBack(p, overshoot = 1.65f))
                val alpha = easeOutCubic((p * 2.2f).coerceIn(0f, 1f))
                val wordStates = sentence.words.mapIndexed { idx, _ ->
                    if (idx == clampedActiveIdx) {
                        CaptionAnimWordState(
                            alpha = alpha,
                            scale = scale,
                            highlightBoxScale = scale,
                            highlightBoxAlpha = alpha
                        )
                    } else {
                        CaptionAnimWordState(alpha = 0f, scale = 0.8f)
                    }
                }
                CaptionAnimSentenceState(
                    focusSingleWord = true,
                    wordStates = wordStates
                )
            }

            CaptionAnimationStyle.SLIDING_BOX -> {
                val activeW = sentence.words[clampedActiveIdx]
                val wDur = max(60f, (activeW.endMs - activeW.startMs).toFloat())
                val slideWin = min(SLIDE_BOX_DURATION_MS, wDur * 0.55f).coerceAtLeast(40f)
                val rawP = ((timeMs - activeW.startMs).coerceAtLeast(0L) / slideWin).coerceIn(0f, 1f)
                val easedP = easeOutCubic(rawP)
                val fromIdx = if (clampedActiveIdx > 0) clampedActiveIdx - 1 else clampedActiveIdx
                val wordStates = sentence.words.mapIndexed { idx, _ ->
                    val isActive = idx == clampedActiveIdx
                    CaptionAnimWordState(
                        alpha = 1f,
                        scale = if (isActive) lerp(1.0f, 1.03f, easedP) else 1f,
                        glowAlpha = if (isActive) glowFactor * 0.65f else 0f
                    )
                }
                CaptionAnimSentenceState(
                    boxFromWordIndex = fromIdx,
                    boxToWordIndex = clampedActiveIdx,
                    boxSlideProgress = if (fromIdx == clampedActiveIdx) 1f else easedP,
                    boxGlowAlpha = glowFactor * 0.55f,
                    hasSlidingBox = highlightEnabled,
                    wordStates = wordStates
                )
            }

            CaptionAnimationStyle.FADE -> {
                val fadeInWin = min(FADE_IN_MS, sentenceDur * 0.28f).coerceAtLeast(40f)
                val fadeOutWin = min(FADE_OUT_MS, sentenceDur * 0.26f).coerceAtLeast(40f)
                val inP = easeOutCubic((elapsedSentence / fadeInWin).coerceIn(0f, 1f))
                val outP = easeOutCubic((remainingSentence / fadeOutWin).coerceIn(0f, 1f))
                val alpha = min(inP, outP)
                val offsetYDp = lerp(5f, 0f, inP) - lerp(0f, 3f, 1f - outP)
                CaptionAnimSentenceState(
                    alpha = alpha,
                    offsetYDp = offsetYDp,
                    wordStates = List(wordCount) {
                        CaptionAnimWordState(alpha = 1f, highlightBoxAlpha = alpha)
                    }
                )
            }

            CaptionAnimationStyle.KARAOKE_SWEEP -> {
                val wordStates = sentence.words.mapIndexed { idx, w ->
                    when {
                        idx < clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 1f,
                            revealFraction = 1f,
                            unrevealedAlpha = dimAlpha,
                            useHighlightColor = true
                        )
                        idx > clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 1f,
                            revealFraction = 0f,
                            unrevealedAlpha = dimAlpha,
                            useHighlightColor = true
                        )
                        else -> {
                            val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                            val p = ((timeMs - w.startMs).coerceAtLeast(0L) / (wDur * 0.9f))
                                .coerceIn(0f, 1f)
                            CaptionAnimWordState(
                                alpha = 1f,
                                revealFraction = easeInOutCubic(p),
                                unrevealedAlpha = dimAlpha,
                                useHighlightColor = true,
                                scale = lerp(1.0f, 1.04f, kotlin.math.sin(p * Math.PI).toFloat())
                            )
                        }
                    }
                }
                CaptionAnimSentenceState(wordStates = wordStates)
            }

            CaptionAnimationStyle.CLEAN_RISE -> {
                val wordStates = sentence.words.mapIndexed { idx, w ->
                    when {
                        idx < clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 1f,
                            offsetYDp = 0f
                        )
                        idx > clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 0f,
                            offsetYDp = 10f
                        )
                        else -> {
                            val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                            val win = min(CLEAN_RISE_DURATION_MS, wDur * 0.72f).coerceAtLeast(45f)
                            val p = easeOutCubic(((timeMs - w.startMs).coerceAtLeast(0L) / win).coerceIn(0f, 1f))
                            CaptionAnimWordState(
                                alpha = p,
                                offsetYDp = lerp(10f, 0f, p),
                                highlightBoxAlpha = p
                            )
                        }
                    }
                }
                CaptionAnimSentenceState(wordStates = wordStates)
            }

            CaptionAnimationStyle.COLOR_GLOW -> {
                val wordStates = sentence.words.mapIndexed { idx, w ->
                    val isActive = idx == clampedActiveIdx
                    if (isActive) {
                        val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                        val win = min(COLOR_GLOW_PULSE_MS, wDur * 0.65f).coerceAtLeast(45f)
                        val p = ((timeMs - w.startMs).coerceAtLeast(0L) / win).coerceIn(0f, 1f)
                        val bump = kotlin.math.sin(p * Math.PI).toFloat()
                        CaptionAnimWordState(
                            alpha = 1f,
                            scale = 1f + bump * 0.08f,
                            useHighlightColor = true,
                            glowAlpha = glowFactor * lerp(1.0f, 0.45f, p)
                        )
                    } else {
                        CaptionAnimWordState(
                            alpha = 0.92f,
                            scale = 1f,
                            useHighlightColor = false,
                            glowAlpha = 0f
                        )
                    }
                }
                CaptionAnimSentenceState(wordStates = wordStates)
            }

            CaptionAnimationStyle.ZOOM_BOX -> {
                val entryWin = min(ZOOM_BOX_ENTRY_MS, sentenceDur * 0.32f).coerceAtLeast(50f)
                val entryP = (elapsedSentence / entryWin).coerceIn(0f, 1f)
                val sentenceScale = lerp(0.84f, 1f, easeOutBack(entryP, overshoot = 1.35f))
                val sentenceAlpha = easeOutCubic((entryP * 1.8f).coerceIn(0f, 1f))
                val wordStates = sentence.words.mapIndexed { idx, w ->
                    val isActive = idx == clampedActiveIdx
                    if (isActive) {
                        val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                        val boxWin = min(150f, wDur * 0.5f).coerceAtLeast(35f)
                        val bp = ((timeMs - w.startMs).coerceAtLeast(0L) / boxWin).coerceIn(0f, 1f)
                        CaptionAnimWordState(
                            alpha = 1f,
                            scale = lerp(1.0f, 1.05f, easeOutBack(bp, 1.2f)),
                            highlightBoxScale = lerp(0.75f, 1f, easeOutBack(bp, 1.3f)),
                            highlightBoxAlpha = easeOutCubic(bp),
                            glowAlpha = glowFactor * 0.65f
                        )
                    } else {
                        CaptionAnimWordState(alpha = 1f, highlightBoxAlpha = 0f)
                    }
                }
                CaptionAnimSentenceState(
                    alpha = sentenceAlpha,
                    scale = sentenceScale,
                    wordStates = wordStates
                )
            }
        }
    }

    /**
     * Computes animation state for a single isolated word (used when Row View is WORD).
     */
    fun computeSingleWordState(
        style: CaptionAnimationStyle,
        word: TimedWord,
        timeMs: Long,
        dimOpacityPercent: Int = 30,
        glowEnabled: Boolean = true,
        glowIntensityPercent: Int = 65
    ): CaptionAnimWordState {
        val wDur = max(60f, (word.endMs - word.startMs).toFloat())
        val elapsed = (timeMs - word.startMs).coerceAtLeast(0L).toFloat()
        val remaining = (word.endMs - timeMs).coerceAtLeast(0L).toFloat()
        val dimAlpha = (dimOpacityPercent.coerceIn(5, 85) / 100f)
        val glowFactor = if (glowEnabled) (glowIntensityPercent.coerceIn(0, 100) / 100f) else 0f

        return when (style) {
            CaptionAnimationStyle.NONE -> CaptionAnimWordState()

            CaptionAnimationStyle.TYPEWRITER -> {
                val revealWindow = (wDur * 0.78f).coerceAtLeast(40f)
                val rawProg = (elapsed / revealWindow).coerceIn(0f, 1f)
                val totalGraphemes = countGraphemes(word.text)
                val shown = max(1, (rawProg * totalGraphemes + 0.35f).toInt()).coerceAtMost(totalGraphemes)
                CaptionAnimWordState(
                    alpha = 1f,
                    revealFraction = shown.toFloat() / totalGraphemes.toFloat()
                )
            }

            CaptionAnimationStyle.WORD_BUILD -> {
                val win = min(WORD_BUILD_DURATION_MS, wDur * 0.65f).coerceAtLeast(40f)
                val p = easeOutCubic((elapsed / win).coerceIn(0f, 1f))
                CaptionAnimWordState(
                    alpha = lerp(0.28f, 1f, p),
                    scale = lerp(0.92f, 1f, p),
                    highlightBoxAlpha = p
                )
            }

            CaptionAnimationStyle.SPOTLIGHT_DIM -> {
                val win = min(140f, wDur * 0.45f).coerceAtLeast(35f)
                val p = easeOutCubic((elapsed / win).coerceIn(0f, 1f))
                CaptionAnimWordState(
                    alpha = lerp(max(dimAlpha, 0.45f), 1f, p),
                    highlightBoxAlpha = p
                )
            }

            CaptionAnimationStyle.WORD_POP -> {
                val win = min(WORD_POP_DURATION_MS, wDur * 0.6f).coerceAtLeast(45f)
                val p = (elapsed / win).coerceIn(0f, 1f)
                val scale = lerp(0.72f, 1f, easeOutBack(p, overshoot = 1.65f))
                val alpha = easeOutCubic((p * 2.2f).coerceIn(0f, 1f))
                CaptionAnimWordState(
                    alpha = alpha,
                    scale = scale,
                    highlightBoxScale = scale,
                    highlightBoxAlpha = alpha
                )
            }

            CaptionAnimationStyle.SLIDING_BOX -> {
                val win = min(SLIDE_BOX_DURATION_MS, wDur * 0.5f).coerceAtLeast(40f)
                val p = easeOutCubic((elapsed / win).coerceIn(0f, 1f))
                CaptionAnimWordState(
                    alpha = 1f,
                    scale = lerp(0.95f, 1.02f, p),
                    glowAlpha = glowFactor * 0.65f,
                    highlightBoxScale = lerp(0.85f, 1f, p),
                    highlightBoxAlpha = 1f
                )
            }

            CaptionAnimationStyle.FADE -> {
                val inWin = min(180f, wDur * 0.35f).coerceAtLeast(35f)
                val outWin = min(160f, wDur * 0.3f).coerceAtLeast(35f)
                val inP = easeOutCubic((elapsed / inWin).coerceIn(0f, 1f))
                val outP = easeOutCubic((remaining / outWin).coerceIn(0f, 1f))
                val alpha = min(inP, outP)
                CaptionAnimWordState(
                    alpha = alpha,
                    offsetYDp = lerp(5f, 0f, inP),
                    highlightBoxAlpha = alpha
                )
            }

            CaptionAnimationStyle.KARAOKE_SWEEP -> {
                val p = (elapsed / (wDur * 0.88f)).coerceIn(0f, 1f)
                CaptionAnimWordState(
                    alpha = 1f,
                    revealFraction = easeInOutCubic(p),
                    unrevealedAlpha = dimAlpha,
                    useHighlightColor = true,
                    scale = lerp(1.0f, 1.04f, kotlin.math.sin(p * Math.PI).toFloat())
                )
            }

            CaptionAnimationStyle.CLEAN_RISE -> {
                val win = min(CLEAN_RISE_DURATION_MS, wDur * 0.7f).coerceAtLeast(45f)
                val p = easeOutCubic((elapsed / win).coerceIn(0f, 1f))
                CaptionAnimWordState(
                    alpha = p,
                    offsetYDp = lerp(10f, 0f, p),
                    highlightBoxAlpha = p
                )
            }

            CaptionAnimationStyle.COLOR_GLOW -> {
                val win = min(COLOR_GLOW_PULSE_MS, wDur * 0.65f).coerceAtLeast(45f)
                val p = (elapsed / win).coerceIn(0f, 1f)
                val bump = kotlin.math.sin(p * Math.PI).toFloat()
                CaptionAnimWordState(
                    alpha = 1f,
                    scale = 1f + bump * 0.08f,
                    useHighlightColor = true,
                    glowAlpha = glowFactor * lerp(1.0f, 0.45f, p)
                )
            }

            CaptionAnimationStyle.ZOOM_BOX -> {
                val win = min(190f, wDur * 0.55f).coerceAtLeast(40f)
                val p = (elapsed / win).coerceIn(0f, 1f)
                val scale = lerp(0.8f, 1.04f, easeOutBack(p, 1.35f))
                CaptionAnimWordState(
                    alpha = easeOutCubic((p * 1.8f).coerceIn(0f, 1f)),
                    scale = scale,
                    highlightBoxScale = scale,
                    highlightBoxAlpha = easeOutCubic(p),
                    glowAlpha = glowFactor * 0.65f
                )
            }
        }
    }
}
