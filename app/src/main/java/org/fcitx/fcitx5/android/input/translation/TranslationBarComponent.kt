/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.translation

import android.content.ClipData
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.annotation.Keep
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.translation.TranslationClient
import org.fcitx.fcitx5.android.data.translation.TranslationTextExtractor
import org.fcitx.fcitx5.android.data.translation.TranslationTriggerMode
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.fcitx.fcitx5.android.utils.toast
import org.mechdancer.dependency.DynamicScope
import splitties.bitflags.hasFlag
import kotlin.math.max
import kotlin.math.min

class TranslationBarComponent : UniqueViewComponent<TranslationBarComponent, View>(),
    InputBroadcastReceiver {

    private val context by manager.context()
    private val theme by manager.theme()
    private val service by manager.inputMethodService()

    private val prefs = AppPrefs.getInstance().translation

    private val ui by lazy {
        TranslationBarUi(context, theme).apply {
            textView.setOnClickListener { handlePrimaryTap() }
            textView.setOnLongClickListener {
                AppUtil.launchMainToTranslation(context)
                true
            }
            actionButton.setOnClickListener { handleActionTap() }
            actionButton.setOnLongClickListener {
                AppUtil.launchMainToTranslation(context)
                true
            }
        }
    }

    override val view: View
        get() = ui.root

    private var currentState: TranslationBarUi.State = TranslationBarUi.State.Ready
    private var lastSuccess: TranslationBarUi.State.Translated? = null
    private var lastPackageName: String? = null
    private var lastFieldId: Int = Int.MIN_VALUE
    private var isSensitiveInput: Boolean = false
    private var hasTypedInCurrentField: Boolean = false

    private var pendingJob: Job? = null
    private var transientResetJob: Job? = null
    private var pendingDebouncingSource: String? = null
    private var pendingManualSource: String? = null
    private var activeRequestSource: String? = null

    @Keep
    private val onPrefsChanged = ManagedPreferenceProvider.OnChangeListener { key ->
        service.lifecycleScope.launch {
            when (key) {
                prefs.enabled.key -> applyVisibilityAndState()
                prefs.displayMode.key,
                prefs.triggerMode.key,
                prefs.tapToReplace.key -> renderCurrent()
                prefs.apiKey.key,
                prefs.baseUrl.key,
                prefs.model.key,
                prefs.promptStyle.key -> {
                    if (currentState is TranslationBarUi.State.Unconfigured ||
                        currentState is TranslationBarUi.State.Error ||
                        !prefs.toClientConfig().isConfigured
                    ) {
                        lastSuccess = null
                        refreshIdleOrConfigState()
                    }
                }
            }
        }
    }

    override fun onScopeSetupFinished(scope: DynamicScope) {
        prefs.registerOnChangeListener(onPrefsChanged)
        applyVisibilityAndState()
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        isSensitiveInput = isSensitiveEditor(info, capFlags)
        val fieldChanged = info.packageName != lastPackageName || info.fieldId != lastFieldId
        lastPackageName = info.packageName
        lastFieldId = info.fieldId
        if (fieldChanged || isSensitiveInput) {
            cancelPendingWork()
            lastSuccess = null
            pendingManualSource = null
            hasTypedInCurrentField = false
        }
        applyVisibilityAndState()
    }

    override fun onTextCommitted(text: String) {
        if (!prefs.enabled.getValue() || isSensitiveInput) return
        val config = prefs.toClientConfig()
        if (!config.isConfigured) {
            transitionTo(TranslationBarUi.State.Unconfigured)
            return
        }
        hasTypedInCurrentField = true
        val beforeCursor = readTextBeforeCursor()
        val candidate = TranslationTextExtractor.extractActiveChineseSegment(beforeCursor)
            ?: TranslationTextExtractor.extractActiveChineseSegment(text)
            ?: return
        pendingManualSource = candidate
        val triggerMode = prefs.triggerMode.getValue()
        if (!TranslationTextExtractor.shouldAutoTrigger(candidate, triggerMode)) {
            cancelPendingWork()
            if (currentState is TranslationBarUi.State.Replaced) {
                refreshIdleOrConfigState()
            }
            return
        }
        scheduleTranslation(candidate, config, immediate = false)
    }

    override fun onEditorTextEdited() {
        if (!prefs.enabled.getValue() || isSensitiveInput || !hasTypedInCurrentField) return
        if (currentState is TranslationBarUi.State.Replaced) return
        val config = prefs.toClientConfig()
        if (!config.isConfigured) return
        val triggerMode = prefs.triggerMode.getValue()
        if (triggerMode == TranslationTriggerMode.ManualOrSend) return
        cancelPendingWork()
        pendingJob = service.lifecycleScope.launch {
            delay(prefs.debounceMs.getValue().toLong())
            val beforeCursor = readTextBeforeCursor() ?: return@launch
            val candidate = TranslationTextExtractor.extractActiveChineseSegment(beforeCursor)
                ?: return@launch
            pendingManualSource = candidate
            if (!TranslationTextExtractor.shouldAutoTrigger(candidate, triggerMode)) {
                return@launch
            }
            scheduleTranslation(candidate, config, immediate = true)
        }
    }

    override fun onReturnPressed() {
        if (!prefs.enabled.getValue() || isSensitiveInput) return
        val config = prefs.toClientConfig()
        if (!config.isConfigured) return
        val source = pendingDebouncingSource
            ?: pendingManualSource
            ?: TranslationTextExtractor.extractActiveChineseSegment(readTextBeforeCursor())
            ?: return
        if (source == lastSuccess?.source && currentState is TranslationBarUi.State.Translated) {
            return
        }
        scheduleTranslation(source, config, immediate = true)
    }

    fun dispose() {
        prefs.unregisterOnChangeListener(onPrefsChanged)
        cancelPendingWork()
        transientResetJob?.cancel()
        transientResetJob = null
        ui.dispose()
    }

    private fun handlePrimaryTap() {
        when (val state = currentState) {
            TranslationBarUi.State.Unconfigured -> AppUtil.launchMainToTranslation(context)
            TranslationBarUi.State.Ready -> triggerManualTranslation()
            is TranslationBarUi.State.Translated -> {
                if (prefs.tapToReplace.getValue()) {
                    replaceChineseWithTranslation(state)
                }
            }
            is TranslationBarUi.State.Error -> {
                if (state.isAuthError) {
                    AppUtil.launchMainToTranslation(context)
                } else {
                    retryLastOrCurrent()
                }
            }
            else -> {}
        }
    }

    private fun handleActionTap() {
        when (val state = currentState) {
            TranslationBarUi.State.Unconfigured -> AppUtil.launchMainToTranslation(context)
            TranslationBarUi.State.Ready -> triggerManualTranslation()
            is TranslationBarUi.State.Translated -> copyTranslation(state.translated)
            is TranslationBarUi.State.Error -> {
                if (state.isAuthError) {
                    AppUtil.launchMainToTranslation(context)
                } else {
                    retryLastOrCurrent()
                }
            }
            TranslationBarUi.State.Translating -> {
                lastSuccess?.let { copyTranslation(it.translated) }
            }
            else -> {}
        }
    }

    private fun triggerManualTranslation() {
        val config = prefs.toClientConfig()
        if (!config.isConfigured) {
            transitionTo(TranslationBarUi.State.Unconfigured)
            return
        }
        val target = TranslationTextExtractor.extractActiveChineseSegment(readTextBeforeCursor())
            ?: pendingManualSource
            ?: pendingDebouncingSource
            ?: return
        scheduleTranslation(target, config, immediate = true)
    }

    private fun replaceChineseWithTranslation(state: TranslationBarUi.State.Translated) {
        val ic = service.currentInputConnection ?: run {
            copyTranslation(state.translated)
            return
        }
        val lookbackLen = max(180, state.source.length + 32)
        val beforeCursor = readTextBeforeCursor(lookbackLen)
        val deleteCount = TranslationTextExtractor.computeReplaceDeleteCount(beforeCursor, state.source)
        if (deleteCount <= 0) {
            copyTranslation(state.translated)
            context.toast(R.string.translation_replace_not_matched)
            return
        }
        ic.beginBatchEdit()
        try {
            ic.deleteSurroundingText(deleteCount, 0)
            ic.commitText(state.translated, 1)
        } finally {
            ic.endBatchEdit()
        }
        cancelPendingWork()
        lastSuccess = null
        pendingManualSource = null
        transitionTo(TranslationBarUi.State.Replaced(state.translated))
        transientResetJob?.cancel()
        transientResetJob = service.lifecycleScope.launch {
            delay(1300L)
            if (currentState is TranslationBarUi.State.Replaced) {
                refreshIdleOrConfigState()
            }
        }
    }

    private fun copyTranslation(text: String) {
        context.clipboardManager.setPrimaryClip(ClipData.newPlainText("translation", text))
        ui.showCopiedFeedback()
    }

    private fun retryLastOrCurrent() {
        val config = prefs.toClientConfig()
        if (!config.isConfigured) {
            transitionTo(TranslationBarUi.State.Unconfigured)
            return
        }
        val target = activeRequestSource
            ?: TranslationTextExtractor.extractActiveChineseSegment(readTextBeforeCursor())
            ?: lastSuccess?.source
            ?: return
        scheduleTranslation(target, config, immediate = true)
    }

    private fun scheduleTranslation(
        initialSegment: String,
        config: TranslationClient.Config,
        immediate: Boolean
    ) {
        if (!immediate && initialSegment == lastSuccess?.source && currentState is TranslationBarUi.State.Translated) {
            return
        }
        if (!immediate && initialSegment == activeRequestSource && pendingJob?.isActive == true) {
            return
        }
        TranslationClient.getCached(initialSegment, config)?.let { cached ->
            cancelPendingWork()
            val translatedState = TranslationBarUi.State.Translated(initialSegment, cached)
            lastSuccess = translatedState
            transitionTo(translatedState)
            return
        }

        cancelPendingWork()
        pendingDebouncingSource = if (immediate) null else initialSegment
        activeRequestSource = initialSegment

        pendingJob = service.lifecycleScope.launch {
            if (!immediate) {
                val configuredDelay = prefs.debounceMs.getValue().toLong()
                val delayMs = if (TranslationTextExtractor.isStrongSentenceTerminated(initialSegment)) {
                    min(configuredDelay, 240L)
                } else {
                    configuredDelay
                }
                delay(delayMs)
            }
            pendingDebouncingSource = null

            val latestSegment = if (immediate) {
                initialSegment
            } else {
                TranslationTextExtractor.extractActiveChineseSegment(readTextBeforeCursor())
                    ?: initialSegment
            }
            activeRequestSource = latestSegment

            TranslationClient.getCached(latestSegment, config)?.let { cached ->
                val translatedState = TranslationBarUi.State.Translated(latestSegment, cached)
                lastSuccess = translatedState
                transitionTo(translatedState)
                return@launch
            }

            transitionTo(TranslationBarUi.State.Translating)
            when (val result = TranslationClient.translate(latestSegment, config)) {
                is TranslationClient.Result.Success -> {
                    val translatedState =
                        TranslationBarUi.State.Translated(result.source, result.translated)
                    lastSuccess = translatedState
                    transitionTo(translatedState)
                }
                is TranslationClient.Result.Error -> {
                    transitionTo(
                        TranslationBarUi.State.Error(result.message, result.isAuthError)
                    )
                }
            }
        }
    }

    private fun readTextBeforeCursor(maxChars: Int = 180): String? {
        return runCatching {
            service.currentInputConnection?.getTextBeforeCursor(maxChars, 0)?.toString()
        }.getOrNull()
    }

    private fun applyVisibilityAndState() {
        val enabled = prefs.enabled.getValue()
        view.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) {
            cancelPendingWork()
            ui.dispose()
            return
        }
        refreshIdleOrConfigState()
    }

    private fun refreshIdleOrConfigState() {
        val next = when {
            isSensitiveInput -> TranslationBarUi.State.Sensitive
            !prefs.toClientConfig().isConfigured -> TranslationBarUi.State.Unconfigured
            lastSuccess != null -> lastSuccess!!
            else -> TranslationBarUi.State.Ready
        }
        transitionTo(next)
    }

    private fun transitionTo(state: TranslationBarUi.State) {
        if (state !is TranslationBarUi.State.Replaced) {
            transientResetJob?.cancel()
            transientResetJob = null
        }
        val keepDisplayedTranslation = currentState is TranslationBarUi.State.Translated
        currentState = state
        ui.render(
            currentState,
            prefs.displayMode.getValue(),
            prefs.triggerMode.getValue(),
            prefs.tapToReplace.getValue(),
            keepDisplayedTranslation
        )
    }

    private fun renderCurrent() {
        ui.render(
            currentState,
            prefs.displayMode.getValue(),
            prefs.triggerMode.getValue(),
            prefs.tapToReplace.getValue(),
            currentState is TranslationBarUi.State.Translated
        )
    }

    private fun cancelPendingWork() {
        pendingJob?.cancel()
        pendingJob = null
        pendingDebouncingSource = null
        activeRequestSource = null
    }

    private fun isSensitiveEditor(info: EditorInfo, capFlags: CapabilityFlags): Boolean {
        if (FcitxApplication.getInstance().isDirectBootMode) return true
        if (capFlags.has(CapabilityFlag.Password)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            info.imeOptions.hasFlag(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        ) {
            return true
        }
        val inputClass = info.inputType and InputType.TYPE_MASK_CLASS
        return inputClass == InputType.TYPE_CLASS_NUMBER ||
            inputClass == InputType.TYPE_CLASS_PHONE ||
            inputClass == InputType.TYPE_CLASS_DATETIME
    }
}
