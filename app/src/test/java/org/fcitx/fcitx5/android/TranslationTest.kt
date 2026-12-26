/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.data.UserDataManager
import org.fcitx.fcitx5.android.data.translation.TranslationClient
import org.fcitx.fcitx5.android.data.translation.TranslationPromptStyle
import org.fcitx.fcitx5.android.data.translation.TranslationTextExtractor
import org.fcitx.fcitx5.android.data.translation.TranslationTriggerMode
import org.junit.Assert
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TranslationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun extractActiveChineseSegment_handlesParagraphsAndSentences() {
        Assert.assertNull(TranslationTextExtractor.extractActiveChineseSegment(null))
        Assert.assertNull(TranslationTextExtractor.extractActiveChineseSegment("hello world"))
        Assert.assertEquals(
            "今天天气不错",
            TranslationTextExtractor.extractActiveChineseSegment("今天天气不错")
        )
        Assert.assertEquals(
            "我们去散步吧",
            TranslationTextExtractor.extractActiveChineseSegment("第一行内容\n今天天气不错。我们去散步吧")
        )
        Assert.assertEquals(
            "我们去散步吧。",
            TranslationTextExtractor.extractActiveChineseSegment("今天天气不错。我们去散步吧。")
        )
        Assert.assertEquals(
            "版本是 3.14 了吗？",
            TranslationTextExtractor.extractActiveChineseSegment("上一句。版本是 3.14 了吗？")
        )
    }

    @Test
    fun sentenceTerminated_detectsChineseAndEnglishPunctuation() {
        Assert.assertTrue(TranslationTextExtractor.isSentenceTerminated("你好。"))
        Assert.assertTrue(TranslationTextExtractor.isSentenceTerminated("真的吗？"))
        Assert.assertTrue(TranslationTextExtractor.isSentenceTerminated("先这样，"))
        Assert.assertFalse(TranslationTextExtractor.isSentenceTerminated("今天天气"))
    }

    @Test
    fun buildEndpointUrl_normalizesPresetsAndCustomPaths() {
        Assert.assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            TranslationClient.buildEndpointUrl("https://api.deepseek.com/v1/")
        )
        Assert.assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            TranslationClient.buildEndpointUrl("https://api.deepseek.com")
        )
        Assert.assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/chat/completions",
            TranslationClient.buildEndpointUrl("https://open.bigmodel.cn/api/paas/v4")
        )
        Assert.assertEquals(
            "https://example.com/custom/v1/chat/completions",
            TranslationClient.buildEndpointUrl("https://example.com/custom/v1/chat/completions")
        )
    }

    @Test
    fun parseAndNormalizeResponse_handlesStandardOpenAIJson() {
        val body = """
            {
              "id": "chatcmpl-123",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "  \"The weather is nice today.\"\n "
                  }
                }
              ]
            }
        """.trimIndent()
        Assert.assertEquals(
            "The weather is nice today.",
            TranslationClient.parseSuccessContent(body)
        )
    }

    @Test
    fun buildRequestBody_producesValidJsonPayload() {
        val config = TranslationClient.Config(
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "sk-test",
            model = "deepseek-chat",
            promptStyle = TranslationPromptStyle.Natural
        )
        val payload = TranslationClient.buildRequestBody("你好世界", config)
        Assert.assertTrue(payload.contains("\"model\":\"deepseek-chat\""))
        Assert.assertTrue(payload.contains("你好世界"))
    }

    @Test
    fun shouldAutoTrigger_conservesTokensPerMode() {
        Assert.assertFalse(
            TranslationTextExtractor.shouldAutoTrigger("你好", TranslationTriggerMode.SmartPunctuation)
        )
        Assert.assertTrue(
            TranslationTextExtractor.shouldAutoTrigger("你好！", TranslationTriggerMode.SmartPunctuation)
        )
        Assert.assertTrue(
            TranslationTextExtractor.shouldAutoTrigger("今天天气真好", TranslationTriggerMode.SmartPunctuation)
        )
        Assert.assertFalse(
            TranslationTextExtractor.shouldAutoTrigger("今天天气真好！", TranslationTriggerMode.ManualOrSend)
        )
        Assert.assertFalse(
            TranslationTextExtractor.shouldAutoTrigger("好", TranslationTriggerMode.RealtimeDebounce)
        )
        Assert.assertTrue(
            TranslationTextExtractor.shouldAutoTrigger("你好", TranslationTriggerMode.RealtimeDebounce)
        )
    }

    @Test
    fun computeReplaceDeleteCount_matchesExactTrailingChineseSegment() {
        Assert.assertEquals(
            6,
            TranslationTextExtractor.computeReplaceDeleteCount("第一句。今天天气真好", "今天天气真好")
        )
        Assert.assertEquals(
            4,
            TranslationTextExtractor.computeReplaceDeleteCount("你好  ", "你好")
        )
        Assert.assertEquals(
            0,
            TranslationTextExtractor.computeReplaceDeleteCount("你好世界", "世界呢")
        )
        Assert.assertEquals(
            0,
            TranslationTextExtractor.computeReplaceDeleteCount(null, "你好")
        )
    }

    @Test
    fun configIsConfigured_allowsLocalEndpointsWithoutApiKey() {
        val local = TranslationClient.Config(
            baseUrl = "http://127.0.0.1:11434/v1",
            apiKey = "",
            model = "hy-mt-1.8b",
            promptStyle = TranslationPromptStyle.Natural
        )
        Assert.assertTrue(local.isConfigured)

        val remoteNoKey = TranslationClient.Config(
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "",
            model = "deepseek-chat",
            promptStyle = TranslationPromptStyle.Natural
        )
        Assert.assertFalse(remoteNoKey.isConfigured)
    }

    @Test
    fun userDataManager_allowsCrossBuildTypeBackupImport() {
        Assert.assertTrue(
            UserDataManager.isCompatiblePackageName(
                "org.fcitx.fcitx5.android",
                "org.fcitx.fcitx5.android.debug"
            )
        )
        Assert.assertTrue(
            UserDataManager.isCompatiblePackageName(
                "org.fcitx.fcitx5.android.debug",
                "org.fcitx.fcitx5.android"
            )
        )
        Assert.assertFalse(
            UserDataManager.isCompatiblePackageName(
                "com.example.other",
                "org.fcitx.fcitx5.android.debug"
            )
        )
    }

    @Test
    fun userDataManager_remapsPrefsXmlAndThemePaths() {
        val root = tempFolder.newFolder("userdata")
        val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
        val themeDir = File(root, "external/theme").apply { mkdirs() }
        val officialPrefs = File(prefsDir, "org.fcitx.fcitx5.android_preferences.xml").apply {
            writeText("<map><boolean name=\"test\" value=\"true\" /></map>")
        }
        val themeJson = File(themeDir, "custom.json").apply {
            writeText("""{"backgroundImage":{"croppedFilePath":"/data/user/0/org.fcitx.fcitx5.android/files/external/theme/bg.png"}}""")
        }

        UserDataManager.remapCrossPackageFiles(
            sourcePackage = "org.fcitx.fcitx5.android",
            targetPackage = "org.fcitx.fcitx5.android.debug",
            targetSharedPrefsDir = prefsDir,
            targetExternalDir = File(root, "external")
        )

        Assert.assertFalse(officialPrefs.exists())
        val debugPrefs = File(prefsDir, "org.fcitx.fcitx5.android.debug_preferences.xml")
        Assert.assertTrue(debugPrefs.isFile)
        Assert.assertTrue(debugPrefs.readText().contains("name=\"test\""))
        Assert.assertTrue(
            themeJson.readText().contains("/org.fcitx.fcitx5.android.debug/")
        )
    }
}
