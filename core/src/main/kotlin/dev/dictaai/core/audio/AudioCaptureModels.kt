package dev.dictaai.core.audio

data class AudioFormatSpec(
    val sampleRateHz: Int = 16_000,
    val channels: Int = 1,
    val bitsPerSample: Int = 16,
)

data class CapturePolicy(
    val minDurationMs: Long = 500L,
    val warningThresholdMs: Long = 270_000L,
    val maxDurationMs: Long = 300_000L,
    val minFreeBytes: Long = 20_971_520L,
)

data class EphemeralAudioHandle(
    val audioId: String,
    val absolutePath: String,
    val format: AudioFormatSpec = AudioFormatSpec(),
)

enum class StopReason {
    USER_STOP,
    MAX_DURATION_REACHED,
    AUDIO_FOCUS_LOST,
}

enum class DiscardReason {
    TOO_SHORT,
    USER_CANCELLED,
}

enum class CaptureError {
    PERMISSION_DENIED,
    INSUFFICIENT_STORAGE,
    STORAGE_IO_ERROR,
    RECORDER_ERROR,
}

sealed interface CaptureState {
    data object Idle : CaptureState
    data class Recording(
        val audioId: String,
        val elapsedMs: Long,
        val warningActive: Boolean,
    ) : CaptureState

    data class Completed(
        val handle: EphemeralAudioHandle,
        val durationMs: Long,
        val stopReason: StopReason,
    ) : CaptureState

    data class Discarded(val reason: DiscardReason) : CaptureState
    data class Failed(val error: CaptureError) : CaptureState
}

sealed interface CaptureStartResult {
    data class Started(val audioId: String) : CaptureStartResult
    data object AlreadyRecording : CaptureStartResult
    data object PendingAudioUnconsumed : CaptureStartResult
    data class Failed(val error: CaptureError) : CaptureStartResult
}
