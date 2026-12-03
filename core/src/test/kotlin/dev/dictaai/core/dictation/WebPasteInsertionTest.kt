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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WebPasteInsertionTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `contratos base preferPasteInsertion false por defecto, pasteAtCursor false por defecto y delay 1200ms`() {
        val fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry")
        val defaultSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = fingerprint,
        )
        assertFalse(defaultSnapshot.preferPasteInsertion)

        val webSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = TargetFieldFingerprint("com.android.chrome", 2, "android.webkit.WebView"),
            preferPasteInsertion = true,
        )
        assertTrue(webSnapshot.preferPasteInsertion)

        val defaultPort = object : TargetFocusPort {
            override fun currentFocusedField(): TargetFieldSnapshot? = defaultSnapshot
            override fun isAccessibilityActive(): Boolean = true
            override fun insertText(expected: TargetFieldFingerprint, newText: String, cursorEnd: Int): Boolean = true
        }
        assertFalse(defaultPort.pasteAtCursor(fingerprint))
        assertEquals(1_200L, GlobalDictationCoordinator.PASTE_CLIPBOARD_CLEAR_DELAY_MS)
    }

    @Test
    fun `(a) campo de navegador con preferPasteInsertion pega con copySensitive y pasteAtCursor sin insertText y programa 1200ms`() {
        val chromeFingerprint = TargetFieldFingerprint("com.android.chrome", 10, "android.widget.EditText")
        val fixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = chromeFingerprint,
                existingText = "Texto previo",
                selectionStart = 12,
                selectionEnd = 12,
                isShowingHintText = false,
                preferPasteInsertion = true,
            ),
        )
        fixture.focusPort.pasteResult = true
        fixture.engine.chunkResponses.add("Hola navegador")

        fixture.coordinator.onPrimaryTap()
        fixture.coordinator.onCaptureTick(1_000L)
        val result = fixture.coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, result)
        assertTrue(fixture.focusPort.insertCalls.isEmpty())
        assertEquals(listOf(chromeFingerprint), fixture.focusPort.pasteCalls)
        assertEquals(listOf("Hola navegador"), fixture.clipboardPort.copyCalls)
        assertEquals(
            listOf(GlobalDictationCoordinator.PASTE_CLIPBOARD_CLEAR_DELAY_MS to "Hola navegador"),
            fixture.clipboardPort.scheduleCalls,
        )
        assertEquals(1, fixture.history.listAll().size)
        assertEquals("Hola navegador", fixture.history.listAll().single().finalText)
    }

    @Test
    fun `(b) campo de navegador donde pasteAtCursor falla cae a insertText y si tambien falla programa 15000ms con una sola copia`() {
        val chromeFingerprint = TargetFieldFingerprint("com.android.chrome", 11, "android.widget.EditText")

        // Subcaso 1: pasteAtCursor devuelve false, pero DirectInsert con insertText logra insertar
        val fallbackToInsertFixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = chromeFingerprint,
                existingText = "Base ",
                selectionStart = 5,
                selectionEnd = 5,
                isShowingHintText = false,
                preferPasteInsertion = true,
            ),
        )
        fallbackToInsertFixture.focusPort.pasteResult = false
        fallbackToInsertFixture.focusPort.insertResult = true
        fallbackToInsertFixture.engine.chunkResponses.add("web")

        fallbackToInsertFixture.coordinator.onPrimaryTap()
        fallbackToInsertFixture.coordinator.onCaptureTick(1_000L)
        val insertedState = fallbackToInsertFixture.coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, insertedState)
        assertEquals(listOf(chromeFingerprint), fallbackToInsertFixture.focusPort.pasteCalls)
        assertEquals(1, fallbackToInsertFixture.focusPort.insertCalls.size)
        assertEquals("Base web", fallbackToInsertFixture.focusPort.insertCalls.single().newText)
        assertEquals(8, fallbackToInsertFixture.focusPort.insertCalls.single().cursorEnd)
        assertEquals(1, fallbackToInsertFixture.history.listAll().size)

        // Subcaso 2: pasteAtCursor devuelve false e insertText también devuelve false -> 15_000L con exactamente 1 copySensitive
        val bothFailFixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = chromeFingerprint,
                existingText = "Base ",
                selectionStart = 5,
                selectionEnd = 5,
                isShowingHintText = false,
                preferPasteInsertion = true,
            ),
        )
        bothFailFixture.focusPort.pasteResult = false
        bothFailFixture.focusPort.insertResult = false
        bothFailFixture.engine.chunkResponses.add("Texto fallido")

        bothFailFixture.coordinator.onPrimaryTap()
        bothFailFixture.coordinator.onCaptureTick(1_000L)
        val noticeState = bothFailFixture.coordinator.onPrimaryTap()

        val notice = assertInstanceOf(FloatingDictationState.Notice::class.java, noticeState)
        assertFalse(notice.isError)
        assertEquals(listOf(chromeFingerprint), bothFailFixture.focusPort.pasteCalls)
        assertEquals(1, bothFailFixture.focusPort.insertCalls.size)
        assertEquals(listOf("Texto fallido"), bothFailFixture.clipboardPort.copyCalls)
        assertEquals(listOf(15_000L to "Texto fallido"), bothFailFixture.clipboardPort.scheduleCalls)
        assertEquals(1, bothFailFixture.history.listAll().size)
        assertEquals("Texto fallido", bothFailFixture.history.listAll().single().finalText)
    }

    @Test
    fun `(c) app nativa con selectionStart negativo y texto previo pega via pasteAtCursor sin insertText y programa 1200ms`() {
        val nativeFingerprint = TargetFieldFingerprint("com.whatsapp", 3, "com.whatsapp:id/entry")
        val fixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = nativeFingerprint,
                existingText = "Texto previo ",
                selectionStart = -1,
                selectionEnd = -1,
                isShowingHintText = false,
                preferPasteInsertion = false,
            ),
        )
        fixture.focusPort.pasteResult = true
        fixture.engine.chunkResponses.add("sin sobrescribir")

        fixture.coordinator.onPrimaryTap()
        fixture.coordinator.onCaptureTick(1_000L)
        val result = fixture.coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, result)
        assertTrue(fixture.focusPort.insertCalls.isEmpty())
        assertEquals(listOf(nativeFingerprint), fixture.focusPort.pasteCalls)
        assertEquals(listOf("sin sobrescribir"), fixture.clipboardPort.copyCalls)
        assertEquals(listOf(1_200L to "sin sobrescribir"), fixture.clipboardPort.scheduleCalls)
        assertEquals(1, fixture.history.listAll().size)
        assertEquals("sin sobrescribir", fixture.history.listAll().single().finalText)
    }

    @Test
    fun `(d) app nativa donde insertText falla pero pasteAtCursor acierta intenta insertText luego copySensitive y pasteAtCursor`() {
        val nativeFingerprint = TargetFieldFingerprint("com.whatsapp", 4, "com.whatsapp:id/entry")
        val fixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = nativeFingerprint,
                existingText = "",
                selectionStart = 0,
                selectionEnd = 0,
                isShowingHintText = false,
                preferPasteInsertion = false,
            ),
        )
        fixture.focusPort.insertResult = false
        fixture.focusPort.pasteResult = true
        fixture.engine.chunkResponses.add("Texto rescatado")

        fixture.coordinator.onPrimaryTap()
        fixture.coordinator.onCaptureTick(1_000L)
        val result = fixture.coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, result)
        assertEquals(1, fixture.focusPort.insertCalls.size)
        assertEquals(listOf(nativeFingerprint), fixture.focusPort.pasteCalls)
        assertEquals(listOf("Texto rescatado"), fixture.clipboardPort.copyCalls)
        assertEquals(listOf(1_200L to "Texto rescatado"), fixture.clipboardPort.scheduleCalls)
        assertEquals(listOf("insertText", "copySensitive", "pasteAtCursor"), fixture.eventLog)
        assertEquals(1, fixture.history.listAll().size)
        assertEquals("Texto rescatado", fixture.history.listAll().single().finalText)
    }

    private fun createFixture(
        initialFocus: TargetFieldSnapshot?,
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("web_paste_${System.nanoTime()}"))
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
        val eventLog = mutableListOf<String>()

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

        val focusPort = FakeTargetFocusPort(currentSnapshot = initialFocus, eventLog = eventLog)
        val clipboardPort = FakeClipboardFallbackPort(eventLog = eventLog)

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
        )

        return Fixture(
            engine = engine,
            history = history,
            focusPort = focusPort,
            clipboardPort = clipboardPort,
            coordinator = coordinator,
            eventLog = eventLog,
        )
    }

    private class Fixture(
        val engine: FakeSttEngine,
        val history: FakeHistoryRepository,
        val focusPort: FakeTargetFocusPort,
        val clipboardPort: FakeClipboardFallbackPort,
        val coordinator: GlobalDictationCoordinator,
        val eventLog: MutableList<String>,
    )

    private class FakeTargetFocusPort(
        var currentSnapshot: TargetFieldSnapshot?,
        private val eventLog: MutableList<String>,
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
            eventLog.add("insertText")
            insertCalls.add(InsertCall(expected, newText, cursorEnd))
            return insertResult
        }

        override fun pasteAtCursor(expected: TargetFieldFingerprint): Boolean {
            eventLog.add("pasteAtCursor")
            pasteCalls.add(expected)
            return pasteResult
        }
    }

    private class FakeClipboardFallbackPort(
        private val eventLog: MutableList<String>,
    ) : ClipboardFallbackPort {
        val copyCalls = mutableListOf<String>()
        val scheduleCalls = mutableListOf<Pair<Long, String>>()
        var cancelPendingCalls = 0

        override fun copySensitive(text: String) {
            eventLog.add("copySensitive")
            copyCalls.add(text)
        }

        override fun scheduleClearAfter(delayMs: Long, expectedText: String) {
            scheduleCalls.add(delayMs to expectedText)
        }

        override fun cancelPendingClear() {
            cancelPendingCalls++
        }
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
            val id = "web-audio-${seq++}"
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

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) = Unit

        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
            assertEquals(16_000, sampleRateHz)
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
