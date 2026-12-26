/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.data.voice.AudioRecorder
import org.fcitx.fcitx5.android.data.voice.LocalSpeechRecognizer
import org.fcitx.fcitx5.android.data.voice.VoiceDownloadMirror
import org.fcitx.fcitx5.android.data.voice.VoiceModelCatalog
import org.fcitx.fcitx5.android.data.voice.VoiceModelFamily
import org.junit.Assert
import org.junit.Test

class VoiceCatalogTest {

    @Test
    fun catalog_hasUniqueIdsAndValidFiles() {
        val ids = VoiceModelCatalog.models.map { it.id }
        Assert.assertEquals(ids.size, ids.distinct().size)
        for (spec in VoiceModelCatalog.models) {
            Assert.assertTrue(spec.repoId.contains("/"))
            Assert.assertTrue(spec.revision.isNotBlank())
            Assert.assertTrue(spec.files.isNotEmpty())
            for (file in spec.files) {
                val mirrorUrl = spec.fileDownloadUrl(file.fileName, VoiceDownloadMirror.HfMirror)
                val hfUrl = spec.fileDownloadUrl(file.fileName, VoiceDownloadMirror.HuggingFace)
                Assert.assertTrue(mirrorUrl.startsWith("https://hf-mirror.com/${spec.repoId}/resolve/"))
                Assert.assertTrue(hfUrl.startsWith("https://huggingface.co/${spec.repoId}/resolve/"))
            }
        }
    }

    @Test
    fun catalog_marksChineseSupportAccurately() {
        val senseVoice = VoiceModelCatalog.findById(VoiceModelCatalog.SENSE_VOICE_ID)!!
        val parakeet = VoiceModelCatalog.findById(VoiceModelCatalog.PARAKEET_TDT_V3_ID)!!
        val whisperBase = VoiceModelCatalog.findById(VoiceModelCatalog.WHISPER_BASE_ID)!!
        Assert.assertTrue(senseVoice.supportsChinese)
        Assert.assertTrue(whisperBase.supportsChinese)
        Assert.assertFalse(parakeet.supportsChinese)
    }

    @Test
    fun cleanTranscript_stripsSenseVoiceMetadataTags() {
        val raw = "<|zh|><|NEUTRAL|><|Speech|><|withitn|>今天天气真好，  我们去散步吧。"
        val cleaned = LocalSpeechRecognizer.cleanTranscript(raw, VoiceModelFamily.SenseVoice)
        Assert.assertEquals("今天天气真好， 我们去散步吧。", cleaned)
    }

    @Test
    fun hasAudibleSpeech_filtersSilenceAndShortNoise() {
        Assert.assertFalse(LocalSpeechRecognizer.hasAudibleSpeech(FloatArray(0)))
        Assert.assertFalse(LocalSpeechRecognizer.hasAudibleSpeech(FloatArray(1000) { 0.5f }))
        Assert.assertFalse(LocalSpeechRecognizer.hasAudibleSpeech(FloatArray(AudioRecorder.SAMPLE_RATE) { 0.0002f }))
        Assert.assertTrue(LocalSpeechRecognizer.hasAudibleSpeech(FloatArray(AudioRecorder.SAMPLE_RATE) { 0.03f }))
    }
}
