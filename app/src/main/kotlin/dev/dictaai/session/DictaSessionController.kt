package dev.dictaai.session

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.dictaai.accessibility.AccessibilityDiagnostics
import dev.dictaai.accessibility.AccessibilityStatusResolver
import dev.dictaai.accessibility.DictaAccessibilityService
import dev.dictaai.audio.AndroidAudioRecorder
import dev.dictaai.audio.FileEphemeralAudioStore
import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.CaptureStartResult
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.audio.EndOfSpeechDetector
import dev.dictaai.core.audio.StopReason
import dev.dictaai.core.dictation.FloatingDictationState
import dev.dictaai.core.dictation.GlobalDictationCoordinator
import dev.dictaai.core.dictation.GlobalDictationPermissions
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import dev.dictaai.core.stt.DeleteModelResult
import dev.dictaai.core.stt.DownloadStartResult
import dev.dictaai.core.stt.LiveChunkConfig
import dev.dictaai.core.stt.LiveSpeechChunker
import dev.dictaai.core.stt.ModelInstallStatus
import dev.dictaai.core.stt.OfflineTranscriptionController
import dev.dictaai.core.stt.SelectModelResult
import dev.dictaai.core.stt.SttCatalogController
import dev.dictaai.core.stt.SttCatalogPolicy
import dev.dictaai.core.stt.SttCatalogSnapshot
import dev.dictaai.core.stt.SttEngineFamily
import dev.dictaai.core.stt.SttErrorMessages
import dev.dictaai.core.stt.SttLanguageMode
import dev.dictaai.core.stt.TranscriptionError
import dev.dictaai.core.stt.TranscriptionOutcome
import dev.dictaai.history.FileDictationHistoryRepository
import dev.dictaai.overlay.AndroidClipboardFallback
import dev.dictaai.overlay.OverlayAppearancePolicy
import dev.dictaai.stt.FileSttModelStorage
import dev.dictaai.stt.HttpsSttDownloader
import dev.dictaai.stt.SafeTarBz2Extractor
import dev.dictaai.stt.SherpaOnnxSttEngine
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object FloatingSessionPolicy {
    fun canOpenAccessibilitySettings(disclosureAccepted: Boolean): Boolean = disclosureAccepted

    fun shouldDiscardOnActivityStop(
        isFloatingActive: Boolean,
        isTranscribing: Boolean,
    ): Boolean = !isFloatingActive && !isTranscribing
}

internal class LiveChunkerBridge(
    private val maxInFlight: Int = DEFAULT_MAX_IN_FLIGHT,
    private val onChunkEmitted: (
        audioId: String,
        samples: FloatArray,
        endSampleOffset: Int,
        onFinished: (accepted: Boolean) -> Unit,
    ) -> Unit,
) {
    private class ActiveChunkerState(
        val audioId: String,
        val chunker: LiveSpeechChunker,
        val inFlightCount: AtomicInteger = AtomicInteger(0),
        @Volatile var stopped: Boolean = false,
        var receivedFirstChunk: Boolean = false,
    )

    private val lock = Any()
    private var active: ActiveChunkerState? = null

    fun startIfNotActive(audioId: String, family: SttEngineFamily): Boolean {
        synchronized(lock) {
            val current = active
            if (current != null && current.audioId == audioId && !current.stopped) {
                return false
            }
            current?.stopped = true
            active = ActiveChunkerState(
                audioId = audioId,
                chunker = LiveSpeechChunker(LiveChunkConfig.forFamily(family)),
            )
            return true
        }
    }

    fun feed(
        audioId: String,
        buffer: ByteArray,
        read: Int,
        totalBytesWritten: Long,
    ) {
        val current = synchronized(lock) { active } ?: return
        if (current.audioId != audioId || current.stopped) return

        val emitted = synchronized(current) {
            if (current.stopped) return
            if (!current.receivedFirstChunk) {
                current.receivedFirstChunk = true
                if (totalBytesWritten != read.toLong()) {
                    current.stopped = true
                    return
                }
            }
            current.chunker.onPcm16Chunk(buffer, read)
        }

        for (chunk in emitted) {
            if (current.stopped) break
            val inFlight = current.inFlightCount.incrementAndGet()
            if (inFlight > maxInFlight) {
                current.inFlightCount.decrementAndGet()
                current.stopped = true
                break
            }
            onChunkEmitted(audioId, chunk.samples, chunk.endSampleOffset) { accepted ->
                current.inFlightCount.decrementAndGet()
                if (!accepted) {
                    current.stopped = true
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            active?.stopped = true
            active = null
        }
    }

    companion object {
        const val DEFAULT_MAX_IN_FLIGHT = 4
    }
}

internal object TranscriptionStatusFormatter {
    fun formatCompletedMetricsNote(outcome: TranscriptionOutcome.Completed): String {
        val durationSec = String.format(Locale.US, "%.1f", outcome.finalizeDurationMs / 1000.0)
        val base = "Último dictado (${outcome.modelId}): espera $durationSec s · " +
            "${outcome.liveChunksCount} en vivo + ${outcome.tailChunksCount} al final."
        return if (outcome.languageFallbackNotice != null) {
            "$base ${outcome.languageFallbackNotice}"
        } else {
            base
        }
    }
}

data class SttCatalogUiState(
    val snapshot: SttCatalogSnapshot = SttCatalogSnapshot(emptyList(), null),
    val catalogMessage: String? = null,
    val pendingMeteredModelId: String? = null,
)

internal class CatalogSnapshotCache(
    private val backgroundExecutor: Executor,
) {
    private val publishLock = Any()
    private val _catalogUiState = MutableStateFlow(SttCatalogUiState())
    val catalogUiState: StateFlow<SttCatalogUiState> = _catalogUiState.asStateFlow()

    val hasActiveModel: Boolean
        get() = activeModelIdFromCache() != null

    fun activeModelIdFromCache(): String? = _catalogUiState.value.snapshot.activeModelId

    fun refreshSnapshotAsync(
        catalog: SttCatalogController,
        onUpdated: ((SttCatalogSnapshot) -> Unit)? = null,
    ) {
        backgroundExecutor.execute {
            updateFromCatalogSerialized(
                catalog = catalog,
                onUpdated = onUpdated,
            )
        }
    }

    fun updateFromCatalogSerialized(
        catalog: SttCatalogController,
        transform: (SttCatalogUiState, SttCatalogSnapshot) -> SttCatalogUiState = { state, snap ->
            state.copy(snapshot = snap)
        },
        onUpdated: ((SttCatalogSnapshot) -> Unit)? = null,
    ) {
        publishSerialized(
            snapshotProvider = { catalog.snapshot() },
            transform = transform,
            onUpdated = onUpdated,
        )
    }

    fun publishSerialized(
        snapshotProvider: () -> SttCatalogSnapshot,
        transform: (SttCatalogUiState, SttCatalogSnapshot) -> SttCatalogUiState = { state, snap ->
            state.copy(snapshot = snap)
        },
        onUpdated: ((SttCatalogSnapshot) -> Unit)? = null,
    ) {
        synchronized(publishLock) {
            val snap = snapshotProvider()
            _catalogUiState.update { state -> transform(state, snap) }
            onUpdated?.invoke(snap)
        }
    }

    fun updateUiState(transform: (SttCatalogUiState) -> SttCatalogUiState) {
        _catalogUiState.update(transform)
    }
}

data class GlobalPermissionStatus(
    val hasMic: Boolean = false,
    val hasOverlay: Boolean = false,
    val hasAccessibility: Boolean = false,
    val hasAccessibilityInSettings: Boolean = false,
    val accessibilityDiagnostics: String? = null,
    val hasNotifications: Boolean = false,
    val hasActiveModel: Boolean = false,
    val isFloatingServiceRunning: Boolean = false,
) {
    val allReadyForFloating: Boolean
        get() = hasMic && hasOverlay && hasAccessibility && hasNotifications && hasActiveModel
}

data class DictaMainUiState(
    val captureState: CaptureState = CaptureState.Idle,
    val statusNote: String? = null,
    val languageMode: SttLanguageMode = SttLanguageMode.SPANISH,
    val isTranscribing: Boolean = false,
    val completedChunks: Int = 0,
    val totalChunks: Int = 0,
    val historyEntries: List<DictationEntry> = emptyList(),
    val floatingState: FloatingDictationState = FloatingDictationState.Idle,
    val floatingIdleOpacity: Float = OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY,
    val autoStopSilenceMs: Long = EndOfSpeechDetector.DEFAULT_SILENCE_TIMEOUT_MS,
    val globalPermissions: GlobalPermissionStatus = GlobalPermissionStatus(),
)

object DictaSessionController {
    private const val OVERLAY_PREFS_NAME = "dicta_overlay_prefs"
    private const val KEY_FLOATING_IDLE_OPACITY = "floating_idle_opacity"
    private const val KEY_AUTO_STOP_SILENCE_MS = "auto_stop_silence_ms"

    private val initLock = Any()
    private val prefsOverrideLock = Any()
    private val warmupLock = Any()
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val transcriptionExecutor = Executors.newSingleThreadExecutor()
    private val historyExecutor = Executors.newSingleThreadExecutor()
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private val prefsExecutor = Executors.newSingleThreadExecutor()
    private val progressThrottleNs = TimeUnit.MILLISECONDS.toNanos(150L)
    private val historyReady = CountDownLatch(1)

    @Volatile
    private var initialized = false

    private var activeWarmupAudioId: String? = null
    private var idleOpacityOverridden = false
    private var autoStopOverridden = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var catalogController: SttCatalogController? = null

    @Volatile
    private var modelStorage: FileSttModelStorage? = null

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
    private lateinit var clipboardFallback: AndroidClipboardFallback
    private lateinit var globalCoordinator: GlobalDictationCoordinator
    private val sttEngine = SherpaOnnxSttEngine()
    private val liveChunkerBridge = LiveChunkerBridge { audioId, samples, endSampleOffset, onFinished ->
        transcriptionExecutor.execute {
            var accepted = false
            try {
                val state = captureController.state
                val stillSameAudio = (state as? CaptureState.Recording)?.audioId == audioId ||
                    (state as? CaptureState.Completed)?.handle?.audioId == audioId
                if (stillSameAudio) {
                    accepted = transcriptionController.submitLiveChunk(
                        audioId = audioId,
                        samples = samples,
                        endSampleOffset = endSampleOffset,
                    )
                }
            } finally {
                onFinished(accepted)
            }
        }
    }

    private val catalogCache = CatalogSnapshotCache(backgroundExecutor = controlExecutor)
    val catalogUiState: StateFlow<SttCatalogUiState> = catalogCache.catalogUiState

    private val _uiState = MutableStateFlow(DictaMainUiState())
    val uiState: StateFlow<DictaMainUiState> = _uiState.asStateFlow()

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            val resolvedAppContext = context.applicationContext
            appContext = resolvedAppContext

            val policy = SttCatalogPolicy()
            val storage = FileSttModelStorage(resolvedAppContext.filesDir)
            val createdCatalog = SttCatalogController(
                storage = storage,
                downloader = HttpsSttDownloader(
                    connectTimeoutMs = policy.connectTimeoutMs,
                    readTimeoutMs = policy.readTimeoutMs,
                ),
                extractor = SafeTarBz2Extractor(),
                policy = policy,
            )
            modelStorage = storage
            catalogController = createdCatalog

            audioStore = FileEphemeralAudioStore(resolvedAppContext.cacheDir)
            val mainHandler = Handler(Looper.getMainLooper())
            val recorder = AndroidAudioRecorder(
                context = resolvedAppContext,
                onAudioFocusLost = {
                    mainHandler.post {
                        if (_uiState.value.floatingState is FloatingDictationState.Recording) {
                            globalCoordinator.onAudioFocusLost()
                        } else {
                            val updated = captureController.onAudioFocusLost()
                            if (updated !is CaptureState.Recording) {
                                stopLiveChunker(cancelSession = updated !is CaptureState.Completed)
                            }
                            _uiState.update { state ->
                                state.copy(
                                    captureState = updated,
                                    statusNote = if (updated !is CaptureState.Recording) null else state.statusNote,
                                )
                            }
                        }
                    }
                },
                onError = { err ->
                    mainHandler.post {
                        if (_uiState.value.floatingState is FloatingDictationState.Recording) {
                            globalCoordinator.onRecorderError()
                        } else {
                            val updated = captureController.onRecorderError(err)
                            stopLiveChunker(cancelSession = true)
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
                    }
                },
                silenceTimeoutMsProvider = { _uiState.value.autoStopSilenceMs },
                onSilenceDetected = {
                    mainHandler.post {
                        if (_uiState.value.floatingState is FloatingDictationState.Recording) {
                            globalCoordinator.onSilenceDetected()
                        }
                    }
                },
                onPcm16Chunk = { audioId, buffer, read, totalBytesWritten ->
                    feedLiveChunker(audioId, buffer, read, totalBytesWritten)
                },
                onCaptureStarting = { audioId ->
                    startLiveSessionAndChunker(audioId, _uiState.value.languageMode)
                },
            )
            captureController = AudioCaptureController(audioStore, recorder)

            transcriptionController = OfflineTranscriptionController(
                captureController = captureController,
                catalogController = createdCatalog,
                modelLocator = storage,
                engine = sttEngine,
                historyRepository = historyRepositoryProxy,
            )

            clipboardFallback = AndroidClipboardFallback(resolvedAppContext)

            globalCoordinator = GlobalDictationCoordinator(
                captureController = captureController,
                transcriptionController = transcriptionController,
                focusPort = DictaAccessibilityService,
                clipboardPort = clipboardFallback,
                permissionsProvider = { readGlobalPermissions(resolvedAppContext) },
                scheduleNoticeDismiss = { delayMs, action ->
                    mainHandler.postDelayed(action, delayMs)
                },
                runAsync = { task ->
                    transcriptionExecutor.execute {
                        task()
                        refreshHistoryFromRepo()
                    }
                },
                languageProvider = { _uiState.value.languageMode },
                onStateChanged = { newState ->
                    _uiState.update {
                        it.copy(
                            floatingState = newState,
                            captureState = captureController.state,
                        )
                    }
                },
                onLiveRecordingStarted = { audioId, languageMode ->
                    startLiveSessionAndChunker(audioId, languageMode)
                },
                onLiveRecordingStopped = {
                    stopLiveChunker(cancelSession = false)
                },
                onTranscriptionCompleted = { completed ->
                    _uiState.update {
                        it.copy(statusNote = TranscriptionStatusFormatter.formatCompletedMetricsNote(completed))
                    }
                },
            )

            initialized = true

            prefsExecutor.execute {
                val prefs = resolvedAppContext.getSharedPreferences(
                    OVERLAY_PREFS_NAME,
                    Context.MODE_PRIVATE,
                )
                val storedOpacity = prefs.getFloat(
                    KEY_FLOATING_IDLE_OPACITY,
                    OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY,
                )
                val clampedOpacity = OverlayAppearancePolicy.clampIdleOpacity(storedOpacity)
                val storedAutoStop = prefs.getLong(
                    KEY_AUTO_STOP_SILENCE_MS,
                    EndOfSpeechDetector.DEFAULT_SILENCE_TIMEOUT_MS,
                ).coerceAtLeast(0L)

                synchronized(prefsOverrideLock) {
                    _uiState.update { state ->
                        state.copy(
                            floatingIdleOpacity = if (idleOpacityOverridden) {
                                state.floatingIdleOpacity
                            } else {
                                clampedOpacity
                            },
                            autoStopSilenceMs = if (autoStopOverridden) {
                                state.autoStopSilenceMs
                            } else {
                                storedAutoStop
                            },
                        )
                    }
                }
            }

            controlExecutor.execute {
                catalogCache.publishSerialized(
                    snapshotProvider = { createdCatalog.refreshIntegrity() },
                    onUpdated = { refreshedSnapshot ->
                        syncActiveModelState(refreshedSnapshot)
                    },
                )
                refreshPermissionState(resolvedAppContext)
            }

            historyExecutor.execute {
                if (captureController.state is CaptureState.Idle) {
                    runCatching { audioStore.purgeOrphans() }
                }
                val repo = FileDictationHistoryRepository(resolvedAppContext.filesDir)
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

    fun onActivityStart(context: Context) {
        ensureInitialized(context)
        refreshPermissionState(context.applicationContext)
        refreshHistoryFromRepo()
        refreshSnapshot()
    }

    private data class PermissionReadout(
        val global: GlobalDictationPermissions,
        val accessibilityDiagnostics: AccessibilityDiagnostics,
    )

    fun refreshPermissionState(context: Context) {
        if (!initialized) return
        val readout = readPermissionReadout(context.applicationContext)
        val perms = readout.global
        val diag = readout.accessibilityDiagnostics
        val wasRunning = _uiState.value.globalPermissions.isFloatingServiceRunning
        _uiState.update { state ->
            state.copy(
                globalPermissions = state.globalPermissions.copy(
                    hasMic = perms.hasMic,
                    hasOverlay = perms.hasOverlay,
                    hasAccessibility = perms.hasAccessibility,
                    hasAccessibilityInSettings = diag.enabledInManager || diag.enabledInSettings,
                    accessibilityDiagnostics = diag.compactSummary(),
                    hasNotifications = perms.hasNotifications,
                    hasActiveModel = catalogCache.hasActiveModel,
                ),
            )
        }
        if (wasRunning && (!perms.hasOverlay || !perms.hasAccessibility)) {
            globalCoordinator.onAccessibilityOrOverlayRevoked()
        }
    }

    fun onAccessibilityServiceChanged(active: Boolean) {
        if (!initialized) return
        val context = appContext
        if (context != null) {
            refreshPermissionState(context)
        } else {
            _uiState.update { state ->
                state.copy(
                    globalPermissions = state.globalPermissions.copy(hasAccessibility = active),
                )
            }
        }
        if (!active) {
            globalCoordinator.onAccessibilityOrOverlayRevoked()
        }
    }

    fun setFloatingServiceRunning(running: Boolean) {
        if (!initialized) return
        _uiState.update { state ->
            state.copy(
                globalPermissions = state.globalPermissions.copy(isFloatingServiceRunning = running),
            )
        }
        if (!running) {
            clipboardFallback.onServiceStopping()
            val currentFloating = _uiState.value.floatingState
            if (currentFloating is FloatingDictationState.Recording ||
                currentFloating is FloatingDictationState.Transcribing
            ) {
                globalCoordinator.onCancelRecording()
            } else {
                globalCoordinator.onDismissNotice()
            }
        }
    }

    fun setFloatingIdleOpacity(opacity: Float) {
        val clamped = OverlayAppearancePolicy.clampIdleOpacity(opacity)
        synchronized(prefsOverrideLock) {
            idleOpacityOverridden = true
            _uiState.update { it.copy(floatingIdleOpacity = clamped) }
        }
        val context = appContext ?: return
        prefsExecutor.execute {
            context.getSharedPreferences(OVERLAY_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_FLOATING_IDLE_OPACITY, clamped)
                .apply()
        }
    }

    fun setAutoStopSilenceMs(ms: Long) {
        val sanitized = ms.coerceAtLeast(0L)
        synchronized(prefsOverrideLock) {
            autoStopOverridden = true
            _uiState.update { it.copy(autoStopSilenceMs = sanitized) }
        }
        val context = appContext ?: return
        prefsExecutor.execute {
            context.getSharedPreferences(OVERLAY_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_AUTO_STOP_SILENCE_MS, sanitized)
                .apply()
        }
    }

    fun onGlobalPrimaryTap(): FloatingDictationState {
        if (!initialized) return FloatingDictationState.Idle
        appContext?.let { refreshPermissionState(it) }
        return globalCoordinator.onPrimaryTap()
    }

    fun onGlobalSilenceDetected(): FloatingDictationState {
        if (!initialized) return FloatingDictationState.Idle
        return globalCoordinator.onSilenceDetected()
    }

    fun onGlobalCaptureTick(elapsedMs: Long): FloatingDictationState {
        if (!initialized) return FloatingDictationState.Idle
        return globalCoordinator.onCaptureTick(elapsedMs)
    }

    fun onGlobalCancelRecording(): FloatingDictationState {
        if (!initialized) return FloatingDictationState.Idle
        return globalCoordinator.onCancelRecording()
    }

    fun onGlobalDismissNotice(): FloatingDictationState {
        if (!initialized) return FloatingDictationState.Idle
        return globalCoordinator.onDismissNotice()
    }

    fun readGlobalPermissions(context: Context): GlobalDictationPermissions {
        return readPermissionReadout(context).global
    }

    private fun readPermissionReadout(context: Context): PermissionReadout {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val hasOverlay = Settings.canDrawOverlays(context)
        val diag = DictaAccessibilityService.inspectDiagnostics(context)
        val hasAccessibility = AccessibilityStatusResolver.isReadyForFloating(diag.status)
        val hasNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val activeModelId = catalogCache.activeModelIdFromCache()
        return PermissionReadout(
            global = GlobalDictationPermissions(
                hasMic = hasMic,
                hasOverlay = hasOverlay,
                hasAccessibility = hasAccessibility,
                hasNotifications = hasNotifications,
                hasActiveModel = activeModelId != null,
            ),
            accessibilityDiagnostics = diag,
        )
    }

    private fun syncActiveModelState(snapshot: SttCatalogSnapshot) {
        val hasActive = snapshot.activeModelId != null
        _uiState.update { state ->
            state.copy(
                globalPermissions = state.globalPermissions.copy(
                    hasActiveModel = hasActive,
                ),
            )
        }
    }

    fun refreshSnapshot() {
        val current = catalogController ?: return
        catalogCache.refreshSnapshotAsync(current) { snapshot ->
            syncActiveModelState(snapshot)
        }
    }

    fun requestDownload(
        modelId: String,
        onMeteredNetwork: Boolean,
        meteredConfirmed: Boolean,
    ) {
        val current = catalogController ?: return
        catalogCache.updateUiState {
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
                            catalogCache.updateFromCatalogSerialized(current)
                        }
                    }
                },
            )
            catalogCache.updateFromCatalogSerialized(
                catalog = current,
                transform = { state, updatedSnapshot ->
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
                },
                onUpdated = { updatedSnapshot ->
                    syncActiveModelState(updatedSnapshot)
                },
            )
        }
    }

    fun dismissMeteredDialog() {
        catalogCache.updateUiState { it.copy(pendingMeteredModelId = null) }
    }

    fun cancelDownload() {
        val current = catalogController ?: return
        controlExecutor.execute {
            current.cancelDownload()
            catalogCache.updateFromCatalogSerialized(current) { updatedSnapshot ->
                syncActiveModelState(updatedSnapshot)
            }
        }
    }

    fun selectActiveModel(modelId: String) {
        if (!initialized) return
        val current = catalogController ?: return
        controlExecutor.execute {
            val result = transcriptionController.withEngineUnloaded {
                current.selectActiveModel(modelId)
            }
            if (result == null) {
                catalogCache.updateUiState {
                    it.copy(catalogMessage = "Espera a que termine la transcripción actual.")
                }
                return@execute
            }
            val message = when (result) {
                is SelectModelResult.Selected -> "Modelo activo: ${result.modelId}"
                SelectModelResult.ModelNotFound -> "El modelo no existe en el catálogo."
                SelectModelResult.NotInstalled -> "Descarga el modelo antes de activarlo."
                SelectModelResult.BusyDownloading -> "Espera a que termine la descarga actual."
                SelectModelResult.ModelCorrupted -> "El modelo está dañado; vuelve a descargarlo."
            }
            catalogCache.updateFromCatalogSerialized(
                catalog = current,
                transform = { state, updatedSnapshot ->
                    state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = message,
                    )
                },
                onUpdated = { updatedSnapshot ->
                    syncActiveModelState(updatedSnapshot)
                },
            )
        }
    }

    fun deleteModel(modelId: String) {
        if (!initialized) return
        val current = catalogController ?: return
        controlExecutor.execute {
            val result = transcriptionController.withEngineUnloaded {
                current.deleteModel(modelId)
            }
            if (result == null) {
                catalogCache.updateUiState {
                    it.copy(catalogMessage = "Espera a que termine la transcripción actual.")
                }
                return@execute
            }
            val message = when (result) {
                is DeleteModelResult.Deleted -> "Modelo ${result.modelId} eliminado."
                DeleteModelResult.ModelNotFound -> "El modelo no existe en el catálogo."
                DeleteModelResult.NotInstalled -> "El modelo no estaba instalado."
                DeleteModelResult.BlockedWhileDownloading -> "Cancela la descarga en curso antes de borrar."
                DeleteModelResult.StorageError -> "No se pudo eliminar el modelo del almacenamiento."
            }
            catalogCache.updateFromCatalogSerialized(
                catalog = current,
                transform = { state, updatedSnapshot ->
                    state.copy(
                        snapshot = updatedSnapshot,
                        catalogMessage = message,
                    )
                },
                onUpdated = { updatedSnapshot ->
                    syncActiveModelState(updatedSnapshot)
                },
            )
        }
    }

    fun startCapture(hasPermission: Boolean) {
        if (!initialized) return
        if (_uiState.value.isTranscribing || _uiState.value.floatingState !is FloatingDictationState.Idle) {
            _uiState.update {
                it.copy(statusNote = "Espera a que termine el dictado actual.")
            }
            return
        }
        val result = captureController.start(hasMicPermission = hasPermission)
        if (result is CaptureStartResult.Started) {
            startLiveSessionAndChunker(result.audioId, _uiState.value.languageMode)
        }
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
        stopLiveChunker(cancelSession = updated !is CaptureState.Completed)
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
        stopLiveChunker(cancelSession = true)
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
        if (updated !is CaptureState.Recording) {
            stopLiveChunker(cancelSession = updated !is CaptureState.Completed)
        }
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
        stopLiveChunker(cancelSession = true)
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

    fun setStatusNote(note: String) {
        _uiState.update { it.copy(statusNote = note) }
    }

    fun unloadEngine() {
        if (!initialized) return
        if (isFloatingSessionActive()) return
        controlExecutor.execute {
            transcriptionController.unloadEngine()
        }
    }

    fun onActivityStop(isFinishing: Boolean) {
        if (!initialized) return
        val snapshot = _uiState.value
        val isFloatingActive = isFloatingSessionActive()
        if (!FloatingSessionPolicy.shouldDiscardOnActivityStop(
                isFloatingActive = isFloatingActive,
                isTranscribing = snapshot.isTranscribing,
            )
        ) {
            return
        }

        when (val current = captureController.state) {
            is CaptureState.Recording -> {
                captureController.cancel()
                stopLiveChunker(cancelSession = true)
                _uiState.update { it.copy(statusNote = null) }
            }
            is CaptureState.Completed -> {
                if (current.stopReason != StopReason.AUDIO_FOCUS_LOST || isFinishing) {
                    stopLiveChunker(cancelSession = true)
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
        if (isFloatingSessionActive()) {
            return
        }
        stopLiveChunker(cancelSession = true)
        captureController.cancel()
        captureController.discardPending()
        transcriptionController.cancelTranscription()
        controlExecutor.execute {
            transcriptionController.unloadEngine()
        }
    }

    private fun startLiveSessionAndChunker(
        audioId: String,
        languageMode: SttLanguageMode,
    ) {
        val snap = catalogUiState.value.snapshot
        val cachedFamily = snap.models
            .firstOrNull { it.spec.id == snap.activeModelId && it.status == ModelInstallStatus.Installed }
            ?.spec
            ?.family
        val chunkerStarted = if (cachedFamily != null) {
            liveChunkerBridge.startIfNotActive(audioId, cachedFamily)
        } else {
            false
        }

        val shouldScheduleWarmup = synchronized(warmupLock) {
            val changed = activeWarmupAudioId != audioId
            if (changed) {
                activeWarmupAudioId = audioId
            }
            changed || chunkerStarted
        }
        if (!shouldScheduleWarmup) {
            return
        }

        transcriptionExecutor.execute {
            val captureState = captureController.state
            val isCurrentCapture = (captureState as? CaptureState.Recording)?.audioId == audioId ||
                (captureState as? CaptureState.Completed)?.handle?.audioId == audioId
            val isStarting = synchronized(warmupLock) { activeWarmupAudioId == audioId }
            if (!isCurrentCapture && !isStarting) {
                return@execute
            }
            val family = transcriptionController.warmupAndBeginLiveSession(audioId, languageMode)
            if (family == null) {
                liveChunkerBridge.stop()
            } else if (cachedFamily == null) {
                liveChunkerBridge.startIfNotActive(audioId, family)
            }
        }
    }

    private fun stopLiveChunker(cancelSession: Boolean) {
        liveChunkerBridge.stop()
        synchronized(warmupLock) {
            activeWarmupAudioId = null
        }
        if (cancelSession) {
            transcriptionController.cancelLiveSession()
        }
    }

    private fun feedLiveChunker(
        audioId: String,
        buffer: ByteArray,
        read: Int,
        totalBytesWritten: Long,
    ) {
        liveChunkerBridge.feed(audioId, buffer, read, totalBytesWritten)
    }

    private fun isFloatingSessionActive(): Boolean {
        val state = _uiState.value
        return state.globalPermissions.isFloatingServiceRunning ||
            state.floatingState is FloatingDictationState.Recording ||
            state.floatingState is FloatingDictationState.Transcribing
    }

    private fun refreshHistoryFromRepo() {
        if (!initialized) return
        historyExecutor.execute {
            val entries = historyRepositoryProxy.listAll()
            _uiState.update { it.copy(historyEntries = entries) }
        }
    }

    private fun formatTranscriptionOutcome(outcome: TranscriptionOutcome): String = when (outcome) {
        is TranscriptionOutcome.Completed ->
            TranscriptionStatusFormatter.formatCompletedMetricsNote(outcome)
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
}
