package com.example.features.audio

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Direct uncompressed PCM WAV writer & MediaStore publisher.
 *
 * Writes the model's float32 output directly into standard uncompressed PCM `.wav`
 * at the model's exact native sample rate and channel count (`44.1 kHz` stereo for
 * HTDemucs, `48 kHz` mono for DPDFNet) — NO AAC/MP3 re-encoding!
 */
object WavExportUtils {

    fun writePlanarFloatAsWav16(
        channels: Array<FloatArray>,
        frameCount: Int,
        sampleRate: Int,
        outputFile: File
    ) {
        outputFile.parentFile?.mkdirs()
        val numChannels = channels.size.coerceAtLeast(1)
        val bitsPerSample = 16
        val byteRate = sampleRate * numChannels * (bitsPerSample / 8)
        val blockAlign = numChannels * (bitsPerSample / 8)
        val dataSize = frameCount.toLong() * blockAlign.toLong()
        val riffChunkSize = 36L + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(riffChunkSize.toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM subchunk size
        header.putShort(1) // AudioFormat = 1 (uncompressed PCM)
        header.putShort(numChannels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize.toInt())

        BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024).use { out ->
            out.write(header.array())
            val blockFrames = 4096
            val pcmBuf = ByteBuffer.allocate(blockFrames * blockAlign).order(ByteOrder.LITTLE_ENDIAN)
            var frame = 0
            while (frame < frameCount) {
                val n = minOf(blockFrames, frameCount - frame)
                pcmBuf.clear()
                for (i in 0 until n) {
                    val idx = frame + i
                    for (c in 0 until numChannels) {
                        val s = channels[c][idx].coerceIn(-1f, 1f)
                        val v = (s * 32767f).roundToInt().coerceIn(-32768, 32767)
                        pcmBuf.putShort(v.toShort())
                    }
                }
                out.write(pcmBuf.array(), 0, n * blockAlign)
                frame += n
            }
        }
    }

    /**
     * Copies a generated native `.wav` file straight into Android's MediaStore Audio library
     * (`Music/S5 Editor/Audio`) without any re-encoding or transcoding.
     */
    fun exportWavDirectToMediaStore(
        context: Context,
        wavFile: File,
        displayName: String
    ): Uri {
        if (!wavFile.exists() || wavFile.length() < 44L) {
            throw IOException("Generated audio file is missing or empty.")
        }

        val safeName = displayName
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .trim()
            .ifBlank { "S5_Audio" }
            .let { if (it.lowercase().endsWith(".wav")) it else "$it.wav" }

        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, safeName)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, AudioToolSpec.EXPORT_RELATIVE_PATH)
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create MediaStore entry for audio export.")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                wavFile.inputStream().use { ins ->
                    ins.copyTo(out, bufferSize = 128 * 1024)
                }
            } ?: throw IOException("Could not open output stream for audio export.")

            val doneValues = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            return uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }
}
