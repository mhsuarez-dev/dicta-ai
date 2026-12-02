package dev.dictaai

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import dev.dictaai.ui.theme.DictaTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val historyRepository: DictationHistoryRepository = InMemoryDictationHistoryRepository()
    private lateinit var audioStore: FileEphemeralAudioStore
    private lateinit var captureController: AudioCaptureController
    private var captureState by mutableStateOf<CaptureState>(CaptureState.Idle)
    private var statusNote by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            DictaTheme {
                DictaHomeScreen(
                    entryCount = historyRepository.listAll().size,
                    captureState = captureState,
                    statusNote = statusNote,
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
    onStartRequested: (Boolean) -> Unit = {},
    onStop: () -> Unit = {},
    onCancel: () -> Unit = {},
    onTick: (Long) -> CaptureState = { captureState },
    onSimulateTranscribe: () -> Unit = {},
    onSimulateSttFailure: () -> Unit = {},
    onDiscardPending: () -> Unit = {},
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

    Scaffold { innerPadding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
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
            }
        }
    }
}

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1_000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d".format(minutes, seconds)
}

private fun formatCaptureState(state: CaptureState): String = when (state) {
    CaptureState.Idle -> "En reposo"
    is CaptureState.Recording -> "Grabando"
    is CaptureState.Completed -> "Audio listo (${state.stopReason})"
    is CaptureState.Discarded -> "Descartado (${state.reason})"
    is CaptureState.Failed -> "Error (${state.error})"
}
