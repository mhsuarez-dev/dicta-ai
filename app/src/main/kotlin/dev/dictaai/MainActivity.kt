package dev.dictaai

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.audio.EndOfSpeechDetector
import dev.dictaai.core.dictation.FloatingDictationState
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.stt.ModelInstallStatus
import dev.dictaai.core.stt.SttCatalogSnapshot
import dev.dictaai.core.stt.SttLanguageMode
import dev.dictaai.core.stt.SttModelCatalogItem
import dev.dictaai.overlay.FloatingDictationService
import dev.dictaai.overlay.OverlayAppearancePolicy
import dev.dictaai.session.DictaSessionController
import dev.dictaai.session.FloatingSessionPolicy
import dev.dictaai.session.GlobalPermissionStatus
import dev.dictaai.ui.theme.DictaTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DictaSessionController.ensureInitialized(applicationContext)

        setContent {
            val catalogUiState by DictaSessionController.catalogUiState.collectAsState()
            val uiState by DictaSessionController.uiState.collectAsState()

            DictaTheme {
                DictaHomeScreen(
                    captureState = uiState.captureState,
                    statusNote = uiState.statusNote,
                    languageMode = uiState.languageMode,
                    isTranscribing = uiState.isTranscribing,
                    completedChunks = uiState.completedChunks,
                    totalChunks = uiState.totalChunks,
                    historyEntries = uiState.historyEntries,
                    floatingState = uiState.floatingState,
                    floatingIdleOpacity = uiState.floatingIdleOpacity,
                    autoStopSilenceMs = uiState.autoStopSilenceMs,
                    globalPermissions = uiState.globalPermissions,
                    catalogSnapshot = catalogUiState.snapshot,
                    catalogMessage = catalogUiState.catalogMessage,
                    pendingMeteredModelId = catalogUiState.pendingMeteredModelId,
                    onRefreshPermissions = {
                        DictaSessionController.refreshPermissionState(applicationContext)
                    },
                    onToggleFloatingService = { enable ->
                        if (enable) {
                            FloatingDictationService.start(applicationContext)
                        } else {
                            FloatingDictationService.stop(applicationContext)
                        }
                    },
                    onIdleOpacityChanged = { opacity ->
                        DictaSessionController.setFloatingIdleOpacity(opacity)
                    },
                    onAutoStopSilenceChanged = { ms ->
                        DictaSessionController.setAutoStopSilenceMs(ms)
                    },
                    onStartRequested = { hasPermission ->
                        DictaSessionController.startCapture(hasPermission)
                    },
                    onStop = {
                        DictaSessionController.stopCapture()
                    },
                    onCancel = {
                        DictaSessionController.cancelCapture()
                    },
                    onTick = { elapsedMs ->
                        DictaSessionController.tickCapture(elapsedMs)
                    },
                    onSelectLanguage = { mode ->
                        DictaSessionController.selectLanguage(mode)
                    },
                    onTranscribePending = {
                        DictaSessionController.startOfflineTranscription()
                    },
                    onCancelTranscription = {
                        DictaSessionController.cancelTranscription()
                    },
                    onDiscardPending = {
                        DictaSessionController.discardPendingCapture()
                    },
                    onCopyHistoryEntry = { entry ->
                        copyToClipboard(entry.finalText)
                    },
                    onDeleteHistoryEntry = { entryId ->
                        DictaSessionController.deleteHistoryEntry(entryId)
                    },
                    onClearHistory = {
                        DictaSessionController.clearHistory()
                    },
                    onDownloadModel = { modelId ->
                        DictaSessionController.requestDownload(
                            modelId = modelId,
                            onMeteredNetwork = isActiveNetworkMetered(applicationContext),
                            meteredConfirmed = false,
                        )
                    },
                    onConfirmMeteredDownload = { modelId ->
                        DictaSessionController.requestDownload(
                            modelId = modelId,
                            onMeteredNetwork = isActiveNetworkMetered(applicationContext),
                            meteredConfirmed = true,
                        )
                    },
                    onDismissMeteredDialog = {
                        DictaSessionController.dismissMeteredDialog()
                    },
                    onCancelModelDownload = {
                        DictaSessionController.cancelDownload()
                    },
                    onSelectActiveModel = { modelId ->
                        DictaSessionController.selectActiveModel(modelId)
                    },
                    onDeleteModel = { modelId ->
                        DictaSessionController.deleteModel(modelId)
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        DictaSessionController.onActivityStart(this)
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("dicta-ai", text))
        DictaSessionController.setStatusNote("Texto copiado al portapapeles")
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            DictaSessionController.onActivityStop(isFinishing = isFinishing)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            DictaSessionController.unloadEngine()
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            DictaSessionController.onActivityFinishing()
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
    floatingState: FloatingDictationState = FloatingDictationState.Idle,
    floatingIdleOpacity: Float = OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY,
    autoStopSilenceMs: Long = EndOfSpeechDetector.DEFAULT_SILENCE_TIMEOUT_MS,
    globalPermissions: GlobalPermissionStatus = GlobalPermissionStatus(),
    catalogSnapshot: SttCatalogSnapshot = SttCatalogSnapshot(emptyList(), null),
    catalogMessage: String? = null,
    pendingMeteredModelId: String? = null,
    onRefreshPermissions: () -> Unit = {},
    onToggleFloatingService: (Boolean) -> Unit = {},
    onIdleOpacityChanged: (Float) -> Unit = {},
    onAutoStopSilenceChanged: (Long) -> Unit = {},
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
    var showAccessibilityDisclosure by remember { mutableStateOf(false) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onRefreshPermissions()
        onStartRequested(granted)
    }

    val floatingMicPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onRefreshPermissions()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onRefreshPermissions()
    }

    LaunchedEffect(captureState is CaptureState.Recording && floatingState !is FloatingDictationState.Recording) {
        if (captureState is CaptureState.Recording && floatingState !is FloatingDictationState.Recording) {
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
            DictaSessionController.refreshSnapshot()
            delay(250L)
        }
    }

    if (showAccessibilityDisclosure) {
        AlertDialog(
            onDismissRequest = { showAccessibilityDisclosure = false },
            title = { Text("Aviso de Accesibilidad (dicta-ai)") },
            text = {
                Text(
                    "Qué hace:\n" +
                        "• Detecta el campo de texto donde está tu cursor e inserta el texto transcrito sin reemplazar tu teclado (compatible con Gboard).\n\n" +
                        "Qué NO hace:\n" +
                        "• Nunca lee ni graba contraseñas, PIN ni códigos OTP.\n" +
                        "• No lee otras pantallas ni envía tu audio o texto a internet (100% offline).\n\n" +
                        "Plan B:\n" +
                        "• Si políticas futuras restringieran Accesibilidad, dicta-ai podrá operar mediante teclado IME propio.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showAccessibilityDisclosure = false
                        if (FloatingSessionPolicy.canOpenAccessibilitySettings(disclosureAccepted = true)) {
                            openAccessibilitySettings(context)
                        }
                    },
                ) {
                    Text("Entendido, abrir Ajustes")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAccessibilityDisclosure = false }) {
                    Text("Cancelar")
                }
            },
        )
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

                FloatingDictationCard(
                    permissions = globalPermissions,
                    floatingState = floatingState,
                    floatingIdleOpacity = floatingIdleOpacity,
                    autoStopSilenceMs = autoStopSilenceMs,
                    onIdleOpacityChanged = onIdleOpacityChanged,
                    onAutoStopSilenceChanged = onAutoStopSilenceChanged,
                    onRequestMic = {
                        floatingMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onOpenOverlaySettings = {
                        openOverlaySettings(context)
                    },
                    onOpenAccessibilityDisclosure = {
                        showAccessibilityDisclosure = true
                    },
                    onOpenAccessibilitySettings = {
                        openAccessibilitySettings(context)
                    },
                    onOpenAppDetailsSettings = {
                        openAppDetailsSettings(context)
                    },
                    onRequestNotifications = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onToggleService = onToggleFloatingService,
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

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

                val floatingBusy = floatingState is FloatingDictationState.Recording ||
                    floatingState is FloatingDictationState.Transcribing

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (captureState is CaptureState.Recording && floatingState !is FloatingDictationState.Recording) {
                        Button(onClick = onStop) { Text("Detener") }
                        OutlinedButton(onClick = onCancel) { Text("Cancelar") }
                    } else {
                        Button(
                            enabled = captureState !is CaptureState.Completed && !isTranscribing && !floatingBusy,
                            onClick = {
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.RECORD_AUDIO,
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    onStartRequested(true)
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                        ) {
                            Text("Iniciar")
                        }
                    }
                }

                if (captureState is CaptureState.Completed && !floatingBusy) {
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FloatingDictationCard(
    permissions: GlobalPermissionStatus,
    floatingState: FloatingDictationState,
    floatingIdleOpacity: Float,
    autoStopSilenceMs: Long,
    onIdleOpacityChanged: (Float) -> Unit,
    onAutoStopSilenceChanged: (Long) -> Unit,
    onRequestMic: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilityDisclosure: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppDetailsSettings: () -> Unit,
    onRequestNotifications: () -> Unit,
    onToggleService: (Boolean) -> Unit,
) {
    val clampedIdleOpacity = OverlayAppearancePolicy.clampIdleOpacity(floatingIdleOpacity)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 2.dp,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Botón flotante global (Gboard)",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "Estado del servicio: ${if (permissions.isFloatingServiceRunning) "Activo" else "Inactivo"} · ${formatFloatingState(floatingState)}",
                style = MaterialTheme.typography.bodySmall,
            )

            PermissionStatusRow(
                label = "Micrófono",
                granted = permissions.hasMic,
                actionLabel = "Conceder",
                onAction = onRequestMic,
            )
            PermissionStatusRow(
                label = "Ventana flotante (Overlay)",
                granted = permissions.hasOverlay,
                actionLabel = "Ajustes",
                onAction = onOpenOverlaySettings,
            )
            if (!permissions.hasAccessibility && permissions.hasAccessibilityInSettings) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "• Accesibilidad (inserción en cursor): Activada en Ajustes, pero desconectada por Android",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onOpenAccessibilitySettings) {
                            Text("Ajustes Acces.")
                        }
                        OutlinedButton(onClick = onOpenAppDetailsSettings) {
                            Text("Batería / App")
                        }
                    }
                }
            } else {
                PermissionStatusRow(
                    label = "Accesibilidad (inserción en cursor)",
                    granted = permissions.hasAccessibility,
                    actionLabel = "Ver aviso",
                    onAction = onOpenAccessibilityDisclosure,
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PermissionStatusRow(
                    label = "Notificaciones (Android 13+)",
                    granted = permissions.hasNotifications,
                    actionLabel = "Conceder",
                    onAction = onRequestNotifications,
                )
            }
            Text(
                text = "• Modelo STT activo: ${if (permissions.hasActiveModel) "Listo" else "Falta seleccionar abajo"}",
                style = MaterialTheme.typography.bodySmall,
                color = if (permissions.hasActiveModel) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
            permissions.accessibilityDiagnostics?.takeIf { it.isNotBlank() }?.let { diagSummary ->
                Text(
                    text = diagSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Opacidad en reposo: ${(clampedIdleOpacity * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(
                    value = clampedIdleOpacity,
                    onValueChange = onIdleOpacityChanged,
                    valueRange = OverlayAppearancePolicy.MIN_IDLE_OPACITY..OverlayAppearancePolicy.MAX_IDLE_OPACITY,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Auto-detención por silencio",
                    style = MaterialTheme.typography.bodySmall,
                )
                val autoStopOptions = listOf(
                    0L to "Desactivado",
                    1_500L to "1,5 s",
                    2_000L to "2 s",
                    3_000L to "3 s",
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for ((optionMs, optionLabel) in autoStopOptions) {
                        val selected = autoStopSilenceMs == optionMs
                        val buttonPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        if (selected) {
                            Button(
                                onClick = { onAutoStopSilenceChanged(optionMs) },
                                contentPadding = buttonPadding,
                            ) {
                                Text(optionLabel, maxLines = 1)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onAutoStopSilenceChanged(optionMs) },
                                contentPadding = buttonPadding,
                            ) {
                                Text(optionLabel, maxLines = 1)
                            }
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (permissions.isFloatingServiceRunning) {
                    OutlinedButton(onClick = { onToggleService(false) }) {
                        Text("Desactivar botón flotante")
                    }
                } else {
                    Button(
                        enabled = permissions.allReadyForFloating,
                        onClick = { onToggleService(true) },
                    ) {
                        Text("Activar botón flotante")
                    }
                }
                TextButton(onClick = onOpenAccessibilityDisclosure) {
                    Text("Aviso Accesibilidad")
                }
            }
        }
    }
}

@Composable
private fun PermissionStatusRow(
    label: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "• $label: ${if (granted) "Listo" else "Falta"}",
            style = MaterialTheme.typography.bodySmall,
            color = if (granted) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.error
            },
            modifier = Modifier.weight(1f),
        )
        if (!granted) {
            TextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

private fun openOverlaySettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private fun openAccessibilitySettings(context: Context) {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private fun openAppDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private fun formatFloatingState(state: FloatingDictationState): String = when (state) {
    FloatingDictationState.Idle -> "Reposo"
    is FloatingDictationState.Recording -> "Grabando (${formatDuration(state.elapsedMs)})"
    is FloatingDictationState.Transcribing -> "Transcribiendo…"
    is FloatingDictationState.Notice -> state.message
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
