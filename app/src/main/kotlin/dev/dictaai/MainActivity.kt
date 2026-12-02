package dev.dictaai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import dev.dictaai.core.repository.DictationHistoryRepository
import dev.dictaai.core.repository.InMemoryDictationHistoryRepository
import dev.dictaai.core.stt.DeleteModelResult
import dev.dictaai.core.stt.DownloadStartResult
import dev.dictaai.core.stt.ModelInstallStatus
import dev.dictaai.core.stt.SelectModelResult
import dev.dictaai.core.stt.SttCatalogController
import dev.dictaai.core.stt.SttCatalogPolicy
import dev.dictaai.core.stt.SttCatalogSnapshot
import dev.dictaai.core.stt.SttErrorMessages
import dev.dictaai.core.stt.SttModelCatalogItem
import dev.dictaai.stt.FileSttModelStorage
import dev.dictaai.stt.HttpsSttDownloader
import dev.dictaai.stt.SafeTarBz2Extractor
import dev.dictaai.ui.theme.DictaTheme
import java.io.File
import java.util.Locale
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

private object SttCatalogHolder {
    private val initLock = Any()
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private val progressThrottleNs = TimeUnit.MILLISECONDS.toNanos(150L)

    @Volatile
    private var controller: SttCatalogController? = null

    private val _uiState = MutableStateFlow(SttCatalogUiState())
    val uiState: StateFlow<SttCatalogUiState> = _uiState.asStateFlow()

    fun ensureInitialized(filesDir: File) {
        if (controller != null) return
        synchronized(initLock) {
            if (controller != null) return
            val policy = SttCatalogPolicy()
            val created = SttCatalogController(
                storage = FileSttModelStorage(filesDir),
                downloader = HttpsSttDownloader(
                    connectTimeoutMs = policy.connectTimeoutMs,
                    readTimeoutMs = policy.readTimeoutMs,
                ),
                extractor = SafeTarBz2Extractor(),
                policy = policy,
            )
            controller = created
            refreshIntegrity()
        }
    }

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

    fun selectActiveModel(modelId: String) {
        val current = controller ?: return
        controlExecutor.execute {
            val result = current.selectActiveModel(modelId)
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

    fun deleteModel(modelId: String) {
        val current = controller ?: return
        controlExecutor.execute {
            val result = current.deleteModel(modelId)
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

class MainActivity : ComponentActivity() {
    private val historyRepository: DictationHistoryRepository = InMemoryDictationHistoryRepository()
    private lateinit var audioStore: FileEphemeralAudioStore
    private lateinit var captureController: AudioCaptureController
    private var captureState by mutableStateOf<CaptureState>(CaptureState.Idle)
    private var statusNote by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SttCatalogHolder.ensureInitialized(applicationContext.filesDir)

        audioStore = FileEphemeralAudioStore(cacheDir)
        audioStore.purgeOrphans()
        val recorder = AndroidAudioRecorder(
            context = applicationContext,
            onAudioFocusLost = {
                runOnUiThread {
                    val updated = captureController.onAudioFocusLost()
                    captureState = updated
                    if (updated !is CaptureState.Recording) statusNote = null
                }
            },
            onError = { err ->
                runOnUiThread {
                    val updated = captureController.onRecorderError(err)
                    captureState = updated
                    if (updated is CaptureState.Failed) {
                        statusNote = "Error de captura: ${updated.error}"
                    }
                }
            },
        )
        captureController = AudioCaptureController(audioStore, recorder)
        captureState = captureController.state

        setContent {
            val catalogUiState by SttCatalogHolder.uiState.collectAsState()
            DictaTheme {
                DictaHomeScreen(
                    entryCount = historyRepository.listAll().size,
                    captureState = captureState,
                    statusNote = statusNote,
                    catalogSnapshot = catalogUiState.snapshot,
                    catalogMessage = catalogUiState.catalogMessage,
                    pendingMeteredModelId = catalogUiState.pendingMeteredModelId,
                    onStartRequested = { hasPermission ->
                        val result = captureController.start(hasMicPermission = hasPermission)
                        captureState = captureController.state
                        statusNote = when (result) {
                            is CaptureStartResult.Started -> "Grabando (${result.audioId})"
                            CaptureStartResult.AlreadyRecording -> "Ya hay una grabación en curso"
                            CaptureStartResult.PendingAudioUnconsumed -> "Consume o descarta el audio pendiente"
                            is CaptureStartResult.Failed -> "Error al iniciar: ${result.error}"
                        }
                    },
                    onStop = {
                        val updated = captureController.stop()
                        captureState = updated
                        if (updated !is CaptureState.Recording) statusNote = null
                    },
                    onCancel = {
                        captureState = captureController.cancel()
                        statusNote = "Grabación cancelada y borrada"
                    },
                    onTick = { elapsedMs ->
                        val updated = captureController.onTick(elapsedMs)
                        captureState = updated
                        if (updated !is CaptureState.Recording) statusNote = null
                        updated
                    },
                    onSimulateTranscribe = {
                        if (captureController.state is CaptureState.Completed) {
                            val result = runCatching {
                                captureController.consumeAndDelete { handle ->
                                    "Transcripción simulada (${handle.audioId})"
                                }
                            }
                            captureState = captureController.state
                            result.onSuccess { message ->
                                statusNote = "$message — audio borrado"
                            }
                        }
                    },
                    onSimulateSttFailure = {
                        if (captureController.state is CaptureState.Completed) {
                            var simulatedFailure = false
                            runCatching {
                                captureController.consumeAndDelete<Unit> {
                                    simulatedFailure = true
                                    error("Fallo simulado de STT")
                                }
                            }
                            captureState = captureController.state
                            if (simulatedFailure) {
                                statusNote = "Fallo STT simulado: audio conservado para reintentar"
                            }
                        }
                    },
                    onDiscardPending = {
                        captureState = captureController.discardPending()
                        statusNote = "Audio pendiente descartado"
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
                        SttCatalogHolder.selectActiveModel(modelId)
                    },
                    onDeleteModel = { modelId ->
                        SttCatalogHolder.deleteModel(modelId)
                    },
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        when (val current = captureController.state) {
            is CaptureState.Recording -> {
                captureController.cancel()
                statusNote = null
            }
            is CaptureState.Completed -> {
                if (current.stopReason != StopReason.AUDIO_FOCUS_LOST || isFinishing) {
                    captureController.discardPending()
                    statusNote = null
                }
            }
            else -> statusNote = null
        }
        captureState = captureController.state
    }

    override fun onDestroy() {
        if (isFinishing && ::captureController.isInitialized) {
            captureController.cancel()
            captureController.discardPending()
        }
        super.onDestroy()
    }
}

@Composable
fun DictaHomeScreen(
    entryCount: Int,
    captureState: CaptureState = CaptureState.Idle,
    statusNote: String? = null,
    catalogSnapshot: SttCatalogSnapshot = SttCatalogSnapshot(emptyList(), null),
    catalogMessage: String? = null,
    pendingMeteredModelId: String? = null,
    onStartRequested: (Boolean) -> Unit = {},
    onStop: () -> Unit = {},
    onCancel: () -> Unit = {},
    onTick: (Long) -> CaptureState = { captureState },
    onSimulateTranscribe: () -> Unit = {},
    onSimulateSttFailure: () -> Unit = {},
    onDiscardPending: () -> Unit = {},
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
                    text = "Historial local: $entryCount dictados",
                    style = MaterialTheme.typography.bodySmall,
                )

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
                            enabled = captureState !is CaptureState.Completed,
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
                        Button(onClick = onSimulateTranscribe) {
                            Text("Simular transcripción (borra audio)")
                        }
                        OutlinedButton(onClick = onSimulateSttFailure) {
                            Text("Simular fallo STT (mantener y reintentar)")
                        }
                        OutlinedButton(onClick = onDiscardPending) {
                            Text("Descartar audio")
                        }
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
private fun SttCatalogModelCard(
    item: SttModelCatalogItem,
    anyDownloadActive: Boolean,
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
                            enabled = !anyDownloadActive,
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
                            Button(onClick = onActivate) {
                                Text("Activar")
                            }
                        }
                        OutlinedButton(onClick = onDelete) {
                            Text("Borrar")
                        }
                    }
                }
            }
        }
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

private fun formatCaptureState(state: CaptureState): String = when (state) {
    CaptureState.Idle -> "En reposo"
    is CaptureState.Recording -> "Grabando"
    is CaptureState.Completed -> "Audio listo (${state.stopReason})"
    is CaptureState.Discarded -> "Descartado (${state.reason})"
    is CaptureState.Failed -> "Error (${state.error})"
}
