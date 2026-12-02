package dev.dictaai.history

import dev.dictaai.core.model.DictationEntry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileDictationHistoryJsonCodecTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun preservaUnicodeEscapesComillasBarrasSaltosYTabsTrasReiniciar() {
        val filesDir = tempDir.newFolder("files-codec")
        val repo = FileDictationHistoryRepository(filesDir)

        val unicodeEntry = DictationEntry(
            id = "e-unicode",
            finalText = "¡Hola! Mañana es año nuevo: áéíóúüñ",
            engineName = "whisper-tiny",
            languageCode = "es",
            createdAtEpochMs = 4_000L,
            updatedAtEpochMs = 4_000L,
        )
        val quotesAndSlashesEntry = DictationEntry(
            id = "e-quotes-slashes",
            finalText = "Dijo \"hola\" \\ ruta\\archivo",
            engineName = "whisper-tiny",
            languageCode = "es",
            createdAtEpochMs = 3_000L,
            updatedAtEpochMs = 3_000L,
        )
        val whitespaceEscapesEntry = DictationEntry(
            id = "e-whitespace",
            finalText = "Línea 1\nLínea 2\r\n\tTab",
            engineName = "moonshine-base-es",
            languageCode = "es",
            createdAtEpochMs = 2_000L,
            updatedAtEpochMs = 2_000L,
        )
        val emojiEntry = DictationEntry(
            id = "e-emoji",
            finalText = "Dictado 🎙️ OK",
            engineName = "whisper-base",
            languageCode = "es",
            createdAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )

        repo.save(unicodeEntry)
        repo.save(quotesAndSlashesEntry)
        repo.save(whitespaceEscapesEntry)
        repo.save(emojiEntry)

        val reloaded = FileDictationHistoryRepository(filesDir)
        assertEquals(
            listOf(unicodeEntry, quotesAndSlashesEntry, whitespaceEscapesEntry, emojiEntry),
            reloaded.listAll(),
        )
    }

    @Test
    fun noCrasheaAnteArrayConObjetoIncompletoOCorruptoYPermiteGuardarAtomicamente() {
        // Caso 1: array JSON bien formado con objeto válido + objeto sin finalText
        val filesDirMissingField = tempDir.newFolder("files-missing-field")
        val historyDirA = File(filesDirMissingField, "history").apply { mkdirs() }
        File(historyDirA, "dictations.json").writeText(
            """
            [
              {"id":"valid-1","finalText":"Entrada válida","engineName":"whisper-tiny","languageCode":"es","createdAtEpochMs":1000,"updatedAtEpochMs":1000},
              {"id":"incomplete-1","engineName":"whisper-tiny","languageCode":"es","createdAtEpochMs":2000}
            ]
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val repoA = FileDictationHistoryRepository(filesDirMissingField)
        val initialA = repoA.listAll()
        assertEquals(1, initialA.size)
        assertEquals("valid-1", initialA.single().id)

        val savedA = DictationEntry(
            id = "new-a",
            finalText = "Nueva entrada tras objeto incompleto",
            engineName = "whisper-tiny",
            languageCode = "es",
            createdAtEpochMs = 5_000L,
        )
        repoA.save(savedA)

        val leftoverTmpsA = historyDirA.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTmpsA.isEmpty())

        val reloadedA = FileDictationHistoryRepository(filesDirMissingField)
        assertTrue(reloadedA.listAll().contains(savedA))

        // Caso 2: array JSON con objeto válido + objeto mal cerrado/corrupto
        val filesDirMalformed = tempDir.newFolder("files-malformed-object")
        val historyDirB = File(filesDirMalformed, "history").apply { mkdirs() }
        File(historyDirB, "dictations.json").writeText(
            """[{"id":"valid-2","finalText":"Otro texto","engineName":"whisper-tiny","languageCode":"es","createdAtEpochMs":1000,"updatedAtEpochMs":1000},{"id":"corrupt-2","finalText":"sin cerrar""",
            Charsets.UTF_8,
        )

        val repoB = FileDictationHistoryRepository(filesDirMalformed)
        repoB.listAll()

        val savedB = DictationEntry(
            id = "new-b",
            finalText = "Guardado atómico tras array corrupto",
            engineName = "whisper-tiny",
            languageCode = "es",
            createdAtEpochMs = 6_000L,
        )
        repoB.save(savedB)

        val leftoverTmpsB = historyDirB.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTmpsB.isEmpty())

        val reloadedB = FileDictationHistoryRepository(filesDirMalformed)
        assertTrue(reloadedB.listAll().contains(savedB))
    }
}
