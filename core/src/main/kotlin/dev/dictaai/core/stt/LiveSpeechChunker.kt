package dev.dictaai.core.stt

import kotlin.math.sqrt

data class LiveChunkConfig(
    val minSpeechSamples: Int,
    val hardMaxSamples: Int,
    val pauseSamples: Int,
    val softMaxSamples: Int = hardMaxSamples,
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
        require(softMaxSamples in minSpeechSamples..hardMaxSamples) {
            "softMaxSamples debe estar en minSpeechSamples..hardMaxSamples"
        }
        require(pauseSamples > 0) { "pauseSamples debe ser > 0" }
        require(frameSamples > 0) { "frameSamples debe ser > 0" }
    }

    companion object {
        fun forFamily(family: SttEngineFamily): LiveChunkConfig = when (family) {
            SttEngineFamily.WHISPER -> LiveChunkConfig(
                minSpeechSamples = 18 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                hardMaxSamples = 28 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                pauseSamples = 5_600,
                softMaxSamples = 25 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
            )

            SttEngineFamily.MOONSHINE -> LiveChunkConfig(
                minSpeechSamples = 6 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                hardMaxSamples = 12 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
                pauseSamples = 4_800,
                softMaxSamples = 10 * AudioPauseSegmenter.SAMPLE_RATE_HZ,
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
    private val preSpeechRms = FloatArray(preSpeechMaxFrames)
    private val preSpeechEndOffsets = IntArray(preSpeechMaxFrames)
    private var preSpeechHead: Int = 0
    private var preSpeechCount: Int = 0

    private val activeBuffer = FloatArray(config.hardMaxSamples)
    private val maxActiveFrames = (config.hardMaxSamples + config.frameSamples - 1) / config.frameSamples + 2
    private val frameStarts = IntArray(maxActiveFrames)
    private val frameLens = IntArray(maxActiveFrames)
    private val frameRmsList = FloatArray(maxActiveFrames)
    private val frameIsSpeechList = BooleanArray(maxActiveFrames)
    private val frameEndOffsets = IntArray(maxActiveFrames)
    private var activeFrameCount: Int = 0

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
                pushPreSpeechFrame(rms, frameEndSampleOffset)
                return null
            }

            speechStarted = true
            flushPreSpeechFramesToActive()
            appendFrameToActive(rms, isSpeech = true, frameEndSampleOffset = frameEndSampleOffset)
            accumulatedSpeechSamples = config.frameSamples
            trailingSilenceSamples = 0
            internalSilenceCompacted = false

            if (activeBufferLen >= config.hardMaxSamples) {
                return emitAtHardLimit(frameEndSampleOffset)
            }
            return null
        }

        if (isSpeech) {
            trailingSilenceSamples = 0
            internalSilenceCompacted = false
            accumulatedSpeechSamples += config.frameSamples
            appendFrameToActive(rms, isSpeech = true, frameEndSampleOffset = frameEndSampleOffset)
            if (activeBufferLen >= config.hardMaxSamples) {
                return emitAtHardLimit(frameEndSampleOffset)
            }
            return null
        }

        trailingSilenceSamples += config.frameSamples
        if (accumulatedSpeechSamples >= config.minSpeechSamples &&
            trailingSilenceSamples >= config.pauseSamples
        ) {
            appendFrameToActive(rms, isSpeech = false, frameEndSampleOffset = frameEndSampleOffset)
            return emitActiveChunk(frameEndSampleOffset)
        }

        if (trailingSilenceSamples <= config.maxInternalSilenceSamples) {
            appendFrameToActive(rms, isSpeech = false, frameEndSampleOffset = frameEndSampleOffset)
            if (activeBufferLen >= config.hardMaxSamples) {
                return emitAtHardLimit(frameEndSampleOffset)
            }
        } else if (!internalSilenceCompacted) {
            internalSilenceCompacted = true
            val trimSamples = (config.maxInternalSilenceSamples - config.compactedSilenceSamples).coerceAtLeast(0)
            val newLen = (activeBufferLen - trimSamples).coerceAtLeast(0)
            activeBufferLen = newLen
            while (activeFrameCount > 0 && frameStarts[activeFrameCount - 1] >= newLen) {
                activeFrameCount--
            }
            if (activeFrameCount > 0) {
                val lastIdx = activeFrameCount - 1
                val endPos = frameStarts[lastIdx] + frameLens[lastIdx]
                if (endPos > newLen) {
                    val trimmed = endPos - newLen
                    frameLens[lastIdx] = newLen - frameStarts[lastIdx]
                    frameEndOffsets[lastIdx] -= trimmed
                }
            }
        }

        return null
    }

    private fun pushPreSpeechFrame(rms: Float, frameEndSampleOffset: Int) {
        if (preSpeechMaxFrames <= 0) return
        val writeIndex = (preSpeechHead + preSpeechCount) % preSpeechMaxFrames
        frameBuffer.copyInto(preSpeechRing[writeIndex])
        preSpeechRms[writeIndex] = rms
        preSpeechEndOffsets[writeIndex] = frameEndSampleOffset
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
            recordActiveFrame(
                start = activeBufferLen,
                len = copyCount,
                rms = preSpeechRms[ringIdx],
                isSpeech = false,
                endOffset = preSpeechEndOffsets[ringIdx] - (config.frameSamples - copyCount),
            )
            activeBufferLen += copyCount
        }
        preSpeechHead = 0
        preSpeechCount = 0
    }

    private fun appendFrameToActive(rms: Float, isSpeech: Boolean, frameEndSampleOffset: Int) {
        val space = config.hardMaxSamples - activeBufferLen
        if (space <= 0) return
        val copyCount = minOf(config.frameSamples, space)
        frameBuffer.copyInto(
            destination = activeBuffer,
            destinationOffset = activeBufferLen,
            startIndex = 0,
            endIndex = copyCount,
        )
        recordActiveFrame(
            start = activeBufferLen,
            len = copyCount,
            rms = rms,
            isSpeech = isSpeech,
            endOffset = frameEndSampleOffset - (config.frameSamples - copyCount),
        )
        activeBufferLen += copyCount
    }

    private fun recordActiveFrame(
        start: Int,
        len: Int,
        rms: Float,
        isSpeech: Boolean,
        endOffset: Int,
    ) {
        if (activeFrameCount >= maxActiveFrames || len <= 0) return
        frameStarts[activeFrameCount] = start
        frameLens[activeFrameCount] = len
        frameRmsList[activeFrameCount] = rms
        frameIsSpeechList[activeFrameCount] = isSpeech
        frameEndOffsets[activeFrameCount] = endOffset
        activeFrameCount++
    }

    private fun emitAtHardLimit(frameEndSampleOffset: Int): LiveChunk {
        if (config.softMaxSamples >= config.hardMaxSamples || activeFrameCount == 0) {
            return emitActiveChunk(frameEndSampleOffset)
        }

        var bestIdx = -1
        var bestRms = Float.MAX_VALUE
        for (i in 0 until activeFrameCount) {
            val frameEndPos = frameStarts[i] + frameLens[i]
            if (frameEndPos in config.softMaxSamples..activeBufferLen) {
                val rms = frameRmsList[i]
                if (rms < bestRms) {
                    bestRms = rms
                    bestIdx = i
                }
            }
        }

        if (bestIdx == -1 || bestIdx >= activeFrameCount - 1) {
            return emitActiveChunk(frameEndSampleOffset)
        }

        val cutBufferLen = frameStarts[bestIdx] + frameLens[bestIdx]
        val cutEndOffset = frameEndOffsets[bestIdx]
        val samples = activeBuffer.copyOf(cutBufferLen)
        shiftLeftoverAfterCut(cutFrameIdx = bestIdx, cutBufferLen = cutBufferLen)
        return LiveChunk(
            samples = samples,
            endSampleOffset = cutEndOffset,
        )
    }

    private fun shiftLeftoverAfterCut(cutFrameIdx: Int, cutBufferLen: Int) {
        val newActiveLen = activeBufferLen - cutBufferLen
        if (newActiveLen <= 0 || cutFrameIdx >= activeFrameCount - 1) {
            resetAccumulator()
            return
        }

        activeBuffer.copyInto(
            destination = activeBuffer,
            destinationOffset = 0,
            startIndex = cutBufferLen,
            endIndex = activeBufferLen,
        )

        val remainingFrames = activeFrameCount - (cutFrameIdx + 1)
        var anySpeech = false
        var speechSamples = 0
        for (k in 0 until remainingFrames) {
            val src = cutFrameIdx + 1 + k
            frameStarts[k] = frameStarts[src] - cutBufferLen
            frameLens[k] = frameLens[src]
            frameRmsList[k] = frameRmsList[src]
            frameIsSpeechList[k] = frameIsSpeechList[src]
            frameEndOffsets[k] = frameEndOffsets[src]
            if (frameIsSpeechList[k]) {
                anySpeech = true
                speechSamples += frameLens[k]
            }
        }

        if (!anySpeech) {
            preSpeechHead = 0
            preSpeechCount = 0
            if (preSpeechMaxFrames > 0) {
                val keepFrom = (remainingFrames - preSpeechMaxFrames).coerceAtLeast(0)
                for (k in keepFrom until remainingFrames) {
                    if (frameLens[k] == config.frameSamples) {
                        val writeIndex = (preSpeechHead + preSpeechCount) % preSpeechMaxFrames
                        activeBuffer.copyInto(
                            destination = preSpeechRing[writeIndex],
                            destinationOffset = 0,
                            startIndex = frameStarts[k],
                            endIndex = frameStarts[k] + config.frameSamples,
                        )
                        preSpeechRms[writeIndex] = frameRmsList[k]
                        preSpeechEndOffsets[writeIndex] = frameEndOffsets[k]
                        preSpeechCount++
                    }
                }
            }
            activeBufferLen = 0
            activeFrameCount = 0
            speechStarted = false
            accumulatedSpeechSamples = 0
            trailingSilenceSamples = 0
            internalSilenceCompacted = false
            return
        }

        var trailingSilence = 0
        for (k in remainingFrames - 1 downTo 0) {
            if (!frameIsSpeechList[k]) {
                trailingSilence += frameLens[k]
            } else {
                break
            }
        }

        activeBufferLen = newActiveLen
        activeFrameCount = remainingFrames
        speechStarted = true
        accumulatedSpeechSamples = speechSamples
        trailingSilenceSamples = trailingSilence
        internalSilenceCompacted = false
        preSpeechHead = 0
        preSpeechCount = 0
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
        activeFrameCount = 0
        speechStarted = false
        accumulatedSpeechSamples = 0
        trailingSilenceSamples = 0
        internalSilenceCompacted = false
        preSpeechHead = 0
        preSpeechCount = 0
    }
}
