package dev.dictaai.core.stt

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.sqrt

object AudioPauseSegmenter {
    const val SAMPLE_RATE_HZ = 16_000
    const val FRAME_SAMPLES = 800
    const val TARGET_SEGMENT_SAMPLES = 448_000
    const val SEARCH_MIN_SAMPLES = 352_000
    const val HARD_MAX_SAMPLES = 480_000
    const val SILENCE_MARGIN_SAMPLES = 4_000
    const val SILENCE_RMS_THRESHOLD = 0.008f
    const val MIN_SEGMENTABLE_CHUNK_SAMPLES = 16_000

    private const val LONG_SILENCE_MIN_SAMPLES = 8_000
    private const val LONG_SILENCE_MIN_FRAMES = LONG_SILENCE_MIN_SAMPLES / FRAME_SAMPLES
    private const val SILENCE_MARGIN_FRAMES = SILENCE_MARGIN_SAMPLES / FRAME_SAMPLES

    fun readSegments(
        pcmPath: String,
        maxSamples: Int = Pcm16ChunkReader.DEFAULT_MAX_SAMPLES,
        allowSplitting: Boolean = true,
        onSegment: (segmentIndex: Int, totalSegments: Int, samples: FloatArray) -> Boolean,
    ): Int {
        require(maxSamples >= 0) { "maxSamples debe ser >= 0" }

        val file = File(pcmPath)
        if (!file.exists() || !file.isFile) {
            throw IOException("Archivo PCM no encontrado: $pcmPath")
        }

        val availableSamples = file.length() / 2L
        val totalSamplesLong = minOf(availableSamples, maxSamples.toLong())
        if (totalSamplesLong <= 0L) {
            return 0
        }

        val totalSamples = totalSamplesLong.toInt()
        val frameRms = computeFrameRms(file, totalSamples)
        val segments = planSegments(
            frameRms = frameRms,
            totalSamples = totalSamples,
            allowSplitting = allowSplitting,
        )
        if (segments.isEmpty()) {
            return 0
        }

        val maxSegmentSamples = segments.maxOf { it.last - it.first + 1 }
        val byteBuffer = ByteArray(maxSegmentSamples * 2)
        var processedSegments = 0

        RandomAccessFile(file, "r").use { raf ->
            for ((index, range) in segments.withIndex()) {
                val segSamples = range.last - range.first + 1
                val bytesToRead = segSamples * 2
                raf.seek(range.first.toLong() * 2L)
                val bytesRead = readFully(raf, byteBuffer, bytesToRead)
                val actualSamples = bytesRead / 2
                if (actualSamples <= 0) {
                    continue
                }

                val floatSamples = FloatArray(actualSamples)
                for (i in 0 until actualSamples) {
                    val low = byteBuffer[i * 2].toInt() and 0xFF
                    val high = byteBuffer[i * 2 + 1].toInt()
                    val sample = (high shl 8) or low
                    floatSamples[i] = sample / 32768.0f
                }

                processedSegments++
                val shouldContinue = onSegment(index, segments.size, floatSamples)
                if (!shouldContinue) {
                    break
                }
            }
        }

        return processedSegments
    }

    fun planSegments(
        frameRms: FloatArray,
        totalSamples: Int,
        allowSplitting: Boolean = true,
    ): List<IntRange> {
        if (totalSamples <= 0 || frameRms.isEmpty()) {
            return emptyList()
        }

        val nFrames = frameRms.size
        if (!allowSplitting) {
            var firstSpeech = -1
            var lastSpeech = -1
            for (f in 0 until nFrames) {
                if (frameRms[f] >= SILENCE_RMS_THRESHOLD) {
                    if (firstSpeech == -1) firstSpeech = f
                    lastSpeech = f
                }
            }
            if (firstSpeech == -1) {
                return emptyList()
            }
            val marginStartFrame = (firstSpeech - SILENCE_MARGIN_FRAMES).coerceAtLeast(0)
            val marginEndFrame = (lastSpeech + 1 + SILENCE_MARGIN_FRAMES).coerceAtMost(nFrames)
            val startSample = (marginStartFrame * FRAME_SAMPLES).coerceIn(0, totalSamples)
            val endSample = (marginEndFrame * FRAME_SAMPLES).coerceIn(0, totalSamples)
            return if (startSample < endSample) listOf(startSample until endSample) else emptyList()
        }

        val speechRegions = mutableListOf<Pair<Int, Int>>()
        var f = 0
        while (f < nFrames) {
            if (frameRms[f] < SILENCE_RMS_THRESHOLD) {
                f++
                continue
            }
            val regionStart = f
            var lastSpeechFrame = f
            var silentRun = 0
            f++
            while (f < nFrames) {
                if (frameRms[f] >= SILENCE_RMS_THRESHOLD) {
                    lastSpeechFrame = f
                    silentRun = 0
                } else {
                    silentRun++
                    if (silentRun >= LONG_SILENCE_MIN_FRAMES) {
                        break
                    }
                }
                f++
            }
            speechRegions.add(regionStart to (lastSpeechFrame + 1))
        }

        if (speechRegions.isEmpty()) {
            return emptyList()
        }

        val rawRegions = mutableListOf<Pair<Int, Int>>()
        var minAllowedStart = 0
        for ((sFrame, eFrame) in speechRegions) {
            val marginStartFrame = (sFrame - SILENCE_MARGIN_FRAMES).coerceAtLeast(0)
            val marginEndFrame = (eFrame + SILENCE_MARGIN_FRAMES).coerceAtMost(nFrames)
            val startSample = (marginStartFrame * FRAME_SAMPLES).coerceAtLeast(minAllowedStart)
            val endSample = minOf(marginEndFrame * FRAME_SAMPLES, totalSamples)
            if (startSample < endSample) {
                rawRegions.add(startSample to endSample)
                minAllowedStart = endSample
            }
        }

        val result = mutableListOf<IntRange>()
        for ((regionStart, regionEnd) in rawRegions) {
            var curStart = regionStart
            while (regionEnd - curStart > HARD_MAX_SAMPLES) {
                val minCut = curStart + SEARCH_MIN_SAMPLES
                val maxCut = curStart + HARD_MAX_SAMPLES
                val targetCut = curStart + TARGET_SEGMENT_SAMPLES

                val minFrame = (minCut + FRAME_SAMPLES - 1) / FRAME_SAMPLES
                val maxFrame = maxCut / FRAME_SAMPLES
                var bestCut = targetCut.coerceIn(minCut, maxCut)
                var bestRms = Float.MAX_VALUE

                for (cutFrame in minFrame..maxFrame) {
                    val candidateSample = cutFrame * FRAME_SAMPLES
                    if (candidateSample <= curStart || candidateSample >= regionEnd) continue
                    val leftFrame = (cutFrame - 1).coerceIn(0, nFrames - 1)
                    val rightFrame = cutFrame.coerceIn(0, nFrames - 1)
                    val energy = minOf(frameRms[leftFrame], frameRms[rightFrame])
                    val dist = abs(candidateSample - targetCut)
                    val bestDist = abs(bestCut - targetCut)
                    if (energy < bestRms || (energy == bestRms && dist < bestDist)) {
                        bestRms = energy
                        bestCut = candidateSample
                    }
                }

                addTrimmedSegment(curStart, bestCut, frameRms, nFrames, result)
                curStart = bestCut
            }
            if (curStart < regionEnd) {
                addTrimmedSegment(curStart, regionEnd, frameRms, nFrames, result)
            }
        }

        return result
    }

    private fun addTrimmedSegment(
        segStart: Int,
        segEnd: Int,
        frameRms: FloatArray,
        nFrames: Int,
        out: MutableList<IntRange>,
    ) {
        if (segStart >= segEnd) return
        val firstFrame = (segStart / FRAME_SAMPLES).coerceIn(0, nFrames - 1)
        val lastFrame = ((segEnd - 1) / FRAME_SAMPLES).coerceIn(0, nFrames - 1)
        var firstSpeech = -1
        var lastSpeech = -1
        for (f in firstFrame..lastFrame) {
            if (frameRms[f] >= SILENCE_RMS_THRESHOLD) {
                if (firstSpeech == -1) firstSpeech = f
                lastSpeech = f
            }
        }
        if (firstSpeech == -1) return

        val trimmedStart = maxOf(
            segStart,
            firstSpeech * FRAME_SAMPLES - SILENCE_MARGIN_SAMPLES,
        )
        val trimmedEnd = minOf(
            segEnd,
            (lastSpeech + 1) * FRAME_SAMPLES + SILENCE_MARGIN_SAMPLES,
        )
        if (trimmedStart < trimmedEnd) {
            out.add(trimmedStart until trimmedEnd)
        }
    }

    private fun computeFrameRms(file: File, totalSamples: Int): FloatArray {
        val totalFrames = (totalSamples + FRAME_SAMPLES - 1) / FRAME_SAMPLES
        val frameRms = FloatArray(totalFrames)
        val frameBuffer = ByteArray(FRAME_SAMPLES * 2)

        BufferedInputStream(FileInputStream(file)).use { input ->
            var remainingSamples = totalSamples
            for (f in 0 until totalFrames) {
                val samplesInFrame = minOf(FRAME_SAMPLES, remainingSamples)
                val bytesToRead = samplesInFrame * 2
                val bytesRead = readFullyStream(input, frameBuffer, bytesToRead)
                val actualSamples = bytesRead / 2
                if (actualSamples <= 0) {
                    break
                }
                var sumSquares = 0.0
                for (i in 0 until actualSamples) {
                    val low = frameBuffer[i * 2].toInt() and 0xFF
                    val high = frameBuffer[i * 2 + 1].toInt()
                    val sample = (high shl 8) or low
                    val normalized = sample / 32768.0f
                    sumSquares += (normalized * normalized).toDouble()
                }
                frameRms[f] = sqrt(sumSquares / actualSamples).toFloat()
                remainingSamples -= actualSamples
            }
        }
        return frameRms
    }

    private fun readFullyStream(input: BufferedInputStream, buffer: ByteArray, length: Int): Int {
        var totalRead = 0
        while (totalRead < length) {
            val read = input.read(buffer, totalRead, length - totalRead)
            if (read <= 0) break
            totalRead += read
        }
        return totalRead
    }

    private fun readFully(raf: RandomAccessFile, buffer: ByteArray, length: Int): Int {
        var totalRead = 0
        while (totalRead < length) {
            val read = raf.read(buffer, totalRead, length - totalRead)
            if (read <= 0) break
            totalRead += read
        }
        return totalRead
    }
}
