/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.data.translation.TranslationClient
import org.fcitx.fcitx5.android.data.translation.TranslationPromptStyle
import org.fcitx.fcitx5.android.data.translation.TranslationTextExtractor
import org.junit.Assert
import org.junit.Test

class TranslationTest {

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
}
