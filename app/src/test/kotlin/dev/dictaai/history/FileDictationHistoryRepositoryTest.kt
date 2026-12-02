package dev.dictaai.history

import dev.dictaai.core.model.DictationEntry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileDictationHistoryRepositoryTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun guardaMultiplesEntradasEnOrdenDescendenteRecargaDeleteByIdYClearAll() {
        val filesDir = tempDir.newFolder("files")
        val repo = FileDictationHistoryRepository(filesDir)

        val e1 = DictationEntry(
            id = "entry-1",
            finalText = "Primer dictado",
            engineName = "whisper-tiny",
            languageCode = "es",
            createdAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )
        val e2 = DictationEntry(
            id = "entry-2",
            finalText = "Tercer dictado cronologico",
            engineName = "whisper-base",
            languageCode = "en",
            createdAtEpochMs = 3_000L,
            updatedAtEpochMs = 3_500L,
        )
        val e3 = DictationEntry(
            id = "entry-3",
            finalText = "Segundo dictado cronologico",
            engineName = "moonshine-base-es",
            languageCode = "es",
            createdAtEpochMs = 2_000L,
            updatedAtEpochMs = 2_000L,
        )

        repo.save(e1)
        repo.save(e2)
        repo.save(e3)

        val historyFile = File(filesDir, "history/dictations.json")
        assertTrue(historyFile.exists())
        assertTrue(historyFile.isFile)

        // Recargar desde nueva instancia y validar orden descendente por createdAtEpochMs
        val reloaded = FileDictationHistoryRepository(filesDir)
        assertEquals(listOf(e2, e3, e1), reloaded.listAll())

        // deleteById
        assertTrue(reloaded.deleteById("entry-3"))
        assertFalse(reloaded.deleteById("no-existe"))

        val afterDelete = FileDictationHistoryRepository(filesDir)
        assertEquals(listOf(e2, e1), afterDelete.listAll())

        // clearAll
        afterDelete.clearAll()
        assertTrue(afterDelete.listAll().isEmpty())

        val afterClear = FileDictationHistoryRepository(filesDir)
        assertTrue(afterClear.listAll().isEmpty())
    }

    @Test
    fun recuperaSinCrashAnteJsonCorruptoYGuardaAtomicamente() {
        val filesDir = tempDir.newFolder("files")
        val historyDir = File(filesDir, "history").apply { mkdirs() }
        val historyFile = File(historyDir, "dictations.json")
        historyFile.writeText("{corrupt", Charsets.UTF_8)

        val repo = FileDictationHistoryRepository(filesDir)
        assertTrue(repo.listAll().isEmpty())

        val recoveredEntry = DictationEntry(
            id = "entry-recovered",
            finalText = "Texto tras recuperacion",
            engineName = "whisper-tiny",
            languageCode = "es",
            createdAtEpochMs = 5_000L,
        )
        repo.save(recoveredEntry)

        // No debe quedar archivo temporal suelto tras guardado atomico
        val leftoverTmps = historyDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTmps.isEmpty())

        val reloaded = FileDictationHistoryRepository(filesDir)
        assertEquals(listOf(recoveredEntry), reloaded.listAll())
    }
}
