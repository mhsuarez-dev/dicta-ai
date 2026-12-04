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
        assertEquals(400_000, whisper.softMaxSamples)
        assertEquals(448_000, whisper.hardMaxSamples)
        assertEquals(5_600, whisper.pauseSamples)

        val moonshine = LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE)
        assertEquals(96_000, moonshine.minSpeechSamples)
        assertEquals(160_000, moonshine.softMaxSamples)
        assertEquals(192_000, moonshine.hardMaxSamples)
        assertEquals(4_800, moonshine.pauseSamples)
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

        // Moonshine: 4 s habla + 1 s silencio (< 6 s) -> 0 emisiones
        val moonshineShort = toLittleEndianPcm16(toneSamples(4 * sampleRate, 8_000) + ShortArray(sampleRate))
        assertTrue(feedInRecorderSteps(moonshineChunker, moonshineShort).isEmpty())
        assertEquals(5 * sampleRate, moonshineChunker.totalSamplesSeen)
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

        // Whisper continuo de 30 s sin pausas -> corta dentro de [25 s .. 28 s] (<= 448_000)
        val whisperContinuous = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.WHISPER))
        val whisper30s = toLittleEndianPcm16(toneSamples(30 * sampleRate, 8_000))
        val whisperHardChunks = feedInRecorderSteps(whisperContinuous, whisper30s)
        assertEquals(1, whisperHardChunks.size)
        assertTrue(whisperHardChunks.single().samples.size in 400_000..448_000)
        assertTrue(whisperHardChunks.single().endSampleOffset in 400_000..448_000)

        // Moonshine continuo de 14 s sin pausas -> corta <= 12 s (192_000)
        val moonshineContinuous = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE))
        val moonshine14s = toLittleEndianPcm16(toneSamples(14 * sampleRate, 8_000))
        val moonshineHardChunks = feedInRecorderSteps(moonshineContinuous, moonshine14s)
        assertEquals(1, moonshineHardChunks.size)
        assertTrue(moonshineHardChunks.single().samples.size in 160_000..192_000)
        assertTrue(moonshineHardChunks.single().endSampleOffset in 160_000..192_000)
    }

    @Test
    fun `T4 recorta silencio inicial muerto y compacta silencios internos largos manteniendo offset exacto`() {
        val sampleRate = 16_000
        val chunker = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE))

        // 5 s silencio inicial + 4 s habla + 3 s silencio interno + 4 s habla + 300 ms pausa
        // Total en flujo = 16 s + 4_800 muestras, pero el bloque emitido descarta silencio inicial y compacta los 3 s internos
        val audio = ShortArray(5 * sampleRate) +
            toneSamples(4 * sampleRate, 8_000) +
            ShortArray(3 * sampleRate) +
            toneSamples(4 * sampleRate, 8_000) +
            ShortArray(4_800)

        val chunks = feedInRecorderSteps(chunker, toLittleEndianPcm16(audio))
        assertEquals(1, chunks.size)
        val emitted = chunks.single()

        // endSampleOffset debe coincidir con el flujo real completo para leer la cola sin huecos
        assertEquals(audio.size, emitted.endSampleOffset)
        assertEquals(audio.size, chunker.totalSamplesSeen)

        // Habla útil = 8 s + <= 250 ms margen inicial + <= 500 ms silencio interno compactado + 300 ms pausa < 10 s
        assertTrue(emitted.samples.size >= 8 * sampleRate)
        assertTrue(
            emitted.samples.size < 10 * sampleRate,
            "No se recortó/compactó el silencio muerto como se esperaba: ${emitted.samples.size}",
        )
    }

    @Test
    fun `T2 corte en minima energia entre softMaxSamples y hardMaxSamples conserva sobrante sin perder muestras`() {
        val sampleRate = 16_000
        val chunker = LiveSpeechChunker(LiveChunkConfig.forFamily(SttEngineFamily.MOONSHINE))

        // 10.5 s voz fuerte + 0.2 s valle de baja energía (RMS ~0.013 > 0.008) + 2.3 s voz fuerte + 0.5 s silencio = 13.5 s
        val part1Samples = (10.5 * sampleRate).toInt()
        val valleySamples = (0.2 * sampleRate).toInt()
        val part2Samples = (2.3 * sampleRate).toInt()
        val pauseSamples = (0.5 * sampleRate).toInt()
        val firstPassAudio = toneSamples(part1Samples, 8_000) +
            toneSamples(valleySamples, 600) +
            toneSamples(part2Samples, 8_000) +
            ShortArray(pauseSamples)

        val firstChunks = feedInRecorderSteps(chunker, toLittleEndianPcm16(firstPassAudio))
        assertEquals(1, firstChunks.size)

        val chunk1 = firstChunks.single()
        val valleyStart = part1Samples // 10.5 s = 168_000
        val valleyEndWithMargin = (10.75 * sampleRate).toInt() // 10.75 s = 172_000
        assertTrue(
            chunk1.endSampleOffset in valleyStart..valleyEndWithMargin,
            "Se esperaba corte cerca del valle [$valleyStart..$valleyEndWithMargin], pero fue ${chunk1.endSampleOffset}",
        )
        assertTrue(chunk1.endSampleOffset < (11.5 * sampleRate).toInt())
        assertTrue(chunk1.endSampleOffset < 12 * sampleRate)
        assertEquals(chunk1.endSampleOffset, chunk1.samples.size)

        // Las muestras posteriores al valle (~1.3 s hasta 12 s + 2.3 s + 0.5 s silencio) deben permanecer retenidas.
        // Al añadir 4 s más de voz + 0.5 s de silencio se completa >= 6 s desde el valle y se emite chunk 2 sin huecos.
        val continuationAudio = toneSamples(4 * sampleRate, 8_000) + ShortArray(pauseSamples)
        val secondChunks = feedInRecorderSteps(chunker, toLittleEndianPcm16(continuationAudio))
        assertEquals(1, secondChunks.size)

        val chunk2 = secondChunks.single()
        assertEquals(
            chunk2.endSampleOffset - chunk1.endSampleOffset,
            chunk2.samples.size,
            "No debe perderse ni duplicarse ninguna muestra retenida tras el corte",
        )
        assertTrue(
            chunk2.samples.size >= 7 * sampleRate,
            "Se perdieron muestras retenidas tras el corte en mínima energía: ${chunk2.samples.size}",
        )
        assertTrue(chunk2.endSampleOffset > chunk1.endSampleOffset)
        assertTrue(chunk2.endSampleOffset <= chunker.totalSamplesSeen)
        assertTrue(
            chunk2.endSampleOffset >= 17 * sampleRate,
            "endSampleOffset de chunk2 debe cubrir continuidad sin saltos: ${chunk2.endSampleOffset}",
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
