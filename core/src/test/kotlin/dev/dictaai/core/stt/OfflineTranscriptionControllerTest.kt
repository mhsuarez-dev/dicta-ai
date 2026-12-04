package dev.dictaai.core.stt

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.AudioFormatSpec
import dev.dictaai.core.audio.AudioRecorderPort
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.audio.EphemeralAudioHandle
import dev.dictaai.core.audio.EphemeralAudioStore
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OfflineTranscriptionControllerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `C1 flujo feliz Whisper multichunk une chunks no vacios borra audio y guarda historial`() {
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
            clockValue = 1_700_000_123_000L,
            chunkSamples = 4,
            maxSamples = 100,
        )
        val audioFile = fixture.recordValidAudio(sampleCount = 10)
        fixture.engine.chunkResponses.addAll(listOf("  Hola mundo  ", "   \n", "  desde dicta  "))

        val progressEvents = mutableListOf<Pair<Int, Int>>()
        val outcome = fixture.controller.transcribePending(
            languageMode = SttLanguageMode.SPANISH,
        ) { completed, total ->
            progressEvents.add(completed to total)
        }

        assertEquals(
            TranscriptionOutcome.Completed(
                text = "Hola mundo desde dicta",
                modelId = "whisper-tiny",
                effectiveLanguageCode = "es",
                historySaved = true,
                languageFallbackNotice = null,
                tailChunksCount = 3,
            ),
            outcome,
        )
        assertEquals(1, fixture.engine.loadCalls.size)
        assertEquals("whisper-tiny", fixture.engine.loadCalls.single().spec.id)
        assertEquals("es", fixture.engine.loadCalls.single().languageCode)
        assertEquals(3, fixture.engine.transcribeCalls)
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progressEvents)

        assertFalse(Files.exists(audioFile))
        assertEquals(CaptureState.Idle, fixture.captureController.state)
        assertFalse(fixture.controller.isBusy)
        assertEquals(TranscriptionState.Idle, fixture.controller.state)

        val entries = fixture.history.listAll()
        assertEquals(1, entries.size)
        assertEquals("Hola mundo desde dicta", entries.single().finalText)
        assertEquals("es", entries.single().languageCode)
        assertEquals(1_700_000_123_000L, entries.single().createdAtEpochMs)
        assertTrue(entries.single().engineName.isNotBlank())
    }

    @Test
    fun `C1 moonshine-base-es fuerza idioma es con aviso en ENGLISH y AUTO tanto con habla como sin habla`() {
        val fixture = createFixture(
            installedIds = setOf("moonshine-base-es"),
            activeModelId = "moonshine-base-es",
            chunkSamples = 8,
            maxSamples = 100,
        )

        // Modo ENGLISH -> fuerza "es" y emite aviso en Completed
        val firstAudio = fixture.recordValidAudio(sampleCount = 4)
        fixture.engine.chunkResponses.add("Texto en español")
        val englishOutcome = fixture.controller.transcribePending(SttLanguageMode.ENGLISH)

        assertTrue(englishOutcome is TranscriptionOutcome.Completed)
        val completed = englishOutcome as TranscriptionOutcome.Completed
        assertEquals("moonshine-base-es", completed.modelId)
        assertEquals("es", completed.effectiveLanguageCode)
        assertEquals("Texto en español", completed.text)
        assertTrue(completed.historySaved)
        assertNotNull(completed.languageFallbackNotice)
        assertTrue(completed.languageFallbackNotice!!.isNotBlank())
        assertEquals("es", fixture.engine.loadCalls.last().languageCode)
        assertEquals("es", fixture.history.listAll().single().languageCode)
        assertFalse(Files.exists(firstAudio))

        // Modo AUTO sin habla -> fuerza "es" y emite aviso en NoSpeechDetected
        val secondAudio = fixture.recordValidAudio(sampleCount = 4)
        fixture.engine.chunkResponses.add("   ")
        val autoEmptyOutcome = fixture.controller.transcribePending(SttLanguageMode.AUTO)

        assertTrue(autoEmptyOutcome is TranscriptionOutcome.NoSpeechDetected)
        val noSpeech = autoEmptyOutcome as TranscriptionOutcome.NoSpeechDetected
        assertNotNull(noSpeech.languageFallbackNotice)
        assertTrue(noSpeech.languageFallbackNotice!!.isNotBlank())
        assertEquals("es", fixture.engine.loadCalls.last().languageCode)
        assertEquals(1, fixture.history.listAll().size)
        assertFalse(Files.exists(secondAudio))

        // Modo SPANISH -> sin aviso de respaldo
        fixture.recordValidAudio(sampleCount = 4)
        fixture.engine.chunkResponses.add("Sin aviso")
        val spanishOutcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH) as TranscriptionOutcome.Completed
        assertNull(spanishOutcome.languageFallbackNotice)
    }

    @Test
    fun `C1 ADV-SABOTEADOR-2 fallo al guardar historial aun borra audio efimero y retorna Completed con historySaved false`() {
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
        )
        fixture.history.failOnSave = IOException("disco solo lectura")
        val audioFile = fixture.recordValidAudio(sampleCount = 4)
        fixture.engine.chunkResponses.add("Dictado importante")

        val outcome = fixture.controller.transcribePending(SttLanguageMode.SPANISH)

        assertEquals(
            TranscriptionOutcome.Completed(
                text = "Dictado importante",
                modelId = "whisper-tiny",
                effectiveLanguageCode = "es",
                historySaved = false,
                languageFallbackNotice = null,
                tailChunksCount = 1,
            ),
            outcome,
        )
        assertFalse(Files.exists(audioFile))
        assertEquals(CaptureState.Idle, fixture.captureController.state)
        assertTrue(fixture.history.listAll().isEmpty())
    }

    @Test
    fun `C2 ADV-BORDES-2 audio de 0 bytes 1 byte o silencio retorna NoSpeechDetected borra audio y no guarda historial`() {
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
            chunkSamples = 4,
            maxSamples = 100,
        )

        // 0 bytes
        val zeroByteFile = fixture.recordRawAudio(byteArrayOf())
        val zeroOutcome = fixture.controller.transcribePending()
        assertEquals(TranscriptionOutcome.NoSpeechDetected(languageFallbackNotice = null), zeroOutcome)
        assertFalse(Files.exists(zeroByteFile))
        assertEquals(CaptureState.Idle, fixture.captureController.state)
        assertTrue(fixture.history.listAll().isEmpty())

        // 1 byte impar
        val oneByteFile = fixture.recordRawAudio(byteArrayOf(0x11))
        val oneOutcome = fixture.controller.transcribePending()
        assertEquals(TranscriptionOutcome.NoSpeechDetected(languageFallbackNotice = null), oneOutcome)
        assertFalse(Files.exists(oneByteFile))
        assertEquals(CaptureState.Idle, fixture.captureController.state)
        assertTrue(fixture.history.listAll().isEmpty())

        // Audio válido pero motor solo devuelve espacios y saltos de línea
        val blankSpeechFile = fixture.recordValidAudio(sampleCount = 6)
        fixture.engine.chunkResponses.addAll(listOf("   \n", ""))
        val blankOutcome = fixture.controller.transcribePending()
        assertEquals(TranscriptionOutcome.NoSpeechDetected(languageFallbackNotice = null), blankOutcome)
        assertFalse(Files.exists(blankSpeechFile))
        assertEquals(CaptureState.Idle, fixture.captureController.state)
        assertTrue(fixture.history.listAll().isEmpty())
    }

    @Test
    fun `C2 fallos previos sin modelo no listo formato invalido o error de carga conservan audio pendiente`() {
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = null,
        )

        // Sin audio pendiente
        assertEquals(TranscriptionOutcome.NoAudioPending, fixture.controller.transcribePending())
        assertEquals(0, fixture.engine.loadCalls.size)

        // Con audio pendiente, sin modelo activo -> NO_ACTIVE_MODEL
        val audioFile = fixture.recordValidAudio(sampleCount = 4)
        assertEquals(
            TranscriptionOutcome.Failed(TranscriptionError.NO_ACTIVE_MODEL),
            fixture.controller.transcribePending(),
        )
        assertTrue(Files.exists(audioFile))
        assertTrue(fixture.captureController.state is CaptureState.Completed)

        // Modelo activo seleccionado pero carpeta borrada en disco -> MODEL_NOT_READY
        fixture.storage.activeModelId = "whisper-tiny"
        fixture.locator.dirs.remove("whisper-tiny")
        assertEquals(
            TranscriptionOutcome.Failed(TranscriptionError.MODEL_NOT_READY),
            fixture.controller.transcribePending(),
        )
        assertTrue(Files.exists(audioFile))
        assertTrue(fixture.captureController.state is CaptureState.Completed)

        // Formato != 16kHz/mono/16bit -> INVALID_AUDIO
        fixture.locator.dirs["whisper-tiny"] = "/fake/models/whisper-tiny"
        fixture.captureController.discardPending()
        val badFormatFile = fixture.recordValidAudio(
            sampleCount = 4,
            format = AudioFormatSpec(sampleRateHz = 44_100, channels = 1, bitsPerSample = 16),
        )
        assertEquals(
            TranscriptionOutcome.Failed(TranscriptionError.INVALID_AUDIO),
            fixture.controller.transcribePending(),
        )
        assertTrue(Files.exists(badFormatFile))
        assertTrue(fixture.captureController.state is CaptureState.Completed)

        // Fallo en ensureLoaded -> ENGINE_LOAD_FAILED
        fixture.captureController.discardPending()
        val validAudio = fixture.recordValidAudio(sampleCount = 4)
        fixture.engine.loadFailure = IllegalStateException("modelo corrupto")
        assertEquals(
            TranscriptionOutcome.Failed(TranscriptionError.ENGINE_LOAD_FAILED),
            fixture.controller.transcribePending(),
        )
        assertTrue(Files.exists(validAudio))
        assertTrue(fixture.captureController.state is CaptureState.Completed)
        assertFalse(fixture.controller.isBusy)
        assertEquals(TranscriptionState.Idle, fixture.controller.state)
    }

    @Test
    fun `C2 ADV-SABOTEADOR-1 fallo en segundo chunk y cancelacion entre chunks no guardan parcial y conservan audio`() {
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
            chunkSamples = 4,
            maxSamples = 100,
        )
        val audioFile = fixture.recordValidAudio(sampleCount = 8) // 2 chunks

        // 1. Error en 2o chunk -> DECODE_FAILED, sin historial parcial, audio conservado
        fixture.engine.onTranscribeChunk = { callIndex, _ ->
            if (callIndex == 0) "texto parcial" else throw RuntimeException("fallo onnx")
        }
        val decodeFail = fixture.controller.transcribePending()
        assertEquals(TranscriptionOutcome.Failed(TranscriptionError.DECODE_FAILED), decodeFail)
        assertTrue(fixture.history.listAll().isEmpty())
        assertFalse(fixture.controller.isBusy)
        assertEquals(TranscriptionState.Idle, fixture.controller.state)
        assertTrue(Files.exists(audioFile))
        assertTrue(fixture.captureController.state is CaptureState.Completed)

        // 2. Cancelacion entre 1o y 2o chunk -> Cancelled, sin historial parcial, audio conservado
        var secondChunkCalled = false
        fixture.engine.transcribeCalls = 0
        fixture.engine.onTranscribeChunk = { callIndex, _ ->
            if (callIndex == 0) {
                fixture.controller.cancelTranscription()
                "parcial cancelado"
            } else {
                secondChunkCalled = true
                "no deberia ejecutarse"
            }
        }
        val cancelled = fixture.controller.transcribePending()
        assertEquals(TranscriptionOutcome.Cancelled, cancelled)
        assertFalse(secondChunkCalled)
        assertTrue(fixture.history.listAll().isEmpty())
        assertFalse(fixture.controller.isBusy)
        assertEquals(TranscriptionState.Idle, fixture.controller.state)
        assertTrue(Files.exists(audioFile))
        assertTrue(fixture.captureController.state is CaptureState.Completed)
    }

    @Test
    fun `Prohibido ADV-BORDES-3 llamada concurrente retorna AlreadyTranscribing y unloadEngine bloquea mientras esta ocupado`() {
        val fixture = createFixture(
            installedIds = setOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
            chunkSamples = 4,
            maxSamples = 100,
        )
        val audioFile = fixture.recordValidAudio(sampleCount = 4)

        val enteredEngine = CountDownLatch(1)
        val releaseEngine = CountDownLatch(1)
        fixture.engine.onTranscribeChunk = { _, _ ->
            enteredEngine.countDown()
            assertTrue(releaseEngine.await(5, TimeUnit.SECONDS))
            "Listo"
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<TranscriptionOutcome> {
                fixture.controller.transcribePending(SttLanguageMode.SPANISH)
            }
            assertTrue(enteredEngine.await(5, TimeUnit.SECONDS))

            assertTrue(fixture.controller.isBusy)
            assertTrue(fixture.controller.state is TranscriptionState.Transcribing)

            // Llamada concurrente -> AlreadyTranscribing sin tocar motor
            val loadCallsBefore = fixture.engine.loadCalls.size
            val transcribeCallsBefore = fixture.engine.transcribeCalls
            assertEquals(
                TranscriptionOutcome.AlreadyTranscribing,
                fixture.controller.transcribePending(SttLanguageMode.SPANISH),
            )
            assertEquals(loadCallsBefore, fixture.engine.loadCalls.size)
            assertEquals(transcribeCallsBefore, fixture.engine.transcribeCalls)

            // unloadEngine mientras ocupado -> false y no descarga motor
            assertFalse(fixture.controller.unloadEngine())
            assertEquals(0, fixture.engine.unloadCalls)

            releaseEngine.countDown()
            val finished = future.get(5, TimeUnit.SECONDS)
            assertTrue(finished is TranscriptionOutcome.Completed)
            assertFalse(Files.exists(audioFile))
            assertFalse(fixture.controller.isBusy)
            assertEquals(TranscriptionState.Idle, fixture.controller.state)

            // En reposo unloadEngine -> true y llama engine.unload()
            assertTrue(fixture.controller.unloadEngine())
            assertEquals(1, fixture.engine.unloadCalls)
        } finally {
            releaseEngine.countDown()
            executor.shutdownNow()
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
            storage = storage,
            locator = locator,
            engine = engine,
            history = history,
            controller = controller,
        )
    }

    private class Fixture(
        val audioStore: TempFileAudioStore,
        val captureController: AudioCaptureController,
        val storage: FakeCatalogStorage,
        val locator: FakeModelLocator,
        val engine: FakeSttEngine,
        val history: FakeHistoryRepository,
        val controller: OfflineTranscriptionController,
    ) {
        fun recordValidAudio(
            sampleCount: Int,
            format: AudioFormatSpec = AudioFormatSpec(),
        ): Path {
            val samples = ShortArray(sampleCount) { ((it + 1) * 500).toShort() }
            val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { bytes.putShort(it) }
            return recordRawAudio(bytes.array(), format)
        }

        fun recordRawAudio(
            rawBytes: ByteArray,
            format: AudioFormatSpec = AudioFormatSpec(),
        ): Path {
            audioStore.nextFormat = format
            val started = captureController.start(hasMicPermission = true) as dev.dictaai.core.audio.CaptureStartResult.Started
            val handle = audioStore.resolve(started.audioId)
            val path = Path.of(handle.absolutePath)
            Files.write(path, rawBytes)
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
        var loadFailure: Throwable? = null
        var onTranscribeChunk: ((callIndex: Int, samples: FloatArray) -> String)? = null
        var transcribeCalls = 0
        var unloadCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) {
            loadCalls.add(LoadCall(spec, modelDir, languageCode))
            loadFailure?.let { throw it }
        }

        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
            assertEquals(16_000, sampleRateHz)
            val index = transcribeCalls++
            onTranscribeChunk?.let { return it(index, samples) }
            return if (chunkResponses.isEmpty()) "" else chunkResponses.removeFirst()
        }

        override fun unload() {
            unloadCalls++
        }
    }

    private class FakeHistoryRepository : DictationHistoryRepository {
        private val items = linkedMapOf<String, DictationEntry>()
        var failOnSave: Throwable? = null

        override fun save(entry: DictationEntry): DictationEntry {
            failOnSave?.let { throw it }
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
