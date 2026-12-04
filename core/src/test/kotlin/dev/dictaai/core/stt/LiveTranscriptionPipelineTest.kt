package dev.dictaai.core.stt

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.AudioFormatSpec
import dev.dictaai.core.audio.AudioRecorderPort
import dev.dictaai.core.audio.CaptureStartResult
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.audio.EphemeralAudioHandle
import dev.dictaai.core.audio.EphemeralAudioStore
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LiveTranscriptionPipelineTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T5 warmupActiveModel precarga modelo activo y transcribePending reutiliza sesion en vivo y solo lee cola`() {
        val sampleRate = 16_000
        val fixture = createFixture(
            installedIds = setOf("moonshine-base-es"),
            activeModelId = "moonshine-base-es",
        )

        // Iniciar grabación de 20 s: 12 s habla + 1 s silencio + 7 s habla
        val started = fixture.captureController.start(hasMicPermission = true) as CaptureStartResult.Started
        val audioFile = Path.of(fixture.audioStore.resolve(started.audioId).absolutePath)
        val part1 = toneSamples(12 * sampleRate, 8_000)
        val pause = ShortArray(1 * sampleRate)
        val part2 = toneSamples(7 * sampleRate, 8_000)
        Files.write(audioFile, toLittleEndianPcm16(part1 + pause + part2))

        // Precarga y apertura de sesión en vivo
        val family = fixture.controller.warmupAndBeginLiveSession(started.audioId, SttLanguageMode.SPANISH)
        assertEquals(SttEngineFamily.MOONSHINE, family)
        assertEquals(1, fixture.engine.loadCalls.size)

        // Procesar bloque en vivo (primeros 13 s = 12s habla + 1s silencio)
        fixture.engine.chunkResponses.add("Primera parte hola hola hola")
        val liveFloat = FloatArray(12 * sampleRate) { 0.25f }
        assertTrue(fixture.controller.submitLiveChunk(started.audioId, liveFloat, endSampleOffset = 13 * sampleRate))
        assertEquals(1, fixture.engine.transcribeCalls)

        // Detener grabación y finalizar con transcribePending: solo debe procesar cola (~7 s)
        fixture.captureController.onTick(20_000L)
        fixture.captureController.stop()
        fixture.engine.chunkResponses.add("Segunda parte final.")

        val outcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH)
        assertTrue(outcome is TranscriptionOutcome.Completed, "Se esperaba Completed y fue $outcome")
        val completed = outcome as TranscriptionOutcome.Completed

        assertEquals("Primera parte hola Segunda parte final.", completed.text)
        assertEquals(2, fixture.engine.transcribeCalls)
        // La segunda llamada solo recibió la cola (~7 s), no los 20 s completos
        assertTrue(fixture.engine.recordedChunkLengths[1] in (6 * sampleRate)..(8 * sampleRate))
        assertFalse(Files.exists(audioFile))
        assertEquals(1, fixture.history.listAll().size)
    }

    @Test
    fun `T5 backpressure maximo 2 bloques en vuelo rechaza tercero sin perder cola en disco`() {
        val sampleRate = 16_000
        val fixture = createFixture(
            installedIds = setOf("whisper-base"),
            activeModelId = "whisper-base",
        )

        val started = fixture.captureController.start(hasMicPermission = true) as CaptureStartResult.Started
        val audioFile = Path.of(fixture.audioStore.resolve(started.audioId).absolutePath)
        val fullPcm = toneSamples(50 * sampleRate, 8_000) // 50 s continuos
        Files.write(audioFile, toLittleEndianPcm16(fullPcm))

        fixture.controller.warmupAndBeginLiveSession(started.audioId, SttLanguageMode.SPANISH)

        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        fixture.engine.onTranscribeChunk = { idx, _ ->
            when (idx) {
                0 -> {
                    firstEntered.countDown()
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    "Bloque uno."
                }
                1 -> "Bloque dos."
                else -> "Cola restante."
            }
        }

        val executor = Executors.newFixedThreadPool(3)
        try {
            val f1 = executor.submit<Boolean> {
                fixture.controller.submitLiveChunk(started.audioId, FloatArray(10 * sampleRate) { 0.2f }, 10 * sampleRate)
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

            // Segundo bloque entra en espera (total en vuelo = 2)
            val f2 = executor.submit<Boolean> {
                fixture.controller.submitLiveChunk(started.audioId, FloatArray(10 * sampleRate) { 0.2f }, 20 * sampleRate)
            }
            // Breve pausa para asegurar que f2 incrementó queuedLiveChunks antes de f3
            Thread.sleep(50L)

            // Tercer bloque excede MAX_QUEUED_LIVE_CHUNKS=2 -> rechazado inmediatamente sin bloquear
            val f3Accepted = fixture.controller.submitLiveChunk(
                started.audioId,
                FloatArray(10 * sampleRate) { 0.2f },
                30 * sampleRate,
            )
            assertFalse(f3Accepted)

            releaseFirst.countDown()
            assertTrue(f1.get(5, TimeUnit.SECONDS))
            assertTrue(f2.get(5, TimeUnit.SECONDS))

            // Cuarto bloque posterior también se rechaza porque backpressureTripped impide saltarse 20s..30s
            assertFalse(
                fixture.controller.submitLiveChunk(
                    started.audioId,
                    FloatArray(10 * sampleRate) { 0.2f },
                    40 * sampleRate,
                ),
            )

            // Al parar, transcribePending procesa exactamente la cola [20 s .. 50 s] sin huecos
            fixture.captureController.onTick(50_000L)
            fixture.captureController.stop()

            val outcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH)
            assertTrue(outcome is TranscriptionOutcome.Completed)
            val completed = outcome as TranscriptionOutcome.Completed
            assertTrue(completed.text.startsWith("Bloque uno. Bloque dos. Cola restante."))
            // Suma de muestras recibidas por cola (~30 s) en <= 2 segmentos (<= 30 s cada uno)
            val tailSamplesTotal = fixture.engine.recordedChunkLengths.drop(2).sum()
            assertTrue(tailSamplesTotal >= 29 * sampleRate)
        } finally {
            releaseFirst.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `T5 cancelLiveSession cambio de modelo idioma o fallo cae a transcripcion completa desde offset 0`() {
        val sampleRate = 16_000
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny", "whisper-base"),
            activeModelId = "whisper-tiny",
        )

        // 1. Cancelación de sesión en vivo -> transcribe desde offset 0
        val s1 = fixture.captureController.start(hasMicPermission = true) as CaptureStartResult.Started
        val f1 = Path.of(fixture.audioStore.resolve(s1.audioId).absolutePath)
        Files.write(f1, toLittleEndianPcm16(toneSamples(6 * sampleRate, 8_000)))
        fixture.controller.beginLiveSession(s1.audioId, SttLanguageMode.SPANISH)
        fixture.engine.chunkResponses.add("Texto descartado")
        assertTrue(fixture.controller.submitLiveChunk(s1.audioId, FloatArray(4 * sampleRate) { 0.2f }, 4 * sampleRate))
        fixture.controller.cancelLiveSession()

        fixture.captureController.onTick(6_000L)
        fixture.captureController.stop()
        fixture.engine.chunkResponses.add("Texto completo tras cancelar")
        val o1 = fixture.controller.transcribePending(SttLanguageMode.SPANISH) as TranscriptionOutcome.Completed
        assertEquals("Texto completo tras cancelar", o1.text)
        assertTrue(fixture.engine.recordedChunkLengths.last() >= 5 * sampleRate)

        // 2. Cambio de idioma antes de parar -> invalida sesión en vivo y transcribe completo en nuevo idioma
        fixture.engine.recordedChunkLengths.clear()
        val s2 = fixture.captureController.start(hasMicPermission = true) as CaptureStartResult.Started
        val f2 = Path.of(fixture.audioStore.resolve(s2.audioId).absolutePath)
        Files.write(f2, toLittleEndianPcm16(toneSamples(6 * sampleRate, 8_000)))
        fixture.controller.beginLiveSession(s2.audioId, SttLanguageMode.SPANISH)
        fixture.engine.chunkResponses.add("Solo español")
        assertTrue(fixture.controller.submitLiveChunk(s2.audioId, FloatArray(4 * sampleRate) { 0.2f }, 4 * sampleRate))

        fixture.captureController.onTick(6_000L)
        fixture.captureController.stop()
        fixture.engine.chunkResponses.add("Full english audio")
        val o2 = fixture.controller.transcribePending(SttLanguageMode.ENGLISH) as TranscriptionOutcome.Completed
        assertEquals("Full english audio", o2.text)
        assertEquals("en", o2.effectiveLanguageCode)
        assertTrue(fixture.engine.recordedChunkLengths.last() >= 5 * sampleRate)

        // 3. Reintento tras error en la cola -> primer intento falla, segundo reintenta completo desde offset 0
        fixture.engine.recordedChunkLengths.clear()
        val s3 = fixture.captureController.start(hasMicPermission = true) as CaptureStartResult.Started
        val f3 = Path.of(fixture.audioStore.resolve(s3.audioId).absolutePath)
        Files.write(f3, toLittleEndianPcm16(toneSamples(6 * sampleRate, 8_000)))
        fixture.controller.beginLiveSession(s3.audioId, SttLanguageMode.SPANISH)
        fixture.engine.chunkResponses.add("Primera mitad")
        assertTrue(fixture.controller.submitLiveChunk(s3.audioId, FloatArray(3 * sampleRate) { 0.2f }, 3 * sampleRate))

        fixture.captureController.onTick(6_000L)
        fixture.captureController.stop()
        fixture.engine.onTranscribeChunk = { _, _ -> throw RuntimeException("fallo temporal") }
        val failOutcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH)
        assertEquals(TranscriptionOutcome.Failed(TranscriptionError.DECODE_FAILED), failOutcome)
        assertTrue(Files.exists(f3))

        // Reintento exitoso desde offset 0
        fixture.engine.onTranscribeChunk = null
        fixture.engine.chunkResponses.add("Reintento completo exitoso")
        val retryOutcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH) as TranscriptionOutcome.Completed
        assertEquals("Reintento completo exitoso", retryOutcome.text)
        assertTrue(fixture.engine.recordedChunkLengths.last() >= 5 * sampleRate)
        assertFalse(Files.exists(f3))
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

    private fun createFixture(
        installedIds: Set<String>,
        activeModelId: String?,
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("audio_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val captureController = AudioCaptureController(audioStore, NoOpRecorder())
        val storage = FakeCatalogStorage(installedIds.toMutableSet(), activeModelId)
        val catalogController = SttCatalogController(
            storage = storage,
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val locator = FakeModelLocator().apply {
            installedIds.forEach { dirs[it] = "/fake/models/$it" }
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
        )
        return Fixture(
            audioStore = audioStore,
            captureController = captureController,
            engine = engine,
            history = history,
            controller = controller,
        )
    }

    private class Fixture(
        val audioStore: TempFileAudioStore,
        val captureController: AudioCaptureController,
        val engine: FakeSttEngine,
        val history: FakeHistoryRepository,
        val controller: OfflineTranscriptionController,
    )

    private class NoOpRecorder : AudioRecorderPort {
        override fun start(handle: EphemeralAudioHandle) = Unit
        override fun stop() = Unit
    }

    private class TempFileAudioStore(private val root: Path) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()

        override fun create(): EphemeralAudioHandle {
            val id = "live-audio-${seq++}"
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
        data class LoadCall(val spec: SttModelSpec, val modelDir: String, val languageCode: String)

        val loadCalls = mutableListOf<LoadCall>()
        val chunkResponses = ArrayDeque<String>()
        val recordedChunkLengths = mutableListOf<Int>()
        var onTranscribeChunk: ((callIndex: Int, samples: FloatArray) -> String)? = null
        var transcribeCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) {
            loadCalls.add(LoadCall(spec, modelDir, languageCode))
        }

        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
            assertEquals(16_000, sampleRateHz)
            recordedChunkLengths.add(samples.size)
            val index = transcribeCalls++
            onTranscribeChunk?.let { return it(index, samples) }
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
