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
    /** Subtle glow alpha (0f..1f) rendered behind the active word (COLOR_GLOW / SLIDING_BOX). */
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
    /** True when the animation draws a continuous sliding pill behind the row. */
    val hasSlidingBox: Boolean = false,
    /** True when a single-word pop animation should override sentence row to focus the active word. */
    val focusSingleWord: Boolean = false,
    val wordStates: List<CaptionAnimWordState> = emptyList()
)

object CaptionAnimationEngine {

    private const val FADE_IN_MS = 220f
    private const val FADE_OUT_MS = 220f
    private const val SLIDE_BOX_DURATION_MS = 180f
    private const val WORD_POP_DURATION_MS = 210f
    private const val WORD_BUILD_DURATION_MS = 190f
    private const val CLEAN_RISE_DURATION_MS = 220f
    private const val ZOOM_BOX_ENTRY_MS = 240f
    private const val COLOR_GLOW_PULSE_MS = 260f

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
        highlightEnabled: Boolean
    ): CaptionAnimSentenceState {
        val wordCount = sentence.words.size
        if (wordCount == 0) {
            return CaptionAnimSentenceState()
        }

        val sentenceDur = max(120f, (sentence.endMs - sentence.startMs).toFloat())
        val elapsedSentence = (timeMs - sentence.startMs).coerceAtLeast(0L).toFloat()
        val remainingSentence = (sentence.endMs - timeMs).coerceAtLeast(0L).toFloat()
        val clampedActiveIdx = activeWordIndex.coerceIn(0, wordCount - 1)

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
                            // Finish revealing slightly before the word ends so it's readable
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
                        idx > clampedActiveIdx -> CaptionAnimWordState(alpha = 0.30f)
                        else -> {
                            val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                            val window = min(140f, wDur * 0.45f).coerceAtLeast(35f)
                            val p = easeOutCubic(((timeMs - w.startMs).coerceAtLeast(0L) / window).coerceIn(0f, 1f))
                            CaptionAnimWordState(
                                alpha = lerp(0.45f, 1f, p),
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
                        glowAlpha = if (isActive) 0.55f else 0f
                    )
                }
                CaptionAnimSentenceState(
                    boxFromWordIndex = fromIdx,
                    boxToWordIndex = clampedActiveIdx,
                    boxSlideProgress = if (fromIdx == clampedActiveIdx) 1f else easedP,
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
                            unrevealedAlpha = 0.28f,
                            useHighlightColor = true
                        )
                        idx > clampedActiveIdx -> CaptionAnimWordState(
                            alpha = 1f,
                            revealFraction = 0f,
                            unrevealedAlpha = 0.28f,
                            useHighlightColor = true
                        )
                        else -> {
                            val wDur = max(60f, (w.endMs - w.startMs).toFloat())
                            val p = ((timeMs - w.startMs).coerceAtLeast(0L) / (wDur * 0.9f))
                                .coerceIn(0f, 1f)
                            CaptionAnimWordState(
                                alpha = 1f,
                                revealFraction = easeInOutCubic(p),
                                unrevealedAlpha = 0.28f,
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
                            glowAlpha = lerp(0.8f, 0.35f, p)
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
                            glowAlpha = 0.35f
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
        timeMs: Long
    ): CaptionAnimWordState {
        val wDur = max(60f, (word.endMs - word.startMs).toFloat())
        val elapsed = (timeMs - word.startMs).coerceAtLeast(0L).toFloat()
        val remaining = (word.endMs - timeMs).coerceAtLeast(0L).toFloat()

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
                    alpha = lerp(0.45f, 1f, p),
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
                    glowAlpha = 0.55f,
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
                    unrevealedAlpha = 0.28f,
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
                    glowAlpha = lerp(0.8f, 0.35f, p)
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
                    glowAlpha = 0.35f
                )
            }
        }
    }
}
