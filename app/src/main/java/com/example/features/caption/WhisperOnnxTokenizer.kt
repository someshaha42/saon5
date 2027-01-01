package com.example.features.caption

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin Whisper byte-level BPE decoder backed by compact pre-decoded binary vocab tables
 * (`assets/whisper_tokenizer/whisper_multilingual.vocab.bin` and `whisper_en.vocab.bin`).
 *
 * Joining raw token bytes BEFORE UTF-8 decoding ensures multi-byte Devanagari (Hindi) and
 * Bengali (Bangla) characters reconstruct cleanly without mojibake.
 */
class WhisperOnnxTokenizer(
    val language: CaptionLanguage,
    private val tokenBytes: Array<ByteArray>,
    val sotTokenId: Int,
    val eosTokenId: Int,
    val langTokenId: Int?,
    val transcribeTokenId: Int?,
    val noTimestampsTokenId: Int,
    val timestampBeginTokenId: Int
) {
    val textVocabSize: Int get() = tokenBytes.size

    fun buildPrompt(useTimestamps: Boolean): LongArray {
        val ids = mutableListOf(sotTokenId.toLong())
        if (langTokenId != null) ids.add(langTokenId.toLong())
        if (transcribeTokenId != null) ids.add(transcribeTokenId.toLong())
        if (!useTimestamps) ids.add(noTimestampsTokenId.toLong())
        return ids.toLongArray()
    }

    fun isTimestampToken(tokenId: Int): Boolean {
        return tokenId >= timestampBeginTokenId && tokenId <= timestampBeginTokenId + 1500
    }

    fun timestampSeconds(tokenId: Int): Float {
        return (tokenId - timestampBeginTokenId) * 0.02f
    }

    fun decodeTokenBytes(tokenIds: List<Int>): String {
        if (tokenIds.isEmpty()) return ""
        val out = ByteArrayOutputStream(tokenIds.size * 4)
        for (id in tokenIds) {
            if (id in 0 until tokenBytes.size) {
                val b = tokenBytes[id]
                if (b.isNotEmpty()) out.write(b)
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        private const val MULTILINGUAL_ASSET = "whisper_tokenizer/whisper_multilingual.vocab.bin"
        private const val ENGLISH_ASSET = "whisper_tokenizer/whisper_en.vocab.bin"

        @Volatile
        private var cachedMultilingual: Array<ByteArray>? = null

        @Volatile
        private var cachedEnglish: Array<ByteArray>? = null

        fun loadForLanguage(context: Context, language: CaptionLanguage): WhisperOnnxTokenizer {
            return when (language) {
                CaptionLanguage.ENGLISH -> {
                    val bytes = cachedEnglish ?: loadBinaryVocab(context, ENGLISH_ASSET).also {
                        cachedEnglish = it
                    }
                    WhisperOnnxTokenizer(
                        language = CaptionLanguage.ENGLISH,
                        tokenBytes = bytes,
                        sotTokenId = 50257,
                        eosTokenId = 50256,
                        langTokenId = null,
                        transcribeTokenId = null,
                        noTimestampsTokenId = 50362,
                        timestampBeginTokenId = 50363
                    )
                }
                CaptionLanguage.HINDI -> {
                    val bytes = cachedMultilingual ?: loadBinaryVocab(context, MULTILINGUAL_ASSET).also {
                        cachedMultilingual = it
                    }
                    WhisperOnnxTokenizer(
                        language = CaptionLanguage.HINDI,
                        tokenBytes = bytes,
                        sotTokenId = 50258,
                        eosTokenId = 50257,
                        langTokenId = 50276,
                        transcribeTokenId = 50359,
                        noTimestampsTokenId = 50363,
                        timestampBeginTokenId = 50364
                    )
                }
                CaptionLanguage.BENGALI -> {
                    val bytes = cachedMultilingual ?: loadBinaryVocab(context, MULTILINGUAL_ASSET).also {
                        cachedMultilingual = it
                    }
                    WhisperOnnxTokenizer(
                        language = CaptionLanguage.BENGALI,
                        tokenBytes = bytes,
                        sotTokenId = 50258,
                        eosTokenId = 50257,
                        langTokenId = 50302,
                        transcribeTokenId = 50359,
                        noTimestampsTokenId = 50363,
                        timestampBeginTokenId = 50364
                    )
                }
            }
        }

        private fun loadBinaryVocab(context: Context, assetPath: String): Array<ByteArray> {
            context.assets.open(assetPath).use { raw ->
                DataInputStream(BufferedInputStream(raw, 64 * 1024)).use { dis ->
                    val hdr = ByteArray(4)
                    dis.readFully(hdr)
                    val count = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN).int
                    val table = Array(count) { ByteArray(0) }
                    for (i in 0 until count) {
                        val len = dis.readUnsignedByte()
                        if (len > 0) {
                            val b = ByteArray(len)
                            dis.readFully(b)
                            table[i] = b
                        }
                    }
                    return table
                }
            }
        }
    }
}
