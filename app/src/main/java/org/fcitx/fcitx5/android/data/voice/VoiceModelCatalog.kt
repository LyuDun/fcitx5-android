/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import androidx.annotation.StringRes
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class VoiceModelFamily {
    SenseVoice,
    ParakeetTdt,
    Whisper
}

enum class VoiceDownloadMirror(
    @StringRes override val stringRes: Int,
    val baseUrl: String
) : ManagedPreferenceEnum {
    HfMirror(R.string.voice_mirror_hf_mirror, "https://hf-mirror.com"),
    HuggingFace(R.string.voice_mirror_huggingface, "https://huggingface.co")
}

enum class WhisperLanguage(
    @StringRes override val stringRes: Int,
    val code: String
) : ManagedPreferenceEnum {
    Auto(R.string.voice_whisper_lang_auto, ""),
    Chinese(R.string.voice_whisper_lang_zh, "zh"),
    English(R.string.voice_whisper_lang_en, "en")
}

data class VoiceModelFileSpec(
    val fileName: String,
    val expectedBytes: Long? = null
)

data class VoiceModelSpec(
    val id: String,
    val family: VoiceModelFamily,
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int,
    val repoId: String,
    val revision: String,
    val files: List<VoiceModelFileSpec>,
    val approxSizeBytes: Long,
    val supportsChinese: Boolean,
    val isRecommended: Boolean = false,
    val whisperPrefix: String = ""
) {
    fun fileDownloadUrl(fileName: String, mirror: VoiceDownloadMirror): String {
        val base = mirror.baseUrl.trimEnd('/')
        return "$base/$repoId/resolve/$revision/$fileName"
    }
}

object VoiceModelCatalog {

    const val SENSE_VOICE_ID = "sense-voice-zh-en-ja-ko-yue"
    const val PARAKEET_TDT_V3_ID = "parakeet-tdt-0.6b-v3-int8"
    const val WHISPER_TINY_ID = "whisper-tiny-int8"
    const val WHISPER_BASE_ID = "whisper-base-int8"

    val models: List<VoiceModelSpec> = listOf(
        VoiceModelSpec(
            id = SENSE_VOICE_ID,
            family = VoiceModelFamily.SenseVoice,
            titleRes = R.string.voice_model_sense_voice_title,
            summaryRes = R.string.voice_model_sense_voice_summary,
            repoId = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17",
            revision = "2365baeacb507f821a0c8120fcee3d484dba7a07",
            files = listOf(
                VoiceModelFileSpec("model.int8.onnx", expectedBytes = 239_233_841L),
                VoiceModelFileSpec("tokens.txt", expectedBytes = 315_894L)
            ),
            approxSizeBytes = 239_549_735L,
            supportsChinese = true,
            isRecommended = true
        ),
        VoiceModelSpec(
            id = WHISPER_BASE_ID,
            family = VoiceModelFamily.Whisper,
            titleRes = R.string.voice_model_whisper_base_title,
            summaryRes = R.string.voice_model_whisper_base_summary,
            repoId = "csukuangfj/sherpa-onnx-whisper-base",
            revision = "main",
            files = listOf(
                VoiceModelFileSpec("base-encoder.int8.onnx", expectedBytes = null),
                VoiceModelFileSpec("base-decoder.int8.onnx", expectedBytes = null),
                VoiceModelFileSpec("base-tokens.txt", expectedBytes = null)
            ),
            approxSizeBytes = 161_000_000L,
            supportsChinese = true,
            isRecommended = false,
            whisperPrefix = "base"
        ),
        VoiceModelSpec(
            id = WHISPER_TINY_ID,
            family = VoiceModelFamily.Whisper,
            titleRes = R.string.voice_model_whisper_tiny_title,
            summaryRes = R.string.voice_model_whisper_tiny_summary,
            repoId = "csukuangfj/sherpa-onnx-whisper-tiny",
            revision = "main",
            files = listOf(
                VoiceModelFileSpec("tiny-encoder.int8.onnx", expectedBytes = null),
                VoiceModelFileSpec("tiny-decoder.int8.onnx", expectedBytes = null),
                VoiceModelFileSpec("tiny-tokens.txt", expectedBytes = 816_730L)
            ),
            approxSizeBytes = 104_000_000L,
            supportsChinese = true,
            isRecommended = false,
            whisperPrefix = "tiny"
        ),
        VoiceModelSpec(
            id = PARAKEET_TDT_V3_ID,
            family = VoiceModelFamily.ParakeetTdt,
            titleRes = R.string.voice_model_parakeet_title,
            summaryRes = R.string.voice_model_parakeet_summary,
            repoId = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
            revision = "2bda32ec70b097a55adaa07d9a7173915b43cc78",
            files = listOf(
                VoiceModelFileSpec("encoder.int8.onnx", expectedBytes = 652_184_281L),
                VoiceModelFileSpec("decoder.int8.onnx", expectedBytes = 11_845_275L),
                VoiceModelFileSpec("joiner.int8.onnx", expectedBytes = 6_355_277L),
                VoiceModelFileSpec("tokens.txt", expectedBytes = 93_939L)
            ),
            approxSizeBytes = 670_478_772L,
            supportsChinese = false,
            isRecommended = false
        )
    )

    fun findById(id: String?): VoiceModelSpec? = models.firstOrNull { it.id == id }
}
