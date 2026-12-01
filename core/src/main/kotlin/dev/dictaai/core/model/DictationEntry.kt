package dev.dictaai.core.model

import java.util.UUID

/**
 * Entrada de historial Local-First.
 * Guarda únicamente el texto final (transcrito local o pulido) con UUID y marcas de tiempo
 * para permitir futura sincronización multi-dispositivo sin romper compatibilidad.
 */
data class DictationEntry(
    val id: String = UUID.randomUUID().toString(),
    val finalText: String,
    val engineName: String,
    val languageCode: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long = createdAtEpochMs,
) {
    init {
        require(id.isNotBlank()) { "id must not be blank" }
        require(finalText.isNotBlank()) { "finalText must not be blank" }
        require(engineName.isNotBlank()) { "engineName must not be blank" }
        require(languageCode.isNotBlank()) { "languageCode must not be blank" }
        require(updatedAtEpochMs >= createdAtEpochMs) { "updatedAtEpochMs must be >= createdAtEpochMs" }
    }
}
