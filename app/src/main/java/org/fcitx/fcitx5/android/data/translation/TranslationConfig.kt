/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.translation

import androidx.annotation.StringRes
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class TranslationProvider(
    @StringRes override val stringRes: Int,
    val defaultBaseUrl: String,
    val defaultModel: String
) : ManagedPreferenceEnum {
    DeepSeek(
        R.string.translation_provider_deepseek,
        "https://api.deepseek.com/v1",
        "deepseek-chat"
    ),
    OpenAI(
        R.string.translation_provider_openai,
        "https://api.openai.com/v1",
        "gpt-4o-mini"
    ),
    Qwen(
        R.string.translation_provider_qwen,
        "https://dashscope.aliyuncs.com/compatible-mode/v1",
        "qwen-turbo"
    ),
    Zhipu(
        R.string.translation_provider_zhipu,
        "https://open.bigmodel.cn/api/paas/v4",
        "glm-4-flash"
    ),
    SiliconFlow(
        R.string.translation_provider_siliconflow,
        "https://api.siliconflow.cn/v1",
        "Qwen/Qwen2.5-7B-Instruct"
    ),
    Custom(
        R.string.translation_provider_custom,
        "",
        ""
    )
}

enum class TranslationDisplayMode(
    @StringRes override val stringRes: Int
) : ManagedPreferenceEnum {
    EnglishOnly(R.string.translation_display_english_only),
    Bilingual(R.string.translation_display_bilingual)
}

enum class TranslationTriggerMode(
    @StringRes override val stringRes: Int
) : ManagedPreferenceEnum {
    SmartPunctuation(R.string.translation_trigger_smart_punctuation),
    ManualOrSend(R.string.translation_trigger_manual_or_send),
    RealtimeDebounce(R.string.translation_trigger_realtime)
}

enum class TranslationPromptStyle(
    @StringRes override val stringRes: Int,
    val systemPrompt: String
) : ManagedPreferenceEnum {
    Natural(
        R.string.translation_style_natural,
        "You are a concise Chinese-to-English translator inside a mobile keyboard learning bar. " +
            "Translate the user's Chinese text into natural, idiomatic everyday English. " +
            "Output ONLY one plain line containing the English translation, with no quotes, explanations, or markdown."
    ),
    Concise(
        R.string.translation_style_concise,
        "You are a concise Chinese-to-English translator. " +
            "Translate the user's Chinese text into brief, direct English. " +
            "Output ONLY one plain line containing the English translation, with no quotes, explanations, or markdown."
    ),
    StudyNote(
        R.string.translation_style_study_note,
        "You are a Chinese-to-English learning assistant in a compact single-line keyboard bar. " +
            "Translate the Chinese text into natural English, and if there is a useful idiomatic phrase or word, " +
            "optionally append ' · ' followed by that key phrase and its short Chinese gloss " +
            "(example: 'Let\\'s grab dinner later. · grab dinner 一起吃晚饭'). " +
            "Output ONLY one short plain line with no markdown or extra commentary."
    )
}
