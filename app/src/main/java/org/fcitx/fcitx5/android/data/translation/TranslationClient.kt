/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.coroutines.resume

object TranslationClient {

    private const val MAX_CACHE_ENTRIES = 64
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 12_000

    data class Config(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val promptStyle: TranslationPromptStyle
    ) {
        val isConfigured: Boolean
            get() = baseUrl.isNotBlank() && model.isNotBlank() &&
                (apiKey.isNotBlank() || isLocalEndpoint(baseUrl))
    }

    fun isLocalEndpoint(rawBaseUrl: String): Boolean {
        val trimmed = rawBaseUrl.trim()
        if (trimmed.isEmpty()) return false
        val normalized = if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
        val host = runCatching { URI(normalized).host?.lowercase() }.getOrNull() ?: return false
        return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]" || host == "10.0.2.2"
    }

    sealed interface Result {
        data class Success(
            val source: String,
            val translated: String,
            val fromCache: Boolean = false
        ) : Result

        data class Error(
            val message: String,
            val isAuthError: Boolean = false,
            val httpStatus: Int? = null
        ) : Result
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, String>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    fun getCached(source: String, config: Config): String? {
        val key = cacheKey(source, config)
        return synchronized(cacheLock) { cache[key] }
    }

    fun clearCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    private fun putCache(source: String, config: Config, translated: String) {
        val key = cacheKey(source, config)
        synchronized(cacheLock) { cache[key] = translated }
    }

    private fun cacheKey(source: String, config: Config): String {
        return "${config.baseUrl.trim()}|${config.model.trim()}|${config.promptStyle.name}|$source"
    }

    fun buildEndpointUrl(rawBaseUrl: String): String {
        var trimmed = rawBaseUrl.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "Base URL cannot be empty" }
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed = "https://$trimmed"
        }
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed
        }
        val path = runCatching { URI(trimmed).path.orEmpty().trimEnd('/') }.getOrDefault("")
        return if (path.isEmpty()) "$trimmed/v1/chat/completions" else "$trimmed/chat/completions"
    }

    fun buildRequestBody(chineseText: String, config: Config): String {
        return buildJsonObject {
            put("model", config.model.trim())
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", config.promptStyle.systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", chineseText)
                }
            }
            put("temperature", 0.2)
            put("max_tokens", 160)
            put("stream", false)
        }.toString()
    }

    fun parseSuccessContent(responseBody: String): String? {
        val root = json.parseToJsonElement(responseBody).jsonObject
        val choices = root["choices"]?.jsonArray ?: return null
        if (choices.isEmpty()) return null
        val message = choices[0].jsonObject["message"]?.jsonObject ?: return null
        val contentEl = message["content"] ?: return null
        val rawText = when (contentEl) {
            is JsonPrimitive -> contentEl.contentOrNull
            is JsonArray -> contentEl.mapNotNull { part ->
                runCatching { part.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            }.joinToString(" ")
            else -> null
        } ?: return null
        return normalizeOutput(rawText).takeIf { it.isNotEmpty() }
    }

    fun parseErrorMessage(responseBody: String): String? {
        return runCatching {
            val root = json.parseToJsonElement(responseBody).jsonObject
            root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                ?: root["message"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun normalizeOutput(raw: String): String {
        var text = raw.replace(Regex("\\s+"), " ").trim()
        val quotePairs = listOf('"' to '"', '“' to '”', '\'' to '\'')
        for ((open, close) in quotePairs) {
            if (text.length >= 2 && text.first() == open && text.last() == close) {
                text = text.substring(1, text.length - 1).trim()
                break
            }
        }
        return text
    }

    suspend fun translate(
        chineseText: String,
        config: Config,
        useCache: Boolean = true
    ): Result {
        val normalizedSource = chineseText.trim()
        if (normalizedSource.isEmpty()) {
            return Result.Error("Empty source text")
        }
        if (!config.isConfigured) {
            return Result.Error("API Key or Base URL not configured", isAuthError = true)
        }
        if (useCache) {
            getCached(normalizedSource, config)?.let { cached ->
                return Result.Success(normalizedSource, cached, fromCache = true)
            }
        }

        val endpoint = try {
            buildEndpointUrl(config.baseUrl)
        } catch (e: Exception) {
            return Result.Error(e.message ?: "Invalid Base URL")
        }
        val payload = buildRequestBody(normalizedSource, config)
        val apiKey = config.apiKey.trim()

        return withContext(Dispatchers.IO) {
            executeRequest(endpoint, apiKey, payload, normalizedSource, config, useCache)
        }
    }

    private suspend fun executeRequest(
        endpoint: String,
        apiKey: String,
        payload: String,
        source: String,
        config: Config,
        useCache: Boolean
    ): Result = suspendCancellableCoroutine { continuation ->
        var connection: HttpURLConnection? = null
        continuation.invokeOnCancellation {
            runCatching { connection?.disconnect() }
        }
        try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                if (apiKey.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }
                setRequestProperty("Accept", "application/json")
            }
            connection = conn

            conn.outputStream.use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            }

            if (!continuation.isActive) return@suspendCancellableCoroutine

            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (!continuation.isActive) return@suspendCancellableCoroutine

            val result = if (status in 200..299) {
                val translated = runCatching { parseSuccessContent(body) }.getOrNull()
                if (translated != null) {
                    if (useCache) putCache(source, config, translated)
                    Result.Success(source, translated, fromCache = false)
                } else {
                    Result.Error("Empty or unrecognized model response", httpStatus = status)
                }
            } else {
                val detail = parseErrorMessage(body)
                val isAuth = status == 401 || status == 403
                val msg = if (detail != null) "HTTP $status: $detail" else "HTTP $status"
                Result.Error(msg, isAuthError = isAuth, httpStatus = status)
            }
            continuation.resume(result)
        } catch (e: IOException) {
            if (continuation.isActive) {
                continuation.resume(Result.Error(e.message ?: "Network error"))
            }
        } catch (e: Exception) {
            if (continuation.isActive) {
                continuation.resume(Result.Error(e.message ?: "Request failed"))
            }
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}
