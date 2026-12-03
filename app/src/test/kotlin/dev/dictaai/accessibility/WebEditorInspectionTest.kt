package dev.dictaai.accessibility

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebEditorInspectionTest {

    @Test
    fun `isWebInsertionEnvironment detecta navegadores y WebView y excluye apps nativas`() {
        assertTrue(NodeFieldInspector.isWebInsertionEnvironment("com.android.chrome", "android.widget.EditText"))
        assertTrue(NodeFieldInspector.isWebInsertionEnvironment("org.mozilla.firefox", "android.widget.EditText"))
        assertTrue(NodeFieldInspector.isWebInsertionEnvironment("com.microsoft.emmx", "android.widget.EditText"))
        assertTrue(NodeFieldInspector.isWebInsertionEnvironment("com.brave.browser", "android.widget.EditText"))
        assertTrue(NodeFieldInspector.isWebInsertionEnvironment("com.sec.android.app.sbrowser", "android.widget.EditText"))
        assertTrue(NodeFieldInspector.isWebInsertionEnvironment("com.example.inapp", "android.webkit.WebView"))

        assertFalse(NodeFieldInspector.isWebInsertionEnvironment("com.whatsapp", "android.widget.EditText"))
    }

    @Test
    fun `en Chrome sin viewIdResourceName dos snapshots con boundsKey desplazado generan el mismo fingerprint y preferPasteInsertion true`() {
        val beforeScroll = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.android.chrome",
                windowId = 42,
                viewIdResourceName = null,
                className = "android.widget.EditText",
                boundsKey = "24,420,1056,540",
                text = "Texto en editor web",
                selectionStart = 19,
                selectionEnd = 19,
                isShowingHintText = false,
            ),
        )
        val afterScroll = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.android.chrome",
                windowId = 42,
                viewIdResourceName = null,
                className = "android.widget.EditText",
                boundsKey = "24,260,1056,380",
                text = "Texto en editor web",
                selectionStart = 19,
                selectionEnd = 19,
                isShowingHintText = false,
            ),
        )

        assertNotNull(beforeScroll)
        assertNotNull(afterScroll)
        assertNotNull(beforeScroll!!.fingerprint)
        assertEquals(beforeScroll.fingerprint, afterScroll!!.fingerprint)
        assertTrue(beforeScroll.preferPasteInsertion)
        assertTrue(afterScroll.preferPasteInsertion)
    }

    @Test
    fun `campo contrasena web en Chrome mantiene isSensitive true y existingText null`() {
        val webPasswordByInputType = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = false,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                packageName = "com.android.chrome",
                windowId = 55,
                viewIdResourceName = null,
                className = "android.widget.EditText",
                boundsKey = "40,300,900,400",
                text = "secretoWeb123",
                selectionStart = 13,
                selectionEnd = 13,
                isShowingHintText = false,
            ),
        )
        assertNotNull(webPasswordByInputType)
        assertTrue(webPasswordByInputType!!.isSensitive)
        assertNull(webPasswordByInputType.existingText)

        val webPasswordByFlag = NodeFieldInspector.inspect(
            RawNodeInfo(
                isEditable = true,
                isPassword = true,
                inputType = InputType.TYPE_CLASS_TEXT,
                packageName = "com.android.chrome",
                windowId = 55,
                viewIdResourceName = null,
                className = "android.widget.EditText",
                boundsKey = "40,420,900,520",
                text = "otraClave456",
                selectionStart = 12,
                selectionEnd = 12,
                isShowingHintText = false,
            ),
        )
        assertNotNull(webPasswordByFlag)
        assertTrue(webPasswordByFlag!!.isSensitive)
        assertNull(webPasswordByFlag.existingText)
    }
}
