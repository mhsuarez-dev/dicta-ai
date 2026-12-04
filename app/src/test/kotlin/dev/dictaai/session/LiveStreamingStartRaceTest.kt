package dev.dictaai.session

import dev.dictaai.core.stt.SttEngineFamily
import dev.dictaai.core.stt.TranscriptionOutcome
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStreamingStartRaceTest {

    @Test
    fun `T4 startIfNotActive es idempotente sin perder estado y acepta hasta 4 bloques antes de backpressure`() {
        assertEquals(4, LiveChunkerBridge.DEFAULT_MAX_IN_FLIGHT)

        data class DispatchedChunk(
            val audioId: String,
            val sampleCount: Int,
            val endSampleOffset: Int,
            val onFinished: (Boolean) -> Unit,
        )

        val dispatched = mutableListOf<DispatchedChunk>()
        val bridge = LiveChunkerBridge { audioId, samples, endSampleOffset, onFinished ->
            dispatched.add(DispatchedChunk(audioId, samples.size, endSampleOffset, onFinished))
        }

        val audioId = "audio-race-1"
        // 1. Primer startIfNotActive antes del primer buffer PCM -> true
        assertTrue(bridge.startIfNotActive(audioId, SttEngineFamily.MOONSHINE))
        // 2. Segunda llamada inmediata con el mismo audioId -> idempotente (false)
        assertFalse(bridge.startIfNotActive(audioId, SttEngineFamily.MOONSHINE))

        val sampleRate = 16_000
        var totalBytesWritten = 0L

        fun feedAudio(samples: ShortArray) {
            val pcmBytes = toLittleEndianPcm16(samples)
            var offset = 0
            val stepBytes = 3_200
            while (offset < pcmBytes.size) {
                val len = minOf(stepBytes, pcmBytes.size - offset)
                val slice = pcmBytes.copyOfRange(offset, offset + len)
                totalBytesWritten += len
                bridge.feed(audioId, slice, len, totalBytesWritten)
                offset += len
            }
        }

        // 3. Primer tramo: 3.0 s de voz (primer buffer tiene totalBytesWritten == read.toLong())
        feedAudio(toneSamples(3 * sampleRate, 8_000))
        assertEquals(0, dispatched.size)

        // Llamada tardía a startIfNotActive a mitad de grabación no reinicia ni pierde los 3.0 s acumulados
        assertFalse(bridge.startIfNotActive(audioId, SttEngineFamily.MOONSHINE))

        // 4. Segundo tramo: +3.5 s voz + 0.4 s silencio (total 6.5 s >= 6 s Moonshine + 400 ms >= 300 ms) -> emite
        feedAudio(toneSamples((3.5 * sampleRate).toInt(), 8_000) + ShortArray((0.4 * sampleRate).toInt()))
        assertEquals(1, dispatched.size)
        assertEquals(audioId, dispatched.single().audioId)
        assertTrue(dispatched.single().sampleCount >= 6 * sampleRate)

        // Liberamos el primer bloque en vuelo
        dispatched.single().onFinished(true)

        // 5. Backpressure: 4 bloques en vuelo simultáneos son aceptados; el 5.º activa backpressure
        val blockSamples = toneSamples((6.5 * sampleRate).toInt(), 8_000) + ShortArray((0.4 * sampleRate).toInt())
        repeat(4) {
            feedAudio(blockSamples)
        }
        assertEquals(5, dispatched.size)

        // 5.º bloque en vuelo excede DEFAULT_MAX_IN_FLIGHT=4 -> rechazado
        feedAudio(blockSamples)
        assertEquals(5, dispatched.size)

        // Limpieza y arranque limpio de una nueva sesión distinta
        dispatched.drop(1).forEach { it.onFinished(true) }
        bridge.stop()
        assertTrue(bridge.startIfNotActive("audio-race-2", SttEngineFamily.MOONSHINE))
    }

    @Test
    fun `T5 TranscriptionStatusFormatter formatea espera y bloques sin incluir texto dictado`() {
        val outcome = TranscriptionOutcome.Completed(
            text = "SECRETO_MEDICO_12345",
            modelId = "moonshine-base-es",
            effectiveLanguageCode = "es",
            historySaved = true,
            liveChunksCount = 3,
            tailChunksCount = 1,
            finalizeDurationMs = 2_400L,
        )

        val note = TranscriptionStatusFormatter.formatCompletedMetricsNote(outcome)

        assertTrue(note.contains("moonshine-base-es"))
        assertTrue(note.contains("2.4"))
        assertTrue(note.contains("3"))
        assertTrue(note.contains("1"))
        assertFalse(note.contains("SECRETO_MEDICO_12345"))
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
