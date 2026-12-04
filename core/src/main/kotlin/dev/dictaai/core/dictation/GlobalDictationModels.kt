package dev.dictaai.core.dictation

data class TargetFieldFingerprint(
    val packageName: String,
    val windowId: Int,
    val fieldKey: String,
) {
    fun isSameTargetApp(other: TargetFieldFingerprint?): Boolean =
        other != null && packageName.isNotBlank() && packageName == other.packageName
}

data class TargetFieldSnapshot(
    val isEditable: Boolean,
    val isSensitive: Boolean,
    val fingerprint: TargetFieldFingerprint?,
    val existingText: String? = null,
    val selectionStart: Int = -1,
    val selectionEnd: Int = -1,
    val isShowingHintText: Boolean = false,
    val preferPasteInsertion: Boolean = false,
)

sealed interface TextInsertionPlan {
    data class DirectInsert(
        val fullText: String,
        val cursorPosition: Int,
    ) : TextInsertionPlan

    data class FallbackRequired(
        val reason: String,
    ) : TextInsertionPlan
}

data class GlobalDictationPermissions(
    val hasMic: Boolean = false,
    val hasOverlay: Boolean = false,
    val hasAccessibility: Boolean = false,
    val hasNotifications: Boolean = false,
    val hasActiveModel: Boolean = false,
)

sealed interface FloatingDictationState {
    data object Idle : FloatingDictationState

    data class Recording(
        val elapsedMs: Long,
        val warningFiveMin: Boolean,
    ) : FloatingDictationState

    data class Transcribing(
        val completedChunks: Int = 0,
        val totalChunks: Int = 0,
    ) : FloatingDictationState

    data class Notice(
        val message: String,
        val isError: Boolean = false,
    ) : FloatingDictationState
}

interface TargetFocusPort {
    fun currentFocusedField(): TargetFieldSnapshot?
    fun isAccessibilityActive(): Boolean
    fun insertText(expected: TargetFieldFingerprint, newText: String, cursorEnd: Int): Boolean
    fun pasteAtCursor(expected: TargetFieldFingerprint): Boolean = false
}

interface ClipboardFallbackPort {
    fun copySensitive(text: String)
    fun scheduleClearAfter(delayMs: Long, expectedText: String)
    fun cancelPendingClear()
}
