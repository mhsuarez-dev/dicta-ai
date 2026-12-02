package dev.dictaai.core.stt

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class Pcm16ChunkReaderTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `expone constantes por defecto esperadas para 16 kHz mono PCM16`() {
        assertEquals(480_000, Pcm16ChunkReader.DEFAULT_CHUNK_SAMPLES)
        assertEquals(4_800_000, Pcm16ChunkReader.DEFAULT_MAX_SAMPLES)
    }

    @Test
    fun `archivo de 0 bytes y 1 byte impar producen 0 chunks`() {
        val emptyFile = tempDir.resolve("empty.pcm")
        Files.write(emptyFile, byteArrayOf())

        var emptyCallbacks = 0
        val emptyCount = Pcm16ChunkReader.readChunks(emptyFile.toString()) { _, _, _ ->
            emptyCallbacks++
            true
        }
        assertEquals(0, emptyCount)
        assertEquals(0, emptyCallbacks)

        val oneByteFile = tempDir.resolve("one_byte.pcm")
        Files.write(oneByteFile, byteArrayOf(0x42))

        var oneByteCallbacks = 0
        val oneByteCount = Pcm16ChunkReader.readChunks(oneByteFile.toString()) { _, _, _ ->
            oneByteCallbacks++
            true
        }
        assertEquals(0, oneByteCount)
        assertEquals(0, oneByteCallbacks)
    }

    @Test
    fun `descarta byte impar final y normaliza PCM16 little endian al rango menos uno a uno`() {
        val samples = shortArrayOf(
            0,
            Short.MAX_VALUE, // 32767
            Short.MIN_VALUE, // -32768
            16_384,
            -16_384,
        )
        val raw = ByteBuffer.allocate(samples.size * 2 + 1)
            .order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            raw.putShort(sample)
        }
        raw.put(0x7F) // byte impar suelto al final que debe descartarse

        val pcmFile = tempDir.resolve("odd_normalized.pcm")
        Files.write(pcmFile, raw.array())

        val received = mutableListOf<FloatArray>()
        val chunkCount = Pcm16ChunkReader.readChunks(
            pcmPath = pcmFile.toString(),
            chunkSamples = 16,
            maxSamples = 100,
        ) { chunkIndex, totalChunks, chunk ->
            assertEquals(0, chunkIndex)
            assertEquals(1, totalChunks)
            received.add(chunk.copyOf())
            true
        }

        assertEquals(1, chunkCount)
        assertEquals(1, received.size)
        val floats = received.single()
        assertEquals(5, floats.size)
        for (value in floats) {
            assertTrue(value in -1.0f..1.0f, "Muestra fuera de [-1.0, 1.0]: $value")
        }
        assertEquals(0.0f, floats[0], 1e-6f)
        assertEquals(32767f / 32768f, floats[1], 1e-5f)
        assertEquals(-1.0f, floats[2], 1e-6f)
        assertEquals(0.5f, floats[3], 1e-6f)
        assertEquals(-0.5f, floats[4], 1e-6f)
    }

    @Test
    fun `divide exactamente en chunkSamples mas 1 y trunca en maxSamples mas 1 con byte impar`() {
        // Caso 1: chunkSamples + 1 -> 2 chunks
        val chunkSamples = 4
        val fiveSamples = shortArrayOf(1000, 2000, 3000, 4000, 5000)
        val splitFile = tempDir.resolve("split.pcm")
        Files.write(splitFile, toLittleEndianBytes(fiveSamples))

        val splitChunks = mutableListOf<Triple<Int, Int, FloatArray>>()
        val splitCount = Pcm16ChunkReader.readChunks(
            pcmPath = splitFile.toString(),
            chunkSamples = chunkSamples,
            maxSamples = 100,
        ) { idx, total, data ->
            splitChunks.add(Triple(idx, total, data.copyOf()))
            true
        }

        assertEquals(2, splitCount)
        assertEquals(2, splitChunks.size)
        assertEquals(0, splitChunks[0].first)
        assertEquals(2, splitChunks[0].second)
        assertEquals(4, splitChunks[0].third.size)
        assertEquals(1, splitChunks[1].first)
        assertEquals(2, splitChunks[1].second)
        assertEquals(1, splitChunks[1].third.size)
        assertArrayEquals(
            floatArrayOf(5000f / 32768f),
            splitChunks[1].third,
            1e-5f,
        )

        // Caso 2: maxSamples + 1 muestras + 1 byte impar -> truncado exactamente a maxSamples
        val maxSamples = 6
        val sevenSamples = shortArrayOf(100, 200, 300, 400, 500, 600, 700)
        val cappedBytes = toLittleEndianBytes(sevenSamples) + byteArrayOf(0x55)
        val cappedFile = tempDir.resolve("capped.pcm")
        Files.write(cappedFile, cappedBytes)

        val readSamples = mutableListOf<Float>()
        val cappedChunks = Pcm16ChunkReader.readChunks(
            pcmPath = cappedFile.toString(),
            chunkSamples = 4,
            maxSamples = maxSamples,
        ) { _, total, data ->
            assertEquals(2, total)
            data.forEach { readSamples.add(it) }
            true
        }

        assertEquals(2, cappedChunks)
        assertEquals(maxSamples, readSamples.size)
        assertEquals(600f / 32768f, readSamples.last(), 1e-5f)
    }

    @Test
    fun `detiene lectura inmediatamente cuando onChunk retorna false`() {
        val samples = ShortArray(10) { ((it + 1) * 1000).toShort() }
        val pcmFile = tempDir.resolve("early_stop.pcm")
        Files.write(pcmFile, toLittleEndianBytes(samples))

        val visitedIndices = mutableListOf<Int>()
        val processed = Pcm16ChunkReader.readChunks(
            pcmPath = pcmFile.toString(),
            chunkSamples = 4,
            maxSamples = 100,
        ) { chunkIndex, totalChunks, _ ->
            assertEquals(3, totalChunks)
            visitedIndices.add(chunkIndex)
            chunkIndex < 1 // retorna false en chunkIndex == 1
        }

        assertEquals(listOf(0, 1), visitedIndices)
        assertEquals(2, processed)
    }

    private fun toLittleEndianBytes(samples: ShortArray): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            buffer.putShort(sample)
        }
        return buffer.array()
    }
}
