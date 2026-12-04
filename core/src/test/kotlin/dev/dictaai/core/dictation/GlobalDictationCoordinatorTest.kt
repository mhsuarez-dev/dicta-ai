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
import dev.dictaai.core.stt.Pcm16ChunkReader
import dev.dictaai.core.stt.SttArchiveExtractor
import dev.dictaai.core.stt.SttArtifactDownloader
import dev.dictaai.core.stt.SttArtifactSpec
import dev.dictaai.core.stt.SttCatalogController
import dev.dictaai.core.stt.SttLanguageMode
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

class GlobalDictationCoordinatorTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `T4 descarta grabacion de 499 ms con Notice y acepta 500 ms con insercion e historial`() {
        val fixture = createFixture()
        fixture.engine.chunkResponses.add("Hola quinientos")

        // 499 ms -> descarta, borra audio, NO llama STT, pasa a Notice
        val startedShort = fixture.coordinator.onPrimaryTap()
        assertInstanceOf(FloatingDictationState.Recording::class.java, startedShort)
        val shortAudioPath = fixture.recorder.lastAudioPath!!
        assertTrue(Files.exists(shortAudioPath))

        val tick499 = fixture.coordinator.onCaptureTick(499L)
        assertEquals(FloatingDictationState.Recording(elapsedMs = 499L, warningFiveMin = false), tick499)

        val stoppedShort = fixture.coordinator.onPrimaryTap()
        val shortNotice = assertInstanceOf(FloatingDictationState.Notice::class.java, stoppedShort)
        assertTrue(shortNotice.isError)
        assertFalse(Files.exists(shortAudioPath))
        assertEquals(0, fixture.engine.transcribeCalls)
        assertTrue(fixture.focusPort.insertCalls.isEmpty())
        assertTrue(fixture.clipboardPort.copyCalls.isEmpty())
        assertTrue(fixture.history.listAll().isEmpty())
        assertEquals(listOf(3_000L), fixture.scheduledDismissDelays)

        // Descartar Notice -> Idle
        assertEquals(FloatingDictationState.Idle, fixture.coordinator.onDismissNotice())

        // 500 ms -> transcribe, inserta y guarda historial
        val startedValid = fixture.coordinator.onPrimaryTap()
        assertInstanceOf(FloatingDictationState.Recording::class.java, startedValid)
        val validAudioPath = fixture.recorder.lastAudioPath!!

        fixture.coordinator.onCaptureTick(500L)
        val stoppedValid = fixture.coordinator.onPrimaryTap()
        assertEquals(FloatingDictationState.Idle, stoppedValid)
        assertFalse(Files.exists(validAudioPath))
        assertEquals(1, fixture.engine.transcribeCalls)
        assertEquals(1, fixture.focusPort.insertCalls.size)
        assertEquals("Hola quinientos", fixture.focusPort.insertCalls.single().newText)
        assertEquals(1, fixture.history.listAll().size)
        assertEquals("Hola quinientos", fixture.history.listAll().single().finalText)
    }

    @Test
    fun `T4 activa aviso en 4m30s y auto-detiene en 5m00s sin duplicar ante colision con toque manual`() {
        val fixture = createFixture()
        fixture.engine.chunkResponses.add("Dictado completo")

        fixture.coordinator.onPrimaryTap()
        val beforeWarning = fixture.coordinator.onCaptureTick(269_999L)
        assertEquals(FloatingDictationState.Recording(elapsedMs = 269_999L, warningFiveMin = false), beforeWarning)

        val atWarning = fixture.coordinator.onCaptureTick(270_000L)
        assertEquals(FloatingDictationState.Recording(elapsedMs = 270_000L, warningFiveMin = true), atWarning)

        // Tope 5:00 exacto -> detiene y transcribe automáticamente
        val atMax = fixture.coordinator.onCaptureTick(300_000L)
        assertEquals(FloatingDictationState.Idle, atMax)
        assertEquals(1, fixture.engine.transcribeCalls)
        assertEquals(1, fixture.focusPort.insertCalls.size)
        assertEquals(1, fixture.history.listAll().size)

        // Tick tardío tras auto-detención no duplica nada
        val lateTick = fixture.coordinator.onCaptureTick(300_500L)
        assertEquals(FloatingDictationState.Idle, lateTick)
        assertEquals(1, fixture.engine.transcribeCalls)
        assertEquals(1, fixture.history.listAll().size)

        // Colisión inversa: toque manual en el milisegundo 300_000L seguido de tick 300_000L
        fixture.engine.chunkResponses.add("Segundo dictado")
        fixture.coordinator.onPrimaryTap()
        fixture.coordinator.onCaptureTick(299_999L)
        val manualStop = fixture.coordinator.onPrimaryTap()
        val collisionTick = fixture.coordinator.onCaptureTick(300_000L)

        assertEquals(FloatingDictationState.Idle, manualStop)
        assertEquals(FloatingDictationState.Idle, collisionTick)
        assertEquals(2, fixture.engine.transcribeCalls)
        assertEquals(2, fixture.focusPort.insertCalls.size)
        assertEquals(2, fixture.history.listAll().size)
    }

    @Test
    fun `T4 texto transcrito solo espacios o saltos de linea no inyecta no toca portapapeles ni guarda historial`() {
        val fixture = createFixture()
        fixture.engine.chunkResponses.add("  \n\t ")

        fixture.coordinator.onPrimaryTap()
        val audioPath = fixture.recorder.lastAudioPath!!
        fixture.coordinator.onCaptureTick(1_200L)
        val result = fixture.coordinator.onPrimaryTap()

        val notice = assertInstanceOf(FloatingDictationState.Notice::class.java, result)
        assertTrue(notice.isError)
        assertFalse(Files.exists(audioPath))
        assertTrue(fixture.focusPort.insertCalls.isEmpty())
        assertTrue(fixture.clipboardPort.copyCalls.isEmpty())
        assertTrue(fixture.clipboardPort.scheduleCalls.isEmpty())
        assertTrue(fixture.history.listAll().isEmpty())
    }

    @Test
    fun `T1 misma app permite insertar aunque cambie campo o windowId pero bloquea otra app y campos sensibles`() {
        // Caso 1: Cambio de paquete de app durante transcripción -> bloquea inserción y portapapeles
        val appChangeFixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry"),
            ),
        )
        appChangeFixture.engine.chunkResponses.add("Mensaje importante")
        appChangeFixture.engine.onTranscribeChunk = { _, _ ->
            // Simula que el usuario cambió de app mientras se transcribía
            appChangeFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("org.telegram.messenger", 2, "org.telegram:id/input"),
            )
            "Mensaje importante"
        }

        appChangeFixture.coordinator.onPrimaryTap()
        appChangeFixture.coordinator.onCaptureTick(1_000L)
        val appChangedState = appChangeFixture.coordinator.onPrimaryTap()

        val appNotice = assertInstanceOf(FloatingDictationState.Notice::class.java, appChangedState)
        assertEquals("Cambio de pantalla; guardado en historial.", appNotice.message)
        assertTrue(appChangeFixture.focusPort.insertCalls.isEmpty())
        assertTrue(appChangeFixture.clipboardPort.copyCalls.isEmpty())
        assertEquals(1, appChangeFixture.history.listAll().size)
        assertEquals("Mensaje importante", appChangeFixture.history.listAll().single().finalText)

        // Caso 2: Misma app (com.example.mail) con cambio de windowId, boundsKey y fieldKey -> SÍ permite insertar y vuelve a Idle
        val sameAppFixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.example.mail", 7, "android.widget.EditText@0,100,1080,220"),
            ),
        )
        sameAppFixture.engine.onTranscribeChunk = { _, _ ->
            sameAppFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.example.mail", 9, "com.example.mail:id/body@0,260,1080,800"),
            )
            "Cuerpo del correo"
        }

        sameAppFixture.coordinator.onPrimaryTap()
        sameAppFixture.coordinator.onCaptureTick(1_000L)
        val sameAppState = sameAppFixture.coordinator.onPrimaryTap()

        assertEquals(FloatingDictationState.Idle, sameAppState)
        assertEquals(1, sameAppFixture.focusPort.insertCalls.size)
        assertEquals("Cuerpo del correo", sameAppFixture.focusPort.insertCalls.single().newText)
        assertTrue(sameAppFixture.clipboardPort.copyCalls.isEmpty())
        assertEquals(1, sameAppFixture.history.listAll().size)
        assertEquals("Cuerpo del correo", sameAppFixture.history.listAll().single().finalText)

        // Caso 3: Misma app pero muta a isSensitive = true -> bloquea inserción y portapapeles, guarda historial
        val sensitiveFixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.example.mail", 7, "com.example.mail:id/search"),
            ),
        )
        sensitiveFixture.engine.onTranscribeChunk = { _, _ ->
            sensitiveFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = true,
                fingerprint = TargetFieldFingerprint("com.example.mail", 7, "com.example.mail:id/password"),
            )
            "clave secreta"
        }

        sensitiveFixture.coordinator.onPrimaryTap()
        sensitiveFixture.coordinator.onCaptureTick(1_000L)
        val sensitiveState = sensitiveFixture.coordinator.onPrimaryTap()

        val sensitiveNotice = assertInstanceOf(FloatingDictationState.Notice::class.java, sensitiveState)
        assertEquals("Cambio de pantalla; guardado en historial.", sensitiveNotice.message)
        assertTrue(sensitiveFixture.focusPort.insertCalls.isEmpty())
        assertTrue(sensitiveFixture.clipboardPort.copyCalls.isEmpty())
        assertEquals(1, sensitiveFixture.history.listAll().size)
    }

    @Test
    fun `T1 TargetFieldFingerprint isSameTargetApp compara packageName no vacio e ignora windowId y fieldKey`() {
        val initial = TargetFieldFingerprint("com.example.mail", 1, "com.example.mail:id/subject")
        val sameAppDifferentField = TargetFieldFingerprint("com.example.mail", 42, "android.widget.EditText@0,300,1080,900")
        val otherApp = TargetFieldFingerprint("org.telegram.messenger", 1, "com.example.mail:id/subject")
        val blankApp = TargetFieldFingerprint("", 1, "id/a")
        val anotherBlankApp = TargetFieldFingerprint("", 1, "id/a")

        assertTrue(initial.isSameTargetApp(sameAppDifferentField))
        assertFalse(initial.isSameTargetApp(otherApp))
        assertFalse(blankApp.isSameTargetApp(anotherBlankApp))
        assertFalse(initial.isSameTargetApp(blankApp))
    }

    @Test
    fun `T5 mismo campo pero fallo de insercion o selectionStart negativo con texto previo activa fallback 15s`() {
        // Caso 1: selectionStart < 0 con texto previo -> fallback directo sin llamar insertText
        val negativeSelFixture = createFixture(
            initialFocus = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.android.chrome", 3, "android.webkit.WebView@0,0,1080,1920"),
                existingText = "Texto WebView previo",
                selectionStart = -1,
                selectionEnd = -1,
                isShowingHintText = false,
            ),
        )
        negativeSelFixture.engine.chunkResponses.add("Texto dictado")

        negativeSelFixture.coordinator.onPrimaryTap()
        negativeSelFixture.coordinator.onCaptureTick(1_000L)
        val fallbackState = negativeSelFixture.coordinator.onPrimaryTap()

        assertInstanceOf(FloatingDictationState.Notice::class.java, fallbackState)
        assertTrue(negativeSelFixture.focusPort.insertCalls.isEmpty())
        assertEquals(listOf("Texto dictado"), negativeSelFixture.clipboardPort.copyCalls)
        assertEquals(listOf(60_000L to "Texto dictado"), negativeSelFixture.clipboardPort.scheduleCalls)
        assertEquals(1, negativeSelFixture.history.listAll().size)

        // Caso 2: insertText devuelve false -> fallback portapapeles 15 s
        val rejectedInsertFixture = createFixture()
        rejectedInsertFixture.focusPort.insertResult = false
        rejectedInsertFixture.engine.chunkResponses.add("Fallback por rechazo")

        rejectedInsertFixture.coordinator.onPrimaryTap()
        rejectedInsertFixture.coordinator.onCaptureTick(1_000L)
        val rejectedState = rejectedInsertFixture.coordinator.onPrimaryTap()

        assertInstanceOf(FloatingDictationState.Notice::class.java, rejectedState)
        assertEquals(1, rejectedInsertFixture.focusPort.insertCalls.size)
        assertEquals(listOf("Fallback por rechazo"), rejectedInsertFixture.clipboardPort.copyCalls)
        assertEquals(listOf(60_000L to "Fallback por rechazo"), rejectedInsertFixture.clipboardPort.scheduleCalls)
        assertEquals(1, rejectedInsertFixture.history.listAll().size)
    }

    @Test
    fun `T5 revocacion de Accesibilidad durante Grabando cancela y borra audio y durante Transcribiendo no inyecta`() {
        // Durante Grabando: revocar cancela captura y borra audio sin transcribir
        val recFixture = createFixture()
        recFixture.coordinator.onPrimaryTap()
        val audioPath = recFixture.recorder.lastAudioPath!!
        recFixture.coordinator.onCaptureTick(1_500L)
        recFixture.focusPort.accessibilityActive = false

        val afterRevokeRec = recFixture.coordinator.onAccessibilityOrOverlayRevoked()
        assertFalse(afterRevokeRec is FloatingDictationState.Recording)
        assertFalse(afterRevokeRec is FloatingDictationState.Transcribing)
        assertFalse(Files.exists(audioPath))
        assertEquals(0, recFixture.engine.transcribeCalls)
        assertTrue(recFixture.focusPort.insertCalls.isEmpty())
        assertEquals(CaptureState.Discarded(DiscardReason.USER_CANCELLED), recFixture.captureController.state)

        // Durante Transcribiendo: accesibilidad se desactiva -> NO inyecta pero sí guarda historial y borra audio
        val transFixture = createFixture()
        transFixture.engine.onTranscribeChunk = { _, _ ->
            transFixture.focusPort.accessibilityActive = false
            "Texto tras revocacion"
        }
        transFixture.coordinator.onPrimaryTap()
        val transAudioPath = transFixture.recorder.lastAudioPath!!
        transFixture.coordinator.onCaptureTick(1_000L)
        val afterTransRevoked = transFixture.coordinator.onPrimaryTap()

        assertInstanceOf(FloatingDictationState.Notice::class.java, afterTransRevoked)
        assertFalse(Files.exists(transAudioPath))
        assertTrue(transFixture.focusPort.insertCalls.isEmpty())
        assertTrue(transFixture.clipboardPort.copyCalls.isEmpty())
        assertEquals(1, transFixture.history.listAll().size)
        assertEquals("Texto tras revocacion", transFixture.history.listAll().single().finalText)
    }

    @Test
    fun `T6 tabla Estado x Evento bloqueo de entrada toque en Notice cancelacion X y cancelacion en Transcribiendo con STT tardio`() {
        // 1. Idle + foco null / no editable / contraseña -> Notice y no graba
        val blockedFixture = createFixture(initialFocus = null)
        assertInstanceOf(FloatingDictationState.Notice::class.java, blockedFixture.coordinator.onPrimaryTap())
        assertEquals(0, blockedFixture.recorder.startCalls)

        // 2. Notice + onPrimaryTap() -> vuelve a Idle inmediatamente SIN iniciar nueva grabación
        blockedFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "id/entry"),
        )
        val afterTapOnNotice = blockedFixture.coordinator.onPrimaryTap()
        assertEquals(FloatingDictationState.Idle, afterTapOnNotice)
        assertEquals(0, blockedFixture.recorder.startCalls)

        // Campo sensible también bloquea
        blockedFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = true,
            fingerprint = TargetFieldFingerprint("com.bank", 1, "id/pin"),
        )
        assertInstanceOf(FloatingDictationState.Notice::class.java, blockedFixture.coordinator.onPrimaryTap())
        assertEquals(0, blockedFixture.recorder.startCalls)

        // 3. Auto-dismiss obsoleto no pisa una grabación nueva
        val staleTimerFixture = createFixture(initialFocus = null)
        assertInstanceOf(FloatingDictationState.Notice::class.java, staleTimerFixture.coordinator.onPrimaryTap())
        val staleCallback = staleTimerFixture.scheduledDismissCallbacks.single()
        staleTimerFixture.coordinator.onPrimaryTap() // Notice -> Idle
        staleTimerFixture.focusPort.currentSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "id/entry"),
        )
        assertInstanceOf(FloatingDictationState.Recording::class.java, staleTimerFixture.coordinator.onPrimaryTap())
        staleCallback.invoke() // timer viejo expira durante nueva grabación
        assertInstanceOf(FloatingDictationState.Recording::class.java, staleTimerFixture.coordinator.state)

        // 4. Grabando + botón secundario X (onCancelRecording) -> borra audio y vuelve a Idle sin transcribir
        val cancelRecFixture = createFixture()
        cancelRecFixture.coordinator.onPrimaryTap()
        val cancelAudio = cancelRecFixture.recorder.lastAudioPath!!
        cancelRecFixture.coordinator.onCaptureTick(2_000L)
        assertEquals(FloatingDictationState.Idle, cancelRecFixture.coordinator.onCancelRecording())
        assertFalse(Files.exists(cancelAudio))
        assertEquals(0, cancelRecFixture.engine.transcribeCalls)
        assertEquals(CaptureState.Discarded(DiscardReason.USER_CANCELLED), cancelRecFixture.captureController.state)

        // 5. Transcribiendo + toque -> cancela transcripción; resultado STT tardío NO inyecta ni toca portapapeles ni historial
        val executor = Executors.newSingleThreadExecutor()
        try {
            val lateFixture = createFixture(
                runAsync = { task -> executor.execute(task) },
            )
            val enteredStt = CountDownLatch(1)
            val releaseStt = CountDownLatch(1)
            val asyncCompleted = CountDownLatch(1)

            lateFixture.engine.onTranscribeChunk = { _, _ ->
                enteredStt.countDown()
                assertTrue(releaseStt.await(5, TimeUnit.SECONDS))
                "Texto tardio que no debe inyectarse"
            }

            lateFixture.coordinator.onPrimaryTap()
            val lateAudio = lateFixture.recorder.lastAudioPath!!
            lateFixture.coordinator.onCaptureTick(1_000L)

            // Detener grabación inicia Transcribiendo en segundo plano
            val transcribingState = lateFixture.coordinator.onPrimaryTap()
            assertInstanceOf(FloatingDictationState.Transcribing::class.java, transcribingState)
            assertTrue(enteredStt.await(5, TimeUnit.SECONDS))

            // Toque mientras Transcribiendo -> vuelve a Idle inmediatamente
            val cancelledState = lateFixture.coordinator.onPrimaryTap()
            assertEquals(FloatingDictationState.Idle, cancelledState)

            // Liberamos STT para simular resultado tardío tras la cancelación
            releaseStt.countDown()
            executor.submit { asyncCompleted.countDown() }.get(5, TimeUnit.SECONDS)

            assertEquals(FloatingDictationState.Idle, lateFixture.coordinator.state)
            assertTrue(lateFixture.focusPort.insertCalls.isEmpty())
            assertTrue(lateFixture.clipboardPort.copyCalls.isEmpty())
            assertTrue(lateFixture.history.listAll().isEmpty())
            assertFalse(Files.exists(lateAudio))
        } finally {
            executor.shutdownNow()
        }
    }

    private fun createFixture(
        initialFocus: TargetFieldSnapshot? = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "com.whatsapp:id/entry"),
        ),
        permissions: GlobalDictationPermissions = GlobalDictationPermissions(
            hasMic = true,
            hasOverlay = true,
            hasAccessibility = true,
            hasNotifications = true,
            hasActiveModel = true,
        ),
        runAsync: (() -> Unit) -> Unit = { it() },
    ): Fixture {
        val audioDir = Files.createDirectory(tempDir.resolve("global_audio_${System.nanoTime()}"))
        val audioStore = TempFileAudioStore(audioDir)
        val recorder = FakeAudioRecorderPort(audioStore)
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
        var currentClock = 1_700_000_000_000L

        val transcriptionController = OfflineTranscriptionController(
            captureController = captureController,
            catalogController = catalogController,
            modelLocator = locator,
            engine = engine,
            historyRepository = history,
            clockMs = { currentClock },
            chunkSamples = 4,
            maxSamples = 100,
        )

        val focusPort = FakeTargetFocusPort(currentSnapshot = initialFocus)
        val clipboardPort = FakeClipboardFallbackPort()
        val scheduledDelays = mutableListOf<Long>()
        val scheduledCallbacks = mutableListOf<() -> Unit>()

        val coordinator = GlobalDictationCoordinator(
            captureController = captureController,
            transcriptionController = transcriptionController,
            focusPort = focusPort,
            clipboardPort = clipboardPort,
            permissionsProvider = { permissions },
            clockMs = { currentClock },
            scheduleNoticeDismiss = { delayMs, action ->
                scheduledDelays.add(delayMs)
                scheduledCallbacks.add(action)
            },
            runAsync = runAsync,
        )

        return Fixture(
            captureController = captureController,
            recorder = recorder,
            engine = engine,
            history = history,
            focusPort = focusPort,
            clipboardPort = clipboardPort,
            coordinator = coordinator,
            scheduledDismissDelays = scheduledDelays,
            scheduledDismissCallbacks = scheduledCallbacks,
        )
    }

    private class Fixture(
        val captureController: AudioCaptureController,
        val recorder: FakeAudioRecorderPort,
        val engine: FakeSttEngine,
        val history: FakeHistoryRepository,
        val focusPort: FakeTargetFocusPort,
        val clipboardPort: FakeClipboardFallbackPort,
        val coordinator: GlobalDictationCoordinator,
        val scheduledDismissDelays: MutableList<Long>,
        val scheduledDismissCallbacks: MutableList<() -> Unit>,
    )

    private class FakeTargetFocusPort(
        var currentSnapshot: TargetFieldSnapshot?,
        var accessibilityActive: Boolean = true,
        var insertResult: Boolean = true,
    ) : TargetFocusPort {
        data class InsertCall(
            val expected: TargetFieldFingerprint,
            val newText: String,
            val cursorEnd: Int,
        )

        val insertCalls = mutableListOf<InsertCall>()

        override fun currentFocusedField(): TargetFieldSnapshot? = currentSnapshot

        override fun isAccessibilityActive(): Boolean = accessibilityActive

        override fun insertText(expected: TargetFieldFingerprint, newText: String, cursorEnd: Int): Boolean {
            insertCalls.add(InsertCall(expected, newText, cursorEnd))
            return insertResult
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
        private val store: TempFileAudioStore,
    ) : AudioRecorderPort {
        var startCalls = 0
        var stopCalls = 0
        var lastAudioPath: Path? = null

        override fun start(handle: EphemeralAudioHandle) {
            startCalls++
            val path = Path.of(handle.absolutePath)
            lastAudioPath = path
            // Escribe 4 muestras PCM16 válidas para permitir que el lector lea 1 chunk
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
            val id = "global-audio-${seq++}"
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

        override fun purgeOrphans(): Int {
            val count = handles.size
            handles.values.forEach { Files.deleteIfExists(Path.of(it.absolutePath)) }
            handles.clear()
            return count
        }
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

    private class FakeSttEngine : SttEnginePortProxy()

    private open class SttEnginePortProxy : dev.dictaai.core.stt.SttEnginePort {
        val chunkResponses = ArrayDeque<String>()
        var onTranscribeChunk: ((callIndex: Int, samples: FloatArray) -> String)? = null
        var transcribeCalls = 0
        var unloadCalls = 0

        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) = Unit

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
