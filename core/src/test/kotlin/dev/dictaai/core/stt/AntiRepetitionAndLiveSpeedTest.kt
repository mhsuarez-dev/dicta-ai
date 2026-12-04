package dev.dictaai.core.stt

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AntiRepetitionAndLiveSpeedTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T1 colapsa bucles intra-token delimitados y pegados preservando siglas cifras y puntos suspensivos`() {
        assertEquals(
            "B.C",
            WhisperRepetitionCleaner.clean("B.C.B.C.B.C.C.C.C.C.C.C.C.C.C.C.C"),
        )
        assertEquals(
            "B.C.",
            WhisperRepetitionCleaner.clean("B.C.B.C.B.C."),
        )
        assertEquals("a-b", WhisperRepetitionCleaner.clean("a-b-a-b-a-b"))
        assertEquals("uno/dos", WhisperRepetitionCleaner.clean("uno/dos/uno/dos/uno/dos"))

        assertEquals("hola", WhisperRepetitionCleaner.clean("holaaaaaaa"))
        assertEquals("c", WhisperRepetitionCleaner.clean("ccccc"))
        assertEquals("BC", WhisperRepetitionCleaner.clean("BCBCBCBC"))
        assertEquals("bla", WhisperRepetitionCleaner.clean("blablabla"))

        // Sin falsos positivos en siglas, cifras, fechas, puntos suspensivos y letras dobles válidas
        assertEquals("S.A.", WhisperRepetitionCleaner.clean("S.A."))
        assertEquals("U.S.A.", WhisperRepetitionCleaner.clean("U.S.A."))
        assertEquals("MFPP.S.Sax", WhisperRepetitionCleaner.clean("MFPP.S.Sax"))
        assertEquals("1.000.000.000", WhisperRepetitionCleaner.clean("1.000.000.000"))
        assertEquals("2026-01-01", WhisperRepetitionCleaner.clean("2026-01-01"))
        assertEquals("...", WhisperRepetitionCleaner.clean("..."))
        assertEquals("hola...", WhisperRepetitionCleaner.clean("hola..."))
        assertEquals("jajaja", WhisperRepetitionCleaner.clean("jajaja"))
        assertEquals("10000", WhisperRepetitionCleaner.clean("10000"))
        assertEquals(
            "lluvia perro acción leer cooperar",
            WhisperRepetitionCleaner.clean("lluvia perro acción leer cooperar"),
        )
    }

    @Test
    fun `T2 colapsa ecos 2x de frases largas exactas o con 1 palabra funcional sin falsos positivos`() {
        assertEquals(
            "...Ambar Rosado que le ponen a la mano.",
            WhisperRepetitionCleaner.clean(
                "...Ambar Rosado que le ponen a mano, que le ponen a la mano.",
            ),
        )
        assertEquals(
            "Que le ponen a la mano.",
            WhisperRepetitionCleaner.clean(
                "Que le ponen a la mano, que le ponen a mano.",
            ),
        )
        assertEquals(
            "Buenas tardes a todos los presentes.",
            WhisperRepetitionCleaner.clean(
                "Buenas tardes a todos los presentes, buenas tardes a todos los presentes.",
            ),
        )
        assertEquals(
            "Creo que esta decisión es importante.",
            WhisperRepetitionCleaner.clean(
                "Creo que esta decisión es importante, creo que esta decision es importante.",
            ),
        )

        // Sin falsos positivos en frases paralelas con cambio de contenido ni repeticiones cortas
        assertEquals(
            "no quiero ir a casa, no quiero ir a clase",
            WhisperRepetitionCleaner.clean("no quiero ir a casa, no quiero ir a clase"),
        )
        assertEquals(
            "no quiero ir a la casa, no quiero ir a clase",
            WhisperRepetitionCleaner.clean("no quiero ir a la casa, no quiero ir a clase"),
        )
        assertEquals("muy muy bien", WhisperRepetitionCleaner.clean("muy muy bien"))
        assertEquals("sí, sí", WhisperRepetitionCleaner.clean("sí, sí"))
        assertEquals("poco a poco", WhisperRepetitionCleaner.clean("poco a poco"))
    }

    @Test
    fun `T3 compacta silencios internos mayores a 1s dentro de bloques de hasta 30s y soporta startSampleOffset`() {
        val sampleRate = 16_000

        // 14 s habla + 5 s silencio muerto + 14 s habla = 33 s brutos; al compactar > 1s cabe en 1 bloque <= 30 s
        val speechA = toneSamples(14 * sampleRate, amplitude = 8_000)
        val deadSilence = ShortArray(5 * sampleRate)
        val speechB = toneSamples(14 * sampleRate, amplitude = 8_000)
        val compactedPath = tempDir.resolve("compacted_33s.pcm")
        Files.write(compactedPath, toLittleEndianPcm16(speechA + deadSilence + speechB))

        val compactedSegments = mutableListOf<FloatArray>()
        val compactedCount = AudioPauseSegmenter.readSegments(compactedPath.toString()) { index, total, samples ->
            assertEquals(compactedSegments.size, index)
            assertEquals(1, total)
            compactedSegments.add(samples.copyOf())
            true
        }

        assertEquals(1, compactedCount)
        assertEquals(1, compactedSegments.size)
        val assembled = compactedSegments.single()
        assertTrue(assembled.size <= AudioPauseSegmenter.HARD_MAX_SAMPLES)
        // 28 s habla + hasta 500 ms silencio interno compactado (+ tolerancia de frames)
        assertTrue(assembled.size >= 28 * sampleRate)
        assertTrue(assembled.size <= 29 * sampleRate + 3_200)

        // startSampleOffset: saltar los primeros 15 s de 28 s deja solo el bloque final (~13 s)
        val speechPart1 = toneSamples(14 * sampleRate, amplitude = 8_000)
        val pause1s = ShortArray(1 * sampleRate)
        val speechPart2 = toneSamples(13 * sampleRate, amplitude = 8_000)
        val offsetPath = tempDir.resolve("tail_offset.pcm")
        Files.write(offsetPath, toLittleEndianPcm16(speechPart1 + pause1s + speechPart2))

        val tailSegments = mutableListOf<FloatArray>()
        val tailCount = AudioPauseSegmenter.readSegments(
            pcmPath = offsetPath.toString(),
            startSampleOffset = 15 * sampleRate,
        ) { _, total, samples ->
            assertEquals(1, total)
            tailSegments.add(samples.copyOf())
            true
        }
        assertEquals(1, tailCount)
        assertEquals(1, tailSegments.size)
        assertTrue(tailSegments.single().size in (12 * sampleRate)..(14 * sampleRate))

        // startSampleOffset más allá del fin de archivo -> 0 segmentos
        val eofCount = AudioPauseSegmenter.readSegments(
            pcmPath = offsetPath.toString(),
            startSampleOffset = 30 * sampleRate,
        ) { _, _, _ -> true }
        assertEquals(0, eofCount)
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
