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
import dev.dictaai.core.stt.SttEnginePort
import dev.dictaai.core.stt.SttModelLocator
import dev.dictaai.core.stt.SttModelSpec
import dev.dictaai.core.stt.SttModelStorage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FocusLossAndTranscribingProgressTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T1 constantes de borrado de portapapeles son 60000 ms para respaldo y 1200 ms para pegado`() {
        assertEquals(60_000L, GlobalDictationCoordinator.CLIPBOARD_CLEAR_DELAY_MS)
        assertEquals(1_200L, GlobalDictationCoordinator.PASTE_CLIPBOARD_CLEAR_DELAY_MS)
    }

    @Test
    fun `T1 perdida de foco null o no editable durante transcripcion guarda historial y copia 60s sin inyectar`() {
        // Caso 1: currentSnapshot == null al concluir la transcripción
        val nullFocusFixture = createFixture()
        nullFocusFixture.engine.onTranscribeChunk = { _, _ ->
            nullFocusFixture.focusPort.currentSnapshot = null
            "Texto rescatado sin foco"
        }

        nullFocusFixture.coordinator.onPrimaryTap()
        nullFocusFixture.coordinator.onCaptureTick(1_500L)
        val nullFocusState = nullFocusFixture.coordinator.onPrimaryTap()

        val nullNotice = assertInstanceOf(FloatingDictationState.Notice::class.java, nullFocusState)
        assertFalse(nullNotice.isError)
        assertTrue(nullFocusFixture.focusPort.insertCalls.isEmpty())
        assertTrue(nullFocusFixture.focusPort.pasteCalls.isEmpty())
        assertEquals(listOf("Texto rescatado sin foco"), nullFocusFixture.clipboardPort.copyCalls)
        assertEquals(
            listOf(60_000L to "Texto rescatado sin foco"),
            nullFocusFixture.clipboardPort.scheduleCalls,
        )
        assertEquals(1, nullFocusFixture.history.listAll().size)
        assertEquals("Texto rescatado sin foco", nullFocusFixture.history.listAll().single().finalText)

        // Caso 2: currentSnapshot con isEditable == false al concluir la transcripción
        val nonEditableFixture = createFixture()
        nonEditableFixture.engine.onTranscribeChunk = { _, _ ->
            nonEditableFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
                isEditable = false,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.google.android.keep", 9, "com.google.android.keep:id/toolbar"),
            )
            "Texto con foco no editable"
        }

        nonEditableFixture.coordinator.onPrimaryTap()
        nonEditableFixture.coordinator.onCaptureTick(1_500L)
        val nonEditableState = nonEditableFixture.coordinator.onPrimaryTap()

        val nonEditableNotice = assertInstanceOf(FloatingDictationState.Notice::class.java, nonEditableState)
        assertFalse(nonEditableNotice.isError)
        assertTrue(nonEditableFixture.focusPort.insertCalls.isEmpty())
        assertTrue(nonEditableFixture.focusPort.pasteCalls.isEmpty())
        assertEquals(listOf("Texto con foco no editable"), nonEditableFixture.clipboardPort.copyCalls)
        assertEquals(
            listOf(60_000L to "Texto con foco no editable"),
            nonEditableFixture.clipboardPort.scheduleCalls,
        )
        assertEquals(1, nonEditableFixture.history.listAll().size)
        assertEquals("Texto con foco no editable", nonEditableFixture.history.listAll().single().finalText)
    }

    @Test
    fun `T1 campo sensible al concluir transcripcion prohibe inyectar y prohibe tocar portapapeles`() {
        val sensitiveFixture = createFixture()
        sensitiveFixture.engine.onTranscribeChunk = { _, _ ->
            sensitiveFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = true,
                fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry"),
            )
            "Texto confidencial"
        }

        sensitiveFixture.coordinator.onPrimaryTap()
        sensitiveFixture.coordinator.onCaptureTick(1_200L)
        val result = sensitiveFixture.coordinator.onPrimaryTap()

        val notice = assertInstanceOf(FloatingDictationState.Notice::class.java, result)
        assertFalse(notice.isError)
        assertTrue(sensitiveFixture.focusPort.insertCalls.isEmpty())
        assertTrue(sensitiveFixture.focusPort.pasteCalls.isEmpty())
        assertTrue(sensitiveFixture.clipboardPort.copyCalls.isEmpty())
        assertTrue(sensitiveFixture.clipboardPort.scheduleCalls.isEmpty())
        assertEquals(1, sensitiveFixture.history.listAll().size)
        assertEquals("Texto confidencial", sensitiveFixture.history.listAll().single().finalText)
    }

    @Test
    fun `T4 Transcribing expone progreso multi-chunk 1_3 2_3 3_3 via onStateChanged`() {
        val sampleState = FloatingDictationState.Transcribing(completedChunks = 1, totalChunks = 3)
        assertEquals(1, sampleState.completedChunks)
        assertEquals(3, sampleState.totalChunks)

        val observedStates = CopyOnWriteArrayList<FloatingDictationState>()
        val fixture = createFixture(
            sampleCount = 10, // con chunkSamples=4 produce 3 chunks: 4 + 4 + 2
            chunkSamples = 4,
            onStateChanged = { observedStates.add(it) },
        )
        fixture.engine.chunkResponses.addAll(listOf("Uno", "Dos", "Tres"))

        fixture.coordinator.onPrimaryTap()
        fixture.coordinator.onCaptureTick(2_000L)
        val finalState = fixture.coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, finalState)
        assertEquals(3, fixture.engine.transcribeCalls)

        val transcribingProgress = observedStates
            .filterIsInstance<FloatingDictationState.Transcribing>()
            .map { it.completedChunks to it.totalChunks }

        assertTrue(transcribingProgress.contains(1 to 3), "Falta 1/3 en $transcribingProgress")
        assertTrue(transcribingProgress.contains(2 to 3), "Falta 2/3 en $transcribingProgress")
        assertTrue(transcribingProgress.contains(3 to 3), "Falta 3/3 en $transcribingProgress")
        val idx1 = transcribingProgress.indexOf(1 to 3)
        val idx2 = transcribingProgress.indexOf(2 to 3)
        val idx3 = transcribingProgress.indexOf(3 to 3)
        assertTrue(idx1 < idx2 && idx2 < idx3, "Progreso fuera de orden: $transcribingProgress")
    }

    @Test
    fun `T4 cancelar durante transcripcion multi-chunk vuelve a Idle y bloquea progreso o inyeccion tardia`() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val observedStates = CopyOnWriteArrayList<FloatingDictationState>()
            val fixture = createFixture(
                sampleCount = 10, // 3 chunks con chunkSamples = 4
                chunkSamples = 4,
                runAsync = { task -> executor.execute(task) },
                onStateChanged = { observedStates.add(it) },
            )
            val chunk1Done = CountDownLatch(1)
            val enteredChunk2 = CountDownLatch(1)
            val releaseChunk2 = CountDownLatch(1)

            fixture.engine.onTranscribeChunk = { idx, _ ->
                when (idx) {
                    0 -> {
                        chunk1Done.countDown()
                        "Primer segmento"
                    }

                    1 -> {
                        enteredChunk2.countDown()
                        assertTrue(releaseChunk2.await(5, TimeUnit.SECONDS))
                        "Segundo segmento tardío"
                    }

                    else -> "Tercer segmento"
                }
            }

            fixture.coordinator.onPrimaryTap()
            fixture.coordinator.onCaptureTick(2_000L)
            val transcribingStart = fixture.coordinator.onPrimaryTap()
            assertInstanceOf(FloatingDictationState.Transcribing::class.java, transcribingStart)

            assertTrue(chunk1Done.await(5, TimeUnit.SECONDS))
            assertTrue(enteredChunk2.await(5, TimeUnit.SECONDS))

            val eventsBeforeCancel = observedStates.size
            val cancelledState = fixture.coordinator.onCancelRecording()
            assertEquals(FloatingDictationState.Idle, cancelledState)

            // Liberar chunk 2 para verificar que callbacks tardíos de progreso/resultado no emiten Transcribiendo ni inyectan
            releaseChunk2.countDown()
            val flush = CountDownLatch(1)
            executor.submit { flush.countDown() }
            assertTrue(flush.await(5, TimeUnit.SECONDS))

            val eventsAfterCancel = observedStates.drop(eventsBeforeCancel)
            assertFalse(
                eventsAfterCancel.any { it is FloatingDictationState.Transcribing },
                "Callback tardío emitió Transcribing tras cancelar: $eventsAfterCancel",
            )
            assertFalse(
                eventsAfterCancel.any { it is FloatingDictationState.Notice },
                "Callback tardío emitió Notice tras cancelar: $eventsAfterCancel",
            )
            assertEquals(FloatingDictationState.Idle, fixture.coordinator.state)
            assertTrue(fixture.focusPort.insertCalls.isEmpty())
            assertTrue(fixture.focusPort.pasteCalls.isEmpty())
            assertTrue(fixture.clipboardPort.copyCalls.isEmpty())
            assertTrue(fixture.history.listAll().isEmpty())
        } finally {
            executor.shutdownNow()
        }
    }

    private fun createFixture(
        sampleCount: Int = 4,
        chunkSamples: Int = 4,
        runAsync: (() -> Unit) -> Unit = { it() },
        onStateChanged: ((FloatingDictationState) -> Unit)? = null,
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("focus_loss_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val recorder = FakeAudioRecorderPort(sampleCount)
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

        val transcriptionController = OfflineTranscriptionController(
            captureController = captureController,
            catalogController = catalogController,
            modelLocator = locator,
            engine = engine,
            historyRepository = history,
            clockMs = { 1_700_000_000_000L },
            chunkSamples = chunkSamples,
            maxSamples = 100,
        )

        val focusPort = FakeTargetFocusPort(
            currentSnapshot = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry"),
            ),
        )
        val clipboardPort = FakeClipboardFallbackPort()

        val coordinator = GlobalDictationCoordinator(
            captureController = captureController,
            transcriptionController = transcriptionController,
            focusPort = focusPort,
            clipboardPort = clipboardPort,
            permissionsProvider = {
                GlobalDictationPermissions(
                    hasMic = true,
                    hasOverlay = true,
                    hasAccessibility = true,
                    hasNotifications = true,
                    hasActiveModel = true,
                )
            },
            clockMs = { 1_700_000_000_000L },
            runAsync = runAsync,
            onStateChanged = onStateChanged,
        )

        return Fixture(
            engine = engine,
            history = history,
            focusPort = focusPort,
            clipboardPort = clipboardPort,
            coordinator = coordinator,
        )
    }

    private class Fixture(
        val engine: FakeSttEngine,
        val history: FakeHistoryRepository,
        val focusPort: FakeTargetFocusPort,
        val clipboardPort: FakeClipboardFallbackPort,
        val coordinator: GlobalDictationCoordinator,
    )

    private class FakeTargetFocusPort(
        var currentSnapshot: TargetFieldSnapshot?,
        var accessibilityActive: Boolean = true,
        var insertResult: Boolean = true,
        var pasteResult: Boolean = false,
    ) : TargetFocusPort {
        data class InsertCall(
            val expected: TargetFieldFingerprint,
            val newText: String,
            val cursorEnd: Int,
        )

        val insertCalls = mutableListOf<InsertCall>()
        val pasteCalls = mutableListOf<TargetFieldFingerprint>()

        override fun currentFocusedField(): TargetFieldSnapshot? = currentSnapshot
        override fun isAccessibilityActive(): Boolean = accessibilityActive
        override fun insertText(expected: TargetFieldFingerprint, newText: String, cursorEnd: Int): Boolean {
            insertCalls.add(InsertCall(expected, newText, cursorEnd))
            return insertResult
        }
        override fun pasteAtCursor(expected: TargetFieldFingerprint): Boolean {
            pasteCalls.add(expected)
            return pasteResult
        }
    }

    private class FakeClipboardFallbackPort : ClipboardFallbackPort {
        val copyCalls = mutableListOf<String>()
        val scheduleCalls = mutableListOf<Pair<Long, String>>()
        var cancelPendingCalls = 0

        override fun copySensitive(text: String) {
            copyCalls.add(text)
        }

        override fun scheduleClearAfter(delayMs: Long, expectedText: String) {
            scheduleCalls.add(delayMs to expectedText)
        }

        override fun cancelPendingClear() {
            cancelPendingCalls++
        }
    }

    private class FakeAudioRecorderPort(
        private val sampleCount: Int,
    ) : AudioRecorderPort {
        override fun start(handle: EphemeralAudioHandle) {
            val path = Path.of(handle.absolutePath)
            val bytes = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(sampleCount) { bytes.putShort(1000) }
            Files.write(path, bytes.array())
        }

        override fun stop() = Unit
    }

    private class TempFileAudioStore(private val root: Path) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()

        override fun create(): EphemeralAudioHandle {
            val id = "focus-audio-${seq++}"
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
        var onTranscribeChunk: ((callIndex: Int, samples: FloatArray) -> String)? = null
        var transcribeCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) = Unit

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
