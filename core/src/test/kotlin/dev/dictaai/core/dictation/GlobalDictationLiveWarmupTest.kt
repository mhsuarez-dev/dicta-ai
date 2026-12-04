package dev.dictaai.core.dictation

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.AudioFormatSpec
import dev.dictaai.core.audio.AudioRecorderPort
import dev.dictaai.core.audio.EphemeralAudioHandle
import dev.dictaai.core.audio.EphemeralAudioStore
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import dev.dictaai.core.stt.ArchiveExtractOutcome
import dev.dictaai.core.stt.ArtifactDownloadOutcome
import dev.dictaai.core.stt.CancellableHandle
import dev.dictaai.core.stt.DiskModelState
import dev.dictaai.core.stt.OfflineTranscriptionController
import dev.dictaai.core.stt.SttArchiveExtractor
import dev.dictaai.core.stt.SttArtifactDownloader
import dev.dictaai.core.stt.SttArtifactSpec
import dev.dictaai.core.stt.SttCatalogController
import dev.dictaai.core.stt.SttEngineFamily
import dev.dictaai.core.stt.SttEnginePort
import dev.dictaai.core.stt.SttLanguageMode
import dev.dictaai.core.stt.SttModelLocator
import dev.dictaai.core.stt.SttModelSpec
import dev.dictaai.core.stt.SttModelStorage
import dev.dictaai.core.stt.TranscriptionOutcome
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

class GlobalDictationLiveWarmupTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T6 iniciar grabacion dispara warmup y sesion en vivo y detener reutiliza bloques en vivo`() {
        val sampleRate = 16_000
        val fixture = createFixture()

        val startedEvents = mutableListOf<Pair<String, SttLanguageMode>>()
        var stoppedCount = 0
        val coordinator = GlobalDictationCoordinator(
            captureController = fixture.captureController,
            transcriptionController = fixture.transcriptionController,
            focusPort = fixture.focusPort,
            clipboardPort = fixture.clipboardPort,
            permissionsProvider = { allPermissions() },
            languageProvider = { SttLanguageMode.SPANISH },
            onLiveRecordingStarted = { audioId, lang ->
                startedEvents.add(audioId to lang)
                val family = fixture.transcriptionController.warmupAndBeginLiveSession(audioId, lang)
                assertEquals(SttEngineFamily.MOONSHINE, family)
            },
            onLiveRecordingStopped = { stoppedCount++ },
        )

        // Al iniciar grabación, se dispara precarga inmediatamente antes de parar
        val recState = coordinator.onPrimaryTap()
        assertInstanceOf(FloatingDictationState.Recording::class.java, recState)
        assertEquals(1, startedEvents.size)
        assertEquals(1, fixture.engine.loadCalls.size)

        val audioId = startedEvents.single().first
        val audioPath = fixture.recorder.lastAudioPath!!
        // Simula 15 s grabados (10 s en vivo + 5 s cola)
        Files.write(audioPath, toLittleEndianPcm16(toneSamples(15 * sampleRate, 8_000)))
        fixture.engine.chunkResponses.add("Hola mundo")
        assertTrue(
            fixture.transcriptionController.submitLiveChunk(
                audioId = audioId,
                samples = FloatArray(10 * sampleRate) { 0.25f },
                endSampleOffset = 10 * sampleRate,
            ),
        )

        coordinator.onCaptureTick(15_000L)
        fixture.engine.chunkResponses.add("desde el overlay")
        val finalState = coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, finalState)
        assertEquals(1, stoppedCount)
        assertEquals(2, fixture.engine.transcribeCalls)
        assertEquals("Hola mundo desde el overlay", fixture.focusPort.insertCalls.single().newText)
    }

    @Test
    fun `T6 cancelacion descarte error de grabadora y revocacion limpian sesion en vivo sin filtrarla`() {
        val sampleRate = 16_000
        val fixture = createFixture()

        val startedIds = mutableListOf<String>()
        var stoppedCount = 0
        val coordinator = GlobalDictationCoordinator(
            captureController = fixture.captureController,
            transcriptionController = fixture.transcriptionController,
            focusPort = fixture.focusPort,
            clipboardPort = fixture.clipboardPort,
            permissionsProvider = { allPermissions() },
            onLiveRecordingStarted = { audioId, lang ->
                startedIds.add(audioId)
                fixture.transcriptionController.warmupAndBeginLiveSession(audioId, lang)
            },
            onLiveRecordingStopped = { stoppedCount++ },
        )

        // 1. Cancelación explícita (✕) cancela sesión en vivo y llama onLiveRecordingStopped
        coordinator.onPrimaryTap()
        fixture.engine.chunkResponses.add("Texto fantasma")
        assertTrue(
            fixture.transcriptionController.submitLiveChunk(
                audioId = startedIds.last(),
                samples = FloatArray(4 * sampleRate) { 0.25f },
                endSampleOffset = 4 * sampleRate,
            ),
        )
        assertEquals(FloatingDictationState.Idle, coordinator.onCancelRecording())
        assertEquals(1, stoppedCount)

        // Siguiente submit con ese audioId ya cancelado debe ser rechazado
        assertEquals(
            false,
            fixture.transcriptionController.submitLiveChunk(
                audioId = startedIds.last(),
                samples = FloatArray(2 * sampleRate) { 0.25f },
                endSampleOffset = 6 * sampleRate,
            ),
        )

        // 2. Descarte < 500 ms cancela sesión en vivo
        coordinator.onPrimaryTap()
        coordinator.onCaptureTick(200L)
        assertInstanceOf(FloatingDictationState.Notice::class.java, coordinator.onPrimaryTap())
        assertEquals(2, stoppedCount)
        assertEquals(FloatingDictationState.Idle, coordinator.onDismissNotice())

        // 3. Error de grabadora cancela sesión en vivo
        coordinator.onPrimaryTap()
        assertInstanceOf(FloatingDictationState.Notice::class.java, coordinator.onRecorderError())
        assertEquals(3, stoppedCount)
        assertEquals(FloatingDictationState.Idle, coordinator.onDismissNotice())

        // 4. Revocación de Accesibilidad cancela sesión en vivo
        coordinator.onPrimaryTap()
        assertInstanceOf(FloatingDictationState.Notice::class.java, coordinator.onAccessibilityOrOverlayRevoked())
        assertEquals(4, stoppedCount)
        assertEquals(FloatingDictationState.Idle, coordinator.onDismissNotice())

        // 5. Nueva grabación válida no arrastra ningún texto de sesiones previas
        coordinator.onPrimaryTap()
        Files.write(fixture.recorder.lastAudioPath!!, toLittleEndianPcm16(toneSamples(2 * sampleRate, 8_000)))
        coordinator.onCaptureTick(2_000L)
        fixture.engine.chunkResponses.add("Dictado limpio")
        assertEquals(FloatingDictationState.Idle, coordinator.onPrimaryTap())
        assertEquals("Dictado limpio", fixture.focusPort.insertCalls.single().newText)
    }

    @Test
    fun `T5 GlobalDictationCoordinator notifica onTranscriptionCompleted y vuelve directo a Idle al insertar`() {
        val sampleRate = 16_000
        var currentClock = 1_700_000_000_000L
        val fixture = createFixture(clockMs = { currentClock })

        var startedAudioId: String? = null
        var captured: TranscriptionOutcome.Completed? = null
        val coordinator = GlobalDictationCoordinator(
            captureController = fixture.captureController,
            transcriptionController = fixture.transcriptionController,
            focusPort = fixture.focusPort,
            clipboardPort = fixture.clipboardPort,
            permissionsProvider = { allPermissions() },
            languageProvider = { SttLanguageMode.SPANISH },
            onLiveRecordingStarted = { audioId, lang ->
                startedAudioId = audioId
                fixture.transcriptionController.warmupAndBeginLiveSession(audioId, lang)
            },
            onTranscriptionCompleted = { outcome ->
                captured = outcome
            },
        )

        val recState = coordinator.onPrimaryTap()
        assertInstanceOf(FloatingDictationState.Recording::class.java, recState)
        val audioId = checkNotNull(startedAudioId)
        val audioPath = fixture.recorder.lastAudioPath!!
        Files.write(audioPath, toLittleEndianPcm16(toneSamples(15 * sampleRate, 8_000)))

        fixture.engine.onTranscribeChunk = { idx, _ ->
            if (idx == 0) {
                "Hola mundo"
            } else {
                currentClock += 1_250L
                "desde el overlay"
            }
        }

        assertTrue(
            fixture.transcriptionController.submitLiveChunk(
                audioId = audioId,
                samples = FloatArray(10 * sampleRate) { 0.25f },
                endSampleOffset = 10 * sampleRate,
            ),
        )

        coordinator.onCaptureTick(15_000L)
        val finalState = coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, finalState)
        assertEquals("Hola mundo desde el overlay", fixture.focusPort.insertCalls.single().newText)
        val outcome = checkNotNull(captured)
        assertEquals(1, outcome.liveChunksCount)
        assertEquals(1, outcome.tailChunksCount)
        assertEquals(1_250L, outcome.finalizeDurationMs)
    }

    private fun allPermissions() = GlobalDictationPermissions(
        hasMic = true,
        hasOverlay = true,
        hasAccessibility = true,
        hasNotifications = true,
        hasActiveModel = true,
    )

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
        clockMs: () -> Long = { 1_700_000_000_000L },
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("global_live_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val recorder = FakeAudioRecorderPort(audioStore)
        val captureController = AudioCaptureController(audioStore, recorder)
        val storage = FakeCatalogStorage(mutableSetOf("moonshine-base-es"), "moonshine-base-es")
        val catalogController = SttCatalogController(
            storage = storage,
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val locator = FakeModelLocator().apply {
            dirs["moonshine-base-es"] = "/fake/models/moonshine-base-es"
        }
        val engine = FakeSttEngine()
        val history = FakeHistoryRepository()
        val transcriptionController = OfflineTranscriptionController(
            captureController = captureController,
            catalogController = catalogController,
            modelLocator = locator,
            engine = engine,
            historyRepository = history,
            clockMs = clockMs,
        )
        val focusPort = FakeTargetFocusPort(
            TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.example.notes", 1, "notes:id/editor"),
            ),
        )
        val clipboardPort = FakeClipboardFallbackPort()
        return Fixture(
            captureController = captureController,
            transcriptionController = transcriptionController,
            recorder = recorder,
            engine = engine,
            focusPort = focusPort,
            clipboardPort = clipboardPort,
        )
    }

    private class Fixture(
        val captureController: AudioCaptureController,
        val transcriptionController: OfflineTranscriptionController,
        val recorder: FakeAudioRecorderPort,
        val engine: FakeSttEngine,
        val focusPort: FakeTargetFocusPort,
        val clipboardPort: FakeClipboardFallbackPort,
    )

    private class FakeTargetFocusPort(
        var currentSnapshot: TargetFieldSnapshot?,
    ) : TargetFocusPort {
        data class InsertCall(
            val expected: TargetFieldFingerprint,
            val newText: String,
            val cursorEnd: Int,
        )

        val insertCalls = mutableListOf<InsertCall>()

        override fun currentFocusedField(): TargetFieldSnapshot? = currentSnapshot
        override fun isAccessibilityActive(): Boolean = true
        override fun insertText(expected: TargetFieldFingerprint, newText: String, cursorEnd: Int): Boolean {
            insertCalls.add(InsertCall(expected, newText, cursorEnd))
            return true
        }
    }

    private class FakeClipboardFallbackPort : ClipboardFallbackPort {
        override fun copySensitive(text: String) = Unit
        override fun scheduleClearAfter(delayMs: Long, expectedText: String) = Unit
        override fun cancelPendingClear() = Unit
    }

    private class FakeAudioRecorderPort(
        private val store: TempFileAudioStore,
    ) : AudioRecorderPort {
        var lastAudioPath: Path? = null

        override fun start(handle: EphemeralAudioHandle) {
            lastAudioPath = Path.of(handle.absolutePath)
            Files.write(lastAudioPath!!, byteArrayOf())
        }

        override fun stop() = Unit
    }

    private class TempFileAudioStore(private val root: Path) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()

        override fun create(): EphemeralAudioHandle {
            val id = "global-live-${seq++}"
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
        val loadCalls = mutableListOf<String>()
        val chunkResponses = ArrayDeque<String>()
        var onTranscribeChunk: ((callIndex: Int, samples: FloatArray) -> String)? = null
        var transcribeCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) {
            loadCalls.add("${spec.id}:$languageCode")
        }

        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
            assertEquals(16_000, sampleRateHz)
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
