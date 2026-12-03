package dev.dictaai.core.dictation

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.AudioFormatSpec
import dev.dictaai.core.audio.AudioRecorderPort
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.audio.DiscardReason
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AutoStopDictationTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T4 onSilenceDetected durante Recording mayor o igual a 0,5 s detiene transcribe y pega en campo objetivo`() {
        val fixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.google.android.keep", 10, "com.google.android.keep:id/edit_note_text"),
                preferPasteInsertion = true,
            ),
            pasteResult = true,
        )
        fixture.engine.chunkResponses.add("Texto detenido por silencio")

        val started = fixture.coordinator.onPrimaryTap()
        assertInstanceOf(FloatingDictationState.Recording::class.java, started)
        val audioPath = fixture.recorder.lastAudioPath!!
        assertTrue(Files.exists(audioPath))

        fixture.coordinator.onCaptureTick(1_500L)
        val stopped = fixture.coordinator.onSilenceDetected()

        assertEquals(FloatingDictationState.Idle, stopped)
        assertEquals(1, fixture.recorder.stopCalls)
        assertFalse(Files.exists(audioPath))
        assertEquals(1, fixture.engine.transcribeCalls)
        assertEquals(listOf("Texto detenido por silencio"), fixture.clipboardPort.copyCalls)
        assertEquals(1, fixture.focusPort.pasteCalls.size)
        assertEquals(1, fixture.history.listAll().size)
        assertEquals("Texto detenido por silencio", fixture.history.listAll().single().finalText)
    }

    @Test
    fun `T4 carrera simultanea o doble disparo de onSilenceDetected es no-op y no duplica transcripcion`() {
        // Caso 1: usuario pulsa onPrimaryTap() justo antes de llegar onSilenceDetected()
        val raceFixture = createFixture()
        raceFixture.engine.chunkResponses.add("Dictado manual prioritario")

        raceFixture.coordinator.onPrimaryTap()
        raceFixture.coordinator.onCaptureTick(1_000L)
        val manualStop = raceFixture.coordinator.onPrimaryTap()
        val lateSilence = raceFixture.coordinator.onSilenceDetected()

        assertEquals(FloatingDictationState.Idle, manualStop)
        assertEquals(FloatingDictationState.Idle, lateSilence)
        assertEquals(1, raceFixture.engine.transcribeCalls)
        assertEquals(1, raceFixture.focusPort.insertCalls.size)
        assertEquals(1, raceFixture.history.listAll().size)

        // Caso 2: doble onSilenceDetected() mientras transcribe en segundo plano
        val executor = Executors.newSingleThreadExecutor()
        try {
            val asyncFixture = createFixture(runAsync = { task -> executor.execute(task) })
            val enteredStt = CountDownLatch(1)
            val releaseStt = CountDownLatch(1)
            asyncFixture.engine.onTranscribeChunk = { _, _ ->
                enteredStt.countDown()
                assertTrue(releaseStt.await(5, TimeUnit.SECONDS))
                "Texto unico"
            }

            asyncFixture.coordinator.onPrimaryTap()
            asyncFixture.coordinator.onCaptureTick(1_200L)

            val firstTrigger = asyncFixture.coordinator.onSilenceDetected()
            assertInstanceOf(FloatingDictationState.Transcribing::class.java, firstTrigger)
            assertTrue(enteredStt.await(5, TimeUnit.SECONDS))

            // Segundo onSilenceDetected() mientras ya está en Transcribing -> no-op, mantiene Transcribing
            val secondTrigger = asyncFixture.coordinator.onSilenceDetected()
            assertInstanceOf(FloatingDictationState.Transcribing::class.java, secondTrigger)

            releaseStt.countDown()
            executor.submit { }.get(5, TimeUnit.SECONDS)

            assertEquals(FloatingDictationState.Idle, asyncFixture.coordinator.state)
            assertEquals(1, asyncFixture.engine.transcribeCalls)
            assertEquals(1, asyncFixture.history.listAll().size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `T4 onSilenceDetected con grabacion menor a 0,5 s muestra aviso de descarte sin transcribir`() {
        val fixture = createFixture()

        fixture.coordinator.onPrimaryTap()
        val shortAudioPath = fixture.recorder.lastAudioPath!!
        fixture.coordinator.onCaptureTick(499L)

        val result = fixture.coordinator.onSilenceDetected()

        val notice = assertInstanceOf(FloatingDictationState.Notice::class.java, result)
        assertTrue(notice.isError)
        assertEquals(CaptureState.Discarded(DiscardReason.TOO_SHORT), fixture.captureController.state)
        assertFalse(Files.exists(shortAudioPath))
        assertEquals(0, fixture.engine.transcribeCalls)
        assertTrue(fixture.focusPort.insertCalls.isEmpty())
        assertTrue(fixture.focusPort.pasteCalls.isEmpty())
        assertTrue(fixture.clipboardPort.copyCalls.isEmpty())
        assertTrue(fixture.history.listAll().isEmpty())
    }

    private fun createFixture(
        initialFocus: TargetFieldSnapshot? = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry"),
        ),
        pasteResult: Boolean = false,
        runAsync: (() -> Unit) -> Unit = { it() },
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("autostop_audio_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val recorder = FakeAudioRecorderPort()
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
            chunkSamples = 4,
            maxSamples = 100,
        )

        val focusPort = FakeTargetFocusPort(currentSnapshot = initialFocus, pasteResult = pasteResult)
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
        )

        return Fixture(captureController, recorder, engine, history, focusPort, clipboardPort, coordinator)
    }

    private class Fixture(
        val captureController: AudioCaptureController,
        val recorder: FakeAudioRecorderPort,
        val engine: FakeSttEngine,
        val history: FakeHistoryRepository,
        val focusPort: FakeTargetFocusPort,
        val clipboardPort: FakeClipboardFallbackPort,
        val coordinator: GlobalDictationCoordinator,
    )

    private class FakeTargetFocusPort(
        var currentSnapshot: TargetFieldSnapshot?,
        var pasteResult: Boolean = false,
    ) : TargetFocusPort {
        val insertCalls = mutableListOf<String>()
        val pasteCalls = mutableListOf<TargetFieldFingerprint>()

        override fun currentFocusedField(): TargetFieldSnapshot? = currentSnapshot
        override fun isAccessibilityActive(): Boolean = true
        override fun insertText(expected: TargetFieldFingerprint, newText: String, cursorEnd: Int): Boolean {
            insertCalls.add(newText)
            return true
        }
        override fun pasteAtCursor(expected: TargetFieldFingerprint): Boolean {
            pasteCalls.add(expected)
            return pasteResult
        }
    }

    private class FakeClipboardFallbackPort : ClipboardFallbackPort {
        val copyCalls = mutableListOf<String>()
        override fun copySensitive(text: String) {
            copyCalls.add(text)
        }
        override fun scheduleClearAfter(delayMs: Long, expectedText: String) = Unit
        override fun cancelPendingClear() = Unit
    }

    private class FakeAudioRecorderPort : AudioRecorderPort {
        var stopCalls = 0
        var lastAudioPath: Path? = null

        override fun start(handle: EphemeralAudioHandle) {
            val path = Path.of(handle.absolutePath)
            lastAudioPath = path
            val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            repeat(4) { bytes.putShort(1000) }
            Files.write(path, bytes.array())
        }

        override fun stop() {
            stopCalls++
        }
    }

    private class TempFileAudioStore(private val root: Path) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()

        override fun create(): EphemeralAudioHandle {
            val id = "autostop-audio-${seq++}"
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
        override fun listAll(): List<DictationEntry> = items.values.toList()
        override fun deleteById(id: String): Boolean = items.remove(id) != null
        override fun clearAll() = items.clear()
    }
}
