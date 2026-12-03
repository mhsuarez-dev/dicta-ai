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

class GlobalDictationCoordinatorConcurrencyTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T2 copySensitive bloqueado en segundo plano no bloquea onCancelRecording ni sobrescribe Idle ni agenda 60s o 1200ms`() {
        val transcriptionExecutor = Executors.newSingleThreadExecutor()
        val mainLooperExecutor = Executors.newSingleThreadExecutor()
        val enteredCopySensitive = CountDownLatch(1)
        val releaseCopySensitive = CountDownLatch(1)
        try {
            val observedStates = CopyOnWriteArrayList<FloatingDictationState>()
            val fixture = createFixture(
                initialFocus = TargetFieldSnapshot(
                    isEditable = true,
                    isSensitive = false,
                    fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry"),
                    preferPasteInsertion = true,
                ),
                runAsync = { task -> transcriptionExecutor.execute(task) },
                onStateChanged = { observedStates.add(it) },
            )
            fixture.engine.chunkResponses.add("Texto dictado concurrente")
            fixture.clipboardPort.onCopySensitive = {
                enteredCopySensitive.countDown()
                assertTrue(releaseCopySensitive.await(5, TimeUnit.SECONDS))
            }

            assertInstanceOf(FloatingDictationState.Recording::class.java, fixture.coordinator.onPrimaryTap())
            fixture.coordinator.onCaptureTick(1_000L)
            assertInstanceOf(FloatingDictationState.Transcribing::class.java, fixture.coordinator.onPrimaryTap())

            assertTrue(
                enteredCopySensitive.await(5, TimeUnit.SECONDS),
                "La transcripción no llegó a invocar copySensitive()",
            )

            var cancelResult: FloatingDictationState? = null
            val cancelFinished = CountDownLatch(1)
            mainLooperExecutor.execute {
                cancelResult = fixture.coordinator.onCancelRecording()
                cancelFinished.countDown()
            }

            assertTrue(
                cancelFinished.await(1, TimeUnit.SECONDS),
                "onCancelRecording() se bloqueó esperando a copySensitive() (stateLock retenido)",
            )
            assertEquals(FloatingDictationState.Idle, cancelResult)
            val eventsCountAtCancel = observedStates.size

            releaseCopySensitive.countDown()
            val bgFinished = CountDownLatch(1)
            transcriptionExecutor.execute { bgFinished.countDown() }
            assertTrue(bgFinished.await(5, TimeUnit.SECONDS))

            assertEquals(FloatingDictationState.Idle, fixture.coordinator.state)
            assertTrue(
                observedStates.drop(eventsCountAtCancel).isEmpty(),
                "No debe emitir cambios de estado tras cancelar: ${observedStates.drop(eventsCountAtCancel)}",
            )
            assertTrue(fixture.focusPort.pasteCalls.isEmpty())
            assertTrue(fixture.focusPort.insertCalls.isEmpty())
            assertFalse(
                fixture.clipboardPort.scheduleCalls.any { (delayMs, _) ->
                    delayMs == 60_000L || delayMs == 1_200L
                },
                "No debe agendar 60_000 ms ni 1_200 ms tras cancelación: ${fixture.clipboardPort.scheduleCalls}",
            )
            assertEquals(
                listOf(0L to "Texto dictado concurrente"),
                fixture.clipboardPort.scheduleCalls,
            )
        } finally {
            releaseCopySensitive.countDown()
            transcriptionExecutor.shutdownNow()
            mainLooperExecutor.shutdownNow()
        }
    }

    @Test
    fun `T3 tabla de 3 casos de precedencia en cambio de foco al terminar transcripcion`() {
        data class PrecedenceCase(
            val label: String,
            val targetAfterTranscription: TargetFieldSnapshot,
            val expectedCopyCalls: List<String>,
            val expectedScheduleCalls: List<Pair<Long, String>>,
            val expectedNoticeMessage: String,
        )

        val dictatedText = "Texto dictado de prueba"
        val cases = listOf(
            PrecedenceCase(
                label = "(a) otra app con !isEditable y isSensitive=false -> copia 60 s",
                targetAfterTranscription = TargetFieldSnapshot(
                    isEditable = false,
                    isSensitive = false,
                    fingerprint = TargetFieldFingerprint("com.android.launcher", 2, "android.view.View@0,0,1080,1920"),
                ),
                expectedCopyCalls = listOf(dictatedText),
                expectedScheduleCalls = listOf(60_000L to dictatedText),
                expectedNoticeMessage = "Foco perdido; copiado 60 s y guardado en historial.",
            ),
            PrecedenceCase(
                label = "(b) otra app con !isEditable y isSensitive=true -> nunca copia ni pega",
                targetAfterTranscription = TargetFieldSnapshot(
                    isEditable = false,
                    isSensitive = true,
                    fingerprint = TargetFieldFingerprint("com.bank.app", 3, "com.bank.app:id/pin_container"),
                ),
                expectedCopyCalls = emptyList(),
                expectedScheduleCalls = emptyList(),
                expectedNoticeMessage = "Cambio de pantalla; guardado en historial.",
            ),
            PrecedenceCase(
                label = "(c) otra app con isEditable=true y distinto fingerprint -> nunca copia ni pega",
                targetAfterTranscription = TargetFieldSnapshot(
                    isEditable = true,
                    isSensitive = false,
                    fingerprint = TargetFieldFingerprint("org.telegram.messenger", 4, "org.telegram:id/input"),
                ),
                expectedCopyCalls = emptyList(),
                expectedScheduleCalls = emptyList(),
                expectedNoticeMessage = "Cambio de pantalla; guardado en historial.",
            ),
        )

        for (case in cases) {
            val fixture = createFixture()
            fixture.engine.onTranscribeChunk = { _, _ ->
                fixture.focusPort.currentSnapshot = case.targetAfterTranscription
                dictatedText
            }

            fixture.coordinator.onPrimaryTap()
            fixture.coordinator.onCaptureTick(1_200L)
            val resultState = fixture.coordinator.onPrimaryTap()

            val notice = assertInstanceOf(
                FloatingDictationState.Notice::class.java,
                resultState,
                "Se esperaba Notice en caso ${case.label}",
            )
            assertFalse(notice.isError, "El aviso no debe ser error en caso ${case.label}")
            assertEquals(case.expectedNoticeMessage, notice.message, "Mensaje incorrecto en caso ${case.label}")
            assertEquals(case.expectedCopyCalls, fixture.clipboardPort.copyCalls, "Copia incorrecta en caso ${case.label}")
            assertEquals(case.expectedScheduleCalls, fixture.clipboardPort.scheduleCalls, "Schedule incorrecto en caso ${case.label}")
            assertTrue(fixture.focusPort.pasteCalls.isEmpty(), "No debe pegar en caso ${case.label}")
            assertTrue(fixture.focusPort.insertCalls.isEmpty(), "No debe insertar en caso ${case.label}")
            assertEquals(1, fixture.history.listAll().size, "Debe guardar historial en caso ${case.label}")
            assertEquals(dictatedText, fixture.history.listAll().single().finalText)
        }
    }

    private fun createFixture(
        initialFocus: TargetFieldSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry"),
        ),
        runAsync: (() -> Unit) -> Unit = { it() },
        onStateChanged: ((FloatingDictationState) -> Unit)? = null,
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("conc_audio_${System.nanoTime()}"))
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

        val focusPort = FakeTargetFocusPort(currentSnapshot = initialFocus)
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
        var pasteResult: Boolean = true,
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
        val copyCalls = CopyOnWriteArrayList<String>()
        val scheduleCalls = CopyOnWriteArrayList<Pair<Long, String>>()
        var onCopySensitive: ((String) -> Unit)? = null

        override fun copySensitive(text: String) {
            copyCalls.add(text)
            onCopySensitive?.invoke(text)
        }

        override fun scheduleClearAfter(delayMs: Long, expectedText: String) {
            scheduleCalls.add(delayMs to expectedText)
        }

        override fun cancelPendingClear() = Unit
    }

    private class FakeAudioRecorderPort : AudioRecorderPort {
        override fun start(handle: EphemeralAudioHandle) {
            val path = Path.of(handle.absolutePath)
            val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            repeat(4) { bytes.putShort(1000) }
            Files.write(path, bytes.array())
        }

        override fun stop() = Unit
    }

    private class TempFileAudioStore(private val root: Path) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()

        override fun create(): EphemeralAudioHandle {
            val id = "conc-audio-${seq++}"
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
