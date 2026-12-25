package com.vaultchat.app.core.media

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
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

    fun startRecording(): Boolean {
        stopAndDiscard()
        val tempFile = File.createTempFile("vn_", ".m4a", context.cacheDir)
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
                setAudioEncodingBitRate(64_000)
                setAudioSamplingRate(44_100)
                setOutputFile(tempFile.absolutePath)
                prepare()
                start()
            }
            recorder = mediaRecorder
            true
        }.getOrElse {
            stopAndDiscard()
            false
        }
    }

    fun sampleAmplitude(): Float {
        val raw = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
        val normalized = min(1f, (raw / 24_000f)).coerceAtLeast(0.12f)
        amplitudes.add(normalized)
        return normalized
    }

    fun stopAndCapture(): VoiceNoteRecording? {
        val file = outputFile ?: return null
        val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(1_000L)
        return try {
            runCatching { recorder?.stop() }
            recorder?.release()
            recorder = null
            if (!file.exists() || file.length() == 0L) return null
            val bytes = file.readBytes()
            val normalizedSamples = normalizeWaveform(amplitudes)
            VoiceNoteRecording(
                audioBytes = bytes,
                durationMs = elapsedMs,
                waveformSamples = normalizedSamples
            )
        } finally {
            file.delete()
            outputFile = null
            amplitudes.clear()
        }
    }

    fun stopAndDiscard() {
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        outputFile?.delete()
        outputFile = null
        amplitudes.clear()
    }

    private fun normalizeWaveform(samples: List<Float>, targetBars: Int = 28): List<Float> {
        if (samples.isEmpty()) {
            return List(targetBars) { idx ->
                val wave = ((idx * 17 + 7) % 10) / 10f
                0.2f + wave * 0.7f
            }
        }
        return List(targetBars) { i ->
            val srcIdx = ((i.toFloat() / targetBars) * samples.size).toInt()
                .coerceIn(0, samples.lastIndex)
            samples[srcIdx].coerceIn(0.15f, 1f)
        }
    }
}
