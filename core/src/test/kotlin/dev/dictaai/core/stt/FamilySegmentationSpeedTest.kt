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
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FamilySegmentationSpeedTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T1 WHISPER 25 s llama transcribeChunk una sola vez y 50 s con pausa en 28 s hace 2 llamadas de hasta 480000 muestras`() {
        val sampleRate = 16_000

        // 1. Audio de 25 s de habla -> 1 sola llamada
        val fixture25 = createFixture(modelId = "whisper-tiny")
        fixture25.engine.chunkResponses.add("Texto veinticinco segundos")
        fixture25.recordPcmSamples(toneSamples(25 * sampleRate, amplitude = 8_000))

        val outcome25 = fixture25.controller.transcribePending(SttLanguageMode.SPANISH)
        assertInstanceOf(TranscriptionOutcome.Completed::class.java, outcome25)
        assertEquals(1, fixture25.engine.transcribeCalls)
        assertEquals(1, fixture25.engine.chunkSizes.size)
        assertTrue(fixture25.engine.chunkSizes.single() <= 480_000)

        // 2. Audio de 50 s con pausa a los ~28 s -> 2 llamadas <= 480_000 muestras
        val fixture50 = createFixture(modelId = "whisper-tiny")
        fixture50.engine.chunkResponses.addAll(listOf("Primera mitad", "Segunda mitad"))
        val speechA = toneSamples(28 * sampleRate, amplitude = 8_000)
        val pause = ShortArray(1 * sampleRate) // 1 s de pausa a los ~28 s
        val speechB = toneSamples(21 * sampleRate, amplitude = 8_000)
        fixture50.recordPcmSamples(speechA + pause + speechB)

        val outcome50 = fixture50.controller.transcribePending(SttLanguageMode.SPANISH)
        assertInstanceOf(TranscriptionOutcome.Completed::class.java, outcome50)
        assertEquals(2, fixture50.engine.transcribeCalls)
        assertEquals(2, fixture50.engine.chunkSizes.size)
        for (size in fixture50.engine.chunkSizes) {
            assertTrue(size <= 480_000, "Segmento Whisper excede 480_000 muestras: $size")
        }
    }

    @Test
    fun `T1 MOONSHINE 45 s se divide en segmentos de hasta 480000 muestras concatenando el texto y silencio puro devuelve NoSpeechDetected`() {
        val sampleRate = 16_000

        // 1. Audio de 45 s de habla con 2 s de silencio inicial y final -> segmentos <= 30 s (480_000 muestras)
        val fixture45 = createFixture(modelId = "moonshine-base-es")
        fixture45.engine.chunkResponses.addAll(
            listOf("Primera parte Moonshine", "Segunda parte Moonshine"),
        )
        val leadingSilence = ShortArray(2 * sampleRate)
        val speech45 = toneSamples(45 * sampleRate, amplitude = 8_000)
        val trailingSilence = ShortArray(2 * sampleRate)
        fixture45.recordPcmSamples(leadingSilence + speech45 + trailingSilence)

        val outcome45 = fixture45.controller.transcribePending(SttLanguageMode.SPANISH)
        val completed = assertInstanceOf(TranscriptionOutcome.Completed::class.java, outcome45)
        assertTrue(
            fixture45.engine.transcribeCalls >= 2,
            "Moonshine 45 s debe dividirse en al menos 2 segmentos (actual=${fixture45.engine.transcribeCalls})",
        )
        assertEquals(fixture45.engine.transcribeCalls, fixture45.engine.chunkSizes.size)
        for (size in fixture45.engine.chunkSizes) {
            assertTrue(size in 1..480_000, "Segmento Moonshine fuera de rango [1..480_000]: $size")
        }
        assertEquals("Primera parte Moonshine Segunda parte Moonshine", completed.text)

        // 2. Audio 100% silencioso -> NoSpeechDetected y 0 llamadas al motor
        val fixtureSilent = createFixture(modelId = "moonshine-base-es")
        fixtureSilent.recordPcmSamples(ShortArray(3 * sampleRate))

        val outcomeSilent = fixtureSilent.controller.transcribePending(SttLanguageMode.SPANISH)
        assertEquals(TranscriptionOutcome.NoSpeechDetected(languageFallbackNotice = null), outcomeSilent)
        assertEquals(0, fixtureSilent.engine.transcribeCalls)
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

    private fun createFixture(modelId: String): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("family_audio_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val captureController = AudioCaptureController(audioStore, NoOpRecorder())

        val storage = FakeCatalogStorage(
            installedModels = mutableSetOf(modelId),
            activeModelId = modelId,
        )
        val catalogController = SttCatalogController(
            storage = storage,
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val locator = FakeModelLocator().apply {
            dirs[modelId] = "/fake/models/$modelId"
        }
        val engine = RecordingSttEngine()
        val history = FakeHistoryRepository()

        val controller = OfflineTranscriptionController(
            captureController = captureController,
            catalogController = catalogController,
            modelLocator = locator,
            engine = engine,
            historyRepository = history,
            clockMs = { 1_700_000_000_000L },
        )

        return Fixture(captureController, audioStore, engine, controller)
    }

    private class Fixture(
        val captureController: AudioCaptureController,
        val audioStore: TempFileAudioStore,
        val engine: RecordingSttEngine,
        val controller: OfflineTranscriptionController,
    ) {
        fun recordPcmSamples(samples: ShortArray) {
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
            val id = "family-audio-${seq++}"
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

    private class RecordingSttEngine : SttEnginePort {
        val chunkResponses = ArrayDeque<String>()
        val chunkSizes = mutableListOf<Int>()
        var transcribeCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) = Unit

        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
            assertEquals(16_000, sampleRateHz)
            transcribeCalls++
            chunkSizes.add(samples.size)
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
        override fun listAll(): List<DictationEntry> = items.values.toList()
        override fun deleteById(id: String): Boolean = items.remove(id) != null
        override fun clearAll() = items.clear()
    }
}
