/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

sealed interface VoiceModelState {
    data object NotDownloaded : VoiceModelState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val currentFile: String
    ) : VoiceModelState {
        val progressPercent: Int
            get() = if (totalBytes > 0L) {
                ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
    }

    data object Verifying : VoiceModelState
    data class Ready(val dir: File) : VoiceModelState
    data class Error(val message: String) : VoiceModelState
}

data class VoiceModelImportResult(
    val importedIds: List<String>,
    val failedReason: String? = null
)

object VoiceModelManager {

    private const val MODELS_DIR_NAME = "voice_models"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 8
    private const val BUFFER_SIZE = 64 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadJobs = mutableMapOf<String, Job>()

    private val _states = MutableStateFlow<Map<String, VoiceModelState>>(emptyMap())
    val states: StateFlow<Map<String, VoiceModelState>> = _states.asStateFlow()

    fun getModelsRoot(context: Context = FcitxApplication.getInstance().applicationContext): File {
        return File(context.filesDir, MODELS_DIR_NAME).apply { mkdirs() }
    }

    fun getModelDir(
        modelId: String,
        context: Context = FcitxApplication.getInstance().applicationContext
    ): File = File(getModelsRoot(context), modelId)

    fun isModelDirComplete(spec: VoiceModelSpec, dir: File): Boolean {
        if (!dir.isDirectory) return false
        return spec.files.all { fileSpec ->
            val file = File(dir, fileSpec.fileName)
            if (!file.isFile) return@all false
            val size = file.length()
            if (size <= 0L) return@all false
            fileSpec.expectedBytes == null || size == fileSpec.expectedBytes
        }
    }

    fun refreshStates(context: Context = FcitxApplication.getInstance().applicationContext) {
        val currentMap = _states.value
        val next = buildMap {
            for (spec in VoiceModelCatalog.models) {
                val existing = currentMap[spec.id]
                if (existing is VoiceModelState.Downloading || existing is VoiceModelState.Verifying) {
                    put(spec.id, existing)
                } else {
                    val dir = getModelDir(spec.id, context)
                    put(
                        spec.id,
                        if (isModelDirComplete(spec, dir)) {
                            VoiceModelState.Ready(dir)
                        } else {
                            VoiceModelState.NotDownloaded
                        }
                    )
                }
            }
        }
        _states.value = next
        ensureValidActiveModel(next)
    }

    fun getActiveModel(
        context: Context = FcitxApplication.getInstance().applicationContext
    ): Pair<VoiceModelSpec, File>? {
        val configuredId = runCatching {
            AppPrefs.getInstance().internal.activeVoiceModelId.getValue()
        }.getOrNull()
        val configuredSpec = VoiceModelCatalog.findById(configuredId)
        if (configuredSpec != null) {
            val dir = getModelDir(configuredSpec.id, context)
            if (isModelDirComplete(configuredSpec, dir)) {
                return configuredSpec to dir
            }
        }
        for (spec in VoiceModelCatalog.models) {
            val dir = getModelDir(spec.id, context)
            if (isModelDirComplete(spec, dir)) {
                runCatching {
                    AppPrefs.getInstance().internal.activeVoiceModelId.setValue(spec.id)
                }
                return spec to dir
            }
        }
        return null
    }

    fun setActiveModel(modelId: String) {
        val spec = VoiceModelCatalog.findById(modelId) ?: return
        if (!isModelDirComplete(spec, getModelDir(modelId))) return
        AppPrefs.getInstance().internal.activeVoiceModelId.setValue(modelId)
    }

    fun startDownload(
        spec: VoiceModelSpec,
        mirror: VoiceDownloadMirror = AppPrefs.getInstance().voice.downloadMirror.getValue(),
        context: Context = FcitxApplication.getInstance().applicationContext
    ) {
        val targetDir = getModelDir(spec.id, context)
        if (isModelDirComplete(spec, targetDir)) {
            updateState(spec.id, VoiceModelState.Ready(targetDir))
            AppPrefs.getInstance().internal.activeVoiceModelId.setValue(spec.id)
            return
        }
        synchronized(downloadJobs) {
            if (downloadJobs[spec.id]?.isActive == true) return
            val job = scope.launch {
                runDownload(spec, mirror, context)
            }
            downloadJobs[spec.id] = job
            job.invokeOnCompletion {
                synchronized(downloadJobs) {
                    if (downloadJobs[spec.id] === job) {
                        downloadJobs.remove(spec.id)
                    }
                }
            }
        }
    }

    fun cancelDownload(modelId: String, context: Context = FcitxApplication.getInstance().applicationContext) {
        synchronized(downloadJobs) {
            downloadJobs.remove(modelId)?.cancel()
        }
        val dir = getModelDir(modelId, context)
        val spec = VoiceModelCatalog.findById(modelId)
        val next = if (spec != null && isModelDirComplete(spec, dir)) {
            VoiceModelState.Ready(dir)
        } else {
            VoiceModelState.NotDownloaded
        }
        updateState(modelId, next)
    }

    fun deleteModel(modelId: String, context: Context = FcitxApplication.getInstance().applicationContext) {
        cancelDownload(modelId, context)
        val activeId = runCatching {
            AppPrefs.getInstance().internal.activeVoiceModelId.getValue()
        }.getOrNull()
        if (activeId == modelId) {
            LocalSpeechRecognizer.release()
        }
        getModelDir(modelId, context).deleteRecursively()
        getStagingDir(modelId, context).deleteRecursively()
        File(getModelsRoot(context), ".previous-$modelId").deleteRecursively()
        updateState(modelId, VoiceModelState.NotDownloaded)
        if (activeId == modelId) {
            AppPrefs.getInstance().internal.activeVoiceModelId.setValue("")
            refreshStates(context)
        }
    }

    fun importFromTreeUri(
        context: Context,
        treeUri: Uri
    ): VoiceModelImportResult {
        val docTreeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return VoiceModelImportResult(emptyList(), "Invalid folder URI")
        val imported = mutableListOf<String>()
        val candidateFolders = collectCandidateDirectories(context, treeUri, docTreeId)

        for ((_, filesMap) in candidateFolders) {
            for (spec in VoiceModelCatalog.models) {
                if (spec.id in imported) continue
                val matched = spec.files.all { f ->
                    val info = filesMap[f.fileName] ?: return@all false
                    info.size > 0L && (f.expectedBytes == null || info.size == f.expectedBytes)
                }
                if (!matched) continue

                val stagingDir = getStagingDir(spec.id, context)
                stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                val copyOk = runCatching {
                    for (fileSpec in spec.files) {
                        val docInfo = filesMap.getValue(fileSpec.fileName)
                        val dest = File(stagingDir, fileSpec.fileName)
                        context.contentResolver.openInputStream(docInfo.uri)?.use { input ->
                            FileOutputStream(dest).use { out ->
                                val buf = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                        } ?: throw IOException("Cannot open ${fileSpec.fileName}")
                    }
                    isModelDirComplete(spec, stagingDir)
                }.getOrDefault(false)

                if (copyOk && promoteStagingDir(spec.id, stagingDir, context)) {
                    imported.add(spec.id)
                    val finalDir = getModelDir(spec.id, context)
                    updateState(spec.id, VoiceModelState.Ready(finalDir))
                } else {
                    stagingDir.deleteRecursively()
                }
            }
        }

        if (imported.isNotEmpty()) {
            val active = runCatching {
                AppPrefs.getInstance().internal.activeVoiceModelId.getValue()
            }.getOrNull()
            if (active.isNullOrBlank() || VoiceModelCatalog.findById(active) == null) {
                AppPrefs.getInstance().internal.activeVoiceModelId.setValue(imported.first())
            }
        }
        refreshStates(context)
        return VoiceModelImportResult(imported)
    }

    private data class DocEntry(
        val name: String,
        val uri: Uri,
        val mimeType: String,
        val size: Long
    )

    private fun collectCandidateDirectories(
        context: Context,
        treeUri: Uri,
        rootDocId: String
    ): List<Pair<String, Map<String, DocEntry>>> {
        val rootEntries = queryChildDocs(context, treeUri, rootDocId)
        val result = mutableListOf<Pair<String, Map<String, DocEntry>>>()
        val rootFiles = rootEntries
            .filter { it.mimeType != DocumentsContract.Document.MIME_TYPE_DIR }
            .associateBy { it.name }
        if (rootFiles.isNotEmpty()) {
            result.add(rootDocId to rootFiles)
        }
        val subdirs = rootEntries.filter { it.mimeType == DocumentsContract.Document.MIME_TYPE_DIR }
        for (dir in subdirs) {
            val subDocId = runCatching { DocumentsContract.getDocumentId(dir.uri) }.getOrNull() ?: continue
            val subEntries = queryChildDocs(context, treeUri, subDocId)
            val subFiles = subEntries
                .filter { it.mimeType != DocumentsContract.Document.MIME_TYPE_DIR }
                .associateBy { it.name }
            if (subFiles.isNotEmpty()) {
                result.add(dir.name to subFiles)
            }
        }
        return result
    }

    private fun queryChildDocs(
        context: Context,
        treeUri: Uri,
        parentDocId: String
    ): List<DocEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        val entries = mutableListOf<DocEntry>()
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idIdx) ?: continue
                    val name = cursor.getString(nameIdx) ?: continue
                    val mime = cursor.getString(mimeIdx).orEmpty()
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    entries.add(DocEntry(name, docUri, mime, size))
                }
            }
        }
        return entries
    }

    private suspend fun runDownload(
        spec: VoiceModelSpec,
        mirror: VoiceDownloadMirror,
        context: Context
    ) {
        val stagingDir = getStagingDir(spec.id, context)
        stagingDir.mkdirs()

        val knownSizes = spec.files.associate { f ->
            f.fileName to (f.expectedBytes ?: 0L)
        }.toMutableMap()

        fun totalEstimate(): Long {
            val sumKnown = knownSizes.values.sum()
            return if (spec.files.all { (knownSizes[it.fileName] ?: 0L) > 0L }) {
                sumKnown
            } else {
                maxOf(sumKnown, spec.approxSizeBytes)
            }
        }

        val completedFileBytes = mutableMapOf<String, Long>()

        try {
            updateState(
                spec.id,
                VoiceModelState.Downloading(0L, totalEstimate(), spec.files.first().fileName)
            )
            for (fileSpec in spec.files) {
                coroutineContext.ensureActive()
                val targetFile = File(stagingDir, fileSpec.fileName)
                if (targetFile.isFile && targetFile.length() > 0L &&
                    (fileSpec.expectedBytes == null || targetFile.length() == fileSpec.expectedBytes)
                ) {
                    completedFileBytes[fileSpec.fileName] = targetFile.length()
                    knownSizes[fileSpec.fileName] = targetFile.length()
                    continue
                }
                val partFile = File(stagingDir, "${fileSpec.fileName}.part")
                val url = spec.fileDownloadUrl(fileSpec.fileName, mirror)
                val downloadedSize = downloadSingleFile(
                    url = url,
                    partFile = partFile,
                    expectedBytes = fileSpec.expectedBytes,
                    currentFileName = fileSpec.fileName,
                    onTotalKnown = { resolvedTotal ->
                        if (resolvedTotal > 0L) {
                            knownSizes[fileSpec.fileName] = resolvedTotal
                        }
                    },
                    onProgress = { fileDone ->
                        updateState(
                            spec.id,
                            VoiceModelState.Downloading(
                                downloadedBytes = completedFileBytes.values.sum() + fileDone,
                                totalBytes = totalEstimate(),
                                currentFile = fileSpec.fileName
                            )
                        )
                    }
                )
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    throw IOException("Failed to finalize ${fileSpec.fileName}")
                }
                completedFileBytes[fileSpec.fileName] = downloadedSize
                knownSizes[fileSpec.fileName] = downloadedSize
            }

            updateState(spec.id, VoiceModelState.Verifying)
            if (!isModelDirComplete(spec, stagingDir)) {
                throw IOException("Downloaded model files failed size check")
            }
            if (!promoteStagingDir(spec.id, stagingDir, context)) {
                throw IOException("Failed to install model into storage")
            }
            val finalDir = getModelDir(spec.id, context)
            AppPrefs.getInstance().internal.activeVoiceModelId.setValue(spec.id)
            updateState(spec.id, VoiceModelState.Ready(finalDir))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            updateState(
                spec.id,
                VoiceModelState.Error(t.message ?: "Download failed")
            )
        }
    }

    private suspend fun downloadSingleFile(
        url: String,
        partFile: File,
        expectedBytes: Long?,
        currentFileName: String,
        onTotalKnown: (Long) -> Unit,
        onProgress: (Long) -> Unit
    ): Long {
        var resumeFrom = if (partFile.isFile) partFile.length() else 0L
        if (expectedBytes != null && resumeFrom > expectedBytes) {
            partFile.delete()
            resumeFrom = 0L
        }

        val conn = openWithRedirects(url, resumeFrom)
        try {
            val status = conn.responseCode
            val supportsAppend = status == HttpURLConnection.HTTP_PARTIAL && resumeFrom > 0L
            if (!supportsAppend && status != HttpURLConnection.HTTP_OK) {
                if (status == 416 && expectedBytes != null && resumeFrom == expectedBytes) {
                    return expectedBytes
                }
                throw IOException("HTTP $status while downloading $currentFileName")
            }
            if (!supportsAppend && resumeFrom > 0L) {
                partFile.delete()
                resumeFrom = 0L
            }

            val contentLength = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
            val expectedTotal = expectedBytes
                ?: if (contentLength > 0L) resumeFrom + contentLength else -1L
            if (expectedTotal > 0L) {
                onTotalKnown(expectedTotal)
            }

            var written = resumeFrom
            var lastNotifyBytes = written
            onProgress(written)

            conn.inputStream.use { input ->
                FileOutputStream(partFile, supportsAppend).use { out ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        written += read
                        if (written - lastNotifyBytes >= 131_072L) {
                            lastNotifyBytes = written
                            onProgress(written)
                        }
                    }
                    out.flush()
                }
            }
            onProgress(written)

            if (written <= 0L) {
                throw IOException("Downloaded empty file: $currentFileName")
            }
            if (expectedTotal > 0L && written != expectedTotal) {
                throw IOException(
                    "Incomplete $currentFileName ($written / $expectedTotal bytes)"
                )
            }
            return written
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun openWithRedirects(initialUrl: String, resumeFrom: Long): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept-Encoding", "identity")
                if (resumeFrom > 0L) {
                    setRequestProperty("Range", "bytes=$resumeFrom-")
                }
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header ($code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many HTTP redirects downloading model")
    }

    private fun getStagingDir(modelId: String, context: Context): File {
        return File(getModelsRoot(context), ".staging-$modelId")
    }

    private fun promoteStagingDir(modelId: String, stagingDir: File, context: Context): Boolean {
        val root = getModelsRoot(context)
        val liveDir = File(root, modelId)
        val prevDir = File(root, ".previous-$modelId")
        prevDir.deleteRecursively()
        if (liveDir.exists() && !liveDir.renameTo(prevDir)) {
            liveDir.deleteRecursively()
        }
        val moved = stagingDir.renameTo(liveDir)
        if (!moved) {
            if (prevDir.exists() && !liveDir.exists()) {
                prevDir.renameTo(liveDir)
            }
            return false
        }
        prevDir.deleteRecursively()
        return true
    }

    private fun updateState(modelId: String, state: VoiceModelState) {
        _states.update { current ->
            current + (modelId to state)
        }
    }

    private fun ensureValidActiveModel(map: Map<String, VoiceModelState>) {
        val prefs = runCatching { AppPrefs.getInstance().internal }.getOrNull() ?: return
        val current = prefs.activeVoiceModelId.getValue()
        if (current.isNotBlank() && map[current] is VoiceModelState.Ready) {
            return
        }
        val firstReady = VoiceModelCatalog.models.firstOrNull { map[it.id] is VoiceModelState.Ready }
        if (firstReady != null) {
            prefs.activeVoiceModelId.setValue(firstReady.id)
        } else if (current.isNotBlank()) {
            prefs.activeVoiceModelId.setValue("")
        }
    }
}
