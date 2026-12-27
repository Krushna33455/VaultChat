package com.vaultchat.app.core.media

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import java.io.File
import kotlin.math.min

data class VoiceNoteRecording(
    val audioBytes: ByteArray,
    val durationMs: Long,
    val waveformSamples: List<Float>,
    val mimeType: String = "audio/mp4"
)

/**
 * Records AAC/M4A voice notes into cache, samples live microphone amplitudes
 * for WhatsApp-style waveform rendering, and wipes the plaintext temp file immediately.
 */
class VoiceNoteRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startTimeMs: Long = 0L
    private val amplitudes = mutableListOf<Float>()

    private companion object {
        const val TAG = "VaultChatVoice"
        const val MIN_VALID_AUDIO_BYTES = 256L
    }

    fun startRecording(): Boolean {
        stopAndDiscard()
        val tempFile = runCatching {
            File.createTempFile("vn_", ".m4a", context.cacheDir)
        }.onFailure {
            Log.w(TAG, "Failed creating temp audio file: ${it.message}")
        }.getOrNull() ?: return false

        outputFile = tempFile
        amplitudes.clear()
        startTimeMs = System.currentTimeMillis()

        return runCatching {
            val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            mediaRecorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioEncodingBitRate(64_000)
                setAudioSamplingRate(44_100)
                setOutputFile(tempFile.absolutePath)
                prepare()
                start()
            }
            recorder = mediaRecorder
            true
        }.getOrElse { ex ->
            Log.w(TAG, "MediaRecorder start failed: ${ex.message}", ex)
            stopAndDiscard()
            false
        }
    }

    fun sampleAmplitude(): Float {
        val raw = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
        val normalized = min(1f, raw / 18_000f).coerceAtLeast(0.12f)
        synchronized(amplitudes) {
            if (amplitudes.size < 1_200) amplitudes.add(normalized)
        }
        return normalized
    }

    fun stopAndCapture(): VoiceNoteRecording? {
        val activeRecorder = recorder
        val file = outputFile
        if (activeRecorder == null || file == null) {
            stopAndDiscard()
            return null
        }
        val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
        return try {
            val stoppedCleanly = runCatching {
                activeRecorder.stop()
                true
            }.onFailure { ex ->
                Log.w(TAG, "MediaRecorder stop failed (likely too short): ${ex.message}")
            }.getOrDefault(false)
            runCatching { activeRecorder.release() }
            recorder = null

            if (!stoppedCleanly || !file.exists() || file.length() < MIN_VALID_AUDIO_BYTES) {
                Log.w(TAG, "Voice recording empty/invalid (len=${file.length()}, elapsed=${elapsedMs}ms)")
                return null
            }
            val bytes = file.readBytes()
            val snapshot = synchronized(amplitudes) { amplitudes.toList() }
            VoiceNoteRecording(
                audioBytes = bytes,
                durationMs = elapsedMs.coerceAtLeast(1_000L),
                waveformSamples = normalizeWaveform(snapshot)
            )
        } finally {
            runCatching { file.delete() }
            outputFile = null
            synchronized(amplitudes) { amplitudes.clear() }
        }
    }

    fun stopAndDiscard() {
        val activeRecorder = recorder
        recorder = null
        if (activeRecorder != null) {
            runCatching { activeRecorder.stop() }
            runCatching { activeRecorder.release() }
        }
        outputFile?.let { runCatching { it.delete() } }
        outputFile = null
        synchronized(amplitudes) { amplitudes.clear() }
    }

    private fun normalizeWaveform(samples: List<Float>, targetBars: Int = 30): List<Float> {
        if (samples.isEmpty()) {
            return List(targetBars) { idx ->
                val wave = ((idx * 17 + 7) % 10) / 10f
                0.2f + wave * 0.65f
            }
        }
        return List(targetBars) { i ->
            val start = (i * samples.size) / targetBars
            val end = (((i + 1) * samples.size) / targetBars).coerceAtLeast(start + 1).coerceAtMost(samples.size)
            val peak = samples.subList(start, end).maxOrNull() ?: 0.15f
            peak.coerceIn(0.15f, 1f)
        }
    }
}
