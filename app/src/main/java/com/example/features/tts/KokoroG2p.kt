package com.example.features.tts

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Offline American English Grapheme-to-Phoneme (G2P) and tokenizer for `onnx-community/Kokoro-82M-ONNX`.
 *
 * Uses bundled assets:
 * - `kokoro_tts/tokenizer.json` (exact 177-symbol IPA vocabulary)
 * - `kokoro_tts/us_gold.tsv.gz` (90,201 official Misaki US English words expanded to v0.19 IPA)
 *
 * Handles text normalization (numbers, years, currency, percentages, abbreviations),
 * inflection fallbacks (`-s`, `-ed`, `-ing`, `'s`), rule-based letter-to-IPA fallback for OOV words,
 * and natural sentence/clause chunking so every chunk stays safely under Kokoro's 510-token cap.
 */
class KokoroG2p private constructor(
    private val vocab: Map<Char, Long>,
    private val exactDict: Map<String, String>,
    private val lowerDict: Map<String, String>
) {

    enum class PauseType {
        NONE,
        COMMA,
        CLAUSE,
        SENTENCE,
        LINE,
        STANZA
    }

    data class PhonemeChunk(
        val text: String,
        val phonemes: String,
        val tokenIds: LongArray,
        val pauseType: PauseType
    )

    private data class RawSegment(
        val text: String,
        val pauseType: PauseType
    )

    /**
     * Tokenizes input into uniformly bounded chunks (`maxTokensPerChunk = 110`) so Kokoro's
     * duration predictor delivers steady pacing on both short lines and multi-paragraph scripts.
     */
    fun chunkAndTokenize(rawText: String, maxTokensPerChunk: Int = 110): List<PhonemeChunk> {
        val normalized = normalizeText(rawText)
        if (normalized.isBlank()) return emptyList()

        val rawPieces = splitIntoNaturalSegments(normalized)
        val chunks = mutableListOf<PhonemeChunk>()

        for ((piece, pauseType) in rawPieces) {
            val ipa = textToIpa(piece)
            val ids = encodeIpaToIds(ipa)
            if (ids.isEmpty()) continue

            if (ids.size <= maxTokensPerChunk) {
                chunks.add(
                    PhonemeChunk(
                        text = piece,
                        phonemes = ipa,
                        tokenIds = ids,
                        pauseType = pauseType
                    )
                )
            } else {
                // Sub-split long sentences evenly at commas/words so chunk length stays uniform
                val words = piece.split(Regex("\\s+")).filter { it.isNotBlank() }
                val buf = StringBuilder()
                val bufIds = ArrayList<Long>(maxTokensPerChunk)
                val bufIpa = StringBuilder()
                val spaceId = vocab[' '] ?: 16L

                for (word in words) {
                    val wordIpa = wordOrPunctToIpa(word)
                    val wordIds = encodeIpaToIds(wordIpa)
                    if (wordIds.isEmpty()) continue

                    val needed = if (bufIds.isEmpty()) wordIds.size else wordIds.size + 1
                    val endsWithComma = buf.isNotEmpty() && (buf.endsWith(",") || buf.endsWith(";"))
                    val hitSoftCommaBreak = endsWithComma && bufIds.size >= (maxTokensPerChunk * 0.58f).toInt()
                    val hitHardCap = bufIds.isNotEmpty() && bufIds.size + needed > maxTokensPerChunk

                    if (hitSoftCommaBreak || hitHardCap) {
                        chunks.add(
                            PhonemeChunk(
                                text = buf.toString().trim(),
                                phonemes = bufIpa.toString().trim(),
                                tokenIds = bufIds.toLongArray(),
                                pauseType = if (endsWithComma) PauseType.COMMA else PauseType.NONE
                            )
                        )
                        buf.clear()
                        bufIpa.clear()
                        bufIds.clear()
                    }
                    if (bufIds.isNotEmpty()) {
                        buf.append(' ')
                        bufIpa.append(' ')
                        bufIds.add(spaceId)
                    }
                    buf.append(word)
                    bufIpa.append(wordIpa)
                    val takeCount = minOf(wordIds.size, maxTokensPerChunk)
                    for (k in 0 until takeCount) {
                        bufIds.add(wordIds[k])
                    }
                }
                if (bufIds.isNotEmpty()) {
                    chunks.add(
                        PhonemeChunk(
                            text = buf.toString().trim(),
                            phonemes = bufIpa.toString().trim(),
                            tokenIds = bufIds.toLongArray(),
                            pauseType = pauseType
                        )
                    )
                }
            }
        }
        return chunks
    }

    private fun encodeIpaToIds(ipa: String): LongArray {
        val out = ArrayList<Long>(ipa.length + 4)
        var lastWasSpace = true
        for (ch in ipa) {
            val id = vocab[ch] ?: continue
            if (ch == ' ') {
                if (lastWasSpace) continue
                lastWasSpace = true
            } else {
                lastWasSpace = false
            }
            out.add(id)
        }
        // Trim trailing space token if present
        while (out.isNotEmpty() && out.last() == (vocab[' '] ?: 16L)) {
            out.removeAt(out.lastIndex)
        }
        return out.toLongArray()
    }

    private fun splitIntoNaturalSegments(text: String): List<RawSegment> {
        val result = mutableListOf<RawSegment>()
        val rawLines = text.split(Regex("\\r?\\n"))

        // Track lines plus whether a blank line (stanza break) follows
        val nonEmptyLines = mutableListOf<Pair<String, Boolean>>()
        var i = 0
        while (i < rawLines.size) {
            val trimmed = rawLines[i].trim()
            if (trimmed.isNotEmpty()) {
                var hasBlankAfter = false
                var j = i + 1
                while (j < rawLines.size && rawLines[j].isBlank()) {
                    hasBlankAfter = true
                    j++
                }
                nonEmptyLines.add(trimmed to hasBlankAfter)
            }
            i++
        }

        for ((lineIdx, pair) in nonEmptyLines.withIndex()) {
            val (line, hasBlankAfter) = pair
            val matcher = SENTENCE_REGEX.findAll(line).toList()
            if (matcher.isEmpty()) {
                val p = when {
                    lineIdx == nonEmptyLines.lastIndex -> PauseType.NONE
                    hasBlankAfter -> PauseType.STANZA
                    else -> PauseType.LINE
                }
                result.add(RawSegment(line, p))
                continue
            }

            matcher.forEachIndexed { segIdx, m ->
                val seg = m.value.trim()
                if (seg.isEmpty()) return@forEachIndexed
                val isLastSegOfLine = segIdx == matcher.lastIndex
                val last = seg.last()
                val pauseType = when {
                    isLastSegOfLine && lineIdx == nonEmptyLines.lastIndex -> PauseType.NONE
                    isLastSegOfLine && hasBlankAfter -> PauseType.STANZA
                    last == '?' || last == '!' || last == '.' || last == '…' -> PauseType.SENTENCE
                    last == ';' || last == ':' -> PauseType.CLAUSE
                    isLastSegOfLine -> PauseType.LINE
                    else -> PauseType.COMMA
                }
                result.add(RawSegment(seg, pauseType))
            }
        }

        if (result.isNotEmpty()) {
            val last = result.last()
            result[result.lastIndex] = last.copy(pauseType = PauseType.NONE)
        }
        return result
    }

    private fun normalizeText(raw: String): String {
        var s = raw
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace('\u2013', '-')
            .replace("\u2014", ", ")
            .replace("...", "…")
            .replace("&", " and ")
            .replace("+", " plus ")
            .replace("@", " at ")
            .replace("%", " percent ")
            .replace(Regex("[\t ]+"), " ")
            .trim()

        // Common abbreviations
        s = ABBREV_MAP.entries.fold(s) { acc, (regex, replacement) ->
            regex.replace(acc, replacement)
        }

        // Currency amounts ($12.50, $100)
        s = CURRENCY_REGEX.replace(s) { m ->
            val dollars = m.groupValues[1].replace(",", "")
            val cents = m.groupValues[2]
            val dNum = dollars.toLongOrNull()
            if (dNum == null) m.value
            else {
                val dWords = numberToWords(dNum) + if (dNum == 1L) " dollar" else " dollars"
                if (cents.isNotEmpty()) {
                    val cNum = cents.padEnd(2, '0').take(2).toLongOrNull() ?: 0L
                    if (cNum > 0L) "$dWords and ${numberToWords(cNum)} ${if (cNum == 1L) "cent" else "cents"}"
                    else dWords
                } else {
                    dWords
                }
            }
        }

        // Decimals (3.14 -> three point one four)
        s = DECIMAL_REGEX.replace(s) { m ->
            val whole = m.groupValues[1].replace(",", "").toLongOrNull() ?: return@replace m.value
            val frac = m.groupValues[2].map { digitWord(it) }.joinToString(" ")
            "${numberToWords(whole)} point $frac"
        }

        // Plain integers / years
        s = INTEGER_REGEX.replace(s) { m ->
            val rawDigits = m.groupValues[1].replace(",", "")
            val n = rawDigits.toLongOrNull() ?: return@replace m.value
            if (rawDigits.length == 4 && n in 1900L..2099L) {
                yearToWords(n.toInt())
            } else if (n in 0L..999_999_999_999L) {
                numberToWords(n)
            } else {
                rawDigits.map { digitWord(it) }.joinToString(" ")
            }
        }

        // Ordinals (1st, 2nd, 3rd, 4th)
        s = ORDINAL_REGEX.replace(s) { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            ordinalToWords(n)
        }

        return s.replace(Regex("[ \t]+"), " ").trim()
    }

    private fun textToIpa(text: String): String {
        val tokens = TOKEN_REGEX.findAll(text).map { it.value }.toList()
        val sb = StringBuilder()
        var prevWasWord = false

        for (tok in tokens) {
            val isPunct = tok.length == 1 && tok[0] in PUNCT_SET
            if (isPunct) {
                sb.append(tok)
                prevWasWord = false
            } else {
                val ipa = wordOrPunctToIpa(tok)
                if (ipa.isBlank()) continue
                if (prevWasWord || (sb.isNotEmpty() && sb.last() in PUNCT_SET)) {
                    sb.append(' ')
                }
                sb.append(ipa)
                prevWasWord = true
            }
        }
        return sb.toString().trim()
    }

    private fun wordOrPunctToIpa(token: String): String {
        val clean = token.trim()
        if (clean.isEmpty()) return ""

        // Hyphenated compound words
        if (clean.contains('-') && clean.length > 1) {
            return clean.split('-').filter { it.isNotBlank() }.joinToString(" ") { lookupWord(it) }
        }
        return lookupWord(clean)
    }

    private fun lookupWord(word: String): String {
        // 1. Exact case match (preserves acronyms like AI, USA, API, MP3, I)
        exactDict[word]?.let { return it }

        // 2. Common tech/spoken acronyms
        val upper = word.uppercase(Locale.US)
        ACRONYM_IPA[upper]?.let { return it }

        // 3. Lowercase dictionary match
        val lower = word.lowercase(Locale.US)
        lowerDict[lower]?.let { return it }

        // 4. Possessive ('s)
        if (lower.endsWith("'s") && lower.length > 2) {
            val stem = lower.dropLast(2)
            val stemIpa = lowerDict[stem] ?: exactDict[word.dropLast(2)]
            if (stemIpa != null) {
                return appendSuffixS(stemIpa)
            }
        }

        // 5. All-caps short acronym spelled letter-by-letter
        if (word.length in 2..5 && word.all { it.isUpperCase() }) {
            return word.map { LETTER_IPA[it.lowercaseChar()] ?: "" }.filter { it.isNotEmpty() }.joinToString(" ")
        }

        // 6. Morphological inflection fallback
        if (lower.endsWith("ing") && lower.length > 4) {
            val stem = lower.dropLast(3)
            val base = lowerDict[stem] ?: lowerDict[stem + "e"] ?: if (stem.length > 2 && stem.last() == stem[stem.lastIndex - 1]) lowerDict[stem.dropLast(1)] else null
            if (base != null) return base + "ɪŋ"
        }
        if (lower.endsWith("ed") && lower.length > 3) {
            val stem = lower.dropLast(2)
            val base = lowerDict[stem] ?: lowerDict[stem + "e"] ?: lowerDict[lower.dropLast(1)]
            if (base != null) return appendSuffixEd(base)
        }
        if (lower.endsWith("es") && lower.length > 3) {
            val stem = lower.dropLast(2)
            lowerDict[stem]?.let { return appendSuffixS(it) }
        }
        if (lower.endsWith("s") && !lower.endsWith("ss") && lower.length > 2) {
            val stem = lower.dropLast(1)
            lowerDict[stem]?.let { return appendSuffixS(it) }
        }
        if (lower.endsWith("ly") && lower.length > 4) {
            lowerDict[lower.dropLast(2)]?.let { return it + "li" }
        }
        if (lower.endsWith("er") && lower.length > 4) {
            val stem = lower.dropLast(2)
            val base = lowerDict[stem] ?: lowerDict[stem + "e"]
            if (base != null) return base + "əɹ"
        }

        // 7. Rule-based English letter-to-IPA fallback for completely unknown words
        return fallbackLettersToIpa(lower)
    }

    private fun appendSuffixS(baseIpa: String): String {
        val last = baseIpa.lastOrNull() ?: return baseIpa + "s"
        return when (last) {
            's', 'z', 'ʃ', 'ʒ', 'ʧ', 'ʤ' -> baseIpa + "ɪz"
            'p', 't', 'k', 'f', 'θ' -> baseIpa + "s"
            else -> baseIpa + "z"
        }
    }

    private fun appendSuffixEd(baseIpa: String): String {
        val last = baseIpa.lastOrNull() ?: return baseIpa + "d"
        return when (last) {
            't', 'd', 'ɾ' -> baseIpa + "ɪd"
            'p', 'k', 'f', 's', 'ʃ', 'ʧ', 'θ' -> baseIpa + "t"
            else -> baseIpa + "d"
        }
    }

    private fun fallbackLettersToIpa(word: String): String {
        val out = StringBuilder()
        var i = 0
        val n = word.length
        while (i < n) {
            val c = word[i]
            val next = if (i + 1 < n) word[i + 1] else '\u0000'
            val next2 = if (i + 2 < n) word[i + 2] else '\u0000'

            // Multi-letter patterns
            when {
                c == 't' && next == 'h' -> { out.append('θ'); i += 2 }
                c == 's' && next == 'h' -> { out.append('ʃ'); i += 2 }
                c == 'c' && next == 'h' -> { out.append('ʧ'); i += 2 }
                c == 'p' && next == 'h' -> { out.append('f'); i += 2 }
                c == 'n' && next == 'g' -> { out.append('ŋ'); i += 2 }
                c == 'q' && next == 'u' -> { out.append("kw"); i += 2 }
                c == 'c' && next == 'k' -> { out.append('k'); i += 2 }
                c == 'e' && next == 'e' -> { out.append('i'); i += 2 }
                c == 'e' && next == 'a' -> { out.append('i'); i += 2 }
                c == 'o' && next == 'o' -> { out.append('u'); i += 2 }
                c == 'o' && next == 'u' -> { out.append("aʊ"); i += 2 }
                c == 'o' && next == 'w' -> { out.append("oʊ"); i += 2 }
                c == 'o' && next == 'i' -> { out.append("ɔɪ"); i += 2 }
                c == 'o' && next == 'y' -> { out.append("ɔɪ"); i += 2 }
                c == 'a' && next == 'i' -> { out.append("eɪ"); i += 2 }
                c == 'a' && next == 'y' -> { out.append("eɪ"); i += 2 }
                c == 'a' && next == 'r' -> { out.append("ɑɹ"); i += 2 }
                c == 'o' && next == 'r' -> { out.append("ɔɹ"); i += 2 }
                c == 'e' && next == 'r' -> { out.append("əɹ"); i += 2 }
                c == 'i' && next == 'r' -> { out.append("ɜɹ"); i += 2 }
                c == 'u' && next == 'r' -> { out.append("ɜɹ"); i += 2 }
                c == 't' && next == 'i' && next2 == 'o' && i + 3 < n && word[i + 3] == 'n' -> {
                    out.append("ʃən"); i += 4
                }
                c == 'e' && i == n - 1 && n > 2 -> { i++ } // silent final 'e'
                c == next && c in "bcdfgklmnpstz" -> { out.append(singleConsonant(c)); i += 2 }
                else -> {
                    out.append(
                        when (c) {
                            'a' -> "æ"
                            'e' -> "ɛ"
                            'i' -> "ɪ"
                            'o' -> "ɑ"
                            'u' -> "ʌ"
                            'y' -> if (i == 0) "j" else "i"
                            'c' -> if (next in "eiy") "s" else "k"
                            'g' -> if (next in "eiy") "ʤ" else "ɡ"
                            'j' -> "ʤ"
                            'r' -> "ɹ"
                            'x' -> "ks"
                            '\'' -> ""
                            else -> if (c in 'a'..'z') singleConsonant(c) else ""
                        }
                    )
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun singleConsonant(c: Char): String = when (c) {
        'g' -> "ɡ"
        'r' -> "ɹ"
        'q' -> "k"
        else -> c.toString()
    }

    companion object {
        private const val ASSET_TOKENIZER = "kokoro_tts/tokenizer.json"
        private const val ASSET_GOLD_DICT = "kokoro_tts/us_gold.dict.bin"
        private const val ASSET_GOLD_DICT_FALLBACK = "kokoro_tts/us_gold.tsv"

        private val PUNCT_SET = setOf('.', ',', '!', '?', ';', ':', '—', '…', '"', '“', '”')
        private val SENTENCE_REGEX = Regex("[^.!?;:]+[.!?;:]*")
        private val TOKEN_REGEX = Regex("[A-Za-z]+(?:'[A-Za-z]+)*|[.,!?;:…\"]")
        private val CURRENCY_REGEX = Regex("\\$(\\d[\\d,]*)(?:\\.(\\d{1,2}))?")
        private val DECIMAL_REGEX = Regex("\\b(\\d[\\d,]*)\\.(\\d+)\\b")
        private val ORDINAL_REGEX = Regex("\\b(\\d+)(?:st|nd|rd|th)\\b", RegexOption.IGNORE_CASE)
        private val INTEGER_REGEX = Regex("\\b(\\d[\\d,]*)\\b")

        private val ABBREV_MAP = linkedMapOf(
            Regex("\\bMr\\.", RegexOption.IGNORE_CASE) to "Mister",
            Regex("\\bMrs\\.", RegexOption.IGNORE_CASE) to "Misses",
            Regex("\\bMs\\.", RegexOption.IGNORE_CASE) to "Miss",
            Regex("\\bDr\\.", RegexOption.IGNORE_CASE) to "Doctor",
            Regex("\\bProf\\.", RegexOption.IGNORE_CASE) to "Professor",
            Regex("\\bSt\\.", RegexOption.IGNORE_CASE) to "Saint",
            Regex("\\bvs\\.", RegexOption.IGNORE_CASE) to "versus",
            Regex("\\betc\\.", RegexOption.IGNORE_CASE) to "et cetera",
            Regex("\\be\\.g\\.", RegexOption.IGNORE_CASE) to "for example",
            Regex("\\bi\\.e\\.", RegexOption.IGNORE_CASE) to "that is"
        )

        private val LETTER_IPA = mapOf(
            'a' to "eɪ", 'b' to "bi", 'c' to "si", 'd' to "di", 'e' to "i",
            'f' to "ɛf", 'g' to "ʤi", 'h' to "eɪʧ", 'i' to "aɪ", 'j' to "ʤeɪ",
            'k' to "keɪ", 'l' to "ɛl", 'm' to "ɛm", 'n' to "ɛn", 'o' to "oʊ",
            'p' to "pi", 'q' to "kju", 'r' to "ɑɹ", 's' to "ɛs", 't' to "ti",
            'u' to "ju", 'v' to "vi", 'w' to "dˈʌbəlju", 'x' to "ɛks", 'y' to "waɪ",
            'z' to "zi"
        )

        private val ACRONYM_IPA = mapOf(
            "AI" to "eɪ aɪ",
            "TTS" to "ti ti ɛs",
            "API" to "eɪ pi aɪ",
            "MP3" to "ɛm pi θɹi",
            "PDF" to "pi di ɛf",
            "UI" to "ju aɪ",
            "UX" to "ju ɛks",
            "OK" to "oʊ keɪ",
            "USA" to "ju ɛs eɪ",
            "UK" to "ju keɪ",
            "ONNX" to "ˈɑnɪks",
            "CPU" to "si pi ju",
            "GPU" to "ʤi pi ju",
            "RAM" to "ɹæm",
            "HD" to "eɪʧ di",
            "FAQ" to "ɛf eɪ kju"
        )

        private val ONES = arrayOf(
            "", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
            "seventeen", "eighteen", "nineteen"
        )
        private val TENS = arrayOf(
            "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"
        )

        private fun digitWord(ch: Char): String = when (ch) {
            '0' -> "zero"
            in '1'..'9' -> ONES[ch - '0']
            else -> ""
        }

        private fun yearToWords(year: Int): String {
            if (year in 2000..2009) {
                val rem = year - 2000
                return if (rem == 0) "two thousand" else "two thousand ${ONES[rem]}"
            }
            val hi = year / 100
            val lo = year % 100
            return when {
                lo == 0 -> "${numberToWords(hi.toLong())} hundred"
                lo < 10 -> "${numberToWords(hi.toLong())} oh ${ONES[lo]}"
                else -> "${numberToWords(hi.toLong())} ${numberToWords(lo.toLong())}"
            }
        }

        private fun numberToWords(n: Long): String {
            if (n == 0L) return "zero"
            if (n < 0L) return "minus ${numberToWords(-n)}"
            val parts = mutableListOf<String>()
            var rem = n
            val billions = rem / 1_000_000_000L
            if (billions > 0) {
                parts.add("${underThousand(billions.toInt())} billion")
                rem %= 1_000_000_000L
            }
            val millions = rem / 1_000_000L
            if (millions > 0) {
                parts.add("${underThousand(millions.toInt())} million")
                rem %= 1_000_000L
            }
            val thousands = rem / 1_000L
            if (thousands > 0) {
                parts.add("${underThousand(thousands.toInt())} thousand")
                rem %= 1_000L
            }
            if (rem > 0) {
                parts.add(underThousand(rem.toInt()))
            }
            return parts.joinToString(" ")
        }

        private fun underThousand(n: Int): String {
            val h = n / 100
            val r = n % 100
            val hPart = if (h > 0) "${ONES[h]} hundred" else ""
            val rPart = when {
                r == 0 -> ""
                r < 20 -> ONES[r]
                else -> {
                    val t = TENS[r / 10]
                    val o = ONES[r % 10]
                    if (o.isEmpty()) t else "$t $o"
                }
            }
            return listOf(hPart, rPart).filter { it.isNotEmpty() }.joinToString(" ")
        }

        private fun ordinalToWords(n: Long): String {
            val base = numberToWords(n)
            return when {
                base.endsWith("one") -> base.dropLast(3) + "first"
                base.endsWith("two") -> base.dropLast(3) + "second"
                base.endsWith("three") -> base.dropLast(5) + "third"
                base.endsWith("five") -> base.dropLast(4) + "fifth"
                base.endsWith("eight") -> base + "h"
                base.endsWith("nine") -> base.dropLast(1) + "th"
                base.endsWith("twelve") -> base.dropLast(6) + "twelfth"
                base.endsWith("y") -> base.dropLast(1) + "ieth"
                else -> base + "th"
            }
        }

        @Volatile
        private var cachedInstance: KokoroG2p? = null

        fun getInstance(context: Context): KokoroG2p {
            cachedInstance?.let { return it }
            synchronized(this) {
                cachedInstance?.let { return it }
                val appCtx = context.applicationContext
                val vocab = loadVocab(appCtx)
                val (exact, lower) = loadDictionary(appCtx)
                val created = KokoroG2p(vocab, exact, lower)
                cachedInstance = created
                return created
            }
        }

        private fun loadVocab(context: Context): Map<Char, Long> {
            val text = context.assets.open(ASSET_TOKENIZER).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val vocabObj = JSONObject(text).getJSONObject("model").getJSONObject("vocab")
            val map = HashMap<Char, Long>(vocabObj.length())
            val keys = vocabObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k.length == 1) {
                    map[k[0]] = vocabObj.getLong(k)
                }
            }
            return map
        }

        private fun loadDictionary(context: Context): Pair<Map<String, String>, Map<String, String>> {
            val exact = HashMap<String, String>(95_000)
            val lower = HashMap<String, String>(95_000)
            val rawStream = runCatching { context.assets.open(ASSET_GOLD_DICT) }.getOrNull()
                ?: context.assets.open(ASSET_GOLD_DICT_FALLBACK)
            rawStream.use { raw ->
                val bis = java.io.BufferedInputStream(raw, 32 * 1024)
                bis.mark(4)
                val b0 = bis.read()
                val b1 = bis.read()
                bis.reset()
                val isGzip = (b0 == 0x1F && b1 == 0x8B)
                val decodedStream = if (isGzip) GZIPInputStream(bis, 32 * 1024) else bis
                decodedStream.use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8), 64 * 1024).use { br ->
                        while (true) {
                            val line = br.readLine() ?: break
                            val tab = line.indexOf('\t')
                            if (tab <= 0 || tab >= line.length - 1) continue
                            val word = line.substring(0, tab)
                            val ipa = line.substring(tab + 1)
                            exact[word] = ipa
                            lower.putIfAbsent(word.lowercase(Locale.US), ipa)
                        }
                    }
                }
            }
            return exact to lower
        }
    }
}
