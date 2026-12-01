package dev.dictaai

import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.InMemoryDictationHistoryRepository
import org.junit.Assert.assertEquals
import org.junit.Test

class AppCoreSmokeTest {

    @Test
    fun appModuleLinksCoreRepositoryContract() {
        val repo = InMemoryDictationHistoryRepository()
        repo.save(
            DictationEntry(
                finalText = "Prueba de enlace app con core",
                engineName = "whisper-tiny-local",
                languageCode = "es",
                createdAtEpochMs = 1_700_000_000_000L,
            ),
        )
        assertEquals(1, repo.listAll().size)
    }
}
