/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import kotlin.math.min
import kotlin.math.sqrt

object LocalSpeechRecognizer {

    private const val MIN_SAMPLES = AudioRecorder.SAMPLE_RATE / 4 // 0.25s
    private const val MIN_SIGNAL_RMS = 0.0015f

    private val specialTagRegex = Regex("<\\|[^|>]+\\|>")
    private val whitespaceRegex = Regex("\\s+")

    private val lock = Any()
    private var loadedRecognizer: OfflineRecognizer? = null
    private var loadedKey: String? = null

    fun prewarm(spec: VoiceModelSpec, modelDir: File, whisperLanguage: WhisperLanguage) {
        synchronized(lock) {
            ensureRecognizerLocked(spec, modelDir, whisperLanguage)
        }
    }

    fun transcribe(
        spec: VoiceModelSpec,
        modelDir: File,
        samples: FloatArray,
        whisperLanguage: WhisperLanguage
    ): String {
        if (!hasAudibleSpeech(samples)) return ""
        synchronized(lock) {
            val recognizer = ensureRecognizerLocked(spec, modelDir, whisperLanguage)
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(samples, AudioRecorder.SAMPLE_RATE)
                recognizer.decode(stream)
                val raw = recognizer.getResult(stream).text
                return cleanTranscript(raw, spec.family)
            } finally {
                stream.release()
            }
        }
    }

    fun release() {
        synchronized(lock) {
            runCatching { loadedRecognizer?.release() }
            loadedRecognizer = null
            loadedKey = null
        }
    }

    fun hasAudibleSpeech(samples: FloatArray): Boolean {
        if (samples.size < MIN_SAMPLES) return false
        var sumSq = 0.0
        for (sample in samples) {
            sumSq += sample * sample
        }
        val rms = sqrt(sumSq / samples.size).toFloat()
        return rms >= MIN_SIGNAL_RMS
    }

    fun cleanTranscript(raw: String, family: VoiceModelFamily): String {
        var text = raw
        if (family == VoiceModelFamily.SenseVoice) {
            text = text.replace(specialTagRegex, " ")
        }
        return text.replace(whitespaceRegex, " ").trim()
    }

    private fun ensureRecognizerLocked(
        spec: VoiceModelSpec,
        modelDir: File,
        whisperLanguage: WhisperLanguage
    ): OfflineRecognizer {
        val langKey = if (spec.family == VoiceModelFamily.Whisper) whisperLanguage.code else ""
        val key = "${spec.id}|${modelDir.absolutePath}|$langKey"
        val existing = loadedRecognizer
        if (existing != null && loadedKey == key) {
            return existing
        }
        runCatching { existing?.release() }
        loadedRecognizer = null
        loadedKey = null

        val threads = min(Runtime.getRuntime().availableProcessors().coerceAtLeast(2), 4)
        val modelConfig = buildModelConfig(spec, modelDir, whisperLanguage, threads)
        val recognizerConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = AudioRecorder.SAMPLE_RATE,
                featureDim = 80,
                dither = 0.0f
            ),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search"
        )
        val created = OfflineRecognizer(config = recognizerConfig)
        loadedRecognizer = created
        loadedKey = key
        return created
    }

    private fun buildModelConfig(
        spec: VoiceModelSpec,
        modelDir: File,
        whisperLanguage: WhisperLanguage,
        threads: Int
    ): OfflineModelConfig {
        fun path(name: String) = File(modelDir, name).absolutePath
        return when (spec.family) {
            VoiceModelFamily.SenseVoice -> OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = path("model.int8.onnx"),
                    language = "",
                    useInverseTextNormalization = true
                ),
                tokens = path("tokens.txt"),
                numThreads = threads,
                debug = false,
                provider = "cpu"
            )
            VoiceModelFamily.ParakeetTdt -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = path("encoder.int8.onnx"),
                    decoder = path("decoder.int8.onnx"),
                    joiner = path("joiner.int8.onnx")
                ),
                tokens = path("tokens.txt"),
                modelType = "nemo_transducer",
                numThreads = threads,
                debug = false,
                provider = "cpu"
            )
            VoiceModelFamily.Whisper -> {
                val prefix = spec.whisperPrefix
                OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = path("$prefix-encoder.int8.onnx"),
                        decoder = path("$prefix-decoder.int8.onnx"),
                        language = whisperLanguage.code,
                        task = "transcribe"
                    ),
                    tokens = path("$prefix-tokens.txt"),
                    modelType = "whisper",
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
            }
        }
    }
}
