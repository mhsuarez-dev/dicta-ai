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
    fun `T2 opacidad en reposo 30 por ciento y 100 por ciento en arrastre o estado activo`() {
        assertEquals(0.30f, OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY, 0.0001f)
        assertEquals(
            0.30f,
            OverlayAppearancePolicy.effectiveAlpha(
                isIdle = true,
                isDragging = false,
                configuredIdleOpacity = 0.30f,
            ),
            0.0001f,
        )
        assertEquals(
            1.0f,
            OverlayAppearancePolicy.effectiveAlpha(
                isIdle = true,
                isDragging = true,
                configuredIdleOpacity = 0.30f,
            ),
            0.0001f,
        )
        assertEquals(
            1.0f,
            OverlayAppearancePolicy.effectiveAlpha(
                isIdle = false,
                isDragging = false,
                configuredIdleOpacity = 0.30f,
            ),
            0.0001f,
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
}
