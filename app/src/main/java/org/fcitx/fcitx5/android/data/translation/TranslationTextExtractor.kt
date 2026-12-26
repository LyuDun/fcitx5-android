/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.translation

object TranslationTextExtractor {

    private const val MAX_LOOKBACK_CHARS = 180
    private const val MAX_SEGMENT_CHARS = 120
    const val MIN_SMART_CHINESE_CHARS = 4
    const val MIN_REALTIME_CHINESE_CHARS = 2

    private val sentenceTerminators = charArrayOf('。', '！', '？', '!', '?', '；', ';')

    fun containsChinese(text: CharSequence?): Boolean {
        if (text.isNullOrEmpty()) return false
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (isHanCodePoint(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    fun countChineseChars(text: CharSequence?): Int {
        if (text.isNullOrEmpty()) return 0
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (isHanCodePoint(cp)) count++
            i += Character.charCount(cp)
        }
        return count
    }

    fun isStrongSentenceTerminated(text: CharSequence?): Boolean {
        if (text.isNullOrBlank()) return false
        val last = text.trimEnd().lastOrNull() ?: return false
        return last in sentenceTerminators
    }

    fun isSentenceTerminated(text: CharSequence?): Boolean {
        if (text.isNullOrBlank()) return false
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return false
        val last = trimmed.last()
        return last in sentenceTerminators || last == '，' || last == ','
    }

    fun shouldAutoTrigger(segment: String, mode: TranslationTriggerMode): Boolean {
        val hanCount = countChineseChars(segment)
        if (hanCount <= 0) return false
        return when (mode) {
            TranslationTriggerMode.ManualOrSend -> false
            TranslationTriggerMode.SmartPunctuation ->
                (isStrongSentenceTerminated(segment) && hanCount >= MIN_REALTIME_CHINESE_CHARS) ||
                    hanCount >= MIN_SMART_CHINESE_CHARS
            TranslationTriggerMode.RealtimeDebounce ->
                isStrongSentenceTerminated(segment) || hanCount >= MIN_REALTIME_CHINESE_CHARS
        }
    }

    /**
     * Returns how many UTF-16 characters directly before the cursor belong to [source]
     * (including any trailing horizontal spaces), or 0 if [textBeforeCursor] does not end with [source].
     */
    fun computeReplaceDeleteCount(textBeforeCursor: CharSequence?, source: String): Int {
        if (textBeforeCursor.isNullOrEmpty() || source.isEmpty()) return 0
        var trimmedEndLen = textBeforeCursor.length
        while (trimmedEndLen > 0) {
            val ch = textBeforeCursor[trimmedEndLen - 1]
            if (ch == ' ' || ch == '\t' || ch == '\u3000') {
                trimmedEndLen--
            } else {
                break
            }
        }
        if (trimmedEndLen < source.length) return 0
        val startIdx = trimmedEndLen - source.length
        if (textBeforeCursor.subSequence(startIdx, trimmedEndLen).toString() != source) {
            return 0
        }
        return textBeforeCursor.length - startIdx
    }

    fun extractActiveChineseSegment(textBeforeCursor: CharSequence?): String? {
        if (textBeforeCursor.isNullOrBlank()) return null
        val tail = if (textBeforeCursor.length > MAX_LOOKBACK_CHARS) {
            textBeforeCursor.subSequence(
                textBeforeCursor.length - MAX_LOOKBACK_CHARS,
                textBeforeCursor.length
            )
        } else {
            textBeforeCursor
        }.toString()

        // Never cross paragraph boundaries
        val lastNewline = tail.lastIndexOfAny(charArrayOf('\n', '\r'))
        val currentParagraph = (if (lastNewline >= 0) tail.substring(lastNewline + 1) else tail).trim()
        if (currentParagraph.isEmpty()) return null

        // If the cursor is right after sentence-ending punctuation, translate the sentence just completed;
        // otherwise translate only the clause currently being composed after the previous boundary.
        val endsWithBoundary = isBoundaryAt(currentParagraph, currentParagraph.length - 1)
        var searchEnd = currentParagraph.length - 1
        if (endsWithBoundary) {
            while (searchEnd >= 0 && (isBoundaryAt(currentParagraph, searchEnd) || currentParagraph[searchEnd].isWhitespace())) {
                searchEnd--
            }
        }
        var boundaryIndex = -1
        for (i in searchEnd downTo 0) {
            if (isBoundaryAt(currentParagraph, i)) {
                boundaryIndex = i
                break
            }
        }

        val segment = (if (boundaryIndex >= 0) {
            currentParagraph.substring(boundaryIndex + 1)
        } else {
            currentParagraph
        }).trim()

        if (segment.isEmpty() || !containsChinese(segment)) return null

        val clipped = if (segment.length > MAX_SEGMENT_CHARS) {
            val commaIdx = segment.lastIndexOfAny(charArrayOf('，', ','), startIndex = segment.length - 1)
            if (commaIdx > 0 && segment.length - commaIdx - 1 in 4..MAX_SEGMENT_CHARS) {
                segment.substring(commaIdx + 1).trim()
            } else {
                segment.takeLast(MAX_SEGMENT_CHARS).trim()
            }
        } else {
            segment
        }

        return clipped.takeIf { it.isNotEmpty() && containsChinese(it) }
    }

    private fun isBoundaryAt(text: String, index: Int): Boolean {
        if (index < 0 || index >= text.length) return false
        val ch = text[index]
        if (ch in sentenceTerminators) return true
        if (ch == '.') {
            val prev = text.getOrNull(index - 1)
            val next = text.getOrNull(index + 1)
            // Keep decimals and domain-like tokens intact (e.g. 3.14 or a.com)
            val prevIsAsciiNumOrAlpha = prev != null && (prev.isDigit() || prev in 'a'..'z' || prev in 'A'..'Z')
            val nextIsAsciiNumOrAlpha = next != null && (next.isDigit() || next in 'a'..'z' || next in 'A'..'Z')
            return !(prevIsAsciiNumOrAlpha && nextIsAsciiNumOrAlpha)
        }
        return false
    }

    private fun isHanCodePoint(cp: Int): Boolean {
        return cp in 0x4E00..0x9FFF ||
            cp in 0x3400..0x4DBF ||
            cp in 0xF900..0xFAFF ||
            cp in 0x20000..0x2EBFF
    }
}
