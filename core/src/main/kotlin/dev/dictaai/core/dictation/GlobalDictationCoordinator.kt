package dev.dictaai.core.dictation

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.CaptureStartResult
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.audio.DiscardReason
import dev.dictaai.core.stt.OfflineTranscriptionController
import dev.dictaai.core.stt.SttLanguageMode
import dev.dictaai.core.stt.TranscriptionOutcome

class GlobalDictationCoordinator(
    private val captureController: AudioCaptureController,
    private val transcriptionController: OfflineTranscriptionController,
    private val focusPort: TargetFocusPort,
    private val clipboardPort: ClipboardFallbackPort,
    private val permissionsProvider: () -> GlobalDictationPermissions,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val scheduleNoticeDismiss: (delayMs: Long, action: () -> Unit) -> Unit = { _, _ -> },
    private val runAsync: (() -> Unit) -> Unit = { it() },
    private val languageProvider: () -> SttLanguageMode = { SttLanguageMode.SPANISH },
    private val onStateChanged: ((FloatingDictationState) -> Unit)? = null,
    private val onLiveRecordingStarted: ((audioId: String, languageMode: SttLanguageMode) -> Unit)? = null,
    private val onLiveRecordingStopped: (() -> Unit)? = null,
    private val onTranscriptionCompleted: ((TranscriptionOutcome.Completed) -> Unit)? = null,
) {
    private val stateLock = Any()

    @Volatile
    var state: FloatingDictationState = FloatingDictationState.Idle
        private set

    private var activeTargetFingerprint: TargetFieldFingerprint? = null
    private var sessionGeneration: Long = 0L
    private var noticeGeneration: Long = 0L

    fun onPrimaryTap(): FloatingDictationState {
        var pendingAsyncTask: (() -> Unit)? = null
        var startedAudioId: String? = null
        var shouldStopLive = false
        var shouldCancelLive = false

        val immediateState = synchronized(stateLock) {
            when (state) {
                is FloatingDictationState.Notice -> {
                    noticeGeneration++
                    updateStateLocked(FloatingDictationState.Idle)
                }

                is FloatingDictationState.Transcribing -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopLive = true
                    shouldCancelLive = true
                    transcriptionController.cancelTranscription()
                    captureController.discardPending()
                    updateStateLocked(FloatingDictationState.Idle)
                }

                is FloatingDictationState.Recording -> {
                    stopRecordingLocked(
                        onLiveOutcome = { stopLive, cancelLive ->
                            shouldStopLive = stopLive
                            shouldCancelLive = cancelLive
                        },
                        onPendingAsyncTask = { task -> pendingAsyncTask = task },
                    )
                }

                FloatingDictationState.Idle -> {
                    startRecordingLocked { audioId ->
                        startedAudioId = audioId
                    }
                }
            }
        }

        if (shouldCancelLive) {
            transcriptionController.cancelLiveSession()
        }
        if (shouldStopLive) {
            onLiveRecordingStopped?.invoke()
        }
        startedAudioId?.let { audioId ->
            onLiveRecordingStarted?.invoke(audioId, languageProvider())
        }
        pendingAsyncTask?.let { task ->
            runAsync(task)
            return synchronized(stateLock) { state }
        }
        return immediateState
    }

    fun onSilenceDetected(): FloatingDictationState {
        var pendingAsyncTask: (() -> Unit)? = null
        var shouldStopLive = false
        var shouldCancelLive = false

        val immediateState = synchronized(stateLock) {
            if (state !is FloatingDictationState.Recording) {
                return@synchronized state
            }
            stopRecordingLocked(
                onLiveOutcome = { stopLive, cancelLive ->
                    shouldStopLive = stopLive
                    shouldCancelLive = cancelLive
                },
                onPendingAsyncTask = { task -> pendingAsyncTask = task },
            )
        }

        if (shouldCancelLive) {
            transcriptionController.cancelLiveSession()
        }
        if (shouldStopLive) {
            onLiveRecordingStopped?.invoke()
        }
        pendingAsyncTask?.let { task ->
            runAsync(task)
            return synchronized(stateLock) { state }
        }
        return immediateState
    }

    private fun stopRecordingLocked(
        onLiveOutcome: (stopLive: Boolean, cancelLive: Boolean) -> Unit,
        onPendingAsyncTask: (() -> Unit) -> Unit,
    ): FloatingDictationState = when (captureController.stop()) {
        is CaptureState.Completed -> {
            val expectedFingerprint = activeTargetFingerprint
            activeTargetFingerprint = null
            if (expectedFingerprint == null) {
                sessionGeneration++
                onLiveOutcome(true, true)
                showNoticeLocked(
                    message = "Foco objetivo perdido; no se pudo transcribir.",
                    isError = true,
                )
            } else {
                val token = ++sessionGeneration
                onLiveOutcome(true, false)
                updateStateLocked(FloatingDictationState.Transcribing())
                onPendingAsyncTask { executeTranscription(token, expectedFingerprint) }
                state
            }
        }

        is CaptureState.Discarded -> {
            sessionGeneration++
            activeTargetFingerprint = null
            onLiveOutcome(true, true)
            showNoticeLocked(
                message = "Dictado muy corto (< 0,5 s); descartado.",
                isError = true,
            )
        }

        is CaptureState.Failed -> {
            sessionGeneration++
            activeTargetFingerprint = null
            onLiveOutcome(true, true)
            showNoticeLocked(
                message = "Error al detener la captura de audio.",
                isError = true,
            )
        }

        else -> state
    }

    fun onCaptureTick(elapsedMs: Long): FloatingDictationState {
        var pendingAsyncTask: (() -> Unit)? = null
        var shouldStopLive = false
        var shouldCancelLive = false

        val immediateState = synchronized(stateLock) {
            if (state !is FloatingDictationState.Recording) {
                return@synchronized state
            }
            when (val captureState = captureController.onTick(elapsedMs)) {
                is CaptureState.Recording -> {
                    updateStateLocked(
                        FloatingDictationState.Recording(
                            elapsedMs = captureState.elapsedMs,
                            warningFiveMin = captureState.warningActive,
                        ),
                    )
                }

                is CaptureState.Completed -> {
                    val expectedFingerprint = activeTargetFingerprint
                    activeTargetFingerprint = null
                    if (expectedFingerprint == null) {
                        sessionGeneration++
                        shouldStopLive = true
                        shouldCancelLive = true
                        captureController.discardPending()
                        showNoticeLocked(
                            message = "Foco objetivo perdido; no se pudo transcribir.",
                            isError = true,
                        )
                    } else {
                        val token = ++sessionGeneration
                        shouldStopLive = true
                        updateStateLocked(FloatingDictationState.Transcribing())
                        pendingAsyncTask = { executeTranscription(token, expectedFingerprint) }
                        state
                    }
                }

                is CaptureState.Discarded -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopLive = true
                    shouldCancelLive = true
                    val message = if (captureState.reason == DiscardReason.TOO_SHORT) {
                        "Dictado muy corto (< 0,5 s); descartado."
                    } else {
                        "Dictado descartado."
                    }
                    showNoticeLocked(message = message, isError = true)
                }

                is CaptureState.Failed -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopLive = true
                    shouldCancelLive = true
                    showNoticeLocked(
                        message = "Error durante la grabación.",
                        isError = true,
                    )
                }

                CaptureState.Idle -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopLive = true
                    shouldCancelLive = true
                    updateStateLocked(FloatingDictationState.Idle)
                }
            }
        }

        if (shouldCancelLive) {
            transcriptionController.cancelLiveSession()
        }
        if (shouldStopLive) {
            onLiveRecordingStopped?.invoke()
        }
        pendingAsyncTask?.let { task ->
            runAsync(task)
            return synchronized(stateLock) { state }
        }
        return immediateState
    }

    fun onCancelRecording(): FloatingDictationState {
        var shouldStopAndCancelLive = false
        val updated = synchronized(stateLock) {
            when (state) {
                is FloatingDictationState.Recording -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopAndCancelLive = true
                    captureController.cancel()
                    updateStateLocked(FloatingDictationState.Idle)
                }

                is FloatingDictationState.Transcribing -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopAndCancelLive = true
                    transcriptionController.cancelTranscription()
                    captureController.discardPending()
                    updateStateLocked(FloatingDictationState.Idle)
                }

                else -> state
            }
        }
        if (shouldStopAndCancelLive) {
            transcriptionController.cancelLiveSession()
            onLiveRecordingStopped?.invoke()
        }
        return updated
    }

    fun onDismissNotice(): FloatingDictationState = synchronized(stateLock) {
        if (state is FloatingDictationState.Notice) {
            noticeGeneration++
            updateStateLocked(FloatingDictationState.Idle)
        } else {
            state
        }
    }

    fun onAccessibilityOrOverlayRevoked(): FloatingDictationState {
        var shouldStopAndCancelLive = false
        val updated = synchronized(stateLock) {
            when (state) {
                is FloatingDictationState.Recording -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopAndCancelLive = true
                    captureController.cancel()
                    showNoticeLocked(
                        message = "Permiso de Accesibilidad u Overlay revocado; grabación cancelada.",
                        isError = true,
                    )
                }

                is FloatingDictationState.Transcribing -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopAndCancelLive = true
                    transcriptionController.cancelTranscription()
                    captureController.discardPending()
                    showNoticeLocked(
                        message = "Permiso revocado durante la transcripción.",
                        isError = true,
                    )
                }

                else -> state
            }
        }
        if (shouldStopAndCancelLive) {
            transcriptionController.cancelLiveSession()
            onLiveRecordingStopped?.invoke()
        }
        return updated
    }

    fun onAudioFocusLost(): FloatingDictationState {
        var pendingAsyncTask: (() -> Unit)? = null
        var shouldStopLive = false
        var shouldCancelLive = false

        val immediateState = synchronized(stateLock) {
            if (state !is FloatingDictationState.Recording) {
                return@synchronized state
            }
            when (captureController.onAudioFocusLost()) {
                is CaptureState.Completed -> {
                    val expectedFingerprint = activeTargetFingerprint
                    activeTargetFingerprint = null
                    if (expectedFingerprint == null) {
                        sessionGeneration++
                        shouldStopLive = true
                        shouldCancelLive = true
                        captureController.discardPending()
                        updateStateLocked(FloatingDictationState.Idle)
                    } else {
                        val token = ++sessionGeneration
                        shouldStopLive = true
                        updateStateLocked(FloatingDictationState.Transcribing())
                        pendingAsyncTask = { executeTranscription(token, expectedFingerprint) }
                        state
                    }
                }

                is CaptureState.Discarded -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopLive = true
                    shouldCancelLive = true
                    showNoticeLocked(
                        message = "Foco de audio perdido; dictado corto descartado.",
                        isError = true,
                    )
                }

                else -> {
                    sessionGeneration++
                    activeTargetFingerprint = null
                    shouldStopLive = true
                    shouldCancelLive = true
                    showNoticeLocked(
                        message = "Foco de audio perdido.",
                        isError = true,
                    )
                }
            }
        }

        if (shouldCancelLive) {
            transcriptionController.cancelLiveSession()
        }
        if (shouldStopLive) {
            onLiveRecordingStopped?.invoke()
        }
        pendingAsyncTask?.let { task ->
            runAsync(task)
            return synchronized(stateLock) { state }
        }
        return immediateState
    }

    fun onRecorderError(): FloatingDictationState {
        var shouldStopAndCancelLive = false
        val updated = synchronized(stateLock) {
            if (state !is FloatingDictationState.Recording) {
                return@synchronized state
            }
            sessionGeneration++
            activeTargetFingerprint = null
            shouldStopAndCancelLive = true
            captureController.onRecorderError(IllegalStateException("Error de grabación"))
            showNoticeLocked(
                message = "Error de grabación; audio efímero borrado.",
                isError = true,
            )
        }
        if (shouldStopAndCancelLive) {
            transcriptionController.cancelLiveSession()
            onLiveRecordingStopped?.invoke()
        }
        return updated
    }

    private fun startRecordingLocked(
        onStartedAudioId: (String) -> Unit,
    ): FloatingDictationState {
        val perms = permissionsProvider()
        if (!perms.hasMic) {
            return showNoticeLocked("Falta permiso de micrófono; ábrelo en dicta-ai.", isError = true)
        }
        if (!perms.hasOverlay) {
            return showNoticeLocked("Falta permiso de ventana flotante; ábrelo en Ajustes.", isError = true)
        }
        if (!perms.hasAccessibility || !focusPort.isAccessibilityActive()) {
            return showNoticeLocked("Activa el servicio de Accesibilidad en Ajustes.", isError = true)
        }
        if (!perms.hasNotifications) {
            return showNoticeLocked("Falta permiso de notificaciones para el servicio.", isError = true)
        }
        if (!perms.hasActiveModel) {
            return showNoticeLocked("Descarga o activa un modelo STT en dicta-ai.", isError = true)
        }

        val snapshot = focusPort.currentFocusedField()
        if (snapshot == null || !snapshot.isEditable || snapshot.fingerprint == null) {
            return showNoticeLocked("Toca un campo de texto editable para dictar.", isError = true)
        }
        if (snapshot.isSensitive) {
            return showNoticeLocked("Bloqueado en campos de contraseña, PIN u OTP.", isError = true)
        }

        return when (val started = captureController.start(hasMicPermission = true)) {
            is CaptureStartResult.Started -> {
                sessionGeneration++
                noticeGeneration++
                activeTargetFingerprint = snapshot.fingerprint
                onStartedAudioId(started.audioId)
                updateStateLocked(
                    FloatingDictationState.Recording(
                        elapsedMs = 0L,
                        warningFiveMin = false,
                    ),
                )
            }

            CaptureStartResult.AlreadyRecording -> state
            CaptureStartResult.PendingAudioUnconsumed -> {
                showNoticeLocked("Hay un audio pendiente sin procesar.", isError = true)
            }

            is CaptureStartResult.Failed -> {
                showNoticeLocked("No se pudo iniciar la grabación (${started.error}).", isError = true)
            }
        }
    }

    private fun executeTranscription(
        token: Long,
        expectedFingerprint: TargetFieldFingerprint,
    ) {
        val outcome = transcriptionController.transcribePending(
            languageMode = languageProvider(),
            onProgress = { completed, total ->
                synchronized(stateLock) {
                    if (token == sessionGeneration && state is FloatingDictationState.Transcribing) {
                        updateStateLocked(
                            FloatingDictationState.Transcribing(
                                completedChunks = completed,
                                totalChunks = total,
                            ),
                        )
                    }
                }
            },
        )

        if (outcome !is TranscriptionOutcome.Completed || outcome.text.isBlank()) {
            synchronized(stateLock) {
                if (token != sessionGeneration) {
                    return
                }
                when (outcome) {
                    is TranscriptionOutcome.Completed -> {
                        showNoticeLocked("No se detectó habla.", isError = true)
                    }

                    is TranscriptionOutcome.NoSpeechDetected -> {
                        showNoticeLocked("No se detectó habla.", isError = true)
                    }

                    TranscriptionOutcome.Cancelled,
                    TranscriptionOutcome.NoAudioPending,
                    TranscriptionOutcome.AlreadyTranscribing -> {
                        updateStateLocked(FloatingDictationState.Idle)
                    }

                    is TranscriptionOutcome.Failed -> {
                        showNoticeLocked(
                            message = "Error al transcribir (${outcome.error}).",
                            isError = true,
                        )
                    }
                }
            }
            return
        }

        val dictatedText = outcome.text
        if (synchronized(stateLock) { token != sessionGeneration }) {
            return
        }
        onTranscriptionCompleted?.invoke(outcome)

        if (!focusPort.isAccessibilityActive()) {
            synchronized(stateLock) {
                if (token == sessionGeneration) {
                    showNoticeLocked(
                        message = "Accesibilidad desactivada; guardado en historial.",
                        isError = false,
                    )
                }
            }
            return
        }

        val currentSnapshot = focusPort.currentFocusedField()
        if (currentSnapshot != null && currentSnapshot.isSensitive) {
            synchronized(stateLock) {
                if (token == sessionGeneration) {
                    showNoticeLocked(
                        message = "Cambio de pantalla; guardado en historial.",
                        isError = false,
                    )
                }
            }
            return
        }

        if (currentSnapshot == null || !currentSnapshot.isEditable) {
            if (synchronized(stateLock) { token != sessionGeneration }) {
                return
            }
            clipboardPort.copySensitive(dictatedText)
            if (synchronized(stateLock) { token != sessionGeneration }) {
                clipboardPort.scheduleClearAfter(0L, dictatedText)
                return
            }
            clipboardPort.scheduleClearAfter(CLIPBOARD_CLEAR_DELAY_MS, dictatedText)
            val published = synchronized(stateLock) {
                if (token == sessionGeneration) {
                    showNoticeLocked(
                        message = "Foco perdido; copiado 60 s y guardado en historial.",
                        isError = false,
                    )
                    true
                } else {
                    false
                }
            }
            if (!published) {
                clipboardPort.scheduleClearAfter(0L, dictatedText)
            }
            return
        }

        if (!expectedFingerprint.isSameTargetApp(currentSnapshot.fingerprint)) {
            synchronized(stateLock) {
                if (token == sessionGeneration) {
                    showNoticeLocked(
                        message = "Cambio de pantalla; guardado en historial.",
                        isError = false,
                    )
                }
            }
            return
        }

        if (synchronized(stateLock) { token != sessionGeneration }) {
            return
        }

        if (currentSnapshot.preferPasteInsertion) {
            clipboardPort.copySensitive(dictatedText)
            if (synchronized(stateLock) { token != sessionGeneration }) {
                clipboardPort.scheduleClearAfter(0L, dictatedText)
                return
            }
            val pasted = focusPort.pasteAtCursor(expectedFingerprint)
            if (synchronized(stateLock) { token != sessionGeneration }) {
                clipboardPort.scheduleClearAfter(0L, dictatedText)
                return
            }
            if (pasted) {
                clipboardPort.scheduleClearAfter(PASTE_CLIPBOARD_CLEAR_DELAY_MS, dictatedText)
                val published = synchronized(stateLock) {
                    if (token == sessionGeneration) {
                        updateStateLocked(FloatingDictationState.Idle)
                        true
                    } else {
                        false
                    }
                }
                if (!published) {
                    clipboardPort.scheduleClearAfter(0L, dictatedText)
                }
                return
            }

            val plan = TextInsertionCalculator.calculate(currentSnapshot, dictatedText)
            val inserted = if (plan is TextInsertionPlan.DirectInsert) {
                focusPort.insertText(
                    expected = expectedFingerprint,
                    newText = plan.fullText,
                    cursorEnd = plan.cursorPosition,
                )
            } else {
                false
            }
            if (synchronized(stateLock) { token != sessionGeneration }) {
                clipboardPort.scheduleClearAfter(0L, dictatedText)
                return
            }
            if (inserted) {
                clipboardPort.scheduleClearAfter(PASTE_CLIPBOARD_CLEAR_DELAY_MS, dictatedText)
                val published = synchronized(stateLock) {
                    if (token == sessionGeneration) {
                        updateStateLocked(FloatingDictationState.Idle)
                        true
                    } else {
                        false
                    }
                }
                if (!published) {
                    clipboardPort.scheduleClearAfter(0L, dictatedText)
                }
            } else {
                clipboardPort.scheduleClearAfter(CLIPBOARD_CLEAR_DELAY_MS, dictatedText)
                val published = synchronized(stateLock) {
                    if (token == sessionGeneration) {
                        showNoticeLocked(
                            message = "Copiado (60 s); toca Pegar en Gboard.",
                            isError = false,
                        )
                        true
                    } else {
                        false
                    }
                }
                if (!published) {
                    clipboardPort.scheduleClearAfter(0L, dictatedText)
                }
            }
            return
        }

        when (val plan = TextInsertionCalculator.calculate(currentSnapshot, dictatedText)) {
            is TextInsertionPlan.DirectInsert -> {
                val inserted = focusPort.insertText(
                    expected = expectedFingerprint,
                    newText = plan.fullText,
                    cursorEnd = plan.cursorPosition,
                )
                if (synchronized(stateLock) { token != sessionGeneration }) {
                    return
                }
                if (inserted) {
                    synchronized(stateLock) {
                        if (token == sessionGeneration) {
                            updateStateLocked(FloatingDictationState.Idle)
                        }
                    }
                } else {
                    pasteOrFallbackOutsideLock(
                        token = token,
                        expectedFingerprint = expectedFingerprint,
                        text = dictatedText,
                        fallbackNotice = "No se pudo insertar; copiado 60 s y guardado en historial.",
                    )
                }
            }

            is TextInsertionPlan.FallbackRequired -> {
                pasteOrFallbackOutsideLock(
                    token = token,
                    expectedFingerprint = expectedFingerprint,
                    text = dictatedText,
                    fallbackNotice = "Sin cursor seguro; copiado 60 s y guardado en historial.",
                )
            }
        }
    }

    private fun pasteOrFallbackOutsideLock(
        token: Long,
        expectedFingerprint: TargetFieldFingerprint,
        text: String,
        fallbackNotice: String,
    ) {
        clipboardPort.copySensitive(text)
        if (synchronized(stateLock) { token != sessionGeneration }) {
            clipboardPort.scheduleClearAfter(0L, text)
            return
        }
        val pasted = focusPort.pasteAtCursor(expectedFingerprint)
        if (synchronized(stateLock) { token != sessionGeneration }) {
            clipboardPort.scheduleClearAfter(0L, text)
            return
        }
        if (pasted) {
            clipboardPort.scheduleClearAfter(PASTE_CLIPBOARD_CLEAR_DELAY_MS, text)
            val published = synchronized(stateLock) {
                if (token == sessionGeneration) {
                    updateStateLocked(FloatingDictationState.Idle)
                    true
                } else {
                    false
                }
            }
            if (!published) {
                clipboardPort.scheduleClearAfter(0L, text)
            }
        } else {
            clipboardPort.scheduleClearAfter(CLIPBOARD_CLEAR_DELAY_MS, text)
            val published = synchronized(stateLock) {
                if (token == sessionGeneration) {
                    showNoticeLocked(message = fallbackNotice, isError = false)
                    true
                } else {
                    false
                }
            }
            if (!published) {
                clipboardPort.scheduleClearAfter(0L, text)
            }
        }
    }

    private fun showNoticeLocked(
        message: String,
        isError: Boolean,
    ): FloatingDictationState {
        val currentNoticeToken = ++noticeGeneration
        val notice = FloatingDictationState.Notice(
            message = message,
            isError = isError,
        )
        val updated = updateStateLocked(notice)
        scheduleNoticeDismiss(NOTICE_AUTO_DISMISS_MS) {
            synchronized(stateLock) {
                if (noticeGeneration == currentNoticeToken && state is FloatingDictationState.Notice) {
                    updateStateLocked(FloatingDictationState.Idle)
                }
            }
        }
        return updated
    }

    private fun updateStateLocked(newState: FloatingDictationState): FloatingDictationState {
        state = newState
        // clockMs referenced so time-based extensions stay deterministic if needed
        clockMs()
        onStateChanged?.invoke(newState)
        return newState
    }

    companion object {
        const val NOTICE_AUTO_DISMISS_MS: Long = 3_000L
        const val CLIPBOARD_CLEAR_DELAY_MS: Long = 60_000L
        const val PASTE_CLIPBOARD_CLEAR_DELAY_MS: Long = 1_200L
    }
}
