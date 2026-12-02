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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OfflineTranscriptionReviewFixesTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `unloadEngine durante transcripcion activa difiere engine unload al finalizar transcribePending`() {
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
            chunkSamples = 4,
            maxSamples = 100,
        )
        fixture.recordValidAudio(sampleCount = 8) // 2 chunks

        val enteredChunk = CountDownLatch(1)
        val releaseChunk = CountDownLatch(1)
        fixture.engine.onTranscribeChunk = { _, _ ->
            enteredChunk.countDown()
            assertTrue(releaseChunk.await(5, TimeUnit.SECONDS))
            "parcial"
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<TranscriptionOutcome> {
                fixture.controller.transcribePending(SttLanguageMode.SPANISH)
            }
            assertTrue(enteredChunk.await(5, TimeUnit.SECONDS))

            assertTrue(fixture.controller.cancelTranscription())
            assertFalse(fixture.controller.unloadEngine())
            assertEquals(0, fixture.engine.unloadCalls)

            releaseChunk.countDown()
            val outcome = future.get(5, TimeUnit.SECONDS)

            assertEquals(TranscriptionOutcome.Cancelled, outcome)
            assertEquals(1, fixture.engine.unloadCalls)
            assertFalse(fixture.controller.isBusy)
            assertEquals(TranscriptionState.Idle, fixture.controller.state)
        } finally {
            releaseChunk.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `withEngineUnloaded evita TOCTOU en reposo y retorna null durante transcripcion activa`() {
        // Parte 1: en reposo, withEngineUnloaded descarga motor antes del bloque y serializa con transcribePending
        val idleFixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
            chunkSamples = 4,
            maxSamples = 100,
        )
        idleFixture.recordValidAudio(sampleCount = 4)
        idleFixture.engine.chunkResponses.add("texto serializado")

        val events = Collections.synchronizedList(mutableListOf<String>())
        idleFixture.engine.onUnload = { events.add("unload") }
        idleFixture.engine.onEnsureLoaded = { events.add("ensureLoaded") }

        val enteredBlock = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val unloadFuture = executor.submit<String?> {
                idleFixture.controller.withEngineUnloaded {
                    events.add("block-start")
                    enteredBlock.countDown()
                    assertTrue(releaseBlock.await(5, TimeUnit.SECONDS))
                    events.add("block-end")
                    "resultado-bloque"
                }
            }
            assertTrue(enteredBlock.await(5, TimeUnit.SECONDS))
            assertEquals(1, idleFixture.engine.unloadCalls)

            val transcribeFuture = executor.submit<TranscriptionOutcome> {
                idleFixture.controller.transcribePending(SttLanguageMode.SPANISH)
            }
            // Da margen a que transcribePending intente entrar y confirme que espera sin devolver AlreadyTranscribing
            Thread.sleep(100)
            assertFalse(transcribeFuture.isDone)
            assertEquals(0, idleFixture.engine.loadCalls.size)

            releaseBlock.countDown()
            assertEquals("resultado-bloque", unloadFuture.get(5, TimeUnit.SECONDS))

            val transcribeOutcome = transcribeFuture.get(5, TimeUnit.SECONDS)
            assertNotEquals(TranscriptionOutcome.AlreadyTranscribing, transcribeOutcome)
            assertTrue(transcribeOutcome is TranscriptionOutcome.Completed)
            assertEquals(listOf("unload", "block-start", "block-end", "ensureLoaded"), events)
        } finally {
            releaseBlock.countDown()
            executor.shutdownNow()
        }

        // Parte 2: mientras transcribePending está transcribiendo, withEngineUnloaded retorna null sin tocar motor
        val busyFixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
            chunkSamples = 4,
            maxSamples = 100,
        )
        busyFixture.recordValidAudio(sampleCount = 4)

        val enteredTranscribe = CountDownLatch(1)
        val releaseTranscribe = CountDownLatch(1)
        busyFixture.engine.onTranscribeChunk = { _, _ ->
            enteredTranscribe.countDown()
            assertTrue(releaseTranscribe.await(5, TimeUnit.SECONDS))
            "listo"
        }

        val busyExecutor = Executors.newSingleThreadExecutor()
        try {
            val activeFuture = busyExecutor.submit<TranscriptionOutcome> {
                busyFixture.controller.transcribePending(SttLanguageMode.SPANISH)
            }
            assertTrue(enteredTranscribe.await(5, TimeUnit.SECONDS))

            var blockExecuted = false
            val unloadResult = busyFixture.controller.withEngineUnloaded {
                blockExecuted = true
                "no-debe-ejecutarse"
            }

            assertNull(unloadResult)
            assertFalse(blockExecuted)
            assertEquals(0, busyFixture.engine.unloadCalls)

            releaseTranscribe.countDown()
            assertTrue(activeFuture.get(5, TimeUnit.SECONDS) is TranscriptionOutcome.Completed)
        } finally {
            releaseTranscribe.countDown()
            busyExecutor.shutdownNow()
        }
    }

    private fun createFixture(
        installedIds: Set<String>,
        activeModelId: String?,
        clockValue: Long = 1_700_000_000_000L,
        chunkSamples: Int = Pcm16ChunkReader.DEFAULT_CHUNK_SAMPLES,
        maxSamples: Int = Pcm16ChunkReader.DEFAULT_MAX_SAMPLES,
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("audio_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val captureController = AudioCaptureController(audioStore, NoOpRecorderPort())

        val storage = FakeCatalogStorage(
            installedModels = installedIds.toMutableSet(),
            activeModelId = activeModelId,
        )
        val catalogController = SttCatalogController(
            storage = storage,
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val locator = FakeModelLocator().apply {
            installedIds.forEach { id -> dirs[id] = "/fake/models/$id" }
        }
        val engine = FakeSttEngine()
        val history = FakeHistoryRepository()
        val controller = OfflineTranscriptionController(
            captureController = captureController,
            catalogController = catalogController,
            modelLocator = locator,
            engine = engine,
            historyRepository = history,
            clockMs = { clockValue },
            chunkSamples = chunkSamples,
            maxSamples = maxSamples,
        )
        return Fixture(
            audioStore = audioStore,
            captureController = captureController,
            engine = engine,
            controller = controller,
        )
    }

    private class Fixture(
        val audioStore: TempFileAudioStore,
        val captureController: AudioCaptureController,
        val engine: FakeSttEngine,
        val controller: OfflineTranscriptionController,
    ) {
        fun recordValidAudio(
            sampleCount: Int,
            format: AudioFormatSpec = AudioFormatSpec(),
        ): Path {
            val samples = ShortArray(sampleCount) { ((it + 1) * 500).toShort() }
            val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { bytes.putShort(it) }
            audioStore.nextFormat = format
            val started = captureController.start(hasMicPermission = true) as CaptureStartResult.Started
            val handle = audioStore.resolve(started.audioId)
            val path = Path.of(handle.absolutePath)
            Files.write(path, bytes.array())
            captureController.onTick(1_000L)
            val completed = captureController.stop()
            assertTrue(completed is CaptureState.Completed)
            return path
        }
    }

    private class TempFileAudioStore(private val root: Path) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()
        var nextFormat: AudioFormatSpec = AudioFormatSpec()

        override fun create(): EphemeralAudioHandle {
            val id = "audio-${seq++}"
            val file = root.resolve("$id.pcm")
            Files.write(file, byteArrayOf())
            val handle = EphemeralAudioHandle(
                audioId = id,
                absolutePath = file.toAbsolutePath().toString(),
                format = nextFormat,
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

        override fun purgeOrphans(): Int {
            val count = handles.size
            handles.values.forEach { Files.deleteIfExists(Path.of(it.absolutePath)) }
            handles.clear()
            return count
        }
    }

    private class NoOpRecorderPort : AudioRecorderPort {
        override fun start(handle: EphemeralAudioHandle) = Unit
        override fun stop() = Unit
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
        var onEnsureLoaded: (() -> Unit)? = null
        var onTranscribeChunk: ((callIndex: Int, samples: FloatArray) -> String)? = null
        var onUnload: (() -> Unit)? = null
        var transcribeCalls = 0
        var unloadCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) {
            onEnsureLoaded?.invoke()
            loadCalls.add(LoadCall(spec, modelDir, languageCode))
        }

        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
            assertEquals(16_000, sampleRateHz)
            val index = transcribeCalls++
            onTranscribeChunk?.let { return it(index, samples) }
            return if (chunkResponses.isEmpty()) "" else chunkResponses.removeFirst()
        }

        override fun unload() {
            unloadCalls++
            onUnload?.invoke()
        }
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
