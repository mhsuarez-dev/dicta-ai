package dev.dictaai.overlay

import android.text.InputType
import dev.dictaai.accessibility.NodeFieldInspector
import dev.dictaai.accessibility.RawNodeInfo
import dev.dictaai.core.dictation.FloatingDictationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepPasteAndOverlayTranscribingTest {

    @Test
    fun `T1 Google Keep y campos editables nativos con supportsPasteAction false activan preferPasteInsertion`() {
        val keepWithEmptyClipboard = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.google.android.keep",
                windowId = 10,
                viewIdResourceName = "com.google.android.keep:id/edit_note_text",
                className = "android.widget.EditText",
                boundsKey = "0,200,1080,800",
                text = "Mi nota",
                selectionStart = 7,
                selectionEnd = 7,
                isShowingHintText = false,
                supportsPasteAction = false,
            ),
        )
        assertNotNull(keepWithEmptyClipboard)
        assertFalse(keepWithEmptyClipboard!!.isSensitive)
        assertTrue(keepWithEmptyClipboard.preferPasteInsertion)

        val whatsappWithEmptyClipboard = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.whatsapp",
                windowId = 11,
                viewIdResourceName = "com.whatsapp:id/entry",
                className = "android.widget.EditText",
                boundsKey = "0,1500,900,1650",
                text = "",
                selectionStart = 0,
                selectionEnd = 0,
                isShowingHintText = true,
                supportsPasteAction = false,
            ),
        )
        assertNotNull(whatsappWithEmptyClipboard)
        assertFalse(whatsappWithEmptyClipboard!!.isSensitive)
        assertTrue(whatsappWithEmptyClipboard.preferPasteInsertion)
    }

    @Test
    fun `T1 campos sensibles o no editables bloquean preferPasteInsertion y ocultan existingText`() {
        val passwordFlag = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = true,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.google.android.keep",
                windowId = 12,
                viewIdResourceName = "com.google.android.keep:id/pin_input",
                className = "android.widget.EditText",
                boundsKey = "0,300,1080,420",
                text = "secreto",
                selectionStart = 7,
                selectionEnd = 7,
                isShowingHintText = false,
                supportsPasteAction = true,
            ),
        )
        assertNotNull(passwordFlag)
        assertTrue(passwordFlag!!.isSensitive)
        assertFalse(passwordFlag.preferPasteInsertion)
        assertNull(passwordFlag.existingText)

        val textPassword = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                packageName = "com.example.bank",
                windowId = 13,
                viewIdResourceName = "com.example.bank:id/pass",
                className = "android.widget.EditText",
                boundsKey = "0,300,1080,420",
                text = "clave123",
                selectionStart = 8,
                selectionEnd = 8,
                isShowingHintText = false,
                supportsPasteAction = false,
            ),
        )
        assertNotNull(textPassword)
        assertTrue(textPassword!!.isSensitive)
        assertFalse(textPassword.preferPasteInsertion)
        assertNull(textPassword.existingText)

        val numericPassword = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                packageName = "com.example.bank",
                windowId = 14,
                viewIdResourceName = "com.example.bank:id/pin",
                className = "android.widget.EditText",
                boundsKey = "0,450,1080,570",
                text = "1234",
                selectionStart = 4,
                selectionEnd = 4,
                isShowingHintText = false,
                supportsPasteAction = false,
            ),
        )
        assertNotNull(numericPassword)
        assertTrue(numericPassword!!.isSensitive)
        assertFalse(numericPassword.preferPasteInsertion)
        assertNull(numericPassword.existingText)

        val nonEditable = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = false,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.google.android.keep",
                windowId = 15,
                viewIdResourceName = "com.google.android.keep:id/note_title_read_only",
                className = "android.widget.TextView",
                boundsKey = "0,100,1080,180",
                text = "Solo lectura",
                selectionStart = -1,
                selectionEnd = -1,
                isShowingHintText = false,
                supportsPasteAction = true,
            ),
        )
        assertNotNull(nonEditable)
        assertFalse(nonEditable!!.isEditable)
        assertFalse(nonEditable.preferPasteInsertion)
        assertNull(nonEditable.existingText)
    }

    @Test
    fun `T5 OverlayTranscribingPolicy ignora toques accidentales en Transcribing y rota mensajes dinamicos sin fracciones`() {
        assertFalse(
            OverlayTranscribingPolicy.shouldDispatchPrimaryTap(
                FloatingDictationState.Transcribing(completedChunks = 1, totalChunks = 3),
            ),
        )
        assertTrue(OverlayTranscribingPolicy.shouldDispatchPrimaryTap(FloatingDictationState.Idle))
        assertTrue(
            OverlayTranscribingPolicy.shouldDispatchPrimaryTap(
                FloatingDictationState.Recording(elapsedMs = 1_000L, warningFiveMin = false),
            ),
        )
        assertTrue(
            OverlayTranscribingPolicy.shouldDispatchPrimaryTap(
                FloatingDictationState.Notice(message = "Aviso", isError = false),
            ),
        )

        val labels = listOf("Transcribiendo…", "Procesando…", "Casi listo…")
        val step0 = OverlayTranscribingPolicy.dynamicLabel(0, labels)
        val step1 = OverlayTranscribingPolicy.dynamicLabel(1, labels)
        val step2 = OverlayTranscribingPolicy.dynamicLabel(2, labels)
        val step3 = OverlayTranscribingPolicy.dynamicLabel(3, labels)

        assertEquals("Transcribiendo…", step0)
        assertEquals("Procesando…", step1)
        assertEquals("Casi listo…", step2)
        assertEquals("Transcribiendo…", step3)
        for (label in listOf(step0, step1, step2, step3)) {
            assertFalse("La etiqueta no debe contener fracciones X/Y: $label", label.contains("/"))
        }
    }

    @Test
    fun `T5 CancelConfirmationPolicy exige 2 toques entre 300 ms y 3000 ms y soporta expiracion y reset`() {
        val policy = CancelConfirmationPolicy()

        // 1.er toque arma la confirmación
        assertEquals(CancelTapOutcome.ARMED, policy.onCancelTap(nowMs = 1_000L))

        // Rebote accidental (+200 ms < 300 ms) se ignora sin cancelar ni desarmar
        assertEquals(CancelTapOutcome.IGNORED_DEBOUNCE, policy.onCancelTap(nowMs = 1_200L))

        // 2.º toque válido (+500 ms dentro de [300, 3000]) confirma cancelación
        assertEquals(CancelTapOutcome.CONFIRMED, policy.onCancelTap(nowMs = 1_500L))

        // Tras expirar (+3500 ms > 3000 ms) vuelve a ARMED sin cancelar
        policy.reset()
        assertEquals(CancelTapOutcome.ARMED, policy.onCancelTap(nowMs = 1_000L))
        assertEquals(CancelTapOutcome.ARMED, policy.onCancelTap(nowMs = 4_500L))

        // Tras reset(), el siguiente toque vuelve a ser ARMED aunque esté a 300 ms
        policy.reset()
        assertEquals(CancelTapOutcome.ARMED, policy.onCancelTap(nowMs = 4_800L))
    }
}
