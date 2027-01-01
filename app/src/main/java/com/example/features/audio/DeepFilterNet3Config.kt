package com.example.features.audio

import android.content.Context

/**
 * Runtime configuration parsed directly from the bundled
 * `assets/deepfilternet3/config.ini`.
 */
data class DeepFilterNet3Config(
    val sampleRate: Int = 48_000,
    val fftSize: Int = 960,
    val hopSize: Int = 480,
    val nbErb: Int = 32,
    val nbDf: Int = 96,
    val normTau: Float = 1.0f,
    val minNbErbFreqs: Int = 2,
    val dfOrder: Int = 5,
    val dfLookahead: Int = 2,
    val convLookahead: Int = 2
) {
    val freqBins: Int get() = fftSize / 2 + 1

    companion object {
        const val ASSET_DIR = "deepfilternet3"
        const val ENC_ASSET_NAME = "enc.onnx"
        const val ERB_DEC_ASSET_NAME = "erb_dec.onnx"
        const val DF_DEC_ASSET_NAME = "df_dec.onnx"
        const val CONFIG_ASSET_NAME = "config.ini"

        fun loadFromAssets(context: Context): DeepFilterNet3Config {
            val text = runCatching {
                context.assets.open("$ASSET_DIR/$CONFIG_ASSET_NAME")
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            }.getOrNull() ?: return DeepFilterNet3Config()
            return parse(text)
        }

        fun parse(iniText: String): DeepFilterNet3Config {
            val sections = mutableMapOf<String, MutableMap<String, String>>()
            var currentSection = ""
            iniText.lineSequence().forEach { rawLine ->
                val line = rawLine.substringBefore('#').substringBefore(';').trim()
                if (line.isEmpty()) return@forEach
                if (line.startsWith('[') && line.endsWith(']')) {
                    currentSection = line.substring(1, line.length - 1).trim().lowercase()
                    sections.getOrPut(currentSection) { mutableMapOf() }
                } else {
                    val eqIdx = line.indexOf('=')
                    if (eqIdx > 0) {
                        val key = line.substring(0, eqIdx).trim().lowercase()
                        val value = line.substring(eqIdx + 1).trim()
                        sections.getOrPut(currentSection) { mutableMapOf() }[key] = value
                    }
                }
            }

            val df = sections["df"].orEmpty()
            val dfn = sections["deepfilternet"].orEmpty()
            val defaults = DeepFilterNet3Config()

            return DeepFilterNet3Config(
                sampleRate = df["sr"]?.toIntOrNull() ?: defaults.sampleRate,
                fftSize = df["fft_size"]?.toIntOrNull() ?: defaults.fftSize,
                hopSize = df["hop_size"]?.toIntOrNull() ?: defaults.hopSize,
                nbErb = df["nb_erb"]?.toIntOrNull() ?: defaults.nbErb,
                nbDf = df["nb_df"]?.toIntOrNull() ?: defaults.nbDf,
                normTau = df["norm_tau"]?.toFloatOrNull() ?: defaults.normTau,
                minNbErbFreqs = df["min_nb_erb_freqs"]?.toIntOrNull() ?: defaults.minNbErbFreqs,
                dfOrder = df["df_order"]?.toIntOrNull() ?: defaults.dfOrder,
                dfLookahead = df["df_lookahead"]?.toIntOrNull() ?: defaults.dfLookahead,
                convLookahead = dfn["conv_lookahead"]?.toIntOrNull() ?: defaults.convLookahead
            )
        }
    }
}
