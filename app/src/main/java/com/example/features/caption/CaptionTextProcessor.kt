package com.example.features.caption

import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Offline caption post-processor that:
 * 1. Splits raw Whisper segments into sentence cues before stripping punctuation.
 * 2. Detects context emojis per word (from currency cues like `$` and word meanings like `lovely`).
 *    Never uses punctuation-symbol emojis (no comma, full stop, question mark, exclamation, or hyphen emojis).
 * 3. Strips ALL punctuation and symbols (`,`, `.`, `।`, `-`, `?`, `!`, quotes, brackets, etc.)
 *    so displayed captions and SRT text never contain punctuation symbols.
 *
 * Word-level emojis are ALWAYS computed and stored in [CaptionSegment.wordEmojis] during
 * generation, regardless of whether the user's Emoji display toggle is currently ON or OFF.
 */
object CaptionTextProcessor {

    private val blockedSymbolEmojis: Set<String> = setOf(
        "❓", "❔", "❗", "❕", "⁉", "⁉️", "‼", "‼️", "➖", "➕", "➗", "✖", "✖️", "🟰", "〰", "〰️"
    )

    private val sentenceSplitRegex = Regex("(?<=[.!?।॥])\\s+")
    private val whitespaceRegex = Regex("\\s+")
    private val wordSeparatorSymbols = Regex("[-–—_/\\\\|]+")
    private val currencyRegex = Regex("[$€£₹¥৳]")
    private val nonWordSymbolRegex = Regex("[^\\p{L}\\p{M}\\p{N}\\s]")

    private val wordEmojiMap: Map<String, String> = mapOf(
        // Emotions & Love
        "lovely" to "😍",
        "love" to "❤️",
        "loved" to "❤️",
        "loving" to "🥰",
        "heart" to "❤️",
        "cute" to "🥰",
        "beautiful" to "✨",
        "pretty" to "🌸",
        "handsome" to "😎",
        "happy" to "😊",
        "glad" to "😊",
        "joy" to "😊",
        "smile" to "😄",
        "smiling" to "😄",
        "laugh" to "😂",
        "laughing" to "😂",
        "funny" to "🤣",
        "hilarious" to "🤣",
        "joke" to "😄",
        "sad" to "😢",
        "unhappy" to "😢",
        "cry" to "😭",
        "crying" to "😭",
        "tears" to "😭",
        "angry" to "😡",
        "mad" to "😠",
        "hate" to "😤",
        "scared" to "😱",
        "fear" to "😨",
        "shock" to "😱",
        "shocked" to "😱",
        "surprise" to "😲",
        "surprised" to "😲",
        "wow" to "🤩",
        "amazing" to "🤯",
        "incredible" to "🤯",
        "awesome" to "🔥",
        "great" to "🔥",
        "perfect" to "💯",
        "best" to "🏆",
        "good" to "👍",
        "nice" to "👍",
        "cool" to "😎",
        "bad" to "👎",
        "worst" to "👎",
        "wrong" to "❌",
        "yes" to "✅",
        "yeah" to "✅",
        "yep" to "✅",
        "ok" to "✅",
        "okay" to "✅",
        "no" to "❌",
        "nope" to "❌",
        "never" to "🚫",
        "stop" to "🛑",
        "sorry" to "🙏",
        "please" to "🙏",
        "thanks" to "🙏",
        "thank" to "🙏",
        "welcome" to "🤗",
        "kiss" to "😘",
        "hug" to "🤗",
        "broken" to "💔",
        "miss" to "🥺",
        "proud" to "🥹",
        "tired" to "😴",
        "sleepy" to "😴",
        "sick" to "🤒",
        "fever" to "🤒",
        "pain" to "😣",

        // Money & Business
        "dollar" to "💵",
        "dollars" to "💵",
        "usd" to "💵",
        "money" to "💰",
        "cash" to "💵",
        "currency" to "💱",
        "rupee" to "💵",
        "rupees" to "💵",
        "euro" to "💶",
        "euros" to "💶",
        "pound" to "💷",
        "pounds" to "💷",
        "rich" to "🤑",
        "wealth" to "💰",
        "wealthy" to "🤑",
        "profit" to "📈",
        "income" to "💰",
        "earn" to "💵",
        "earned" to "💵",
        "earning" to "💵",
        "salary" to "💵",
        "price" to "🏷️",
        "cost" to "💸",
        "pay" to "💳",
        "paid" to "💳",
        "payment" to "💳",
        "buy" to "🛒",
        "bought" to "🛍️",
        "sell" to "💰",
        "sold" to "💰",
        "sale" to "🏷️",
        "free" to "🆓",
        "discount" to "🏷️",
        "million" to "💰",
        "billion" to "🤑",
        "bank" to "🏦",
        "invest" to "📈",
        "business" to "💼",
        "growth" to "📈",
        "grow" to "📈",
        "drop" to "📉",
        "loss" to "📉",

        // Achievement, Energy & Reactions
        "fire" to "🔥",
        "hot" to "🔥",
        "lit" to "🔥",
        "boom" to "💥",
        "rocket" to "🚀",
        "launch" to "🚀",
        "fast" to "⚡",
        "quick" to "⚡",
        "speed" to "⚡",
        "power" to "⚡",
        "energy" to "⚡",
        "strong" to "💪",
        "strength" to "💪",
        "muscle" to "💪",
        "workout" to "💪",
        "gym" to "💪",
        "win" to "🏆",
        "won" to "🏆",
        "winner" to "🏆",
        "victory" to "🏆",
        "champion" to "🏆",
        "trophy" to "🏆",
        "medal" to "🥇",
        "king" to "👑",
        "queen" to "👑",
        "boss" to "👑",
        "star" to "⭐",
        "stars" to "⭐",
        "magic" to "✨",
        "shine" to "✨",
        "sparkle" to "✨",
        "party" to "🎉",
        "celebrate" to "🎉",
        "congrats" to "🎉",
        "congratulations" to "🎉",
        "birthday" to "🎂",
        "gift" to "🎁",
        "present" to "🎁",
        "goal" to "🎯",
        "target" to "🎯",
        "focus" to "🎯",
        "check" to "✅",
        "done" to "✅",
        "finished" to "✅",
        "success" to "🎉",
        "successful" to "🎉",
        "lucky" to "🍀",
        "luck" to "🍀",

        // Communication, Ideas & Tech
        "question" to "🤔",
        "questions" to "🤔",
        "ask" to "🤔",
        "answer" to "💡",
        "idea" to "💡",
        "ideas" to "💡",
        "tip" to "💡",
        "tips" to "💡",
        "smart" to "🧠",
        "brain" to "🧠",
        "mind" to "🧠",
        "think" to "🤔",
        "thinking" to "🤔",
        "wonder" to "🤔",
        "learn" to "📚",
        "study" to "📚",
        "book" to "📚",
        "books" to "📚",
        "read" to "📖",
        "write" to "✍️",
        "note" to "📝",
        "video" to "🎬",
        "videos" to "🎬",
        "movie" to "🎬",
        "film" to "🎬",
        "camera" to "📷",
        "photo" to "📸",
        "photos" to "📸",
        "picture" to "🖼️",
        "music" to "🎵",
        "song" to "🎵",
        "songs" to "🎶",
        "sing" to "🎤",
        "audio" to "🎧",
        "sound" to "🔊",
        "listen" to "🎧",
        "voice" to "🗣️",
        "speak" to "🗣️",
        "talk" to "💬",
        "chat" to "💬",
        "message" to "💬",
        "comment" to "💬",
        "comments" to "💬",
        "call" to "📞",
        "phone" to "📱",
        "mobile" to "📱",
        "app" to "📱",
        "computer" to "💻",
        "laptop" to "💻",
        "code" to "💻",
        "coding" to "💻",
        "ai" to "🤖",
        "robot" to "🤖",
        "game" to "🎮",
        "games" to "🎮",
        "gaming" to "🎮",
        "play" to "▶️",
        "watch" to "👀",
        "look" to "👀",
        "see" to "👀",
        "eye" to "👀",
        "eyes" to "👀",
        "subscribe" to "🔔",
        "bell" to "🔔",
        "notification" to "🔔",
        "share" to "🔁",
        "like" to "👍",
        "warning" to "⚠️",
        "careful" to "⚠️",
        "danger" to "⚠️",
        "alert" to "🚨",
        "secret" to "🔒",
        "lock" to "🔒",
        "locked" to "🔒",
        "key" to "🔑",
        "unlock" to "🔓",
        "link" to "🔗",
        "search" to "🔍",
        "find" to "🔍",

        // Time, Nature, Places, Food & Life
        "time" to "⏰",
        "clock" to "⏰",
        "wait" to "⏳",
        "soon" to "⏳",
        "today" to "📅",
        "tomorrow" to "📅",
        "morning" to "🌅",
        "sun" to "☀️",
        "sunny" to "☀️",
        "day" to "☀️",
        "night" to "🌙",
        "moon" to "🌙",
        "sleep" to "😴",
        "dream" to "💭",
        "rain" to "🌧️",
        "raining" to "🌧️",
        "snow" to "❄️",
        "cold" to "🥶",
        "storm" to "⛈️",
        "cloud" to "☁️",
        "flower" to "🌸",
        "flowers" to "💐",
        "rose" to "🌹",
        "tree" to "🌳",
        "world" to "🌍",
        "earth" to "🌍",
        "global" to "🌍",
        "home" to "🏠",
        "house" to "🏠",
        "work" to "💼",
        "job" to "💼",
        "office" to "🏢",
        "school" to "🏫",
        "car" to "🚗",
        "drive" to "🚗",
        "travel" to "✈️",
        "flight" to "✈️",
        "plane" to "✈️",
        "food" to "🍔",
        "eat" to "🍽️",
        "eating" to "🍽️",
        "hungry" to "😋",
        "delicious" to "😋",
        "yummy" to "😋",
        "coffee" to "☕",
        "tea" to "🍵",
        "water" to "💧",
        "drink" to "🥤",
        "pizza" to "🍕",
        "cake" to "🍰"
    )

    /**
     * Strips all punctuation and symbols from [rawText] without attaching emojis.
     */
    fun stripSymbols(rawText: String): String {
        return rawText
            .replace(wordSeparatorSymbols, " ")
            .replace(nonWordSymbolRegex, "")
            .replace(whitespaceRegex, " ")
            .trim()
    }

    /**
     * Extracts clean symbol-free text AND word-level emojis from a raw sentence string.
     * Detects currency symbols (`$`, `€`, `£`, `₹`, etc.) BEFORE stripping them.
     * Never emits comma, full stop, question mark, exclamation, or hyphen symbol emojis.
     */
    fun extractCleanWordsAndEmojis(rawText: String): Pair<String, Map<Int, String>> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return "" to emptyMap()

        val rawTokens = trimmed
            .replace(wordSeparatorSymbols, " ")
            .split(whitespaceRegex)
            .filter { it.isNotEmpty() }

        val cleanWords = ArrayList<String>(rawTokens.size)
        val emojiMap = LinkedHashMap<Int, String>()

        for (rawToken in rawTokens) {
            val hasCurrencySymbol = currencyRegex.containsMatchIn(rawToken)
            val cleanWord = rawToken
                .replace(nonWordSymbolRegex, "")
                .trim()
            if (cleanWord.isEmpty()) continue

            val wordIndex = cleanWords.size
            cleanWords += cleanWord

            val lower = cleanWord.lowercase()
            val candidate = if (hasCurrencySymbol) "💵" else wordEmojiMap[lower]
            if (candidate != null && candidate !in blockedSymbolEmojis) {
                emojiMap[wordIndex] = candidate
            }
        }

        if (cleanWords.isEmpty()) return "" to emptyMap()
        return cleanWords.joinToString(" ") to emojiMap
    }

    /**
     * Computes word-level emojis for manually edited caption text without altering or
     * stripping any characters from the user's edited wording.
     */
    fun detectWordEmojisForText(text: String): Map<Int, String> {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return emptyMap()
        val words = cleaned.split(whitespaceRegex).filter { it.isNotEmpty() }
        val emojiMap = LinkedHashMap<Int, String>()
        words.forEachIndexed { idx, token ->
            val hasCurrencySymbol = currencyRegex.containsMatchIn(token)
            val lookupKey = token.replace(nonWordSymbolRegex, "").lowercase()
            val candidate = if (hasCurrencySymbol) "💵" else wordEmojiMap[lookupKey]
            if (candidate != null && candidate !in blockedSymbolEmojis) {
                emojiMap[idx] = candidate
            }
        }
        return emojiMap
    }

    /**
     * Splits raw Whisper segments on sentence boundaries, extracts per-word emojis FIRST,
     * and strips ALL symbols/punctuation from the resulting [CaptionSegment] texts.
     */
    fun processRawSegments(rawSegments: List<CaptionSegment>): List<CaptionSegment> {
        val output = mutableListOf<CaptionSegment>()
        var nextIndex = 1

        for (seg in rawSegments) {
            val trimmed = seg.text.trim().replace(whitespaceRegex, " ")
            if (trimmed.isEmpty()) continue

            val parts = trimmed.split(sentenceSplitRegex)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue

            val segDuration = max(200L, seg.endMs - seg.startMs)
            val totalWeight = parts.sumOf { it.length.toDouble() }.coerceAtLeast(1.0)
            val gapMs = if (parts.size > 1 && segDuration > parts.size * 350L) 140L else 0L
            val usableDuration = (segDuration - gapMs * (parts.size - 1)).coerceAtLeast(parts.size * 80L)

            var cursorMs = seg.startMs.coerceAtLeast(0L)
            parts.forEachIndexed { idx, partText ->
                val partDuration = if (idx == parts.lastIndex) {
                    (seg.endMs - cursorMs).coerceAtLeast(80L)
                } else {
                    ((partText.length.toDouble() / totalWeight) * usableDuration).roundToLong().coerceAtLeast(80L)
                }
                val partEnd = (cursorMs + partDuration).coerceAtLeast(cursorMs + 80L)

                val (cleanText, wordEmojis) = extractCleanWordsAndEmojis(partText)
                if (cleanText.isNotEmpty()) {
                    output += CaptionSegment(
                        index = nextIndex++,
                        startMs = cursorMs,
                        endMs = partEnd,
                        text = cleanText,
                        noSpeechProb = seg.noSpeechProb,
                        wordEmojis = wordEmojis
                    )
                }
                cursorMs = partEnd + gapMs
            }
        }

        return output
    }
}
