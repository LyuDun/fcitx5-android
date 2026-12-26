/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.voice.VoiceModelCatalog
import org.fcitx.fcitx5.android.data.voice.VoiceModelManager
import org.fcitx.fcitx5.android.data.voice.VoiceModelSpec
import org.fcitx.fcitx5.android.data.voice.VoiceModelState
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.utils.LongClickPreference
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.setup
import org.fcitx.fcitx5.android.utils.toast
import java.util.Locale

class VoiceSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().voice) {

    companion object {
        @Volatile
        var requestPermissionOnOpen: Boolean = false
    }

    private val voicePrefs = AppPrefs.getInstance().voice
    private val internalPrefs = AppPrefs.getInstance().internal

    private var permissionPref: Preference? = null
    private val modelPreferences = mutableMapOf<String, LongClickPreference>()

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionSummary()
        if (!granted && isAdded) {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.voice_permission_title)
                .setMessage(R.string.voice_permission_denied_dialog)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.voice_open_app_settings) { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", requireContext().packageName, null)
                    )
                    startActivity(intent)
                }
                .show()
        }
    }

    private val importFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val ctx = context ?: return@registerForActivityResult
        uri ?: return@registerForActivityResult
        lifecycleScope.withLoadingDialog(ctx, R.string.voice_importing_models) {
            val result = withContext(Dispatchers.IO) {
                VoiceModelManager.importFromTreeUri(ctx, uri)
            }
            if (!isAdded) return@withLoadingDialog
            if (result.importedIds.isNotEmpty()) {
                val names = result.importedIds.mapNotNull { id ->
                    VoiceModelCatalog.findById(id)?.let { getString(it.titleRes) }
                }.joinToString(", ")
                ctx.toast(getString(R.string.voice_import_success, names))
            } else {
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.voice_import_not_found_title)
                    .setMessage(R.string.voice_import_not_found_message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            renderModelStates(VoiceModelManager.states.value)
        }
    }

    private val onActiveModelChanged = ManagedPreferenceProvider.OnChangeListener { key ->
        if (key == internalPrefs.activeVoiceModelId.key) {
            lifecycleScope.launch {
                renderModelStates(VoiceModelManager.states.value)
            }
        }
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = requireContext()

        screen.addCategory(R.string.voice_category_setup) {
            val permPref = Preference(ctx).apply {
                setup(
                    title = ctx.getString(R.string.voice_permission_title),
                    summary = null,
                    icon = R.drawable.ic_baseline_keyboard_voice_24
                ) {
                    handlePermissionClick()
                }
            }
            permissionPref = permPref
            addPreference(permPref)

            addPreference(
                title = R.string.voice_import_orca_folder,
                summary = R.string.voice_import_orca_folder_summary,
                icon = R.drawable.ic_baseline_library_books_24
            ) {
                importFolderLauncher.launch(null)
            }
        }

        screen.addCategory(R.string.voice_category_models) {
            VoiceModelCatalog.models.forEach { spec ->
                val pref = createModelPreference(this, spec)
                modelPreferences[spec.id] = pref
                addPreference(pref)
            }
        }

        internalPrefs.registerOnChangeListener(onActiveModelChanged)
        updatePermissionSummary()
        VoiceModelManager.refreshStates(ctx)
        renderModelStates(VoiceModelManager.states.value)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceModelManager.states.collect { stateMap ->
                    renderModelStates(stateMap)
                }
            }
        }
        if (requestPermissionOnOpen) {
            requestPermissionOnOpen = false
            if (!hasMicPermission()) {
                requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionSummary()
        context?.let { VoiceModelManager.refreshStates(it) }
    }

    override fun onDestroy() {
        internalPrefs.unregisterOnChangeListener(onActiveModelChanged)
        modelPreferences.clear()
        permissionPref = null
        super.onDestroy()
    }

    private fun createModelPreference(
        category: PreferenceCategory,
        spec: VoiceModelSpec
    ): LongClickPreference {
        return LongClickPreference(category.context).apply {
            isSingleLineTitle = false
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                onModelTapped(spec)
                true
            }
            setOnPreferenceLongClickListener {
                onModelLongPressed(spec)
            }
        }
    }

    private fun onModelTapped(spec: VoiceModelSpec) {
        val ctx = context ?: return
        when (val state = VoiceModelManager.states.value[spec.id] ?: VoiceModelState.NotDownloaded) {
            VoiceModelState.NotDownloaded, is VoiceModelState.Error -> {
                VoiceModelManager.startDownload(spec, voicePrefs.downloadMirror.getValue(), ctx)
                ctx.toast(getString(R.string.voice_download_started, getString(spec.titleRes)))
            }
            is VoiceModelState.Downloading -> {
                VoiceModelManager.cancelDownload(spec.id, ctx)
                ctx.toast(R.string.voice_download_cancelled)
            }
            VoiceModelState.Verifying -> Unit
            is VoiceModelState.Ready -> {
                val activeId = internalPrefs.activeVoiceModelId.getValue()
                if (activeId == spec.id) {
                    confirmDeleteModel(spec)
                } else {
                    VoiceModelManager.setActiveModel(spec.id)
                    ctx.toast(getString(R.string.voice_model_activated, getString(spec.titleRes)))
                }
            }
        }
    }

    private fun onModelLongPressed(spec: VoiceModelSpec) {
        val state = VoiceModelManager.states.value[spec.id]
        if (state is VoiceModelState.Ready || state is VoiceModelState.Error) {
            confirmDeleteModel(spec)
        }
    }

    private fun confirmDeleteModel(spec: VoiceModelSpec) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle(R.string.voice_delete_model_title)
            .setMessage(getString(R.string.voice_delete_model_message, getString(spec.titleRes)))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.voice_delete_action) { _, _ ->
                VoiceModelManager.deleteModel(spec.id, ctx)
                ctx.toast(R.string.voice_model_deleted)
            }
            .show()
    }

    private fun renderModelStates(stateMap: Map<String, VoiceModelState>) {
        if (!isAdded) return
        val activeId = internalPrefs.activeVoiceModelId.getValue()
        for (spec in VoiceModelCatalog.models) {
            val pref = modelPreferences[spec.id] ?: continue
            val state = stateMap[spec.id] ?: VoiceModelState.NotDownloaded
            val baseTitle = getString(spec.titleRes)
            val baseSummary = getString(spec.summaryRes)
            val sizeLabel = formatMegabytes(spec.approxSizeBytes)
            val isActive = state is VoiceModelState.Ready && activeId == spec.id

            pref.title = when {
                isActive -> getString(R.string.voice_model_title_active, baseTitle)
                state is VoiceModelState.Ready -> getString(R.string.voice_model_title_ready, baseTitle)
                spec.isRecommended -> getString(R.string.voice_model_title_recommended, baseTitle)
                else -> baseTitle
            }

            pref.summary = when (state) {
                VoiceModelState.NotDownloaded ->
                    getString(R.string.voice_model_summary_not_downloaded, sizeLabel, baseSummary)
                is VoiceModelState.Downloading -> {
                    val doneMb = formatMegabytes(state.downloadedBytes)
                    val totalMb = formatMegabytes(state.totalBytes)
                    getString(
                        R.string.voice_model_summary_downloading,
                        state.progressPercent,
                        doneMb,
                        totalMb
                    )
                }
                VoiceModelState.Verifying ->
                    getString(R.string.voice_model_summary_verifying)
                is VoiceModelState.Ready -> {
                    if (isActive) {
                        getString(R.string.voice_model_summary_active, sizeLabel, baseSummary)
                    } else {
                        getString(R.string.voice_model_summary_ready, sizeLabel, baseSummary)
                    }
                }
                is VoiceModelState.Error ->
                    getString(R.string.voice_model_summary_error, state.message)
            }
        }
    }

    private fun handlePermissionClick() {
        val ctx = context ?: return
        if (hasMicPermission()) {
            ctx.toast(R.string.voice_permission_granted_summary)
        } else {
            requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun hasMicPermission(): Boolean {
        val ctx = context ?: return false
        return ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun updatePermissionSummary() {
        val pref = permissionPref ?: return
        pref.setSummary(
            if (hasMicPermission()) {
                R.string.voice_permission_granted_summary
            } else {
                R.string.voice_permission_missing_summary
            }
        )
    }

    private fun formatMegabytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.0f MB", mb.coerceAtLeast(1.0))
    }
}
