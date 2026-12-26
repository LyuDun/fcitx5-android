/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.sqrt

class AudioRecorder {

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_DURATION_MS = 60_000L
        private const val CHUNK_SHORTS = 1600 // 100 ms at 16 kHz
    }

    private var recordJob: Job? = null
    private var audioRecord: AudioRecord? = null

    private val lock = Any()
    private var sampleBuffer = FloatArray(0)
    private var sampleCount = 0

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    val isRecording: Boolean
        get() = recordJob?.isActive == true

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        onMaxDurationReached: (() -> Unit)? = null,
        onError: ((Throwable) -> Unit)? = null
    ): Boolean {
        stopAndReleaseInternal()
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            onError?.invoke(IllegalStateException("AudioRecord buffer size unavailable: $minBufBytes"))
            return false
        }
        val bufferBytes = max(minBufBytes * 2, CHUNK_SHORTS * 2 * 4)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
        } catch (t: Throwable) {
            onError?.invoke(t)
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onError?.invoke(IllegalStateException("AudioRecord failed to initialize"))
            return false
        }

        synchronized(lock) {
            sampleBuffer = FloatArray(SAMPLE_RATE * 10)
            sampleCount = 0
        }
        _amplitude.value = 0f
        _elapsedMs.value = 0L
        audioRecord = recorder

        try {
            recorder.startRecording()
        } catch (t: Throwable) {
            runCatching { recorder.release() }
            audioRecord = null
            onError?.invoke(t)
            return false
        }

        val startedAt = System.currentTimeMillis()
        recordJob = scope.launch(Dispatchers.IO) {
            val chunk = ShortArray(CHUNK_SHORTS)
            var hitMaxDuration = false
            try {
                while (isActive && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        appendSamples(chunk, read)
                        _amplitude.value = computeNormalizedRms(chunk, read)
                    } else if (read < 0) {
                        break
                    }
                    val elapsed = System.currentTimeMillis() - startedAt
                    _elapsedMs.value = elapsed
                    if (elapsed >= MAX_DURATION_MS) {
                        hitMaxDuration = true
                        break
                    }
                }
            } finally {
                if (hitMaxDuration) {
                    withContext(Dispatchers.Main.immediate) {
                        onMaxDurationReached?.invoke()
                    }
                }
            }
        }
        return true
    }

    suspend fun stopAndCollect(): FloatArray = withContext(Dispatchers.IO) {
        stopAndReleaseInternal()
        synchronized(lock) {
            sampleBuffer.copyOf(sampleCount)
        }
    }

    fun cancel() {
        stopAndReleaseInternal()
        synchronized(lock) {
            sampleBuffer = FloatArray(0)
            sampleCount = 0
        }
    }

    private fun stopAndReleaseInternal() {
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
            runCatching { rec.release() }
        }
        recordJob?.cancel()
        recordJob = null
        _amplitude.value = 0f
    }

    private fun appendSamples(chunk: ShortArray, count: Int) {
        synchronized(lock) {
            val needed = sampleCount + count
            if (needed > sampleBuffer.size) {
                val newCap = max(sampleBuffer.size * 2, needed + SAMPLE_RATE * 5)
                sampleBuffer = sampleBuffer.copyOf(newCap)
            }
            for (i in 0 until count) {
                sampleBuffer[sampleCount + i] = chunk[i] / 32768.0f
            }
            sampleCount += count
        }
    }

    private fun computeNormalizedRms(chunk: ShortArray, count: Int): Float {
        if (count <= 0) return 0f
        var sumSq = 0.0
        for (i in 0 until count) {
            val normalized = chunk[i] / 32768.0
            sumSq += normalized * normalized
        }
        val rms = sqrt(sumSq / count)
        // Map conversational speech RMS (~0.005..0.2) smoothly to 0..1
        return (rms * 5.0).toFloat().coerceIn(0f, 1f)
    }
}
