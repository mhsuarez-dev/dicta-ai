package dev.dictaai.core.dictation

import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class TextInsertionCalculatorTest {

    private val defaultFingerprint = TargetFieldFingerprint(
        packageName = "com.whatsapp",
        windowId = 10,
        fieldKey = "com.whatsapp:id/entry",
    )

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("matrixCases")
    fun `T3 matriz de insercion en inicio medio fin reemplazo e isShowingHintText`(
        caseName: String,
        existingText: String?,
        selectionStart: Int,
        selectionEnd: Int,
        isShowingHintText: Boolean,
        dictatedText: String,
        expectedText: String,
        expectedCursor: Int,
    ) {
        val snapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = defaultFingerprint,
            existingText = existingText,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
            isShowingHintText = isShowingHintText,
        )

        val plan = TextInsertionCalculator.calculate(snapshot, dictatedText)

        val direct = assertInstanceOf(TextInsertionPlan.DirectInsert::class.java, plan)
        assertEquals(expectedText, direct.fullText, "Texto incorrecto en caso: $caseName")
        assertEquals(expectedCursor, direct.cursorPosition, "Cursor incorrecto en caso: $caseName")
    }

    @Test
    fun `T3 ignora hint aunque existingText contenga texto largo y selectionStart sea positivo`() {
        val snapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = defaultFingerprint,
            existingText = "Escribe un mensaje aquí...",
            selectionStart = 10,
            selectionEnd = 15,
            isShowingHintText = true,
        )

        val plan = TextInsertionCalculator.calculate(snapshot, "Buenos días")

        assertEquals(
            TextInsertionPlan.DirectInsert(
                fullText = "Buenos días",
                cursorPosition = 11,
            ),
            plan,
        )
    }

    @Test
    fun `T3 selectionStart negativo con texto previo real exige FallbackRequired para no sobrescribir`() {
        val snapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = defaultFingerprint,
            existingText = "Texto previo importante",
            selectionStart = -1,
            selectionEnd = -1,
            isShowingHintText = false,
        )

        val plan = TextInsertionCalculator.calculate(snapshot, "dictado")

        val fallback = assertInstanceOf(TextInsertionPlan.FallbackRequired::class.java, plan)
        assertTrue(fallback.reason.isNotBlank())
    }

    @Test
    fun `T3 empty string con selectionStart negativo permite DirectInsert`() {
        val snapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = defaultFingerprint,
            existingText = "",
            selectionStart = -1,
            selectionEnd = -1,
            isShowingHintText = false,
        )

        val plan = TextInsertionCalculator.calculate(snapshot, "Hola")

        assertEquals(TextInsertionPlan.DirectInsert(fullText = "Hola", cursorPosition = 4), plan)
    }

    @Test
    fun `T3 normaliza rangos invertidos y acota indices fuera de limite sin lanzar excepciones`() {
        // Rango invertido [8, 3] sobre "Hola mundo" -> reemplaza [3, 8) ("a mun")
        val invertedSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = defaultFingerprint,
            existingText = "Hola mundo",
            selectionStart = 8,
            selectionEnd = 3,
            isShowingHintText = false,
        )
        val invertedPlan = TextInsertionCalculator.calculate(invertedSnapshot, "XYZ")
        assertEquals(
            TextInsertionPlan.DirectInsert(
                fullText = "HolXYZdo",
                cursorPosition = 6,
            ),
            invertedPlan,
        )

        // Rango fuera de límite superior [999, 1050] sobre "Hola" -> acota al final (4)
        val overflowSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = defaultFingerprint,
            existingText = "Hola",
            selectionStart = 999,
            selectionEnd = 1050,
            isShowingHintText = false,
        )
        val overflowPlan = TextInsertionCalculator.calculate(overflowSnapshot, "!")
        assertEquals(
            TextInsertionPlan.DirectInsert(
                fullText = "Hola!",
                cursorPosition = 5,
            ),
            overflowPlan,
        )

        // selectionStart válido con selectionEnd negativo -> no falla y produce rango válido
        val mixedNegativeSnapshot = TargetFieldSnapshot(
            isEditable = true,
            isSensitive = false,
            fingerprint = defaultFingerprint,
            existingText = "Hola",
            selectionStart = 2,
            selectionEnd = -5,
            isShowingHintText = false,
        )
        val mixedPlan = TextInsertionCalculator.calculate(mixedNegativeSnapshot, "X")
        val mixedDirect = assertInstanceOf(TextInsertionPlan.DirectInsert::class.java, mixedPlan)
        assertTrue(mixedDirect.fullText.contains("X"))
        assertTrue(mixedDirect.cursorPosition in 0..mixedDirect.fullText.length)
    }

    @Test
    fun `T3 propiedades Unicode surrogates tildes y combinacion de rangos arbitrarios`() {
        val unicodeCorpus = listOf(
            "Hola 👋 mundo 🌍",
            "🚀✨🎉",
            "Café con ñ y ü",
            "e\u0301l",
            "日本語テスト",
            "A👨‍👩‍👧‍👦B",
        )
        val dictatedSamples = listOf(
            " dictado ",
            "🔥",
            "acción",
            "测试",
        )

        for (existing in unicodeCorpus) {
            for (dictated in dictatedSamples) {
                val candidateIndices = listOf(-1, 0, 1, existing.length / 2, existing.length, existing.length + 50)
                for (start in candidateIndices) {
                    for (end in candidateIndices) {
                        val snapshot = TargetFieldSnapshot(
                            isEditable = true,
                            isSensitive = false,
                            fingerprint = defaultFingerprint,
                            existingText = existing,
                            selectionStart = start,
                            selectionEnd = end,
                            isShowingHintText = false,
                        )

                        val plan = TextInsertionCalculator.calculate(snapshot, dictated)

                        if (start < 0 && existing.isNotEmpty()) {
                            assertInstanceOf(TextInsertionPlan.FallbackRequired::class.java, plan)
                        } else {
                            val direct = assertInstanceOf(TextInsertionPlan.DirectInsert::class.java, plan)
                            assertTrue(
                                direct.fullText.contains(dictated),
                                "fullText debe contener el texto dictado",
                            )
                            assertTrue(
                                direct.cursorPosition in 0..direct.fullText.length,
                                "cursorPosition=${direct.cursorPosition} fuera de 0..${direct.fullText.length}",
                            )
                            if (start in 0..existing.length && start == end) {
                                assertEquals(existing.length + dictated.length, direct.fullText.length)
                                assertEquals(start + dictated.length, direct.cursorPosition)
                                assertEquals(
                                    existing.substring(0, start) + dictated + existing.substring(start),
                                    direct.fullText,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        @JvmStatic
        fun matrixCases(): Stream<Arguments> = Stream.of(
            Arguments.of("campo null con cursor 0", null, 0, 0, false, "Hola mundo", "Hola mundo", 10),
            Arguments.of("campo vacío con cursor -1", "", -1, -1, false, "Hola", "Hola", 4),
            Arguments.of("inserción al inicio", "mundo", 0, 0, false, "Hola ", "Hola mundo", 5),
            Arguments.of("inserción en medio", "Hola mundo", 5, 5, false, "gran ", "Hola gran mundo", 10),
            Arguments.of("inserción al final", "Hola", 4, 4, false, " mundo", "Hola mundo", 10),
            Arguments.of("reemplazo de selección", "Hola mundo", 5, 10, false, "Dicta", "Hola Dicta", 10),
            Arguments.of("hint con selección -1", "Escribe...", -1, -1, true, "Nuevo texto", "Nuevo texto", 11),
            Arguments.of("hint con selección rango", "Escribe...", 0, 5, true, "Nuevo", "Nuevo", 5),
            Arguments.of("hint con cursor al medio", "Escribe...", 3, 3, true, "Listo", "Listo", 5),
        )
    }
}
