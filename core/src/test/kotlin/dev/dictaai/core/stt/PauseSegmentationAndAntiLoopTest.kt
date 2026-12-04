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
    fun `T2 audio con pausa de 1s entre 13s y 13s empaqueta en 1 segmento y 18s+1s+18s divide en 2 segmentos menores o iguales a 480000`() {
        val sampleRate = 16_000
        val leadingSilence = ShortArray(2 * sampleRate) // 2 s
        val speechA = toneSamples(13 * sampleRate, amplitude = 8_000) // 13 s
        val pauseMid = ShortArray(1 * sampleRate) // 1 s
        val speechB = toneSamples(13 * sampleRate, amplitude = 8_000) // 13 s
        val trailingSilence = ShortArray(2 * sampleRate) // 2 s

        val allSamples = leadingSilence + speechA + pauseMid + speechB + trailingSilence
        val pcmPath = tempDir.resolve("speech_with_pause_13s.pcm")
        Files.write(pcmPath, toLittleEndianPcm16(allSamples))

        assertEquals(480_000, AudioPauseSegmenter.HARD_MAX_SAMPLES)
        assertEquals(448_000, AudioPauseSegmenter.TARGET_SEGMENT_SAMPLES)
        assertEquals(352_000, AudioPauseSegmenter.SEARCH_MIN_SAMPLES)

        val segments = mutableListOf<FloatArray>()
        val count = AudioPauseSegmenter.readSegments(pcmPath.toString()) { index, total, samples ->
            assertEquals(segments.size, index)
            assertEquals(1, total)
            segments.add(samples.copyOf())
            true
        }

        assertEquals(1, count)
        assertEquals(1, segments.size)

        // Margen permitido: 27 s (13s + 1s + 13s) + hasta 250 ms (4000 muestras) + tolerancia de frame (1600) por extremo
        val maxAllowedPacked = (27 * sampleRate) + 2 * (4_000 + 1_600)
        val packed = segments.single()
        assertTrue(
            packed.size <= AudioPauseSegmenter.HARD_MAX_SAMPLES,
            "Segmento empaquetado excede HARD_MAX_SAMPLES: ${packed.size}",
        )
        assertTrue(
            packed.size >= 26 * sampleRate,
            "Segmento empaquetado recortó habla útil inesperadamente: ${packed.size}",
        )
        assertTrue(
            packed.size <= maxAllowedPacked,
            "Silencios largos extremos no fueron recortados suficientemente: ${packed.size} > $maxAllowedPacked",
        )

        // Caso 18s + 1s + 18s -> supera 30 s -> debe dividir en 2 segmentos <= 480_000
        val speech18A = toneSamples(18 * sampleRate, amplitude = 8_000)
        val speech18B = toneSamples(18 * sampleRate, amplitude = 8_000)
        val pcm37sPath = tempDir.resolve("speech_with_pause_18s.pcm")
        Files.write(pcm37sPath, toLittleEndianPcm16(leadingSilence + speech18A + pauseMid + speech18B + trailingSilence))

        val segments18 = mutableListOf<FloatArray>()
        val count18 = AudioPauseSegmenter.readSegments(pcm37sPath.toString()) { index, total, samples ->
            assertEquals(segments18.size, index)
            assertEquals(2, total)
            segments18.add(samples.copyOf())
            true
        }

        assertEquals(2, count18)
        assertEquals(2, segments18.size)
        val maxAllowed18 = (18 * sampleRate) + 2 * (4_000 + 1_600)
        for (segment in segments18) {
            assertTrue(
                segment.size <= AudioPauseSegmenter.HARD_MAX_SAMPLES,
                "Segmento excede HARD_MAX_SAMPLES: ${segment.size}",
            )
            assertTrue(
                segment.size >= 17 * sampleRate,
                "Segmento recortó habla útil inesperadamente: ${segment.size}",
            )
            assertTrue(
                segment.size <= maxAllowed18,
                "Silencios largos extremos no fueron recortados: ${segment.size} > $maxAllowed18",
            )
        }
    }

    @Test
    fun `T2 audio Whisper de 25 s se procesa en 1 solo segmento y uno de 50 s en hasta 2 segmentos de hasta 30 s cortados en pausa`() {
        val sampleRate = 16_000

        // 25 s continuos (400_000 muestras <= 480_000) -> 1 solo segmento
        val speech25s = toneSamples(25 * sampleRate, amplitude = 8_000)
        val pcm25s = tempDir.resolve("continuous_25s.pcm")
        Files.write(pcm25s, toLittleEndianPcm16(speech25s))

        val segments25s = mutableListOf<FloatArray>()
        val count25s = AudioPauseSegmenter.readSegments(pcm25s.toString()) { index, total, samples ->
            assertEquals(segments25s.size, index)
            assertEquals(1, total)
            segments25s.add(samples.copyOf())
            true
        }
        assertEquals(1, count25s)
        assertEquals(1, segments25s.size)
        assertEquals(25 * sampleRate, segments25s.single().size)

        // 50 s con pausa breve (~0,3 s = 4_800 muestras) alrededor de los 27,5 s -> <= 2 segmentos <= 480_000 cortados en la pausa
        val part1 = toneSamples(27 * sampleRate + 8_000, amplitude = 8_000) // 27,5 s
        val briefPause = ShortArray(4_800) // 0,3 s dentro de [22 s..30 s]
        val part2 = toneSamples(22 * sampleRate + 3_200, amplitude = 8_000) // 22,2 s -> total 50 s
        val pcm50s = tempDir.resolve("speech_50s_pause_27s.pcm")
        Files.write(pcm50s, toLittleEndianPcm16(part1 + briefPause + part2))

        val segments50s = mutableListOf<FloatArray>()
        val count50s = AudioPauseSegmenter.readSegments(pcm50s.toString()) { index, total, samples ->
            assertEquals(segments50s.size, index)
            assertTrue(total <= 2, "Se esperaban <= 2 segmentos, total fue $total")
            segments50s.add(samples.copyOf())
            true
        }

        assertTrue(count50s in 1..2, "Se esperaban <= 2 segmentos, obtuvo $count50s")
        assertEquals(2, segments50s.size)
        for (segment in segments50s) {
            assertTrue(segment.isNotEmpty())
            assertTrue(
                segment.size <= AudioPauseSegmenter.HARD_MAX_SAMPLES,
                "Segmento de 50 s supera 480_000 muestras (30 s): ${segment.size}",
            )
        }
        // El primer corte debe quedar cerca de la pausa (~27,5 s..28 s), no antes de SEARCH_MIN_SAMPLES (22 s)
        assertTrue(
            segments50s[0].size in AudioPauseSegmenter.SEARCH_MIN_SAMPLES..AudioPauseSegmenter.HARD_MAX_SAMPLES,
            "Primer segmento fuera de ventana de pausa [352_000..480_000]: ${segments50s[0].size}",
        )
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
