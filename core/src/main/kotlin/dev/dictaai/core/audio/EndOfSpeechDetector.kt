package dev.dictaai.core.audio

import kotlin.math.sqrt

class EndOfSpeechDetector(
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    private val silenceThresholdRms: Float = DEFAULT_SILENCE_THRESHOLD_RMS,
    minSpeechMs: Long = MIN_SPEECH_MS,
    private val silenceTimeoutMs: Long = DEFAULT_SILENCE_TIMEOUT_MS,
) {
    private val minSpeechSamples: Long
    private val silenceTimeoutSamples: Long

    private var speechSamples: Long = 0L
    private var silenceSamples: Long = 0L
    private var armed: Boolean = false
    private var triggered: Boolean = false

    init {
        require(sampleRateHz > 0) { "sampleRateHz debe ser > 0" }
        minSpeechSamples = (minSpeechMs.coerceAtLeast(0L) * sampleRateHz.toLong()) / 1_000L
        silenceTimeoutSamples = if (silenceTimeoutMs <= 0L) {
            0L
        } else {
            (silenceTimeoutMs * sampleRateHz.toLong()) / 1_000L
        }
    }

    fun onPcm16Chunk(bytes: ByteArray, length: Int): Boolean {
        if (silenceTimeoutSamples <= 0L || triggered || length <= 1 || bytes.isEmpty()) {
            return false
        }
        val safeLength = minOf(length, bytes.size)
        val sampleCount = safeLength / 2
        if (sampleCount <= 0) {
            return false
        }

        var sumSquares = 0.0
        var i = 0
        val byteLimit = sampleCount * 2
        while (i < byteLimit) {
            val low = bytes[i].toInt() and 0xFF
            val high = bytes[i + 1].toInt()
            val sample = (high shl 8) or low
            val normalized = sample / 32768.0
            sumSquares += normalized * normalized
            i += 2
        }
        val rms = sqrt(sumSquares / sampleCount).toFloat()

        if (rms >= silenceThresholdRms) {
            speechSamples += sampleCount.toLong()
            if (speechSamples >= minSpeechSamples) {
                armed = true
            }
            silenceSamples = 0L
            return false
        }

        if (!armed) {
            return false
        }

        silenceSamples += sampleCount.toLong()
        if (silenceSamples >= silenceTimeoutSamples) {
            triggered = true
            return true
        }
        return false
    }

    fun reset() {
        speechSamples = 0L
        silenceSamples = 0L
        armed = false
        triggered = false
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ: Int = 16_000
        const val DEFAULT_SILENCE_THRESHOLD_RMS: Float = 0.008f
        const val MIN_SPEECH_MS: Long = 300L
        const val DEFAULT_SILENCE_TIMEOUT_MS: Long = 2_000L
    }
}
