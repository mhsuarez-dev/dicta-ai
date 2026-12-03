package dev.dictaai.stt

import dev.dictaai.core.stt.EmbeddedSttManifest
import dev.dictaai.core.stt.SttEngineFamily
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SherpaOnnxConfigTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun resuelveRutasEIdiomaParaWhisperTinyYMoonshineBaseEs() {
        val whisperSpec = EmbeddedSttManifest.findById("whisper-tiny")!!
        val whisperDir = tempDir.newFolder("whisper-tiny")
        File(whisperDir, "tiny-encoder.int8.onnx").writeBytes(byteArrayOf(1))
        File(whisperDir, "tiny-decoder.int8.onnx").writeBytes(byteArrayOf(2))
        File(whisperDir, "tiny-tokens.txt").writeBytes(byteArrayOf(3))

        val whisperEs = SherpaModelPathResolver.resolve(whisperSpec, whisperDir, "es")
        assertEquals(SttEngineFamily.WHISPER, whisperEs.family)
        assertEquals(File(whisperDir, "tiny-encoder.int8.onnx").absolutePath, whisperEs.encoderPath)
        assertEquals(File(whisperDir, "tiny-decoder.int8.onnx").absolutePath, whisperEs.decoderPath)
        assertEquals(File(whisperDir, "tiny-tokens.txt").absolutePath, whisperEs.tokensPath)
        assertEquals("es", whisperEs.whisperLanguage)

        val whisperEn = SherpaModelPathResolver.resolve(whisperSpec, whisperDir, "en")
        assertEquals("en", whisperEn.whisperLanguage)

        val whisperAuto = SherpaModelPathResolver.resolve(whisperSpec, whisperDir, "auto")
        assertEquals("", whisperAuto.whisperLanguage)

        val moonshineSpec = EmbeddedSttManifest.findById("moonshine-base-es")!!
        val moonshineDir = tempDir.newFolder("moonshine-base-es")
        File(moonshineDir, "encoder_model.ort").writeBytes(byteArrayOf(1))
        File(moonshineDir, "decoder_model_merged.ort").writeBytes(byteArrayOf(2))
        File(moonshineDir, "tokens.txt").writeBytes(byteArrayOf(3))
        File(moonshineDir, "LICENSE").writeBytes(byteArrayOf(4))

        val moonshinePaths = SherpaModelPathResolver.resolve(moonshineSpec, moonshineDir, "es")
        assertEquals(SttEngineFamily.MOONSHINE, moonshinePaths.family)
        assertEquals(File(moonshineDir, "encoder_model.ort").absolutePath, moonshinePaths.encoderPath)
        assertEquals(File(moonshineDir, "decoder_model_merged.ort").absolutePath, moonshinePaths.decoderPath)
        assertEquals(File(moonshineDir, "tokens.txt").absolutePath, moonshinePaths.tokensPath)
    }

    @Test
    fun lanzaIllegalStateExceptionSiFaltaAlgunArchivoRequerido() {
        val whisperSpec = EmbeddedSttManifest.findById("whisper-tiny")!!
        val incompleteWhisperDir = tempDir.newFolder("incomplete-whisper")
        File(incompleteWhisperDir, "tiny-encoder.int8.onnx").writeBytes(byteArrayOf(1))
        File(incompleteWhisperDir, "tiny-tokens.txt").writeBytes(byteArrayOf(3))

        assertThrows(IllegalStateException::class.java) {
            SherpaModelPathResolver.resolve(whisperSpec, incompleteWhisperDir, "es")
        }

        val moonshineSpec = EmbeddedSttManifest.findById("moonshine-base-es")!!
        val incompleteMoonshineDir = tempDir.newFolder("incomplete-moonshine")
        File(incompleteMoonshineDir, "encoder_model.ort").writeBytes(byteArrayOf(1))
        File(incompleteMoonshineDir, "decoder_model_merged.ort").writeBytes(byteArrayOf(2))

        assertThrows(IllegalStateException::class.java) {
            SherpaModelPathResolver.resolve(moonshineSpec, incompleteMoonshineDir, "es")
        }
    }

    @Test
    fun `T2 resolveThreadCount limita hilos de SherpaOnnxSttEngine entre 1 y 4`() {
        val cases = listOf(
            0 to 1,
            -2 to 1,
            1 to 1,
            2 to 2,
            4 to 4,
            8 to 4,
        )
        for ((availableProcessors, expectedThreads) in cases) {
            assertEquals(
                "Hilos esperados para availableProcessors=$availableProcessors",
                expectedThreads,
                SherpaOnnxSttEngine.resolveThreadCount(availableProcessors),
            )
        }
    }
}
