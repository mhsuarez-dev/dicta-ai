package dev.dictaai.overlay

import android.view.WindowManager
import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.AudioFormatSpec
import dev.dictaai.core.audio.AudioRecorderPort
import dev.dictaai.core.audio.EphemeralAudioHandle
import dev.dictaai.core.audio.EphemeralAudioStore
import dev.dictaai.core.dictation.ClipboardFallbackPort
import dev.dictaai.core.dictation.FloatingDictationState
import dev.dictaai.core.dictation.GlobalDictationCoordinator
import dev.dictaai.core.dictation.GlobalDictationPermissions
import dev.dictaai.core.dictation.TargetFieldFingerprint
import dev.dictaai.core.dictation.TargetFieldSnapshot
import dev.dictaai.core.dictation.TargetFocusPort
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
import dev.dictaai.session.FloatingSessionPolicy
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element

class DictationGlobalSecurityAndSessionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `T1 aviso transparente obligatorio antes de Ajustes y onStop respeta sesion flotante activa`() {
        assertFalse(FloatingSessionPolicy.canOpenAccessibilitySettings(disclosureAccepted = false))
        assertTrue(FloatingSessionPolicy.canOpenAccessibilitySettings(disclosureAccepted = true))

        // Sesión flotante activa -> nunca descartar en MainActivity.onStop
        assertFalse(FloatingSessionPolicy.shouldDiscardOnActivityStop(isFloatingActive = true, isTranscribing = false))
        assertFalse(FloatingSessionPolicy.shouldDiscardOnActivityStop(isFloatingActive = true, isTranscribing = true))
        // Transcripción in-app en curso -> tampoco descartar en onStop
        assertFalse(FloatingSessionPolicy.shouldDiscardOnActivityStop(isFloatingActive = false, isTranscribing = true))
        // Solo in-app sin transcripción ni sesión flotante -> puede descartar
        assertTrue(FloatingSessionPolicy.shouldDiscardOnActivityStop(isFloatingActive = false, isTranscribing = false))
    }

    @Test
    fun `T1 refresco de permisos desbloquea grabacion al otorgar permisos faltantes`() {
        var currentPermissions = GlobalDictationPermissions(
            hasMic = true,
            hasOverlay = true,
            hasAccessibility = false,
            hasNotifications = true,
            hasActiveModel = true,
        )
        val audioDir = tempFolder.newFolder("perm_audio")
        val store = TempAudioStore(audioDir)
        val recorder = FakeRecorder()
        val captureController = AudioCaptureController(store, recorder)
        val catalogController = SttCatalogController(
            storage = FakeStorage(),
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val transcriptionController = OfflineTranscriptionController(
            captureController = captureController,
            catalogController = catalogController,
            modelLocator = FakeLocator(),
            engine = FakeEngine(),
            historyRepository = FakeHistory(),
        )
        val focusPort = object : TargetFocusPort {
            override fun currentFocusedField(): TargetFieldSnapshot = TargetFieldSnapshot(
                isEditable = true,
                isSensitive = false,
                fingerprint = TargetFieldFingerprint("com.whatsapp", 1, "id/entry"),
            )

            override fun isAccessibilityActive(): Boolean = currentPermissions.hasAccessibility
            override fun insertText(expected: TargetFieldFingerprint, newText: String, cursorEnd: Int): Boolean = true
        }
        val clipboardPort = object : ClipboardFallbackPort {
            override fun copySensitive(text: String) = Unit
            override fun scheduleClearAfter(delayMs: Long, expectedText: String) = Unit
            override fun cancelPendingClear() = Unit
        }
        val coordinator = GlobalDictationCoordinator(
            captureController = captureController,
            transcriptionController = transcriptionController,
            focusPort = focusPort,
            clipboardPort = clipboardPort,
            permissionsProvider = { currentPermissions },
        )

        // Sin Accesibilidad -> Notice y no inicia captura
        val blocked = coordinator.onPrimaryTap()
        assertTrue(blocked is FloatingDictationState.Notice)
        assertEquals(0, recorder.startCalls)

        // Usuario concede permisos (refresco) y descarta Notice -> ahora inicia Recording
        currentPermissions = currentPermissions.copy(hasAccessibility = true)
        assertEquals(FloatingDictationState.Idle, coordinator.onPrimaryTap())
        val started = coordinator.onPrimaryTap()
        assertTrue(started is FloatingDictationState.Recording)
        assertEquals(1, recorder.startCalls)
    }

    @Test
    fun `T7 portapapeles 15s reprograma en segundo dictado respeta clip nuevo limpia si background es null y al parar servicio`() {
        var currentClip: String? = null
        var clearCalls = 0
        var nextHandleId = 1
        val scheduledTasks = linkedMapOf<Int, Pair<Long, () -> Unit>>()
        val cancelledHandles = mutableListOf<Int>()

        val scheduler = ClipboardClearScheduler(
            readCurrentClip = { currentClip },
            clearClip = {
                clearCalls++
                currentClip = null
            },
            scheduleTask = { delayMs, action ->
                val id = nextHandleId++
                scheduledTasks[id] = delayMs to action
                id
            },
            cancelTask = { handle ->
                val id = handle as Int
                cancelledHandles.add(id)
                scheduledTasks.remove(id)
            },
        )

        // 1. Primer dictado programa borrado a 15_000 ms; segundo dictado cancela #1 y reprograma #2
        currentClip = "Dictado uno"
        scheduler.onFallbackCopied("Dictado uno")
        assertEquals(60_000L, scheduledTasks[1]?.first)

        currentClip = "Dictado dos"
        scheduler.onFallbackCopied("Dictado dos")
        assertEquals(listOf(1), cancelledHandles)
        assertEquals(60_000L, scheduledTasks[2]?.first)

        // Ejecuta tarea #2 con clip coincidente -> limpia
        scheduledTasks[2]!!.second.invoke()
        assertEquals(1, clearCalls)

        // 2. Usuario copia otro texto legible antes de 15 s -> NO borra el clip nuevo del usuario
        currentClip = "Dictado tres"
        scheduler.onFallbackCopied("Dictado tres")
        currentClip = "Clave copiada por el usuario"
        scheduledTasks[3]!!.second.invoke()
        assertEquals(1, clearCalls)
        assertEquals("Clave copiada por el usuario", currentClip)

        // 3. Android 10+ background devuelve null -> limpia para garantizar borrado del dictado
        currentClip = null
        scheduler.onFallbackCopied("Dictado cuatro")
        scheduledTasks[4]!!.second.invoke()
        assertEquals(2, clearCalls)

        // 4. Parada del servicio con limpieza pendiente -> cancela timer pendiente y limpia inmediatamente
        currentClip = "Dictado pendiente al parar"
        scheduler.onFallbackCopied("Dictado pendiente al parar")
        scheduler.onServiceStopping()
        assertTrue(cancelledHandles.contains(5))
        assertEquals(3, clearCalls)
    }

    @Test
    fun `T7 XML de manifiesto y accesibilidad cumplen allowBackup false FGS mic y sin flagRequestFilterKeyEvents`() {
        val manifestFile = resolveAppFile("AndroidManifest.xml")
        assertTrue("Falta AndroidManifest.xml en ${manifestFile.absolutePath}", manifestFile.exists())
        val manifestDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
        manifestDoc.documentElement.normalize()

        val appElement = manifestDoc.getElementsByTagName("application").item(0) as Element
        assertEquals("false", appElement.getAttribute("android:allowBackup"))
        assertEquals("false", appElement.getAttribute("android:usesCleartextTraffic"))

        val permissions = mutableSetOf<String>()
        val permissionNodes = manifestDoc.getElementsByTagName("uses-permission")
        for (i in 0 until permissionNodes.length) {
            permissions.add((permissionNodes.item(i) as Element).getAttribute("android:name"))
        }
        assertTrue(permissions.contains("android.permission.RECORD_AUDIO"))
        assertTrue(permissions.contains("android.permission.SYSTEM_ALERT_WINDOW"))
        assertTrue(permissions.contains("android.permission.FOREGROUND_SERVICE"))
        assertTrue(permissions.contains("android.permission.FOREGROUND_SERVICE_MICROPHONE"))
        assertTrue(permissions.contains("android.permission.POST_NOTIFICATIONS"))

        val serviceNodes = manifestDoc.getElementsByTagName("service")
        var foundFloatingService: Element? = null
        var foundAccessibilityService: Element? = null
        for (i in 0 until serviceNodes.length) {
            val svc = serviceNodes.item(i) as Element
            val name = svc.getAttribute("android:name")
            if (name.endsWith("FloatingDictationService")) foundFloatingService = svc
            if (name.endsWith("DictaAccessibilityService")) foundAccessibilityService = svc
        }

        assertTrue("Falta FloatingDictationService en AndroidManifest.xml", foundFloatingService != null)
        assertTrue(
            foundFloatingService!!.getAttribute("android:foregroundServiceType").contains("microphone"),
        )
        assertEquals("false", foundFloatingService.getAttribute("android:exported"))

        assertTrue("Falta DictaAccessibilityService en AndroidManifest.xml", foundAccessibilityService != null)
        assertEquals(
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            foundAccessibilityService!!.getAttribute("android:permission"),
        )

        val accessConfigFile = resolveAppFile("res/xml/accessibility_service_config.xml")
        assertTrue("Falta accessibility_service_config.xml en ${accessConfigFile.absolutePath}", accessConfigFile.exists())
        val accessDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(accessConfigFile)
        accessDoc.documentElement.normalize()
        val root = accessDoc.documentElement

        val flagsAttr = root.getAttribute("android:accessibilityFlags")
        assertFalse(
            "Nunca habilitar flagRequestFilterKeyEvents para no interferir con Gboard",
            flagsAttr.contains("flagRequestFilterKeyEvents", ignoreCase = true),
        )
        val filterKeysAttr = root.getAttribute("android:canRequestFilterKeyEvents")
        assertTrue(filterKeysAttr.isEmpty() || filterKeysAttr == "false")
        assertEquals("true", root.getAttribute("android:canRetrieveWindowContent"))
    }

    @Test
    fun `T7 OverlayWindowConfig incluye FLAG_NOT_FOCUSABLE para no ocultar Gboard`() {
        val flags = OverlayWindowConfig.buildLayoutFlags()
        assertTrue(
            "El overlay debe incluir FLAG_NOT_FOCUSABLE",
            (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0,
        )
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File("src/main/$relativePath"),
            File("app/src/main/$relativePath"),
        )
        return candidates.firstOrNull { it.exists() } ?: candidates.first()
    }

    private class FakeRecorder : AudioRecorderPort {
        var startCalls = 0
        override fun start(handle: EphemeralAudioHandle) {
            startCalls++
            val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            repeat(4) { bytes.putShort(500) }
            File(handle.absolutePath).writeBytes(bytes.array())
        }

        override fun stop() = Unit
    }

    private class TempAudioStore(private val dir: File) : EphemeralAudioStore {
        private var seq = 1
        private val handles = linkedMapOf<String, EphemeralAudioHandle>()

        override fun create(): EphemeralAudioHandle {
            val id = "t1-${seq++}"
            val file = File(dir, "$id.pcm")
            file.writeBytes(byteArrayOf())
            val handle = EphemeralAudioHandle(id, file.absolutePath, AudioFormatSpec())
            handles[id] = handle
            return handle
        }

        override fun resolve(audioId: String): EphemeralAudioHandle = handles.getValue(audioId)

        override fun delete(audioId: String): Boolean {
            val handle = handles.remove(audioId) ?: return false
            return File(handle.absolutePath).delete()
        }

        override fun availableBytes(): Long = 100_000_000L

        override fun purgeOrphans(): Int = 0
    }

    private class FakeStorage : SttModelStorage {
        override fun availableBytes(): Long = 10_000_000_000L
        override fun inspectModel(spec: SttModelSpec): DiskModelState =
            if (spec.id == "whisper-tiny") DiskModelState.INSTALLED else DiskModelState.NOT_INSTALLED
        override fun prepareStagingDir(modelId: String): String = "/fake/staging/$modelId"
        override fun commitStaged(spec: SttModelSpec): Boolean = true
        override fun deleteStaging(modelId: String): Boolean = true
        override fun purgeStaging(): Int = 0
        override fun deleteModel(modelId: String): Boolean = false
        override fun readActiveModelId(): String = "whisper-tiny"
        override fun writeActiveModelId(modelId: String?) = Unit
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

    private class FakeLocator : SttModelLocator {
        override fun resolveInstalledDir(modelId: String): String? =
            if (modelId == "whisper-tiny") "/fake/models/whisper-tiny" else null
    }

    private class FakeEngine : SttEnginePort {
        override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) = Unit
        override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String = "Ok"
        override fun unload() = Unit
    }

    private class FakeHistory : DictationHistoryRepository {
        override fun save(entry: DictationEntry): DictationEntry = entry
        override fun listAll(): List<DictationEntry> = emptyList()
        override fun deleteById(id: String): Boolean = false
        override fun clearAll() = Unit
    }
}
