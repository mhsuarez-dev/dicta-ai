package dev.dictaai.core.repository

import dev.dictaai.core.model.DictationEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DictationHistoryRepositoryTest {

    @Test
    fun `guarda lista ordenada por fecha descendente y permite borrar por id o limpiar todo`() {
        val repository = InMemoryDictationHistoryRepository()
        val older = DictationEntry(
            finalText = "Primer dictado de prueba",
            engineName = "whisper-base-local",
            languageCode = "es",
            createdAtEpochMs = 1_000L,
        )
        val newer = DictationEntry(
            finalText = "Segundo dictado más reciente",
            engineName = "whisper-base-local",
            languageCode = "es",
            createdAtEpochMs = 2_000L,
        )

        repository.save(older)
        repository.save(newer)

        assertEquals(listOf(newer, older), repository.listAll())
        assertTrue(repository.deleteById(older.id))
        assertFalse(repository.deleteById(older.id))
        assertEquals(listOf(newer), repository.listAll())

        repository.clearAll()
        assertTrue(repository.listAll().isEmpty())
    }
}
