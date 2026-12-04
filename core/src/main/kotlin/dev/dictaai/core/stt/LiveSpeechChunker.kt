package dev.dictaai.core.stt

import kotlin.math.sqrt

data class LiveChunkConfig(
    val minSpeechSamples: Int,
    val hardMaxSamples: Int,
    val pauseSamples: Int,
    val sampleRateHz: Int = AudioPauseSegmenter.SAMPLE_RATE_HZ,
    val frameSamples: Int = AudioPauseSegmenter.FRAME_SAMPLES,
    val silenceRmsThreshold: Float = AudioPauseSegmenter.SILENCE_RMS_THRESHOLD,
    val preSpeechMarginSamples: Int = AudioPauseSegmenter.SILENCE_MARGIN_SAMPLES,
    val maxInternalSilenceSamples: Int = AudioPauseSegmenter.INTERNAL_SILENCE_COMPACT_THRESHOLD_SAMPLES,
    val compactedSilenceSamples: Int = AudioPauseSegmenter.SILENCE_MARGIN_SAMPLES * 2,
) {
    init {
        require(minSpeechSamples > 0) { "minSpeechSamples debe ser > 0" }
        require(hardMaxSamples >= minSpeechSamples) { "hardMaxSamples debe ser >= minSpeechSamples" }
        require(pauseSamples > 0) { "pauseSamples debe ser > 0" }
        require(frameSamples > 0) { "frameSamples debe ser > 0" }
    }

    companion object {
        fun forFamily(family: SttEngineFamily): LiveChunkConfig = when (family) {
            SttEngineFamily.WHISPER -> LiveChunkConfig(
                minSpeechSamples = 18 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                hardMaxSamples = 28 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                pauseSamples = 5_600,
            )

            SttEngineFamily.MOONSHINE -> LiveChunkConfig(
                minSpeechSamples = 10 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                hardMaxSamples = 22 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                pauseSamples = 5_600,
            )
        }
    }
}

data class LiveChunk(
    val samples: FloatArray,
    val endSampleOffset: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LiveChunk) return false
        return endSampleOffset == other.endSampleOffset && samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + endSampleOffset
        return result
    }
}

class LiveSpeechChunker(
    private val config: LiveChunkConfig,
) {
    var totalSamplesSeen: Int = 0
        private set

    private val frameBuffer = FloatArray(config.frameSamples)
    private var framePos: Int = 0

    private var hasPendingLowByte: Boolean = false
    private var pendingLowByte: Byte = 0

    private val preSpeechMaxFrames: Int = (config.preSpeechMarginSamples / config.frameSamples).coerceAtLeast(0)
    private val preSpeechRing: Array<FloatArray> = Array(preSpeechMaxFrames) { FloatArray(config.frameSamples) }
    private var preSpeechHead: Int = 0
    private var preSpeechCount: Int = 0

    private val activeBuffer = FloatArray(config.hardMaxSamples)
    private var activeBufferLen: Int = 0
    private var speechStarted: Boolean = false
    private var accumulatedSpeechSamples: Int = 0
    private var trailingSilenceSamples: Int = 0
    private var internalSilenceCompacted: Boolean = false

    fun onPcm16Chunk(bytes: ByteArray, byteCount: Int = bytes.size): List<LiveChunk> {
        if (byteCount <= 0 || bytes.isEmpty()) {
            return emptyList()
        }
        val safeLength = minOf(byteCount, bytes.size)
        val emitted = ArrayList<LiveChunk>(1)
        var idx = 0

        if (hasPendingLowByte) {
            val low = pendingLowByte.toInt() and 0xFF
            val high = bytes[0].toInt()
            hasPendingLowByte = false
            idx = 1
            pushSample(((high shl 8) or low) / 32768.0f, emitted)
        }

        while (idx + 1 < safeLength) {
            val low = bytes[idx].toInt() and 0xFF
            val high = bytes[idx + 1].toInt()
            val sample = (high shl 8) or low
            pushSample(sample / 32768.0f, emitted)
            idx += 2
        }

        if (idx < safeLength) {
            pendingLowByte = bytes[idx]
            hasPendingLowByte = true
        }

        return emitted
    }

    fun reset() {
        totalSamplesSeen = 0
        framePos = 0
        hasPendingLowByte = false
        pendingLowByte = 0
        resetAccumulator()
    }

    private fun pushSample(normalized: Float, emitted: MutableList<LiveChunk>) {
        totalSamplesSeen++
        frameBuffer[framePos++] = normalized
        if (framePos == config.frameSamples) {
            framePos = 0
            processCompletedFrame(totalSamplesSeen)?.let { emitted.add(it) }
        }
    }

    private fun processCompletedFrame(frameEndSampleOffset: Int): LiveChunk? {
        var sumSquares = 0.0
        for (i in 0 until config.frameSamples) {
            val s = frameBuffer[i]
            sumSquares += (s * s).toDouble()
        }
        val rms = sqrt(sumSquares / config.frameSamples).toFloat()
        val isSpeech = rms >= config.silenceRmsThreshold

        if (!speechStarted) {
            if (!isSpeech) {
                pushPreSpeechFrame()
                return null
            }

            speechStarted = true
            flushPreSpeechFramesToActive()
            appendFrameToActive()
            accumulatedSpeechSamples = config.frameSamples
            trailingSilenceSamples = 0
            internalSilenceCompacted = false

            if (activeBufferLen >= config.hardMaxSamples) {
                return emitActiveChunk(frameEndSampleOffset)
            }
            return null
        }

        if (isSpeech) {
            trailingSilenceSamples = 0
            internalSilenceCompacted = false
            accumulatedSpeechSamples += config.frameSamples
            appendFrameToActive()
            if (activeBufferLen >= config.hardMaxSamples) {
                return emitActiveChunk(frameEndSampleOffset)
            }
            return null
        }

        trailingSilenceSamples += config.frameSamples
        if (accumulatedSpeechSamples >= config.minSpeechSamples &&
            trailingSilenceSamples >= config.pauseSamples
        ) {
            appendFrameToActive()
            return emitActiveChunk(frameEndSampleOffset)
        }

        if (trailingSilenceSamples <= config.maxInternalSilenceSamples) {
            appendFrameToActive()
            if (activeBufferLen >= config.hardMaxSamples) {
                return emitActiveChunk(frameEndSampleOffset)
            }
        } else if (!internalSilenceCompacted) {
            internalSilenceCompacted = true
            val trimSamples = (config.maxInternalSilenceSamples - config.compactedSilenceSamples).coerceAtLeast(0)
            activeBufferLen = (activeBufferLen - trimSamples).coerceAtLeast(0)
        }

        return null
    }

    private fun pushPreSpeechFrame() {
        if (preSpeechMaxFrames <= 0) return
        val writeIndex = (preSpeechHead + preSpeechCount) % preSpeechMaxFrames
        frameBuffer.copyInto(preSpeechRing[writeIndex])
        if (preSpeechCount < preSpeechMaxFrames) {
            preSpeechCount++
        } else {
            preSpeechHead = (preSpeechHead + 1) % preSpeechMaxFrames
        }
    }

    private fun flushPreSpeechFramesToActive() {
        for (i in 0 until preSpeechCount) {
            val ringIdx = (preSpeechHead + i) % preSpeechMaxFrames
            val space = config.hardMaxSamples - activeBufferLen
            if (space <= 0) break
            val copyCount = minOf(config.frameSamples, space)
            preSpeechRing[ringIdx].copyInto(
                destination = activeBuffer,
                destinationOffset = activeBufferLen,
                startIndex = 0,
                endIndex = copyCount,
            )
            activeBufferLen += copyCount
        }
        preSpeechHead = 0
        preSpeechCount = 0
    }

    private fun appendFrameToActive() {
        val space = config.hardMaxSamples - activeBufferLen
        if (space <= 0) return
        val copyCount = minOf(config.frameSamples, space)
        frameBuffer.copyInto(
            destination = activeBuffer,
            destinationOffset = activeBufferLen,
            startIndex = 0,
            endIndex = copyCount,
        )
        activeBufferLen += copyCount
    }

    private fun emitActiveChunk(endSampleOffset: Int): LiveChunk {
        val samples = activeBuffer.copyOf(activeBufferLen)
        resetAccumulator()
        return LiveChunk(
            samples = samples,
            endSampleOffset = endSampleOffset,
        )
    }

    private fun resetAccumulator() {
        activeBufferLen = 0
        speechStarted = false
        accumulatedSpeechSamples = 0
        trailingSilenceSamples = 0
        internalSilenceCompacted = false
        preSpeechHead = 0
        preSpeechCount = 0
    }
}
