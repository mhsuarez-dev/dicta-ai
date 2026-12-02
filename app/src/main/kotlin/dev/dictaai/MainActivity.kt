package dev.dictaai

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.dictaai.audio.AndroidAudioRecorder
import dev.dictaai.audio.FileEphemeralAudioStore
import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.CaptureStartResult
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.audio.StopReason
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import dev.dictaai.core.stt.DeleteModelResult
import dev.dictaai.core.stt.DownloadStartResult
import dev.dictaai.core.stt.ModelInstallStatus
import dev.dictaai.core.stt.OfflineTranscriptionController
import dev.dictaai.core.stt.SelectModelResult
import dev.dictaai.core.stt.SttCatalogController
import dev.dictaai.core.stt.SttCatalogPolicy
import dev.dictaai.core.stt.SttCatalogSnapshot
import dev.dictaai.core.stt.SttErrorMessages
import dev.dictaai.core.stt.SttLanguageMode
import dev.dictaai.core.stt.SttModelCatalogItem
import dev.dictaai.core.stt.SttModelLocator
import dev.dictaai.core.stt.TranscriptionError
import dev.dictaai.core.stt.TranscriptionOutcome
import dev.dictaai.history.FileDictationHistoryRepository
import dev.dictaai.stt.FileSttModelStorage
import dev.dictaai.stt.HttpsSttDownloader
import dev.dictaai.stt.SafeTarBz2Extractor
import dev.dictaai.stt.SherpaOnnxSttEngine
import dev.dictaai.ui.theme.DictaTheme
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private data class SttCatalogUiState(
    val snapshot: SttCatalogSnapshot = SttCatalogSnapshot(emptyList(), null),
    val catalogMessage: String? = null,
    val pendingMeteredModelId: String? = null,
)

private data class DictaMainUiState(
    val captureState: CaptureState = CaptureState.Idle,
    val statusNote: String? = null,
    val languageMode: SttLanguageMode = SttLanguageMode.SPANISH,
    val isTranscribing: Boolean = false,
    val completedChunks: Int = 0,
    val totalChunks: Int = 0,
    val historyEntries: List<DictationEntry> = emptyList(),
)

private object SttCatalogHolder {
    private val initLock = Any()
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private val progressThrottleNs = TimeUnit.MILLISECONDS.toNanos(150L)

    @Volatile
    private var controller: SttCatalogController? = null

    @Volatile
    private var modelStorage: FileSttModelStorage? = null

    private val _uiState = MutableStateFlow(SttCatalogUiState())
    val uiState: StateFlow<SttCatalogUiState> = _uiState.asStateFlow()

    fun ensureInitialized(filesDir: File) {
        if (controller != null) return
        synchronized(initLock) {
            if (controller != null) return
            val policy = SttCatalogPolicy()
            val storage = FileSttModelStorage(filesDir)
            val created = SttCatalogController(
                storage = storage,
                downloader = HttpsSttDownloader(
                    connectTimeoutMs = policy.connectTimeoutMs,
                    readTimeoutMs = policy.readTimeoutMs,
                ),
                extractor = SafeTarBz2Extractor(),
                policy = policy,
            )
            modelStorage = storage
            controller = created
            refreshIntegrity()
        }
    }

    fun catalogController(): SttCatalogController? = controller

    fun modelLocator(): SttModelLocator? = modelStorage

    fun refreshIntegrity() {
        val current = controller ?: return
        controlExecutor.execute {
            val refreshedSnapshot = current.refreshIntegrity()
            _uiState.update { it.copy(snapshot = refreshedSnapshot) }
        }
    }

    fun refreshSnapshot() {
        val current = controller ?: return
        _uiState.update { it.copy(snapshot = current.snapshot()) }
    }

    fun requestDownload(modelId: String, onMeteredNetwork: Boolean, meteredConfirmed: Boolean) {
        val current = controller ?: return
        _uiState.update {
            it.copy(
                pendingMeteredModelId = null,
                catalogMessage = null,
            )
        }
        downloadExecutor.execute {
            val lastProgressAtNs = AtomicLong(System.nanoTime() - progressThrottleNs)
            val result = current.startDownload(
                modelId = modelId,
                onMeteredNetwork = onMeteredNetwork,
                meteredConfirmed = meteredConfirmed,
                onProgress = { bytesRead, totalBytes ->
                    val nowNs = System.nanoTime()
                    val prevNs = lastProgressAtNs.get()
                    val isFinal = totalBytes > 0L && bytesRead >= totalBytes
                    if (isFinal || nowNs - prevNs >= progressThrottleNs) {
                        if (lastProgressAtNs.compareAndSet(prevNs, nowNs) || isFinal) {
                            _uiState.update { it.copy(snapshot = current.snapshot()) }
                        }
                    }
                },
            )
            val updatedSnapshot = current.snapshot()
            _uiState.update { state ->
                when (result) {
                    is DownloadStartResult.Completed -> state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = "Modelo ${result.modelId} instalado y verificado.",
                    )
                    DownloadStartResult.AlreadyInstalled -> state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = "El modelo ya está instalado.",
                    )
                    is DownloadStartResult.AlreadyDownloading -> state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = "Ya hay una descarga en curso (${result.modelId}).",
                    )
                    DownloadStartResult.MeteredConfirmationRequired -> state.copy(
                        snapshot = updatedSnapshot,
                        pendingMeteredModelId = modelId,
                    )
                    DownloadStartResult.ModelNotFound -> state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = "El modelo solicitado no existe en el catálogo.",
                    )
                    DownloadStartResult.Cancelled -> state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = "Descarga cancelada.",
                    )
                    is DownloadStartResult.Failed -> state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = SttErrorMessages.formatCatalogError(result.error),
                    )
                }
            }
        }
    }

    fun dismissMeteredDialog() {
        _uiState.update { it.copy(pendingMeteredModelId = null) }
    }

    fun cancelDownload() {
        val current = controller ?: return
        controlExecutor.execute {
            current.cancelDownload()
            _uiState.update { it.copy(snapshot = current.snapshot()) }
        }
    }

    fun selectActiveModel(
        modelId: String,
        transcriptionController: OfflineTranscriptionController,
    ) {
        val current = controller ?: return
        controlExecutor.execute {
            val result = transcriptionController.withEngineUnloaded {
                current.selectActiveModel(modelId)
            }
            if (result == null) {
                _uiState.update {
                    it.copy(catalogMessage = "Espera a que termine la transcripción actual.")
                }
                return@execute
            }
            val updatedSnapshot = current.snapshot()
            val message = when (result) {
                is SelectModelResult.Selected -> "Modelo activo: ${result.modelId}"
                SelectModelResult.ModelNotFound -> "El modelo no existe en el catálogo."
                SelectModelResult.NotInstalled -> "Descarga el modelo antes de activarlo."
                SelectModelResult.BusyDownloading -> "Espera a que termine la descarga actual."
                SelectModelResult.ModelCorrupted -> "El modelo está dañado; vuelve a descargarlo."
            }
            _uiState.update {
                it.copy(
                    snapshot = updatedSnapshot,
                    catalogMessage = message,
                )
            }
        }
    }

    fun deleteModel(
        modelId: String,
        transcriptionController: OfflineTranscriptionController,
    ) {
        val current = controller ?: return
        controlExecutor.execute {
            val result = transcriptionController.withEngineUnloaded {
                current.deleteModel(modelId)
            }
            if (result == null) {
                _uiState.update {
                    it.copy(catalogMessage = "Espera a que termine la transcripción actual.")
                }
                return@execute
            }
            val updatedSnapshot = current.snapshot()
            val message = when (result) {
                is DeleteModelResult.Deleted -> "Modelo ${result.modelId} eliminado."
                DeleteModelResult.ModelNotFound -> "El modelo no existe en el catálogo."
                DeleteModelResult.NotInstalled -> "El modelo no estaba instalado."
                DeleteModelResult.BlockedWhileDownloading -> "Cancela la descarga en curso antes de borrar."
                DeleteModelResult.StorageError -> "No se pudo eliminar el modelo del almacenamiento."
            }
            _uiState.update {
                it.copy(
                    snapshot = updatedSnapshot,
                    catalogMessage = message,
                )
            }
        }
    }
}

private object DictaSessionHolder {
    private val initLock = Any()
    private val transcriptionExecutor = Executors.newSingleThreadExecutor()
    private val historyExecutor = Executors.newSingleThreadExecutor()
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private val historyReady = CountDownLatch(1)

    @Volatile
    private var initialized = false

    @Volatile
    private var historyRepositoryInstance: FileDictationHistoryRepository? = null

    private val historyRepositoryProxy = object : DictationHistoryRepository {
        private fun awaitRepo(): FileDictationHistoryRepository {
            historyReady.await()
            return checkNotNull(historyRepositoryInstance)
        }

        override fun save(entry: DictationEntry): DictationEntry = awaitRepo().save(entry)
        override fun listAll(): List<DictationEntry> = awaitRepo().listAll()
        override fun deleteById(id: String): Boolean = awaitRepo().deleteById(id)
        override fun clearAll() = awaitRepo().clearAll()
    }

    private lateinit var audioStore: FileEphemeralAudioStore
    private lateinit var captureController: AudioCaptureController
    private lateinit var transcriptionController: OfflineTranscriptionController
    private val sttEngine = SherpaOnnxSttEngine()

    private val _uiState = MutableStateFlow(DictaMainUiState())
    val uiState: StateFlow<DictaMainUiState> = _uiState.asStateFlow()

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            val appContext = context.applicationContext
            SttCatalogHolder.ensureInitialized(appContext.filesDir)

            audioStore = FileEphemeralAudioStore(appContext.cacheDir)
            val mainHandler = Handler(Looper.getMainLooper())
            val recorder = AndroidAudioRecorder(
                context = appContext,
                onAudioFocusLost = {
                    mainHandler.post {
                        val updated = captureController.onAudioFocusLost()
                        _uiState.update { state ->
                            state.copy(
                                captureState = updated,
                                statusNote = if (updated !is CaptureState.Recording) null else state.statusNote,
                            )
                        }
                    }
                },
                onError = { err ->
                    mainHandler.post {
                        val updated = captureController.onRecorderError(err)
                        _uiState.update { state ->
                            state.copy(
                                captureState = updated,
                                statusNote = if (updated is CaptureState.Failed) {
                                    "Error de captura: ${updated.error}"
                                } else {
                                    state.statusNote
                                },
                            )
                        }
                    }
                },
            )
            captureController = AudioCaptureController(audioStore, recorder)

            val catalogController = checkNotNull(SttCatalogHolder.catalogController())
            val modelLocator = checkNotNull(SttCatalogHolder.modelLocator())
            transcriptionController = OfflineTranscriptionController(
                captureController = captureController,
                catalogController = catalogController,
                modelLocator = modelLocator,
                engine = sttEngine,
                historyRepository = historyRepositoryProxy,
            )

            initialized = true

            historyExecutor.execute {
                if (captureController.state is CaptureState.Idle) {
                    runCatching { audioStore.purgeOrphans() }
                }
                val repo = FileDictationHistoryRepository(appContext.filesDir)
                historyRepositoryInstance = repo
                historyReady.countDown()
                val entries = repo.listAll()
                _uiState.update {
                    it.copy(
                        captureState = captureController.state,
                        historyEntries = entries,
                    )
                }
            }
        }
    }

    fun startCapture(hasPermission: Boolean) {
        if (!initialized) return
        if (_uiState.value.isTranscribing) {
            _uiState.update {
                it.copy(statusNote = "Espera a que termine la transcripción actual.")
            }
            return
        }
        val result = captureController.start(hasMicPermission = hasPermission)
        val note = when (result) {
            is CaptureStartResult.Started -> "Grabando (${result.audioId})"
            CaptureStartResult.AlreadyRecording -> "Ya hay una grabación en curso"
            CaptureStartResult.PendingAudioUnconsumed -> "Consume o descarta el audio pendiente"
            is CaptureStartResult.Failed -> "Error al iniciar: ${result.error}"
        }
        _uiState.update {
            it.copy(
                captureState = captureController.state,
                statusNote = note,
            )
        }
    }

    fun stopCapture() {
        if (!initialized) return
        val updated = captureController.stop()
        _uiState.update { state ->
            state.copy(
                captureState = updated,
                statusNote = if (updated !is CaptureState.Recording) null else state.statusNote,
            )
        }
    }

    fun cancelCapture() {
        if (!initialized) return
        val updated = captureController.cancel()
        _uiState.update {
            it.copy(
                captureState = updated,
                statusNote = "Grabación cancelada y borrada",
            )
        }
    }

    fun tickCapture(elapsedMs: Long): CaptureState {
        if (!initialized) return _uiState.value.captureState
        val updated = captureController.onTick(elapsedMs)
        _uiState.update { state ->
            state.copy(
                captureState = updated,
                statusNote = if (updated !is CaptureState.Recording) null else state.statusNote,
            )
        }
        return updated
    }

    fun selectLanguage(mode: SttLanguageMode) {
        if (!initialized || _uiState.value.isTranscribing) return
        _uiState.update { it.copy(languageMode = mode) }
    }

    fun startOfflineTranscription() {
        if (!initialized) return
        val currentState = _uiState.value
        if (currentState.isTranscribing || captureController.state !is CaptureState.Completed) {
            return
        }
        val selectedLanguage = currentState.languageMode
        _uiState.update {
            it.copy(
                isTranscribing = true,
                completedChunks = 0,
                totalChunks = 0,
                statusNote = "Transcribiendo offline...",
            )
        }

        transcriptionExecutor.execute {
            val outcome = transcriptionController.transcribePending(
                languageMode = selectedLanguage,
            ) { completed, total ->
                _uiState.update {
                    it.copy(
                        completedChunks = completed,
                        totalChunks = total,
                    )
                }
            }
            val updatedHistory = historyRepositoryProxy.listAll()
            val updatedCapture = captureController.state
            val message = formatTranscriptionOutcome(outcome)

            _uiState.update {
                it.copy(
                    captureState = updatedCapture,
                    isTranscribing = false,
                    completedChunks = 0,
                    totalChunks = 0,
                    statusNote = message,
                    historyEntries = updatedHistory,
                )
            }
        }
    }

    fun cancelTranscription() {
        if (!initialized) return
        transcriptionController.cancelTranscription()
        _uiState.update {
            it.copy(statusNote = "Cancelando transcripción...")
        }
    }

    fun discardPendingCapture() {
        if (!initialized || _uiState.value.isTranscribing) return
        val updated = captureController.discardPending()
        _uiState.update {
            it.copy(
                captureState = updated,
                statusNote = "Audio pendiente descartado",
            )
        }
    }

    fun deleteHistoryEntry(entryId: String) {
        if (!initialized) return
        historyExecutor.execute {
            val deleted = historyRepositoryProxy.deleteById(entryId)
            val updated = historyRepositoryProxy.listAll()
            _uiState.update {
                it.copy(
                    historyEntries = updated,
                    statusNote = if (deleted) "Dictado eliminado del historial" else it.statusNote,
                )
            }
        }
    }

    fun clearHistory() {
        if (!initialized) return
        historyExecutor.execute {
            historyRepositoryProxy.clearAll()
            _uiState.update {
                it.copy(
                    historyEntries = emptyList(),
                    statusNote = "Historial local limpiado",
                )
            }
        }
    }

    fun selectActiveModel(modelId: String) {
        if (!initialized) return
        SttCatalogHolder.selectActiveModel(modelId, transcriptionController)
    }

    fun deleteModel(modelId: String) {
        if (!initialized) return
        SttCatalogHolder.deleteModel(modelId, transcriptionController)
    }

    fun setStatusNote(note: String) {
        _uiState.update { it.copy(statusNote = note) }
    }

    fun unloadEngine() {
        if (!initialized) return
        controlExecutor.execute {
            transcriptionController.unloadEngine()
        }
    }

    fun onActivityStop(isFinishing: Boolean) {
        if (!initialized) return
        val isTranscribing = _uiState.value.isTranscribing
        when (val current = captureController.state) {
            is CaptureState.Recording -> {
                captureController.cancel()
                _uiState.update { it.copy(statusNote = null) }
            }
            is CaptureState.Completed -> {
                if (!isTranscribing && (current.stopReason != StopReason.AUDIO_FOCUS_LOST || isFinishing)) {
                    captureController.discardPending()
                    _uiState.update { it.copy(statusNote = null) }
                }
            }
            else -> _uiState.update { it.copy(statusNote = null) }
        }
        _uiState.update { it.copy(captureState = captureController.state) }
    }

    fun onActivityFinishing() {
        if (!initialized) return
        captureController.cancel()
        captureController.discardPending()
        transcriptionController.cancelTranscription()
        controlExecutor.execute {
            transcriptionController.unloadEngine()
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DictaSessionHolder.ensureInitialized(applicationContext)

        setContent {
            val catalogUiState by SttCatalogHolder.uiState.collectAsState()
            val uiState by DictaSessionHolder.uiState.collectAsState()

            DictaTheme {
                DictaHomeScreen(
                    captureState = uiState.captureState,
                    statusNote = uiState.statusNote,
                    languageMode = uiState.languageMode,
                    isTranscribing = uiState.isTranscribing,
                    completedChunks = uiState.completedChunks,
                    totalChunks = uiState.totalChunks,
                    historyEntries = uiState.historyEntries,
                    catalogSnapshot = catalogUiState.snapshot,
                    catalogMessage = catalogUiState.catalogMessage,
                    pendingMeteredModelId = catalogUiState.pendingMeteredModelId,
                    onStartRequested = { hasPermission ->
                        DictaSessionHolder.startCapture(hasPermission)
                    },
                    onStop = {
                        DictaSessionHolder.stopCapture()
                    },
                    onCancel = {
                        DictaSessionHolder.cancelCapture()
                    },
                    onTick = { elapsedMs ->
                        DictaSessionHolder.tickCapture(elapsedMs)
                    },
                    onSelectLanguage = { mode ->
                        DictaSessionHolder.selectLanguage(mode)
                    },
                    onTranscribePending = {
                        DictaSessionHolder.startOfflineTranscription()
                    },
                    onCancelTranscription = {
                        DictaSessionHolder.cancelTranscription()
                    },
                    onDiscardPending = {
                        DictaSessionHolder.discardPendingCapture()
                    },
                    onCopyHistoryEntry = { entry ->
                        copyToClipboard(entry.finalText)
                    },
                    onDeleteHistoryEntry = { entryId ->
                        DictaSessionHolder.deleteHistoryEntry(entryId)
                    },
                    onClearHistory = {
                        DictaSessionHolder.clearHistory()
                    },
                    onDownloadModel = { modelId ->
                        SttCatalogHolder.requestDownload(
                            modelId = modelId,
                            onMeteredNetwork = isActiveNetworkMetered(applicationContext),
                            meteredConfirmed = false,
                        )
                    },
                    onConfirmMeteredDownload = { modelId ->
                        SttCatalogHolder.requestDownload(
                            modelId = modelId,
                            onMeteredNetwork = isActiveNetworkMetered(applicationContext),
                            meteredConfirmed = true,
                        )
                    },
                    onDismissMeteredDialog = {
                        SttCatalogHolder.dismissMeteredDialog()
                    },
                    onCancelModelDownload = {
                        SttCatalogHolder.cancelDownload()
                    },
                    onSelectActiveModel = { modelId ->
                        DictaSessionHolder.selectActiveModel(modelId)
                    },
                    onDeleteModel = { modelId ->
                        DictaSessionHolder.deleteModel(modelId)
                    },
                )
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("dicta-ai", text))
        DictaSessionHolder.setStatusNote("Texto copiado al portapapeles")
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            DictaSessionHolder.onActivityStop(isFinishing = isFinishing)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            DictaSessionHolder.unloadEngine()
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            DictaSessionHolder.onActivityFinishing()
        }
        super.onDestroy()
    }
}

@Composable
fun DictaHomeScreen(
    captureState: CaptureState = CaptureState.Idle,
    statusNote: String? = null,
    languageMode: SttLanguageMode = SttLanguageMode.SPANISH,
    isTranscribing: Boolean = false,
    completedChunks: Int = 0,
    totalChunks: Int = 0,
    historyEntries: List<DictationEntry> = emptyList(),
    catalogSnapshot: SttCatalogSnapshot = SttCatalogSnapshot(emptyList(), null),
    catalogMessage: String? = null,
    pendingMeteredModelId: String? = null,
    onStartRequested: (Boolean) -> Unit = {},
    onStop: () -> Unit = {},
    onCancel: () -> Unit = {},
    onTick: (Long) -> CaptureState = { captureState },
    onSelectLanguage: (SttLanguageMode) -> Unit = {},
    onTranscribePending: () -> Unit = {},
    onCancelTranscription: () -> Unit = {},
    onDiscardPending: () -> Unit = {},
    onCopyHistoryEntry: (DictationEntry) -> Unit = {},
    onDeleteHistoryEntry: (String) -> Unit = {},
    onClearHistory: () -> Unit = {},
    onDownloadModel: (String) -> Unit = {},
    onConfirmMeteredDownload: (String) -> Unit = {},
    onDismissMeteredDialog: () -> Unit = {},
    onCancelModelDownload: () -> Unit = {},
    onSelectActiveModel: (String) -> Unit = {},
    onDeleteModel: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onStartRequested(granted)
    }

    LaunchedEffect(captureState is CaptureState.Recording) {
        if (captureState is CaptureState.Recording) {
            val startedAt = SystemClock.elapsedRealtime()
            while (true) {
                val updated = onTick(SystemClock.elapsedRealtime() - startedAt)
                if (updated !is CaptureState.Recording) break
                delay(100L)
            }
        }
    }

    val hasActiveTransfer = catalogSnapshot.models.any {
        it.status is ModelInstallStatus.Downloading || it.status is ModelInstallStatus.Verifying
    }
    LaunchedEffect(hasActiveTransfer) {
        while (hasActiveTransfer) {
            SttCatalogHolder.refreshSnapshot()
            delay(250L)
        }
    }

    if (pendingMeteredModelId != null) {
        val pendingSpec = catalogSnapshot.models.firstOrNull { it.spec.id == pendingMeteredModelId }?.spec
        AlertDialog(
            onDismissRequest = onDismissMeteredDialog,
            title = { Text("Descarga en red de uso medido") },
            text = {
                val sizeLabel = pendingSpec?.let { formatSizeMb(it.downloadBytes) }.orEmpty()
                val nameLabel = pendingSpec?.displayName ?: pendingMeteredModelId
                Text("Estás conectado a datos móviles o red medida. ¿Deseas descargar $nameLabel ($sizeLabel) ahora?")
            },
            confirmButton = {
                Button(onClick = { onConfirmMeteredDownload(pendingMeteredModelId) }) {
                    Text("Descargar")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissMeteredDialog) {
                    Text("Cancelar")
                }
            },
        )
    }

    Scaffold { innerPadding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "dicta-ai",
                    style = MaterialTheme.typography.headlineMedium,
                )
                Text(
                    text = "Modo activo: 100% Local (STT offline)",
                    style = MaterialTheme.typography.bodyMedium,
                )

                Text(
                    text = "Idioma de transcripción",
                    style = MaterialTheme.typography.labelLarge,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (mode in SttLanguageMode.entries) {
                        if (mode == languageMode) {
                            Button(
                                enabled = !isTranscribing,
                                onClick = { onSelectLanguage(mode) },
                            ) {
                                Text(mode.displayName)
                            }
                        } else {
                            OutlinedButton(
                                enabled = !isTranscribing,
                                onClick = { onSelectLanguage(mode) },
                            ) {
                                Text(mode.displayName)
                            }
                        }
                    }
                }

                val elapsedMs = when (captureState) {
                    is CaptureState.Recording -> captureState.elapsedMs
                    is CaptureState.Completed -> captureState.durationMs
                    else -> 0L
                }
                Text(
                    text = "Captura efímera: ${formatDuration(elapsedMs)} · ${formatCaptureState(captureState)}",
                    style = MaterialTheme.typography.bodyMedium,
                )

                if (captureState is CaptureState.Recording && captureState.warningActive) {
                    Text(
                        text = "Aviso (4:30+): límite de 5:00 próximo; al terminar puedes iniciar un nuevo dictado.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                statusNote?.let {
                    Text(text = it, style = MaterialTheme.typography.bodySmall)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (captureState is CaptureState.Recording) {
                        Button(onClick = onStop) { Text("Detener") }
                        OutlinedButton(onClick = onCancel) { Text("Cancelar") }
                    } else {
                        Button(
                            enabled = captureState !is CaptureState.Completed && !isTranscribing,
                            onClick = {
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.RECORD_AUDIO,
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    onStartRequested(true)
                                } else {
                                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                        ) {
                            Text("Iniciar")
                        }
                    }
                }

                if (captureState is CaptureState.Completed) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isTranscribing) {
                            val progressLabel = if (totalChunks > 0) {
                                "Transcribiendo offline ($completedChunks / $totalChunks segmentos)..."
                            } else {
                                "Cargando modelo STT offline..."
                            }
                            Text(text = progressLabel, style = MaterialTheme.typography.bodySmall)
                            if (totalChunks > 0) {
                                LinearProgressIndicator(
                                    progress = { (completedChunks.toFloat() / totalChunks.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            OutlinedButton(onClick = onCancelTranscription) {
                                Text("Cancelar transcripción")
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = onTranscribePending) {
                                    Text("Transcribir offline")
                                }
                                OutlinedButton(onClick = onDiscardPending) {
                                    Text("Descartar audio")
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Historial local (${historyEntries.size})",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(
                        enabled = historyEntries.isNotEmpty(),
                        onClick = onClearHistory,
                    ) {
                        Text("Limpiar todo")
                    }
                }

                if (historyEntries.isEmpty()) {
                    Text(
                        text = "Sin dictados guardados todavía.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    for (entry in historyEntries) {
                        HistoryEntryCard(
                            entry = entry,
                            onCopy = { onCopyHistoryEntry(entry) },
                            onDelete = { onDeleteHistoryEntry(entry.id) },
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                Text(
                    text = "Catálogo STT local",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "Modelo activo: ${catalogSnapshot.activeModelId ?: "Ninguno"}",
                    style = MaterialTheme.typography.bodySmall,
                )

                catalogMessage?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                for (item in catalogSnapshot.models) {
                    SttCatalogModelCard(
                        item = item,
                        anyDownloadActive = hasActiveTransfer,
                        isTranscribing = isTranscribing,
                        onDownload = { onDownloadModel(item.spec.id) },
                        onCancelDownload = onCancelModelDownload,
                        onActivate = { onSelectActiveModel(item.spec.id) },
                        onDelete = { onDeleteModel(item.spec.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryEntryCard(
    entry: DictationEntry,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 1.dp,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = entry.finalText,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "${entry.languageCode} · ${entry.engineName} · ${formatTimestamp(entry.createdAtEpochMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onCopy) {
                    Text("Copiar")
                }
                TextButton(onClick = onDelete) {
                    Text("Borrar")
                }
            }
        }
    }
}

@Composable
private fun SttCatalogModelCard(
    item: SttModelCatalogItem,
    anyDownloadActive: Boolean,
    isTranscribing: Boolean,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onActivate: () -> Unit,
    onDelete: () -> Unit,
) {
    val spec = item.spec
    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 2.dp,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = spec.displayName,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = "${formatSizeMb(spec.downloadBytes)} · Idiomas: ${spec.languages.joinToString(", ")} · ${spec.licenseName}",
                style = MaterialTheme.typography.bodySmall,
            )
            spec.licenseNotice?.let { notice ->
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "Estado: ${formatInstallStatus(item.status, item.isActive)}",
                style = MaterialTheme.typography.bodySmall,
            )

            when (val status = item.status) {
                is ModelInstallStatus.Downloading -> {
                    val progress = if (status.totalBytes > 0L) {
                        (status.bytesDownloaded.toFloat() / status.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                ModelInstallStatus.Verifying -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                else -> Unit
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (item.status) {
                    ModelInstallStatus.NotInstalled, ModelInstallStatus.Corrupted -> {
                        Button(
                            enabled = !anyDownloadActive && !isTranscribing,
                            onClick = onDownload,
                        ) {
                            Text(if (item.status == ModelInstallStatus.Corrupted) "Reintentar" else "Descargar")
                        }
                    }
                    is ModelInstallStatus.Downloading, ModelInstallStatus.Verifying -> {
                        OutlinedButton(onClick = onCancelDownload) {
                            Text("Cancelar")
                        }
                    }
                    ModelInstallStatus.Installed -> {
                        if (!item.isActive) {
                            Button(
                                enabled = !isTranscribing,
                                onClick = onActivate,
                            ) {
                                Text("Activar")
                            }
                        }
                        OutlinedButton(
                            enabled = !isTranscribing,
                            onClick = onDelete,
                        ) {
                            Text("Borrar")
                        }
                    }
                }
            }
        }
    }
}

private fun formatTranscriptionOutcome(outcome: TranscriptionOutcome): String = when (outcome) {
    is TranscriptionOutcome.Completed -> {
        val base = if (outcome.historySaved) {
            "Transcripción completada (${outcome.modelId}, ${outcome.effectiveLanguageCode}) y audio borrado."
        } else {
            "Transcripción completada y audio borrado, pero no se pudo guardar en el historial."
        }
        if (outcome.languageFallbackNotice != null) {
            "$base ${outcome.languageFallbackNotice}"
        } else {
            base
        }
    }
    is TranscriptionOutcome.NoSpeechDetected -> {
        val base = "No se detectó habla; audio efímero borrado."
        if (outcome.languageFallbackNotice != null) {
            "$base ${outcome.languageFallbackNotice}"
        } else {
            base
        }
    }
    TranscriptionOutcome.Cancelled -> "Transcripción cancelada; audio conservado para reintentar."
    TranscriptionOutcome.NoAudioPending -> "No hay audio pendiente para transcribir."
    TranscriptionOutcome.AlreadyTranscribing -> "Ya hay una transcripción en curso."
    is TranscriptionOutcome.Failed -> when (outcome.error) {
        TranscriptionError.NO_ACTIVE_MODEL ->
            "Selecciona e instala un modelo STT activo antes de transcribir."
        TranscriptionError.MODEL_NOT_READY ->
            "El modelo activo no está listo en disco; verifica o vuelve a descargarlo."
        TranscriptionError.INVALID_AUDIO ->
            "Formato de audio inválido (se requiere 16 kHz mono 16-bit)."
        TranscriptionError.ENGINE_LOAD_FAILED ->
            "No se pudo cargar el motor STT offline; audio conservado."
        TranscriptionError.DECODE_FAILED ->
            "Falló la decodificación offline; audio conservado para reintentar."
    }
}

private fun isActiveNetworkMetered(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    return cm?.isActiveNetworkMetered == true
}

private fun formatSizeMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MiB", mb)
}

private fun formatInstallStatus(status: ModelInstallStatus, isActive: Boolean): String = when (status) {
    ModelInstallStatus.NotInstalled -> "No instalado"
    is ModelInstallStatus.Downloading -> {
        val pct = if (status.totalBytes > 0L) {
            ((status.bytesDownloaded * 100L) / status.totalBytes).coerceIn(0L, 100L)
        } else {
            0L
        }
        "Descargando ($pct%)"
    }
    ModelInstallStatus.Verifying -> "Verificando SHA-256 / extrayendo"
    ModelInstallStatus.Installed -> if (isActive) "Instalado (Activo)" else "Instalado"
    ModelInstallStatus.Corrupted -> "Dañado"
}

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1_000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

private val TIMESTAMP_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd/MM HH:mm", Locale.getDefault())

private fun formatTimestamp(epochMs: Long): String {
    return TIMESTAMP_FORMATTER.format(
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()),
    )
}

private fun formatCaptureState(state: CaptureState): String = when (state) {
    CaptureState.Idle -> "En reposo"
    is CaptureState.Recording -> "Grabando"
    is CaptureState.Completed -> "Audio listo (${state.stopReason})"
    is CaptureState.Discarded -> "Descartado (${state.reason})"
    is CaptureState.Failed -> "Error (${state.error})"
}
