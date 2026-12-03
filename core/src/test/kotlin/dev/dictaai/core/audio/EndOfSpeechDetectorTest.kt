package dev.dictaai.core.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EndOfSpeechDetectorTest {

    @Test
    fun `T3 silencio inicial prolongado de 5 s sin voz previa nunca dispara`() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            silenceThresholdRms = 0.008f,
            minSpeechMs = 300L,
            silenceTimeoutMs = 2_000L,
        )
        val silentChunk = silencePcm16Bytes(samples = 1_600) // 100 ms

        var triggers = 0
        repeat(50) { // 5,0 s de silencio inicial
            if (detector.onPcm16Chunk(silentChunk, silentChunk.size)) {
                triggers++
            }
        }
        assertEquals(0, triggers)
    }

    @Test
    fun `T3 voz minima seguida de pausa breve de 1 s y nueva voz reinicia contador y no dispara`() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            silenceThresholdRms = 0.008f,
            minSpeechMs = 300L,
            silenceTimeoutMs = 2_000L,
        )
        val speechChunk = tonePcm16Bytes(samples = 1_600, amplitude = 8_000) // 100 ms
        val silentChunk = silencePcm16Bytes(samples = 1_600) // 100 ms

        // 400 ms de voz (>= 300 ms)
        repeat(4) {
            assertFalse(detector.onPcm16Chunk(speechChunk, speechChunk.size))
        }
        // Pausa breve de 1,0 s (< 2,0 s)
        repeat(10) {
            assertFalse(detector.onPcm16Chunk(silentChunk, silentChunk.size))
        }
        // Nueva voz -> debe reiniciar el contador de silencio
        repeat(2) {
            assertFalse(detector.onPcm16Chunk(speechChunk, speechChunk.size))
        }
        // Otros 1,5 s de silencio (1,0 + 1,5 sería > 2,0 s si no se hubiera reiniciado) -> no debe disparar
        repeat(15) {
            assertFalse(
                detector.onPcm16Chunk(silentChunk, silentChunk.size),
                "Disparó en frame de silencio $it sin haberse cumplido 2,0 s continuos tras la última voz",
            )
        }
    }

    @Test
    fun `T3 voz de al menos 300 ms seguida de 2 s de silencio dispara exactamente una vez hasta reset`() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            silenceThresholdRms = 0.008f,
            minSpeechMs = 300L,
            silenceTimeoutMs = 2_000L,
        )
        val speechChunk = tonePcm16Bytes(samples = 1_600, amplitude = 8_000) // 100 ms
        val silentChunk = silencePcm16Bytes(samples = 1_600) // 100 ms

        // 300 ms de voz
        repeat(3) {
            assertFalse(detector.onPcm16Chunk(speechChunk, speechChunk.size))
        }

        // 1,9 s de silencio -> todavía no dispara
        repeat(19) {
            assertFalse(detector.onPcm16Chunk(silentChunk, silentChunk.size))
        }

        // Completa 2,0 s -> dispara exactamente una vez
        assertTrue(detector.onPcm16Chunk(silentChunk, silentChunk.size))

        // Chunks posteriores de silencio devuelven false hasta reset()
        repeat(20) {
            assertFalse(detector.onPcm16Chunk(silentChunk, silentChunk.size))
        }

        // Tras reset(), exige nueva voz >= 300 ms y 2,0 s de silencio
        detector.reset()
        repeat(25) {
            assertFalse(detector.onPcm16Chunk(silentChunk, silentChunk.size))
        }
        repeat(3) {
            assertFalse(detector.onPcm16Chunk(speechChunk, speechChunk.size))
        }
        var postResetTriggers = 0
        repeat(20) {
            if (detector.onPcm16Chunk(silentChunk, silentChunk.size)) {
                postResetTriggers++
            }
        }
        assertEquals(1, postResetTriggers)
    }

    @Test
    fun `T3 silenceTimeoutMs 0 desactivado nunca dispara aunque haya voz y 5 s de silencio`() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            silenceThresholdRms = 0.008f,
            minSpeechMs = 300L,
            silenceTimeoutMs = 0L,
        )
        val speechChunk = tonePcm16Bytes(samples = 1_600, amplitude = 8_000)
        val silentChunk = silencePcm16Bytes(samples = 1_600)

        repeat(5) {
            assertFalse(detector.onPcm16Chunk(speechChunk, speechChunk.size))
        }
        repeat(50) {
            assertFalse(detector.onPcm16Chunk(silentChunk, silentChunk.size))
        }
    }

    private fun silencePcm16Bytes(samples: Int): ByteArray = ByteArray(samples * 2)

    private fun tonePcm16Bytes(samples: Int, amplitude: Int): ByteArray {
        val buffer = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        val frequencyHz = 440.0
        val sampleRate = 16_000.0
        for (i in 0 until samples) {
            val value = (amplitude * sin(2.0 * PI * frequencyHz * i / sampleRate)).roundToInt()
            buffer.putShort(value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        return buffer.array()
    }
}
