package dev.dictaai.core.dictation

object TextInsertionCalculator {

    fun calculate(
        snapshot: TargetFieldSnapshot,
        dictatedText: String,
    ): TextInsertionPlan {
        val existing = if (snapshot.isShowingHintText) "" else snapshot.existingText.orEmpty()
        if (existing.isEmpty()) {
            return TextInsertionPlan.DirectInsert(
                fullText = dictatedText,
                cursorPosition = dictatedText.length,
            )
        }

        if (snapshot.selectionStart < 0) {
            return TextInsertionPlan.FallbackRequired(
                reason = "El campo tiene texto previo pero no expone posición de cursor.",
            )
        }

        val length = existing.length
        val rawEnd = if (snapshot.selectionEnd < 0) snapshot.selectionStart else snapshot.selectionEnd
        val clampedStart = snapshot.selectionStart.coerceIn(0, length)
        val clampedEnd = rawEnd.coerceIn(0, length)
        val rangeStart = minOf(clampedStart, clampedEnd)
        val rangeEnd = maxOf(clampedStart, clampedEnd)

        val fullText = buildString(length - (rangeEnd - rangeStart) + dictatedText.length) {
            append(existing, 0, rangeStart)
            append(dictatedText)
            append(existing, rangeEnd, length)
        }

        return TextInsertionPlan.DirectInsert(
            fullText = fullText,
            cursorPosition = rangeStart + dictatedText.length,
        )
    }
}
