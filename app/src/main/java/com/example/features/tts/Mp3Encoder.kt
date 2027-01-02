package com.example.features.tts

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.example.core.platform.AndroidPlatformCompat
import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.MPEGMode
import de.sciss.jump3r.mp3.Presets
import de.sciss.jump3r.mp3.Quantize
import de.sciss.jump3r.mp3.QuantizePVT
import de.sciss.jump3r.mp3.Reservoir
import de.sciss.jump3r.mp3.Takehiro
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mp3.VbrMode
import de.sciss.jump3r.mp3.Version
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-Java LAME MP3 encoder powered by `de.sciss.jump3r.mp3.*` (completely avoids `javax.sound`).
 * Encodes Kokoro's 24 kHz mono float32 waveform into real, standards-compliant MP3 files
 * and publishes them directly to `Music/S5 Editor` via `MediaStore` (zero storage permissions).
 */
object Mp3Encoder {

    private const val DEFAULT_BITRATE_KBPS = 128
    private const val CHUNK_SAMPLES = 4096

    data class SaveResult(
        val uri: Uri,
        val displayName: String,
        val sizeBytes: Long
    )

    fun encodeFloatPcmToMp3Bytes(
        pcmFloat: FloatArray,
        sampleRate: Int,
        bitrateKbps: Int = DEFAULT_BITRATE_KBPS,
        onProgress: (Int) -> Unit = {}
    ): ByteArray {
        require(pcmFloat.isNotEmpty()) { "Audio buffer is empty." }

        // Gently peak-normalize only if clipping or overly quiet
        var maxAbs = 0f
        for (s in pcmFloat) {
            val a = abs(s)
            if (a > maxAbs) maxAbs = a
        }
        val gain = when {
            maxAbs > 0.99f -> 0.97f / maxAbs
            maxAbs in 0.001f..0.35f -> (0.85f / maxAbs).coerceAtMost(3.0f)
            else -> 1.0f
        }

        // jump3r's lame_encode_buffer_int expects 32-bit signed left-shifted? No — standard LAME int
        // samples use 32-bit full-scale integer range (short * 65536 = float * 2147483647f).
        // Let's convert cleanly with clamping inside [-32767..32767] << 16.
        val lame = Lame()
        val ga = GainAnalysis()
        val bs = BitStream()
        val p = Presets()
        val qupvt = QuantizePVT()
        val qu = Quantize()
        val vbr = VBRTag()
        val ver = Version()
        val id3 = ID3Tag()
        val rv = Reservoir()
        val tak = Takehiro()
        val psy = de.sciss.jump3r.mp3.PsyModel()
        val mpg = MPGLib()
        val intf = Interface()
        val common = Common()

        lame.setModules(ga, bs, p, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        p.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)

        val gfp = lame.lame_init()
        id3.id3tag_init(gfp)
        gfp.num_channels = 1
        gfp.in_samplerate = sampleRate
        gfp.out_samplerate = sampleRate
        gfp.brate = bitrateKbps
        gfp.mode = MPEGMode.MONO
        gfp.quality = if (bitrateKbps >= 256) 2 else 4
        gfp.VBR = VbrMode.vbr_off
        gfp.write_id3tag_automatic = false
        gfp.bWriteVbrTag = false
        gfp.num_samples = pcmFloat.size

        val initRc = lame.lame_init_params(gfp)
        check(initRc >= 0) { "Failed to initialize MP3 encoder (code $initRc)." }

        val mp3Out = ByteArrayOutputStream(max(16_384, pcmFloat.size / 3))
        val intBuf = IntArray(CHUNK_SAMPLES)
        val mp3BufSize = (1.25 * CHUNK_SAMPLES + 7200).toInt()
        val mp3Buf = ByteArray(mp3BufSize)

        try {
            var offset = 0
            val total = pcmFloat.size
            var lastPct = -1
            while (offset < total) {
                val n = minOf(CHUNK_SAMPLES, total - offset)
                for (i in 0 until n) {
                    val v = (pcmFloat[offset + i] * gain).coerceIn(-1f, 1f)
                    val s16 = (v * 32767f).roundToInt().coerceIn(-32767, 32767)
                    // jump3r's lame_encode_buffer_int shifts right by 16 internally -> supply s16 << 16
                    intBuf[i] = s16 shl 16
                }
                val encoded = lame.lame_encode_buffer_int(gfp, intBuf, intBuf, n, mp3Buf, 0, mp3Buf.size)
                if (encoded > 0) {
                    mp3Out.write(mp3Buf, 0, encoded)
                }
                offset += n
                val pct = ((offset.toFloat() / total.toFloat()) * 90f).roundToInt().coerceIn(0, 90)
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress(pct)
                }
            }

            val flushed = lame.lame_encode_flush(gfp, mp3Buf, 0, mp3Buf.size)
            if (flushed > 0) {
                mp3Out.write(mp3Buf, 0, flushed)
            }
            onProgress(95)
        } finally {
            runCatching { lame.lame_close(gfp) }
        }

        return mp3Out.toByteArray()
    }

    fun saveMp3ToMusic(
        context: Context,
        mp3Bytes: ByteArray,
        textSnippet: String
    ): SaveResult {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val slug = textSnippet
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(24)
            .ifBlank { "speech" }
        val displayName = "tts_${slug}_$stamp.mp3"

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
            if (AndroidPlatformCompat.supportsScopedMediaStore) {
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/S5 Editor")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create MP3 file in Music folder.")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(mp3Bytes)
                out.flush()
            } ?: error("Could not open output stream for MP3 file.")

            if (AndroidPlatformCompat.supportsScopedMediaStore) {
                val ready = ContentValues().apply {
                    put(MediaStore.Audio.Media.IS_PENDING, 0)
                }
                resolver.update(uri, ready, null, null)
            }
            return SaveResult(
                uri = uri,
                displayName = displayName,
                sizeBytes = mp3Bytes.size.toLong()
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    fun writeTempMp3ForShare(context: Context, mp3Bytes: ByteArray, fileName: String): File {
        val dir = File(context.cacheDir, "tts_exports").apply { mkdirs() }
        val file = File(dir, fileName)
        FileOutputStream(file).use {
            it.write(mp3Bytes)
            it.flush()
        }
        return file
    }
}
