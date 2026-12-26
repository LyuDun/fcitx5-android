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
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.translation.TranslationClient
import org.fcitx.fcitx5.android.data.translation.TranslationTextExtractor
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.mechdancer.dependency.DynamicScope
import splitties.bitflags.hasFlag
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
    private var pendingDebouncingSource: String? = null
    private var activeRequestSource: String? = null

    @Keep
    private val onPrefsChanged = ManagedPreferenceProvider.OnChangeListener { key ->
        service.lifecycleScope.launch {
            when (key) {
                prefs.enabled.key -> applyVisibilityAndState()
                prefs.displayMode.key -> renderCurrent()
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
        scheduleTranslation(candidate, config, immediate = false)
    }

    override fun onEditorTextEdited() {
        if (!prefs.enabled.getValue() || isSensitiveInput || !hasTypedInCurrentField) return
        val config = prefs.toClientConfig()
        if (!config.isConfigured) return
        cancelPendingWork()
        pendingJob = service.lifecycleScope.launch {
            delay(prefs.debounceMs.getValue().toLong())
            val beforeCursor = readTextBeforeCursor() ?: return@launch
            val candidate = TranslationTextExtractor.extractActiveChineseSegment(beforeCursor)
                ?: return@launch
            scheduleTranslation(candidate, config, immediate = true)
        }
    }

    override fun onReturnPressed() {
        if (!prefs.enabled.getValue() || isSensitiveInput) return
        val source = pendingDebouncingSource ?: return
        val config = prefs.toClientConfig()
        if (!config.isConfigured) return
        scheduleTranslation(source, config, immediate = true)
    }

    fun dispose() {
        prefs.unregisterOnChangeListener(onPrefsChanged)
        cancelPendingWork()
        ui.dispose()
    }

    private fun handlePrimaryTap() {
        when (currentState) {
            TranslationBarUi.State.Unconfigured -> AppUtil.launchMainToTranslation(context)
            is TranslationBarUi.State.Error -> {
                val err = currentState as TranslationBarUi.State.Error
                if (err.isAuthError) {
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
                val delayMs = if (TranslationTextExtractor.isSentenceTerminated(initialSegment)) {
                    min(configuredDelay, 180L)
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

    private fun readTextBeforeCursor(): String? {
        return runCatching {
            service.currentInputConnection?.getTextBeforeCursor(180, 0)?.toString()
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
        val keepDisplayedTranslation = currentState is TranslationBarUi.State.Translated
        currentState = state
        ui.render(currentState, prefs.displayMode.getValue(), keepDisplayedTranslation)
    }

    private fun renderCurrent() {
        ui.render(
            currentState,
            prefs.displayMode.getValue(),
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
