package dev.dictaai.core.stt

enum class SttLanguageMode(
    val code: String,
    val displayName: String,
) {
    SPANISH(code = "es", displayName = "Español"),
    ENGLISH(code = "en", displayName = "Inglés"),
    AUTO(code = "auto", displayName = "Auto"),
}

enum class TranscriptionError {
    NO_ACTIVE_MODEL,
    MODEL_NOT_READY,
    INVALID_AUDIO,
    ENGINE_LOAD_FAILED,
    DECODE_FAILED,
}

sealed interface TranscriptionState {
    data object Idle : TranscriptionState
    data class Transcribing(
        val modelId: String,
        val completedChunks: Int = 0,
        val totalChunks: Int = 0,
    ) : TranscriptionState
}

sealed interface TranscriptionOutcome {
    data class Completed(
        val text: String,
        val modelId: String,
        val effectiveLanguageCode: String,
        val historySaved: Boolean,
        val languageFallbackNotice: String? = null,
        val liveChunksCount: Int = 0,
        val tailChunksCount: Int = 0,
        val finalizeDurationMs: Long = 0L,
    ) : TranscriptionOutcome

    data class NoSpeechDetected(
        val languageFallbackNotice: String? = null,
    ) : TranscriptionOutcome

    data object Cancelled : TranscriptionOutcome
    data object NoAudioPending : TranscriptionOutcome
    data object AlreadyTranscribing : TranscriptionOutcome
    data class Failed(val error: TranscriptionError) : TranscriptionOutcome
}
