package dev.dictaai.accessibility

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.runners.Enclosed
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Enclosed::class)
class NodeFieldInspectorTest {

    @RunWith(Parameterized::class)
    class InputTypeMatrixTest(
        private val label: String,
        private val inputType: Int,
        private val isPasswordFlag: Boolean,
        private val expectedSensitive: Boolean,
    ) {
        @Test
        fun `T2 matriz inputType e isPassword detecta sensibilidad con precision de mascara`() {
            val actual = NodeFieldInspector.isSensitiveInputType(inputType, isPasswordFlag)
            assertEquals(
                "Sensibilidad incorrecta para [$label] (inputType=0x${inputType.toString(16)}, isPassword=$isPasswordFlag)",
                expectedSensitive,
                actual,
            )

            val snapshot = NodeFieldInspector.inspect(
                RawNodeInfo(
                    isEditable = true,
                    isPassword = isPasswordFlag,
                    inputType = inputType,
                    packageName = "com.example.app",
                    windowId = 1,
                    viewIdResourceName = "com.example.app:id/field",
                    className = "android.widget.EditText",
                    boundsKey = "0,0,500,100",
                    text = "secreto123",
                    selectionStart = 10,
                    selectionEnd = 10,
                    isShowingHintText = false,
                ),
            )
            assertNotNull(snapshot)
            assertEquals(expectedSensitive, snapshot!!.isSensitive)
            if (expectedSensitive) {
                assertNull(
                    "Campo sensible nunca debe exponer existingText en el snapshot",
                    snapshot.existingText,
                )
            }
        }

        companion object {
            @JvmStatic
            @Parameterized.Parameters(name = "{0} -> sensitive={3}")
            fun cases(): Collection<Array<Any>> = listOf(
                // Sensibles (deben bloquearse)
                arrayOf(
                    "TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    false,
                    true,
                ),
                arrayOf(
                    "TYPE_TEXT_FLAG_NO_SUGGESTIONS | TYPE_TEXT_VARIATION_PASSWORD",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    false,
                    true,
                ),
                arrayOf(
                    "TYPE_TEXT_FLAG_NO_SUGGESTIONS | TYPE_TEXT_VARIATION_PASSWORD sin clase explícita",
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    false,
                    true,
                ),
                arrayOf(
                    "TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                    false,
                    true,
                ),
                arrayOf(
                    "TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_WEB_PASSWORD",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                    false,
                    true,
                ),
                arrayOf(
                    "TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD",
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                    false,
                    true,
                ),
                arrayOf(
                    "isPassword=true con inputType=0",
                    0,
                    true,
                    true,
                ),
                arrayOf(
                    "isPassword=true con TYPE_TEXT_VARIATION_NORMAL",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL,
                    true,
                    true,
                ),
                // No sensibles (deben permitirse)
                arrayOf(
                    "inputType=0 sin flag password",
                    0,
                    false,
                    false,
                ),
                arrayOf(
                    "TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_NORMAL",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL,
                    false,
                    false,
                ),
                arrayOf(
                    "TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_EMAIL_ADDRESS",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                    false,
                    false,
                ),
                arrayOf(
                    "TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_URI (mismo bit de variacion 0x10 que PIN)",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                    false,
                    false,
                ),
                arrayOf(
                    "TYPE_CLASS_TEXT | TYPE_TEXT_FLAG_NO_SUGGESTIONS",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    false,
                    false,
                ),
                arrayOf(
                    "TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_NORMAL",
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_NORMAL,
                    false,
                    false,
                ),
                arrayOf(
                    "TYPE_CLASS_PHONE",
                    InputType.TYPE_CLASS_PHONE,
                    false,
                    false,
                ),
            )
        }
    }

    class FocusAndFingerprintBehaviorTest {

        @Test
        fun `T2 nodo null devuelve null y nodo no editable marca isEditable false`() {
            assertNull(NodeFieldInspector.inspect(null))

            val nonEditableSnapshot = NodeFieldInspector.inspect(
                RawNodeInfo(
                    isEditable = false,
                    isPassword = false,
                    inputType = InputType.TYPE_CLASS_TEXT,
                    packageName = "com.whatsapp",
                    windowId = 5,
                    viewIdResourceName = "com.whatsapp:id/title",
                    className = "android.widget.TextView",
                    boundsKey = "0,0,1080,100",
                    text = "Chat",
                    selectionStart = -1,
                    selectionEnd = -1,
                    isShowingHintText = false,
                ),
            )
            assertTrue(nonEditableSnapshot == null || !nonEditableSnapshot.isEditable)
        }

        @Test
        fun `T2 huella sin viewIdResourceName usa className y boundsKey para distinguir campos`() {
            val fieldA = NodeFieldInspector.inspect(
                RawNodeInfo(
                    isEditable = true,
                    isPassword = false,
                    inputType = InputType.TYPE_CLASS_TEXT,
                    packageName = "com.example.chat",
                    windowId = 12,
                    viewIdResourceName = null,
                    className = "android.widget.EditText",
                    boundsKey = "0,100,1080,220",
                    text = "Hola",
                    selectionStart = 4,
                    selectionEnd = 4,
                    isShowingHintText = false,
                ),
            )
            val fieldB = NodeFieldInspector.inspect(
                RawNodeInfo(
                    isEditable = true,
                    isPassword = false,
                    inputType = InputType.TYPE_CLASS_TEXT,
                    packageName = "com.example.chat",
                    windowId = 12,
                    viewIdResourceName = null,
                    className = "android.widget.EditText",
                    boundsKey = "0,300,1080,420",
                    text = "Adiós",
                    selectionStart = 5,
                    selectionEnd = 5,
                    isShowingHintText = false,
                ),
            )

            assertNotNull(fieldA)
            assertNotNull(fieldB)
            assertNotNull(fieldA!!.fingerprint)
            assertNotNull(fieldB!!.fingerprint)
            assertEquals("com.example.chat", fieldA.fingerprint!!.packageName)
            assertEquals(12, fieldA.fingerprint!!.windowId)
            assertNotEquals(fieldA.fingerprint, fieldB.fingerprint)
            assertFalse(fieldA.isSensitive)
            assertEquals("Hola", fieldA.existingText)
        }
    }
}
