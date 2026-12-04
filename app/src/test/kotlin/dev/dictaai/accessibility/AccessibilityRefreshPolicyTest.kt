package dev.dictaai.accessibility

import android.text.InputType
import dev.dictaai.core.dictation.TargetFieldFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityRefreshPolicyTest {

    private val expectedFingerprint = TargetFieldFingerprint(
        packageName = "com.whatsapp",
        windowId = 1,
        fieldKey = "com.whatsapp:id/entry",
    )

    @Test
    fun `T5 refresh false en pasteAtCursorWithRefresh aborta inmediatamente sin leer ni pegar`() {
        val adapter = FakeFocusedNodeAdapter(
            refreshResult = false,
            rawInfo = editableRawInfo(),
        )

        val pasted = AccessibilityNodeActionPolicy.pasteAtCursorWithRefresh(
            node = adapter,
            expected = expectedFingerprint,
        )

        assertFalse(pasted)
        assertEquals(listOf("refresh"), adapter.events)
        assertEquals(0, adapter.extractCalls)
        assertEquals(0, adapter.pasteCalls)
    }

    @Test
    fun `T5 refresh false en insertTextWithRefresh aborta inmediatamente sin leer ni insertar`() {
        val adapter = FakeFocusedNodeAdapter(
            refreshResult = false,
            rawInfo = editableRawInfo(),
        )

        val inserted = AccessibilityNodeActionPolicy.insertTextWithRefresh(
            node = adapter,
            expected = expectedFingerprint,
            newText = "Texto dictado",
            cursorEnd = 13,
        )

        assertFalse(inserted)
        assertEquals(listOf("refresh"), adapter.events)
        assertEquals(0, adapter.extractCalls)
        assertEquals(0, adapter.setTextCalls)
    }

    @Test
    fun `T5 refresh true pero nodo muta a isSensitive true bloquea sin pegar ni insertar`() {
        val sensitiveAdapterForPaste = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(
                isPassword = true,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            ),
        )

        val pasted = AccessibilityNodeActionPolicy.pasteAtCursorWithRefresh(
            node = sensitiveAdapterForPaste,
            expected = expectedFingerprint,
        )

        assertFalse(pasted)
        assertEquals(listOf("refresh", "extractRawInfo"), sensitiveAdapterForPaste.events)
        assertEquals(0, sensitiveAdapterForPaste.pasteCalls)

        val sensitiveAdapterForInsert = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(
                isPassword = false,
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            ),
        )

        val inserted = AccessibilityNodeActionPolicy.insertTextWithRefresh(
            node = sensitiveAdapterForInsert,
            expected = expectedFingerprint,
            newText = "1234",
            cursorEnd = 4,
        )

        assertFalse(inserted)
        assertEquals(listOf("refresh", "extractRawInfo"), sensitiveAdapterForInsert.events)
        assertEquals(0, sensitiveAdapterForInsert.setTextCalls)
    }

    @Test
    fun `T5 refresh true con nodo valido ejecuta refresh antes de extractRawInfo y luego pega o inserta`() {
        val pasteAdapter = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(),
        )
        assertTrue(
            AccessibilityNodeActionPolicy.pasteAtCursorWithRefresh(
                node = pasteAdapter,
                expected = expectedFingerprint,
            ),
        )
        assertEquals(listOf("refresh", "extractRawInfo", "performPaste"), pasteAdapter.events)

        val insertAdapter = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(),
        )
        assertTrue(
            AccessibilityNodeActionPolicy.insertTextWithRefresh(
                node = insertAdapter,
                expected = expectedFingerprint,
                newText = "Hola mundo",
                cursorEnd = 10,
            ),
        )
        assertEquals(listOf("refresh", "extractRawInfo", "performSetText"), insertAdapter.events)
    }

    @Test
    fun `T1 misma app con distinto windowId boundsKey y viewId permite pegar e insertar tras refresh`() {
        val pasteAdapter = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(
                packageName = "com.whatsapp",
                windowId = 99,
                viewIdResourceName = "com.whatsapp:id/reply_input",
                boundsKey = "0,800,1080,1200",
            ),
        )
        assertTrue(
            AccessibilityNodeActionPolicy.pasteAtCursorWithRefresh(
                node = pasteAdapter,
                expected = expectedFingerprint,
            ),
        )
        assertEquals(listOf("refresh", "extractRawInfo", "performPaste"), pasteAdapter.events)

        val insertAdapter = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(
                packageName = "com.whatsapp",
                windowId = 105,
                viewIdResourceName = null,
                boundsKey = "0,900,1080,1400",
            ),
        )
        assertTrue(
            AccessibilityNodeActionPolicy.insertTextWithRefresh(
                node = insertAdapter,
                expected = expectedFingerprint,
                newText = "Texto en misma app",
                cursorEnd = 18,
            ),
        )
        assertEquals(listOf("refresh", "extractRawInfo", "performSetText"), insertAdapter.events)
    }

    @Test
    fun `T1 cambio de packageName tras refresh bloquea pegar e insertar`() {
        val pasteOtherApp = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(
                packageName = "org.telegram.messenger",
                windowId = 1,
                viewIdResourceName = "org.telegram:id/entry",
            ),
        )
        assertFalse(
            AccessibilityNodeActionPolicy.pasteAtCursorWithRefresh(
                node = pasteOtherApp,
                expected = expectedFingerprint,
            ),
        )
        assertEquals(listOf("refresh", "extractRawInfo"), pasteOtherApp.events)
        assertEquals(0, pasteOtherApp.pasteCalls)

        val insertOtherApp = FakeFocusedNodeAdapter(
            refreshResult = true,
            rawInfo = editableRawInfo(
                packageName = "org.telegram.messenger",
                windowId = 1,
                viewIdResourceName = "org.telegram:id/entry",
            ),
        )
        assertFalse(
            AccessibilityNodeActionPolicy.insertTextWithRefresh(
                node = insertOtherApp,
                expected = expectedFingerprint,
                newText = "No debe insertarse",
                cursorEnd = 18,
            ),
        )
        assertEquals(listOf("refresh", "extractRawInfo"), insertOtherApp.events)
        assertEquals(0, insertOtherApp.setTextCalls)
    }

    private fun editableRawInfo(
        isPassword: Boolean = false,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        packageName: String = "com.whatsapp",
        windowId: Int = 1,
        viewIdResourceName: String? = "com.whatsapp:id/entry",
        boundsKey: String = "0,1500,900,1650",
    ): RawNodeInfo = RawNodeInfo(
        isEditable = true,
        isPassword = isPassword,
        inputType = inputType,
        packageName = packageName,
        windowId = windowId,
        viewIdResourceName = viewIdResourceName,
        className = "android.widget.EditText",
        boundsKey = boundsKey,
        text = "",
        selectionStart = 0,
        selectionEnd = 0,
        isShowingHintText = true,
        supportsPasteAction = true,
    )

    private class FakeFocusedNodeAdapter(
        private val refreshResult: Boolean,
        private val rawInfo: RawNodeInfo,
        private val pasteResult: Boolean = true,
        private val setTextResult: Boolean = true,
    ) : FocusedNodeAdapter {
        val events = mutableListOf<String>()
        var extractCalls = 0
        var pasteCalls = 0
        var setTextCalls = 0

        override fun refresh(): Boolean {
            events.add("refresh")
            return refreshResult
        }

        override fun extractRawInfo(): RawNodeInfo {
            events.add("extractRawInfo")
            extractCalls++
            return rawInfo
        }

        override fun performPaste(): Boolean {
            events.add("performPaste")
            pasteCalls++
            return pasteResult
        }

        override fun performSetText(newText: String, cursorEnd: Int): Boolean {
            events.add("performSetText")
            setTextCalls++
            return setTextResult
        }
    }
}
