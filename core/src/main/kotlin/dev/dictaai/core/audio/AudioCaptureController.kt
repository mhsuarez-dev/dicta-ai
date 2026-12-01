package dev.dictaai.core.audio

import java.io.IOException

interface AudioRecorderPort {
    fun start(handle: EphemeralAudioHandle)
    fun stop()
}

class AudioCaptureController(
    private val store: EphemeralAudioStore,
    private val recorder: AudioRecorderPort,
    private val policy: CapturePolicy = CapturePolicy(),
) {
    private val lock = Any()
    private var activeHandle: EphemeralAudioHandle? = null

    @Volatile
    var state: CaptureState = CaptureState.Idle
        private set

    fun start(hasMicPermission: Boolean): CaptureStartResult = synchronized(lock) {
        when (state) {
            is CaptureState.Recording -> return CaptureStartResult.AlreadyRecording
            is CaptureState.Completed -> return CaptureStartResult.PendingAudioUnconsumed
            else -> Unit
        }
        if (!hasMicPermission) {
            state = CaptureState.Failed(CaptureError.PERMISSION_DENIED)
            return CaptureStartResult.Failed(CaptureError.PERMISSION_DENIED)
        }
        if (store.availableBytes() < policy.minFreeBytes) {
            state = CaptureState.Failed(CaptureError.INSUFFICIENT_STORAGE)
            return CaptureStartResult.Failed(CaptureError.INSUFFICIENT_STORAGE)
        }
        val handle = try {
            store.create()
        } catch (_: IOException) {
            state = CaptureState.Failed(CaptureError.STORAGE_IO_ERROR)
            return CaptureStartResult.Failed(CaptureError.STORAGE_IO_ERROR)
        } catch (_: Throwable) {
            state = CaptureState.Failed(CaptureError.RECORDER_ERROR)
            return CaptureStartResult.Failed(CaptureError.RECORDER_ERROR)
        }
        try {
            recorder.start(handle)
        } catch (t: Throwable) {
            runCatching { store.delete(handle.audioId) }
            val error = if (t is IOException) CaptureError.STORAGE_IO_ERROR else CaptureError.RECORDER_ERROR
            state = CaptureState.Failed(error)
            return CaptureStartResult.Failed(error)
        }
        activeHandle = handle
        state = CaptureState.Recording(handle.audioId, 0L, warningActive = false)
        return CaptureStartResult.Started(handle.audioId)
    }

    fun onTick(elapsedMs: Long): CaptureState = synchronized(lock) {
        val current = state as? CaptureState.Recording ?: return state
        if (elapsedMs < 0L || elapsedMs < current.elapsedMs) return current
        if (elapsedMs >= policy.maxDurationMs) {
            return finishRecording(current, policy.maxDurationMs, StopReason.MAX_DURATION_REACHED)
        }
        val updated = current.copy(
            elapsedMs = elapsedMs,
            warningActive = elapsedMs >= policy.warningThresholdMs,
        )
        state = updated
        return updated
    }

    fun stop(): CaptureState = synchronized(lock) {
        val current = state as? CaptureState.Recording ?: return state
        return finishRecording(current, current.elapsedMs, StopReason.USER_STOP)
    }

    fun onAudioFocusLost(): CaptureState = synchronized(lock) {
        val current = state as? CaptureState.Recording ?: return state
        return finishRecording(current, current.elapsedMs, StopReason.AUDIO_FOCUS_LOST)
    }

    fun cancel(): CaptureState = synchronized(lock) {
        val current = state as? CaptureState.Recording ?: return state
        runCatching { recorder.stop() }
        runCatching { store.delete(current.audioId) }
        activeHandle = null
        val discarded = CaptureState.Discarded(DiscardReason.USER_CANCELLED)
        state = discarded
        return discarded
    }

    fun <T> consumeAndDelete(consumer: (EphemeralAudioHandle) -> T): T {
        val completed = synchronized(lock) {
            state as? CaptureState.Completed
                ?: throw IllegalStateException("No hay audio completado para consumir")
        }
        val result = consumer(completed.handle)
        synchronized(lock) {
            if (state == completed) {
                runCatching { store.delete(completed.handle.audioId) }
                state = CaptureState.Idle
            }
        }
        return result
    }

    fun discardPending(): CaptureState = synchronized(lock) {
        val current = state
        if (current is CaptureState.Completed) {
            runCatching { store.delete(current.handle.audioId) }
            state = CaptureState.Idle
        }
        return state
    }

    private fun finishRecording(
        current: CaptureState.Recording,
        durationMs: Long,
        reason: StopReason,
    ): CaptureState {
        try {
            recorder.stop()
        } catch (t: Throwable) {
            runCatching { store.delete(current.audioId) }
            activeHandle = null
            val error = if (t is IOException) CaptureError.STORAGE_IO_ERROR else CaptureError.RECORDER_ERROR
            val failed = CaptureState.Failed(error)
            state = failed
            return failed
        }
        if (durationMs < policy.minDurationMs) {
            runCatching { store.delete(current.audioId) }
            activeHandle = null
            val discarded = CaptureState.Discarded(DiscardReason.TOO_SHORT)
            state = discarded
            return discarded
        }
        val handle = activeHandle ?: store.resolve(current.audioId)
        activeHandle = null
        val completed = CaptureState.Completed(handle, durationMs, reason)
        state = completed
        return completed
    }
}
