package dev.dictaai.core.stt

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.AudioFormatSpec
import dev.dictaai.core.audio.AudioRecorderPort
import dev.dictaai.core.audio.CaptureStartResult
import dev.dictaai.core.audio.EphemeralAudioHandle
import dev.dictaai.core.audio.EphemeralAudioStore
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PauseSegmentationAndAntiLoopTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T2 audio con pausa real divide en 2 segmentos menores o iguales a 320000 y recorta silencios extremos`() {
        val sampleRate = 16_000
        val leadingSilence = ShortArray(2 * sampleRate) // 2 s
        val speechA = toneSamples(13 * sampleRate, amplitude = 8_000) // 13 s
        val pauseMid = ShortArray(1 * sampleRate) // 1 s
        val speechB = toneSamples(13 * sampleRate, amplitude = 8_000) // 13 s
        val trailingSilence = ShortArray(2 * sampleRate) // 2 s

        val allSamples = leadingSilence + speechA + pauseMid + speechB + trailingSilence
        val pcmPath = tempDir.resolve("speech_with_pause.pcm")
        Files.write(pcmPath, toLittleEndianPcm16(allSamples))

        assertEquals(320_000, AudioPauseSegmenter.HARD_MAX_SAMPLES)

        val segments = mutableListOf<FloatArray>()
        val count = AudioPauseSegmenter.readSegments(pcmPath.toString()) { index, total, samples ->
            assertEquals(segments.size, index)
            assertEquals(2, total)
            segments.add(samples.copyOf())
            true
        }

        assertEquals(2, count)
        assertEquals(2, segments.size)

        // Margen permitido: 13 s de habla + hasta 250 ms (4000 muestras) + tolerancia de frame (1600 muestras) por extremo
        val maxAllowedWithTrimmedSilence = (13 * sampleRate) + 2 * (4_000 + 1_600)
        for (segment in segments) {
            assertTrue(
                segment.size <= AudioPauseSegmenter.HARD_MAX_SAMPLES,
                "Segmento excede HARD_MAX_SAMPLES: ${segment.size}",
            )
            assertTrue(
                segment.size >= 12 * sampleRate,
                "Segmento recortó habla útil inesperadamente: ${segment.size}",
            )
            assertTrue(
                segment.size <= maxAllowedWithTrimmedSilence,
                "Silencios largos extremos no fueron recortados suficientemente: ${segment.size} > $maxAllowedWithTrimmedSilence",
            )
        }
    }

    @Test
    fun `T2 habla continua mayor a 20 s sin pausas divide en al menos 2 segmentos sin superar 320000 muestras`() {
        val sampleRate = 16_000
        val totalSpeechSamples = 26 * sampleRate // 26 s continuos = 416_000 muestras
        val continuousSpeech = toneSamples(totalSpeechSamples, amplitude = 8_000)
        val pcmPath = tempDir.resolve("continuous_26s.pcm")
        Files.write(pcmPath, toLittleEndianPcm16(continuousSpeech))

        val segments = mutableListOf<FloatArray>()
        val count = AudioPauseSegmenter.readSegments(pcmPath.toString()) { index, total, samples ->
            assertEquals(segments.size, index)
            assertTrue(total >= 2)
            segments.add(samples.copyOf())
            true
        }

        assertTrue(count >= 2, "Se esperaban >= 2 segmentos, obtuvo $count")
        assertTrue(segments.size >= 2)
        for (segment in segments) {
            assertTrue(segment.isNotEmpty())
            assertTrue(
                segment.size <= AudioPauseSegmenter.HARD_MAX_SAMPLES,
                "Segmento continuo supera 320_000 muestras: ${segment.size}",
            )
        }
        assertEquals(totalSpeechSamples, segments.sumOf { it.size })
    }

    @Test
    fun `T2 audio 100 por ciento silencioso produce 0 segmentos y NoSpeechDetected sin invocar motor ni guardar historial`() {
        val sampleRate = 16_000
        val silentSamples = ShortArray(2 * sampleRate) // 2 s = 32_000 muestras de 0
        val silentPath = tempDir.resolve("pure_silence.pcm")
        Files.write(silentPath, toLittleEndianPcm16(silentSamples))

        val collected = mutableListOf<FloatArray>()
        val segmentCount = AudioPauseSegmenter.readSegments(silentPath.toString()) { _, _, samples ->
            collected.add(samples.copyOf())
            true
        }
        assertEquals(0, segmentCount)
        assertTrue(collected.isEmpty())

        val fixture = createControllerFixture(chunkSamples = Pcm16ChunkReader.DEFAULT_CHUNK_SAMPLES)
        val audioFile = fixture.recordPcmSamples(silentSamples)
        assertTrue(Files.exists(audioFile))

        val outcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH)

        assertEquals(TranscriptionOutcome.NoSpeechDetected(languageFallbackNotice = null), outcome)
        assertFalse(Files.exists(audioFile))
        assertEquals(0, fixture.engine.transcribeCalls)
        assertTrue(fixture.history.listAll().isEmpty())
    }

    @Test
    fun `T3 limpiador colapsa bucle real de Whisper Tiny con cola truncada y patrones de 1 a 12 palabras`() {
        val realCapture =
            "Para todos los efectos legales. A la autoridad de la empresa, " +
                "la autoridad de la autoridad de la autoridad de la autoridad de la autoridad de"
        val cleanedReal = WhisperRepetitionCleaner.clean(realCapture)

        assertFalse(
            cleanedReal.contains("la autoridad de la autoridad", ignoreCase = true),
            "El bucle repetitivo no fue colapsado: '$cleanedReal'",
        )
        assertTrue(cleanedReal.contains("Para todos los efectos legales."))
        assertTrue(cleanedReal.contains("autoridad"))
        assertTrue(
            Regex("autoridad", RegexOption.IGNORE_CASE).findAll(cleanedReal).count() <= 2,
            "Quedaron demasiadas repeticiones de 'autoridad': '$cleanedReal'",
        )

        // Patrón de 1 palabra (>= 3 repeticiones -> 1)
        assertEquals("hola", WhisperRepetitionCleaner.clean("hola hola hola hola"))

        // Patrón de 4 palabras (>= 3 repeticiones -> 1)
        assertEquals(
            "en la casa grande",
            WhisperRepetitionCleaner.clean("en la casa grande en la casa grande en la casa grande"),
        )

        // Patrón con puntuación/mayúsculas mixtas
        val mixedCaseCleaned = WhisperRepetitionCleaner.clean("Sí, claro. sí, claro. Sí, claro.")
        assertEquals(
            1,
            Regex("sí,?\\s+claro", RegexOption.IGNORE_CASE).findAll(mixedCaseCleaned).count(),
            "No colapsó repetición con puntuación/mayúsculas mixtas: '$mixedCaseCleaned'",
        )

        // Patrón de 12 palabras (>= 3 repeticiones -> 1)
        val twelveWords = "uno dos tres cuatro cinco seis siete ocho nueve diez once doce"
        assertEquals(
            twelveWords,
            WhisperRepetitionCleaner.clean("$twelveWords $twelveWords $twelveWords"),
        )
    }

    @Test
    fun `T3 frontera 2 vs 3 preserva repeticiones naturales de 2 veces`() {
        assertEquals("muy muy bien", WhisperRepetitionCleaner.clean("muy muy bien"))
        assertEquals("sí, sí", WhisperRepetitionCleaner.clean("sí, sí"))
        assertEquals("poco a poco", WhisperRepetitionCleaner.clean("poco a poco"))
    }

    @Test
    fun `T3 integracion OfflineTranscriptionController limpia bucle del motor antes de retornar y guardar historial`() {
        val fixture = createControllerFixture(chunkSamples = Pcm16ChunkReader.DEFAULT_CHUNK_SAMPLES)
        val speechSamples = toneSamples(16_000, amplitude = 8_000) // 1 s de voz (> 0.008f RMS)
        fixture.recordPcmSamples(speechSamples)
        fixture.engine.chunkResponses.add(
            "Hola mundo. repetir esto repetir esto repetir esto repetir",
        )

        val outcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH)
        assertTrue(outcome is TranscriptionOutcome.Completed, "Se esperaba Completed y fue $outcome")
        val completed = outcome as TranscriptionOutcome.Completed

        assertFalse(
            completed.text.contains("repetir esto repetir esto", ignoreCase = true),
            "Completed.text todavía contiene bucle: '${completed.text}'",
        )
        assertTrue(completed.text.contains("Hola mundo."))
        assertTrue(completed.text.contains("repetir esto"))
        assertEquals(1, fixture.history.listAll().size)
        assertEquals(completed.text, fixture.history.listAll().single().finalText)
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

    private fun createControllerFixture(chunkSamples: Int): ControllerFixture {
        val audioDir = Files.createDirectory(tempDir.resolve("audio_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val recorder = NoOpRecorder()
        val captureController = AudioCaptureController(audioStore, recorder)

        val storage = FakeCatalogStorage(
            installedModels = mutableSetOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
        )
        val catalogController = SttCatalogController(
            storage = storage,
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val locator = FakeModelLocator().apply {
            dirs["whisper-tiny"] = "/fake/models/whisper-tiny"
        }
        val engine = FakeSttEngine()
        val history = FakeHistoryRepository()

        val controller = OfflineTranscriptionController(
            captureController = captureController,
            catalogController = catalogController,
            modelLocator = locator,
            engine = engine,
            historyRepository = history,
            clockMs = { 1_700_000_000_000L },
            chunkSamples = chunkSamples,
            maxSamples = Pcm16ChunkReader.DEFAULT_MAX_SAMPLES,
        )

        return ControllerFixture(
            captureController = captureController,
            audioStore = audioStore,
            engine = engine,
            history = history,
            controller = controller,
        )
    }

    private class ControllerFixture(
        val captureController: AudioCaptureController,
        val audioStore: TempFileAudioStore,
        val engine: FakeSttEngine,
        val history: FakeHistoryRepository,
        val controller: OfflineTranscriptionController,
    ) {
        fun recordPcmSamples(samples: ShortArray): Path {
            val started = captureController.start(hasMicPermission = true) as CaptureStartResult.Started
            val handle = audioStore.resolve(started.audioId)
            val path = Path.of(handle.absolutePath)
            val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) {
                buffer.putShort(s)
            }
            Files.write(path, buffer.array())
            captureController.onTick(1_000L)
            captureController.stop()
            return path
        }
    }

    private class NoOpRecorder : AudioRecorderPort {
        override fun start(handle: EphemeralAudioHandle) = Unit
        override fun stop() = Unit
    }

    private class TempFileAudioStore(private val root: Path) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()

        override fun create(): EphemeralAudioHandle {
            val id = "seg-audio-${seq++}"
            val file = root.resolve("$id.pcm")
            Files.write(file, byteArrayOf())
            val handle = EphemeralAudioHandle(
                audioId = id,
                absolutePath = file.toAbsolutePath().toString(),
                format = AudioFormatSpec(),
            )
            handles[id] = handle
            return handle
        }

        override fun resolve(audioId: String): EphemeralAudioHandle =
            handles[audioId] ?: throw IllegalArgumentException("Audio no encontrado: $audioId")

        override fun delete(audioId: String): Boolean {
            val handle = handles.remove(audioId) ?: return false
            return Files.deleteIfExists(Path.of(handle.absolutePath))
        }

        override fun availableBytes(): Long = 100_000_000L

        override fun purgeOrphans(): Int = 0
    }

    private class FakeCatalogStorage(
        val installedModels: MutableSet<String>,
        var activeModelId: String?,
    ) : SttModelStorage {
        override fun availableBytes(): Long = 10_000_000_000L
        override fun inspectModel(spec: SttModelSpec): DiskModelState =
            if (spec.id in installedModels) DiskModelState.INSTALLED else DiskModelState.NOT_INSTALLED
        override fun prepareStagingDir(modelId: String): String = "/fake/staging/$modelId"
        override fun commitStaged(spec: SttModelSpec): Boolean = true
        override fun deleteStaging(modelId: String): Boolean = true
        override fun purgeStaging(): Int = 0
        override fun deleteModel(modelId: String): Boolean = installedModels.remove(modelId)
        override fun readActiveModelId(): String? = activeModelId
        override fun writeActiveModelId(modelId: String?) {
            activeModelId = modelId
        }
    }

    private class NoOpDownloader : SttArtifactDownloader {
        override fun downloadVerified(
            artifact: SttArtifactSpec,
            destinationPath: String,
            maxRedirects: Int,
            isCancelled: () -> Boolean,
            onRegisterCancel: (CancellableHandle) -> Unit,
            onBytesRead: (Long) -> Unit,
        ): ArtifactDownloadOutcome = ArtifactDownloadOutcome.Verified
    }

    private class NoOpExtractor : SttArchiveExtractor {
        override fun extractSafe(
            archivePath: String,
            targetDir: String,
            requiredFiles: Map<String, Long>,
            maxExtractedBytes: Long,
            maxEntries: Int,
            isCancelled: () -> Boolean,
        ): ArchiveExtractOutcome = ArchiveExtractOutcome.Extracted
    }

    private class FakeModelLocator : SttModelLocator {
        val dirs = linkedMapOf<String, String>()
        override fun resolveInstalledDir(modelId: String): String? = dirs[modelId]
    }

    private class FakeSttEngine : SttEnginePort {
        val chunkResponses = ArrayDeque<String>()
        var transcribeCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) = Unit

        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
            assertEquals(16_000, sampleRateHz)
            transcribeCalls++
            return if (chunkResponses.isEmpty()) "" else chunkResponses.removeFirst()
        }

        override fun unload() = Unit
    }

    private class FakeHistoryRepository : DictationHistoryRepository {
        private val items = linkedMapOf<String, DictationEntry>()

        override fun save(entry: DictationEntry): DictationEntry {
            items[entry.id] = entry
            return entry
        }

        override fun listAll(): List<DictationEntry> =
            items.values.sortedByDescending { it.createdAtEpochMs }

        override fun deleteById(id: String): Boolean = items.remove(id) != null

        override fun clearAll() {
            items.clear()
        }
    }
}
