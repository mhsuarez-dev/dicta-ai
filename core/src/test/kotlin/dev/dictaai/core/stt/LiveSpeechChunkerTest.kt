package dev.dictaai.core.stt

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LiveSpeechChunkerTest {

    @Test
    fun `T4 configuracion por familia Whisper y Moonshine cumple umbrales exactos`() {
        val whisper = LiveChunkConfig.forFamily(SttEngineFamily.WHISPER)
        assertEquals(288_000, whisper.minSpeechSamples)
        assertEquals(448_000, whisper.hardMaxSamples)
        assertEquals(5_600, whisper.pauseSamples)

        val moonshine = LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE)
        assertEquals(160_000, moonshine.minSpeechSamples)
        assertEquals(352_000, moonshine.hardMaxSamples)
        assertEquals(5_600, moonshine.pauseSamples)
    }

    @Test
    fun `T4 audios cortos por debajo de minSpeechSamples no emiten bloques prematuros`() {
        val sampleRate = 16_000
        val whisperChunker = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.WHISPER))
        val moonshineChunker = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE))

        // Whisper: 12 s habla + 1 s silencio (< 18 s) -> 0 emisiones
        val whisperShort = toLittleEndianPcm16(toneSamples(12 * sampleRate, 8_000) + ShortArray(sampleRate))
        assertTrue(feedInRecorderSteps(whisperChunker, whisperShort).isEmpty())
        assertEquals(13 * sampleRate, whisperChunker.totalSamplesSeen)

        // Moonshine: 8 s habla + 1 s silencio (< 10 s) -> 0 emisiones
        val moonshineShort = toLittleEndianPcm16(toneSamples(8 * sampleRate, 8_000) + ShortArray(sampleRate))
        assertTrue(feedInRecorderSteps(moonshineChunker, moonshineShort).isEmpty())
        assertEquals(9 * sampleRate, moonshineChunker.totalSamplesSeen)
    }

    @Test
    fun `T4 emite bloque al detectar pausa natural tras minSpeechSamples y respeta tope duro sin pausa`() {
        val sampleRate = 16_000

        // Whisper con pausa natural (350 ms) tras 18 s de habla
        val whisperChunker = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.WHISPER))
        val whisperWithPause = toLittleEndianPcm16(
            toneSamples(18 * sampleRate, 8_000) + ShortArray(5_600),
        )
        val whisperChunks = feedInRecorderSteps(whisperChunker, whisperWithPause)
        assertEquals(1, whisperChunks.size)
        assertEquals(18 * sampleRate + 5_600, whisperChunks.single().endSampleOffset)
        assertTrue(whisperChunks.single().samples.size <= 448_000)

        // Whisper continuo de 30 s sin pausas -> corta al tope duro de 28 s (448_000)
        val whisperContinuous = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.WHISPER))
        val whisper30s = toLittleEndianPcm16(toneSamples(30 * sampleRate, 8_000))
        val whisperHardChunks = feedInRecorderSteps(whisperContinuous, whisper30s)
        assertEquals(1, whisperHardChunks.size)
        assertEquals(448_000, whisperHardChunks.single().samples.size)
        assertEquals(448_000, whisperHardChunks.single().endSampleOffset)

        // Moonshine continuo de 24 s sin pausas -> corta al tope duro de 22 s (352_000)
        val moonshineContinuous = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE))
        val moonshine24s = toLittleEndianPcm16(toneSamples(24 * sampleRate, 8_000))
        val moonshineHardChunks = feedInRecorderSteps(moonshineContinuous, moonshine24s)
        assertEquals(1, moonshineHardChunks.size)
        assertEquals(352_000, moonshineHardChunks.single().samples.size)
        assertEquals(352_000, moonshineHardChunks.single().endSampleOffset)
    }

    @Test
    fun `T4 recorta silencio inicial muerto y compacta silencios internos largos manteniendo offset exacto`() {
        val sampleRate = 16_000
        val chunker = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE))

        // 5 s silencio inicial + 5 s habla + 3 s silencio interno + 6 s habla + 350 ms pausa
        // Total en flujo = 19 s + 5_600 muestras, pero el bloque emitido debe descartar silencio inicial y compactar los 3 s internos
        val audio = ShortArray(5 * sampleRate) +
            toneSamples(5 * sampleRate, 8_000) +
            ShortArray(3 * sampleRate) +
            toneSamples(6 * sampleRate, 8_000) +
            ShortArray(5_600)

        val chunks = feedInRecorderSteps(chunker, toLittleEndianPcm16(audio))
        assertEquals(1, chunks.size)
        val emitted = chunks.single()

        // endSampleOffset debe coincidir con el flujo real completo para leer la cola sin huecos
        assertEquals(audio.size, emitted.endSampleOffset)
        assertEquals(audio.size, chunker.totalSamplesSeen)

        // Habla útil = 11 s + <= 250 ms margen inicial + <= 500 ms silencio interno compactado + 350 ms pausa < 13 s
        assertTrue(emitted.samples.size >= 11 * sampleRate)
        assertTrue(
            emitted.samples.size < 13 * sampleRate,
            "No se recortó/compactó el silencio muerto como se esperaba: ${emitted.samples.size}",
        )
    }

    private fun feedInRecorderSteps(
        chunker: LiveSpeechChunker,
        pcmBytes: ByteArray,
        stepBytes: Int = 3_200,
    ): List<LiveChunk> {
        val result = mutableListOf<LiveChunk>()
        var offset = 0
        while (offset < pcmBytes.size) {
            val len = minOf(stepBytes, pcmBytes.size - offset)
            val slice = pcmBytes.copyOfRange(offset, offset + len)
            result.addAll(chunker.onPcm16Chunk(slice, len))
            offset += len
        }
        return result
    }

    private fun toneSamples(count: Int, amplitude: Int): ShortArray {
        val samples = ShortArray(count)
        val frequencyHz = 440.0
        val sampleRate = 16_000.0
        for (i in 0 until count) {
            val value = (amplitude * sin(2.0 * PI * frequencyHz * i / sampleRate)).roundToInt()
            samples[i] = value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return samples
    }

    private fun toLittleEndianPcm16(samples: ShortArray): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            buffer.putShort(s)
        }
        return buffer.array()
    }
}
