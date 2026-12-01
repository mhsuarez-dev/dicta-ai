package dev.dictaai.core.repository

import dev.dictaai.core.model.DictationEntry

/**
 * Contrato desacoplado de historial local (Local-First) sin dependencias de plataforma.
 */
interface DictationHistoryRepository {
    fun save(entry: DictationEntry): DictationEntry
    fun listAll(): List<DictationEntry>
    fun deleteById(id: String): Boolean
    fun clearAll()
}

/**
 * Implementación mínima en memoria para pruebas unitarias y arranque del esqueleto.
 */
class InMemoryDictationHistoryRepository : DictationHistoryRepository {
    private val entries = LinkedHashMap<String, DictationEntry>()

    override fun save(entry: DictationEntry): DictationEntry {
        entries[entry.id] = entry
        return entry
    }

    override fun listAll(): List<DictationEntry> =
        entries.values.sortedByDescending { it.createdAtEpochMs }

    override fun deleteById(id: String): Boolean = entries.remove(id) != null

    override fun clearAll() {
        entries.clear()
    }
}
