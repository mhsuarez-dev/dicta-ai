package dev.dictaai.stt

import dev.dictaai.core.stt.EmbeddedSttManifest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SherpaOnnxSttEngineCacheTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun reutilizaHandleConMismoModeloEIdiomaLiberaAntesDeCambiarYUnloadLiberaActivo() {
        val whisperTiny = EmbeddedSttManifest.findById("whisper-tiny")!!
        val moonshineBaseEs = EmbeddedSttManifest.findById("moonshine-base-es")!!

        val dirA = tempDir.newFolder("whisper-tiny").apply {
            File(this, "tiny-encoder.int8.onnx").writeBytes(byteArrayOf(1))
            File(this, "tiny-decoder.int8.onnx").writeBytes(byteArrayOf(2))
            File(this, "tiny-tokens.txt").writeBytes(byteArrayOf(3))
        }
        val dirB = tempDir.newFolder("moonshine-base-es").apply {
            File(this, "encoder_model.ort").writeBytes(byteArrayOf(1))
            File(this, "decoder_model_merged.ort").writeBytes(byteArrayOf(2))
            File(this, "tokens.txt").writeBytes(byteArrayOf(3))
            File(this, "LICENSE").writeBytes(byteArrayOf(4))
        }

        val events = mutableListOf<String>()
        var factoryCalls = 0
        var releaseCalls = 0
        var decodeCalls = 0

        val engine = SherpaOnnxSttEngine(
            recognizerFactory = { paths ->
                val id = ++factoryCalls
                events.add("create:$id:${paths.family}:${paths.whisperLanguage}")
                object : SherpaRecognizerHandle {
                    override fun decode(samples: FloatArray, sampleRateHz: Int): String {
                        decodeCalls++
                        return "decoded-$id"
                    }

                    override fun release() {
                        releaseCalls++
                        events.add("release:$id")
                    }
                }
            },
        )

        // Mismo modelo e idioma -> reutiliza handle (1 sola creación, 0 releases)
        engine.ensureLoaded(whisperTiny, dirA.absolutePath, "es")
        engine.ensureLoaded(whisperTiny, dirA.absolutePath, "es")
        assertEquals(1, factoryCalls)
        assertEquals(0, releaseCalls)

        // Cambio de idioma -> libera handle 1 ANTES de crear handle 2
        engine.ensureLoaded(whisperTiny, dirA.absolutePath, "en")
        assertEquals(2, factoryCalls)
        assertEquals(1, releaseCalls)
        val release1Idx = events.indexOf("release:1")
        val create2Idx = events.indexOf("create:2:WHISPER:en")
        assertTrue(release1Idx >= 0 && create2Idx > release1Idx)

        // Cambio de modelo -> libera handle 2 ANTES de crear handle 3
        engine.ensureLoaded(moonshineBaseEs, dirB.absolutePath, "es")
        assertEquals(3, factoryCalls)
        assertEquals(2, releaseCalls)
        val release2Idx = events.indexOf("release:2")
        val create3Idx = events.indexOf("create:3:MOONSHINE:")
        assertTrue(release2Idx >= 0 && create3Idx > release2Idx)

        // Audio vacío retorna "" sin invocar decode()
        assertEquals("", engine.transcribeChunk(FloatArray(0), 16_000))
        assertEquals(0, decodeCalls)

        // unload() libera el handle activo
        engine.unload()
        assertEquals(3, releaseCalls)
        assertTrue(events.contains("release:3"))
    }

    @Test
    fun resolverEnDirectorioIncompletoNoExponeRutaAbsolutaEnMensajeDeError() {
        val whisperTiny = EmbeddedSttManifest.findById("whisper-tiny")!!
        val incompleteDir = tempDir.newFolder("incomplete-whisper-dir")
        File(incompleteDir, "tiny-encoder.int8.onnx").writeBytes(byteArrayOf(1))

        val error = assertThrows(IllegalStateException::class.java) {
            SherpaModelPathResolver.resolve(whisperTiny, incompleteDir, "es")
        }

        val message = error.message.orEmpty()
        assertTrue(message.isNotBlank())
        assertFalse(
            "El mensaje de error no debe contener la ruta absoluta del directorio",
            message.contains(incompleteDir.absolutePath),
        )
    }
}
