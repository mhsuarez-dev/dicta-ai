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
    const val INTERNAL_SILENCE_COMPACT_THRESHOLD_SAMPLES = 16_000

    private const val LONG_SILENCE_MIN_SAMPLES = 8_000
    private const val LONG_SILENCE_MIN_FRAMES = LONG_SILENCE_MIN_SAMPLES / FRAME_SAMPLES
    private const val SILENCE_MARGIN_FRAMES = SILENCE_MARGIN_SAMPLES / FRAME_SAMPLES
    private const val RMS_BUFFER_BYTES = 65_536

    private data class RawSpeechRegion(
        val startSample: Int,
        val endSample: Int,
        val speechStartSample: Int,
        val speechEndSample: Int,
    )

    private data class SegmentPiece(
        val range: IntRange,
        val speechStartSample: Int,
        val speechEndSample: Int,
    ) {
        val sampleCount: Int
            get() = range.last - range.first + 1
    }

    fun readSegments(
        pcmPath: String,
        maxSamples: Int = Pcm16ChunkReader.DEFAULT_MAX_SAMPLES,
        allowSplitting: Boolean = true,
        startSampleOffset: Int = 0,
        maxSegmentSamples: Int = HARD_MAX_SAMPLES,
        onSegment: (segmentIndex: Int, totalSegments: Int, samples: FloatArray) -> Boolean,
    ): Int {
        require(maxSamples >= 0) { "maxSamples debe ser >= 0" }
        require(startSampleOffset >= 0) { "startSampleOffset debe ser >= 0" }
        require(maxSegmentSamples >= FRAME_SAMPLES) { "maxSegmentSamples debe ser >= $FRAME_SAMPLES" }

        val file = File(pcmPath)
        if (!file.exists() || !file.isFile) {
            throw IOException("Archivo PCM no encontrado: $pcmPath")
        }

        val availableSamples = file.length() / 2L
        val effectiveEndSample = minOf(availableSamples, maxSamples.toLong())
        val remainingSamplesLong = effectiveEndSample - startSampleOffset.toLong()
        if (remainingSamplesLong <= 0L) {
            return 0
        }

        val remainingSamples = remainingSamplesLong.toInt()
        val frameRms = computeFrameRms(
            file = file,
            startSampleOffset = startSampleOffset,
            sampleCount = remainingSamples,
        )
        val packedSegments = planPackedSegments(
            frameRms = frameRms,
            totalSamples = remainingSamples,
            allowSplitting = allowSplitting,
            maxSegmentSamples = maxSegmentSamples,
        )
        if (packedSegments.isEmpty()) {
            return 0
        }

        var maxRangeSamples = 0
        for (group in packedSegments) {
            for (range in group) {
                val len = range.last - range.first + 1
                if (len > maxRangeSamples) {
                    maxRangeSamples = len
                }
            }
        }
        if (maxRangeSamples <= 0) {
            return 0
        }

        val byteBuffer = ByteArray(maxRangeSamples * 2)
        var processedSegments = 0

        RandomAccessFile(file, "r").use { raf ->
            for ((index, ranges) in packedSegments.withIndex()) {
                val expectedSamples = ranges.sumOf { (it.last - it.first + 1).coerceAtLeast(0) }
                if (expectedSamples <= 0) {
                    continue
                }
                val assembled = FloatArray(expectedSamples)
                var writePos = 0

                for (range in ranges) {
                    val segSamples = range.last - range.first + 1
                    if (segSamples <= 0) continue
                    val bytesToRead = segSamples * 2
                    raf.seek((startSampleOffset.toLong() + range.first.toLong()) * 2L)
                    val bytesRead = readFully(raf, byteBuffer, bytesToRead)
                    val actualSamples = bytesRead / 2
                    if (actualSamples <= 0) continue

                    for (i in 0 until actualSamples) {
                        val low = byteBuffer[i * 2].toInt() and 0xFF
                        val high = byteBuffer[i * 2 + 1].toInt()
                        val sample = (high shl 8) or low
                        assembled[writePos++] = sample / 32768.0f
                    }
                }

                if (writePos <= 0) {
                    continue
                }
                val floatSamples = if (writePos == assembled.size) {
                    assembled
                } else {
                    assembled.copyOf(writePos)
                }

                processedSegments++
                val shouldContinue = onSegment(index, packedSegments.size, floatSamples)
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
        maxSegmentSamples: Int = HARD_MAX_SAMPLES,
    ): List<IntRange> {
        require(maxSegmentSamples >= FRAME_SAMPLES) { "maxSegmentSamples debe ser >= $FRAME_SAMPLES" }
        val packed = planPackedSegments(
            frameRms = frameRms,
            totalSamples = totalSamples,
            allowSplitting = allowSplitting,
            maxSegmentSamples = maxSegmentSamples,
        )
        if (packed.isEmpty()) {
            return emptyList()
        }

        val result = ArrayList<IntRange>(packed.size)
        for (ranges in packed) {
            if (ranges.size == 1) {
                result.add(ranges[0])
            } else {
                val mergedRange = ranges.first().first..ranges.last().last
                if (!allowSplitting || mergedRange.last - mergedRange.first + 1 <= maxSegmentSamples) {
                    result.add(mergedRange)
                } else {
                    result.addAll(ranges)
                }
            }
        }
        return result
    }

    fun planPackedSegments(
        frameRms: FloatArray,
        totalSamples: Int,
        allowSplitting: Boolean = true,
        maxSegmentSamples: Int = HARD_MAX_SAMPLES,
    ): List<List<IntRange>> {
        require(maxSegmentSamples >= FRAME_SAMPLES) { "maxSegmentSamples debe ser >= $FRAME_SAMPLES" }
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
            return if (startSample < endSample) listOf(listOf(startSample until endSample)) else emptyList()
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

        val rawRegions = mutableListOf<RawSpeechRegion>()
        var minAllowedStart = 0
        for ((sFrame, eFrame) in speechRegions) {
            val marginStartFrame = (sFrame - SILENCE_MARGIN_FRAMES).coerceAtLeast(0)
            val marginEndFrame = (eFrame + SILENCE_MARGIN_FRAMES).coerceAtMost(nFrames)
            val startSample = (marginStartFrame * FRAME_SAMPLES).coerceAtLeast(minAllowedStart)
            val endSample = minOf(marginEndFrame * FRAME_SAMPLES, totalSamples)
            val speechStartSample = minOf(sFrame * FRAME_SAMPLES, endSample)
            val speechEndSample = minOf(eFrame * FRAME_SAMPLES, endSample)
            if (startSample < endSample) {
                rawRegions.add(
                    RawSpeechRegion(
                        startSample = startSample,
                        endSample = endSample,
                        speechStartSample = speechStartSample,
                        speechEndSample = speechEndSample,
                    ),
                )
                minAllowedStart = endSample
            }
        }

        val effectiveHardMax = maxSegmentSamples
        val effectiveTarget = if (maxSegmentSamples == HARD_MAX_SAMPLES) {
            TARGET_SEGMENT_SAMPLES
        } else {
            ((maxSegmentSamples.toLong() * TARGET_SEGMENT_SAMPLES) / HARD_MAX_SAMPLES)
                .toInt()
                .coerceIn(FRAME_SAMPLES, effectiveHardMax)
        }
        val effectiveSearchMin = if (maxSegmentSamples == HARD_MAX_SAMPLES) {
            SEARCH_MIN_SAMPLES
        } else {
            ((maxSegmentSamples.toLong() * SEARCH_MIN_SAMPLES) / HARD_MAX_SAMPLES)
                .toInt()
                .coerceIn(FRAME_SAMPLES, effectiveTarget)
        }

        val pieces = mutableListOf<SegmentPiece>()
        for (region in rawRegions) {
            var curStart = region.startSample
            while (region.endSample - curStart > effectiveHardMax) {
                val minCut = curStart + effectiveSearchMin
                val maxCut = curStart + effectiveHardMax
                val targetCut = curStart + effectiveTarget

                val minFrame = (minCut + FRAME_SAMPLES - 1) / FRAME_SAMPLES
                val maxFrame = maxCut / FRAME_SAMPLES
                var bestCut = targetCut.coerceIn(minCut, maxCut)
                var bestRms = Float.MAX_VALUE

                for (cutFrame in minFrame..maxFrame) {
                    val candidateSample = cutFrame * FRAME_SAMPLES
                    if (candidateSample <= curStart || candidateSample >= region.endSample) continue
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

                buildTrimmedPiece(curStart, bestCut, frameRms, nFrames)?.let { pieces.add(it) }
                curStart = bestCut
            }
            if (curStart < region.endSample) {
                buildTrimmedPiece(curStart, region.endSample, frameRms, nFrames)?.let { pieces.add(it) }
            }
        }

        if (pieces.isEmpty()) {
            return emptyList()
        }

        val packedSegments = mutableListOf<List<IntRange>>()
        var currentRanges = mutableListOf<IntRange>()
        var currentTotalSamples = 0
        var lastPiece: SegmentPiece? = null

        for (piece in pieces) {
            val prev = lastPiece
            if (prev == null) {
                currentRanges.add(piece.range)
                currentTotalSamples = piece.sampleCount
                lastPiece = piece
                continue
            }

            val speechGap = piece.speechStartSample - prev.speechEndSample
            val rangeGap = piece.range.first - (prev.range.last + 1)

            if (speechGap <= INTERNAL_SILENCE_COMPACT_THRESHOLD_SAMPLES && rangeGap >= 0) {
                val extraSamples = rangeGap + piece.sampleCount
                if (currentTotalSamples + extraSamples <= effectiveHardMax) {
                    val lastIdx = currentRanges.lastIndex
                    currentRanges[lastIdx] = currentRanges[lastIdx].first..piece.range.last
                    currentTotalSamples += extraSamples
                    lastPiece = piece
                } else {
                    packedSegments.add(currentRanges.toList())
                    currentRanges = mutableListOf(piece.range)
                    currentTotalSamples = piece.sampleCount
                    lastPiece = piece
                }
            } else {
                if (currentTotalSamples + piece.sampleCount <= effectiveHardMax) {
                    currentRanges.add(piece.range)
                    currentTotalSamples += piece.sampleCount
                    lastPiece = piece
                } else {
                    packedSegments.add(currentRanges.toList())
                    currentRanges = mutableListOf(piece.range)
                    currentTotalSamples = piece.sampleCount
                    lastPiece = piece
                }
            }
        }

        if (currentRanges.isNotEmpty()) {
            packedSegments.add(currentRanges.toList())
        }

        return packedSegments
    }

    private fun buildTrimmedPiece(
        segStart: Int,
        segEnd: Int,
        frameRms: FloatArray,
        nFrames: Int,
    ): SegmentPiece? {
        if (segStart >= segEnd) return null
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
        if (firstSpeech == -1) return null

        val trimmedStart = maxOf(
            segStart,
            firstSpeech * FRAME_SAMPLES - SILENCE_MARGIN_SAMPLES,
        )
        val trimmedEnd = minOf(
            segEnd,
            (lastSpeech + 1) * FRAME_SAMPLES + SILENCE_MARGIN_SAMPLES,
        )
        if (trimmedStart >= trimmedEnd) return null

        val speechStartSample = maxOf(trimmedStart, firstSpeech * FRAME_SAMPLES)
        val speechEndSample = minOf(trimmedEnd, (lastSpeech + 1) * FRAME_SAMPLES)
        return SegmentPiece(
            range = trimmedStart until trimmedEnd,
            speechStartSample = speechStartSample,
            speechEndSample = speechEndSample,
        )
    }

    private fun computeFrameRms(
        file: File,
        startSampleOffset: Int,
        sampleCount: Int,
    ): FloatArray {
        val totalFrames = (sampleCount + FRAME_SAMPLES - 1) / FRAME_SAMPLES
        val frameRms = FloatArray(totalFrames)
        val frameBuffer = ByteArray(FRAME_SAMPLES * 2)

        FileInputStream(file).use { fis ->
            if (startSampleOffset > 0) {
                fis.channel.position(startSampleOffset.toLong() * 2L)
            }
            BufferedInputStream(fis, RMS_BUFFER_BYTES).use { input ->
                var remainingSamples = sampleCount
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

