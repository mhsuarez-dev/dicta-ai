package dev.dictaai.core.stt

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException

object Pcm16ChunkReader {
    const val DEFAULT_CHUNK_SAMPLES = 480_000
    const val DEFAULT_MAX_SAMPLES = 4_800_000

    fun readChunks(
        pcmPath: String,
        chunkSamples: Int = DEFAULT_CHUNK_SAMPLES,
        maxSamples: Int = DEFAULT_MAX_SAMPLES,
        onChunk: (chunkIndex: Int, totalChunks: Int, samples: FloatArray) -> Boolean,
    ): Int {
        require(chunkSamples > 0) { "chunkSamples debe ser > 0" }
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
        val totalChunks = ((totalSamples.toLong() + chunkSamples.toLong() - 1L) / chunkSamples.toLong()).toInt()
        val bufferSizeSamples = minOf(chunkSamples, totalSamples)
        val byteBuffer = ByteArray(bufferSizeSamples * 2)
        var processedChunks = 0

        BufferedInputStream(FileInputStream(file)).use { input ->
            var remainingSamples = totalSamples
            for (chunkIndex in 0 until totalChunks) {
                val samplesInChunk = minOf(chunkSamples, remainingSamples)
                val bytesToRead = samplesInChunk * 2
                val bytesRead = readFully(input, byteBuffer, bytesToRead)
                val actualSamples = bytesRead / 2
                if (actualSamples <= 0) {
                    break
                }

                val floatSamples = FloatArray(actualSamples)
                for (i in 0 until actualSamples) {
                    val low = byteBuffer[i * 2].toInt() and 0xFF
                    val high = byteBuffer[i * 2 + 1].toInt()
                    val sample = (high shl 8) or low
                    floatSamples[i] = sample / 32768.0f
                }

                processedChunks++
                remainingSamples -= actualSamples
                val shouldContinue = onChunk(chunkIndex, totalChunks, floatSamples)
                if (!shouldContinue) {
                    break
                }
            }
        }

        return processedChunks
    }

    private fun readFully(input: BufferedInputStream, buffer: ByteArray, length: Int): Int {
        var totalRead = 0
        while (totalRead < length) {
            val read = input.read(buffer, totalRead, length - totalRead)
            if (read <= 0) break
            totalRead += read
        }
        return totalRead
    }
}
