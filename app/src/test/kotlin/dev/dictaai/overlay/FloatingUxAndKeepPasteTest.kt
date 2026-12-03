package dev.dictaai.overlay

import android.text.InputType
import android.view.WindowManager
import dev.dictaai.accessibility.NodeFieldInspector
import dev.dictaai.accessibility.RawNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingUxAndKeepPasteTest {

    @Test
    fun `T1 Google Keep con ACTION_PASTE activa pegado real y contrasena sensible lo bloquea`() {
        val keepSnapshot = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.google.android.keep",
                windowId = 42,
                viewIdResourceName = "com.google.android.keep:id/edit_note_text",
                className = "android.widget.EditText",
                boundsKey = "0,200,1080,800",
                text = "Nota de prueba",
                selectionStart = 14,
                selectionEnd = 14,
                isShowingHintText = false,
                supportsPasteAction = true,
            ),
        )
        assertNotNull(keepSnapshot)
        assertFalse(keepSnapshot!!.isSensitive)
        assertTrue(keepSnapshot.preferPasteInsertion)

        val sensitiveByFlagSnapshot = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = true,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.google.android.keep",
                windowId = 42,
                viewIdResourceName = "com.google.android.keep:id/password_field",
                className = "android.widget.EditText",
                boundsKey = "0,200,1080,320",
                text = "clave-secreta",
                selectionStart = 13,
                selectionEnd = 13,
                isShowingHintText = false,
                supportsPasteAction = true,
            ),
        )
        assertNotNull(sensitiveByFlagSnapshot)
        assertTrue(sensitiveByFlagSnapshot!!.isSensitive)
        assertFalse(sensitiveByFlagSnapshot.preferPasteInsertion)
        assertNull(sensitiveByFlagSnapshot.existingText)

        val sensitiveByInputTypeSnapshot = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                packageName = "com.google.android.keep",
                windowId = 42,
                viewIdResourceName = "com.google.android.keep:id/password_variation_field",
                className = "android.widget.EditText",
                boundsKey = "0,340,1080,460",
                text = "otra-clave",
                selectionStart = 10,
                selectionEnd = 10,
                isShowingHintText = false,
                supportsPasteAction = true,
            ),
        )
        assertNotNull(sensitiveByInputTypeSnapshot)
        assertTrue(sensitiveByInputTypeSnapshot!!.isSensitive)
        assertFalse(sensitiveByInputTypeSnapshot.preferPasteInsertion)
        assertNull(sensitiveByInputTypeSnapshot.existingText)
    }

    @Test
    fun `T2 opacidad en reposo 40 por ciento y 100 por ciento en arrastre o estado activo`() {
        assertEquals(0.40f, OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY, 0.001f)
        assertEquals(
            0.40f,
            OverlayAppearancePolicy.effectiveAlpha(
                isIdle = true,
                isDragging = false,
                configuredIdleOpacity = 0.40f,
            ),
            0.001f,
        )
        assertEquals(
            1.0f,
            OverlayAppearancePolicy.effectiveAlpha(
                isIdle = true,
                isDragging = true,
                configuredIdleOpacity = 0.40f,
            ),
            0.001f,
        )
        assertEquals(
            1.0f,
            OverlayAppearancePolicy.effectiveAlpha(
                isIdle = false,
                isDragging = false,
                configuredIdleOpacity = 0.40f,
            ),
            0.001f,
        )
    }

    @Test
    fun `T3 zona inferior X en borde exacto y flags sin foco ni toque`() {
        val zoneCenterX = 540f
        val zoneCenterY = 1800f
        val radiusPx = 60f

        assertTrue(
            "Centro de la zona (distancia == 0) debe estar dentro",
            DismissZoneGeometry.isInsideDismissZone(
                buttonCenterX = zoneCenterX,
                buttonCenterY = zoneCenterY,
                zoneCenterX = zoneCenterX,
                zoneCenterY = zoneCenterY,
                radiusPx = radiusPx,
            ),
        )
        assertTrue(
            "Borde exacto (distancia == radiusPx) debe estar dentro",
            DismissZoneGeometry.isInsideDismissZone(
                buttonCenterX = zoneCenterX + radiusPx,
                buttonCenterY = zoneCenterY,
                zoneCenterX = zoneCenterX,
                zoneCenterY = zoneCenterY,
                radiusPx = radiusPx,
            ),
        )
        assertFalse(
            "1 px fuera del borde (distancia == radiusPx + 1f) debe quedar fuera",
            DismissZoneGeometry.isInsideDismissZone(
                buttonCenterX = zoneCenterX + radiusPx + 1f,
                buttonCenterY = zoneCenterY,
                zoneCenterX = zoneCenterX,
                zoneCenterY = zoneCenterY,
                radiusPx = radiusPx,
            ),
        )

        val flags = DismissZoneGeometry.buildDismissZoneFlags()
        assertTrue(
            "La zona X debe incluir FLAG_NOT_FOCUSABLE",
            (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0,
        )
        assertTrue(
            "La zona X debe incluir FLAG_NOT_TOUCHABLE",
            (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0,
        )
    }

    @Test
    fun `T6 clampIdleOpacity cubre limites NaN e infinitos y ticks de Recording sin cambio no requieren relayout`() {
        val opacityCases = listOf(
            0.0f to OverlayAppearancePolicy.MIN_IDLE_OPACITY,
            -1.0f to OverlayAppearancePolicy.MIN_IDLE_OPACITY,
            0.149f to OverlayAppearancePolicy.MIN_IDLE_OPACITY,
            0.15f to 0.15f,
            0.70f to 0.70f,
            1.0f to 1.0f,
            1.5f to OverlayAppearancePolicy.MAX_IDLE_OPACITY,
            Float.NaN to OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY,
            Float.POSITIVE_INFINITY to OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY,
            Float.NEGATIVE_INFINITY to OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY,
        )
        for ((input, expected) in opacityCases) {
            assertEquals(
                "clampIdleOpacity($input) devolvió valor inesperado",
                expected,
                OverlayAppearancePolicy.clampIdleOpacity(input),
                0.0001f,
            )
        }

        // Cambio de fase Idle -> Recording sí requiere re-layout
        assertTrue(
            OverlayTranscribingPolicy.shouldRelayoutRecordingTick(
                prevState = dev.dictaai.core.dictation.FloatingDictationState.Idle,
                nextState = dev.dictaai.core.dictation.FloatingDictationState.Recording(
                    elapsedMs = 0L,
                    warningFiveMin = false,
                ),
            ),
        )
        // Ticks consecutivos de Recording sin cambio de warningFiveMin NO requieren re-layout
        assertFalse(
            OverlayTranscribingPolicy.shouldRelayoutRecordingTick(
                prevState = dev.dictaai.core.dictation.FloatingDictationState.Recording(
                    elapsedMs = 1_000L,
                    warningFiveMin = false,
                ),
                nextState = dev.dictaai.core.dictation.FloatingDictationState.Recording(
                    elapsedMs = 1_100L,
                    warningFiveMin = false,
                ),
            ),
        )
        // Al cruzar a warningFiveMin=true sí requiere re-layout para actualizar color de píldora
        assertTrue(
            OverlayTranscribingPolicy.shouldRelayoutRecordingTick(
                prevState = dev.dictaai.core.dictation.FloatingDictationState.Recording(
                    elapsedMs = 269_900L,
                    warningFiveMin = false,
                ),
                nextState = dev.dictaai.core.dictation.FloatingDictationState.Recording(
                    elapsedMs = 270_000L,
                    warningFiveMin = true,
                ),
            ),
        )
        // Ticks consecutivos ya dentro de warningFiveMin=true NO requieren re-layout
        assertFalse(
            OverlayTranscribingPolicy.shouldRelayoutRecordingTick(
                prevState = dev.dictaai.core.dictation.FloatingDictationState.Recording(
                    elapsedMs = 270_000L,
                    warningFiveMin = true,
                ),
                nextState = dev.dictaai.core.dictation.FloatingDictationState.Recording(
                    elapsedMs = 270_100L,
                    warningFiveMin = true,
                ),
            ),
        )
    }
}
