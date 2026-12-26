/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import androidx.annotation.Keep
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.translation.TranslationClient
import org.fcitx.fcitx5.android.data.translation.TranslationProvider
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.toast

class TranslationSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().translation) {

    private val translation = AppPrefs.getInstance().translation
    private var isSyncingPreset = false
    private var testPreference: Preference? = null

    @Keep
    private val onTranslationPrefChanged = ManagedPreferenceProvider.OnChangeListener { key ->
        when (key) {
            translation.enabled.key -> {
                testPreference?.isEnabled = translation.enabled.getValue()
            }
            translation.provider.key -> {
                if (isSyncingPreset) return@OnChangeListener
                val selected = translation.provider.getValue()
                if (selected != TranslationProvider.Custom) {
                    isSyncingPreset = true
                    findPreference<EditTextPreference>(translation.baseUrl.key)?.text =
                        selected.defaultBaseUrl
                    findPreference<EditTextPreference>(translation.model.key)?.text =
                        selected.defaultModel
                    isSyncingPreset = false
                }
            }
            translation.baseUrl.key, translation.model.key -> {
                if (isSyncingPreset) return@OnChangeListener
                val current = translation.provider.getValue()
                if (current != TranslationProvider.Custom) {
                    val urlChanged = translation.baseUrl.getValue().trim() != current.defaultBaseUrl
                    val modelChanged = translation.model.getValue().trim() != current.defaultModel
                    if (urlChanged || modelChanged) {
                        isSyncingPreset = true
                        findPreference<ListPreference>(translation.provider.key)?.value =
                            TranslationProvider.Custom.name
                        isSyncingPreset = false
                    }
                }
            }
        }
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = requireContext()
        screen.addPreference(
            title = R.string.translation_test_connection,
            summary = R.string.translation_test_connection_summary
        ) {
            val config = translation.toClientConfig()
            if (!config.isConfigured) {
                ctx.toast(R.string.translation_missing_config)
                return@addPreference
            }
            val sample = getString(R.string.translation_test_sample)
            lifecycleScope.withLoadingDialog(ctx, R.string.translation_testing) {
                val startMs = System.currentTimeMillis()
                val result = TranslationClient.translate(sample, config, useCache = false)
                val elapsedMs = System.currentTimeMillis() - startMs
                if (!isAdded) return@withLoadingDialog
                when (result) {
                    is TranslationClient.Result.Success -> {
                        AlertDialog.Builder(ctx)
                            .setTitle(getString(R.string.translation_test_success_title, elapsedMs))
                            .setMessage(
                                getString(
                                    R.string.translation_test_success_message,
                                    sample,
                                    result.translated
                                )
                            )
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                    is TranslationClient.Result.Error -> {
                        AlertDialog.Builder(ctx)
                            .setTitle(R.string.translation_test_failed_title)
                            .setMessage(result.message)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
            }
        }
        testPreference = screen.getPreference(screen.preferenceCount - 1).apply {
            isEnabled = translation.enabled.getValue()
        }
        translation.registerOnChangeListener(onTranslationPrefChanged)
    }

    override fun onDestroy() {
        translation.unregisterOnChangeListener(onTranslationPrefChanged)
        testPreference = null
        super.onDestroy()
    }
}
