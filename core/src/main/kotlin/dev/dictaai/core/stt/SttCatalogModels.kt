package dev.dictaai.core.stt

enum class SttEngineFamily {
    WHISPER,
    MOONSHINE,
}

enum class SttDeliveryFormat {
    DIRECT_FILES,
    TAR_BZ2,
}

enum class DiskModelState {
    NOT_INSTALLED,
    INSTALLED,
    CORRUPTED,
}

enum class CatalogError {
    INSUFFICIENT_STORAGE,
    INVALID_URL,
    TOO_MANY_REDIRECTS,
    HTTP_ERROR,
    NETWORK_ERROR,
    SIZE_MISMATCH,
    CHECKSUM_MISMATCH,
    ARCHIVE_UNSAFE,
    STORAGE_IO_ERROR,
}

data class SttArtifactSpec(
    val relativeName: String,
    val url: String,
    val expectedBytes: Long,
    val sha256Hex: String,
)

data class SttModelSpec(
    val id: String,
    val displayName: String,
    val family: SttEngineFamily,
    val deliveryFormat: SttDeliveryFormat,
    val languages: List<String>,
    val licenseName: String,
    val licenseNotice: String?,
    val artifacts: List<SttArtifactSpec>,
    val requiredFiles: Map<String, Long>,
    val downloadBytes: Long,
    val diskRequiredBytes: Long,
    val maxExtractedBytes: Long = 0L,
    val maxArchiveEntries: Int = 0,
)

data class SttCatalogPolicy(
    val minFreeMarginBytes: Long = 104_857_600L, // 100 MiB
    val maxRedirects: Int = 5,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 30_000,
)

sealed interface ModelInstallStatus {
    data object NotInstalled : ModelInstallStatus
    data class Downloading(
        val bytesDownloaded: Long = 0L,
        val totalBytes: Long = 0L,
    ) : ModelInstallStatus

    data object Verifying : ModelInstallStatus
    data object Installed : ModelInstallStatus
    data object Corrupted : ModelInstallStatus
}

data class SttModelCatalogItem(
    val spec: SttModelSpec,
    val status: ModelInstallStatus,
    val isActive: Boolean,
)

data class SttCatalogSnapshot(
    val models: List<SttModelCatalogItem>,
    val activeModelId: String?,
)

sealed interface DownloadStartResult {
    data class Completed(val modelId: String) : DownloadStartResult
    data object AlreadyInstalled : DownloadStartResult
    data class AlreadyDownloading(val modelId: String) : DownloadStartResult
    data object MeteredConfirmationRequired : DownloadStartResult
    data object ModelNotFound : DownloadStartResult
    data object Cancelled : DownloadStartResult
    data class Failed(val error: CatalogError) : DownloadStartResult
}

sealed interface SelectModelResult {
    data class Selected(val modelId: String) : SelectModelResult
    data object ModelNotFound : SelectModelResult
    data object NotInstalled : SelectModelResult
    data object BusyDownloading : SelectModelResult
    data object ModelCorrupted : SelectModelResult
}

sealed interface DeleteModelResult {
    data class Deleted(val modelId: String) : DeleteModelResult
    data object ModelNotFound : DeleteModelResult
    data object NotInstalled : DeleteModelResult
    data object BlockedWhileDownloading : DeleteModelResult
    data object StorageError : DeleteModelResult
}

sealed interface ArtifactDownloadOutcome {
    data object Verified : ArtifactDownloadOutcome
    data object Cancelled : ArtifactDownloadOutcome
    data class Failed(val error: CatalogError) : ArtifactDownloadOutcome
}

sealed interface ArchiveExtractOutcome {
    data object Extracted : ArchiveExtractOutcome
    data object Cancelled : ArchiveExtractOutcome
    data class Failed(val error: CatalogError) : ArchiveExtractOutcome
}

interface CancellableHandle {
    fun cancel()
}

sealed interface TarEntryClassification {
    data class RequiredFile(val flatName: String) : TarEntryClassification
    data object IgnoredOptionalFile : TarEntryClassification
    data object UnsafePath : TarEntryClassification
}

object SttPathSanitizer {
    private val MODEL_ID_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,63}$")

    fun isValidModelId(modelId: String): Boolean = MODEL_ID_REGEX.matches(modelId)

    fun isSafeTarDirectoryPath(entryName: String): Boolean {
        if (hasForbiddenPathChars(entryName)) return false
        val trimmed = if (entryName.endsWith('/')) entryName.dropLast(1) else entryName
        if (trimmed.isEmpty()) return false
        val segments = trimmed.split('/')
        return segments.none { it.isEmpty() || it == "." || it == ".." }
    }

    fun normalizeTarEntryToFlatRequiredName(
        entryName: String,
        rootPrefix: String?,
        requiredFiles: Set<String>,
    ): TarEntryClassification {
        if (hasForbiddenPathChars(entryName) || entryName.endsWith('/')) {
            return TarEntryClassification.UnsafePath
        }
        val segments = entryName.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return TarEntryClassification.UnsafePath
        }
        val flatCandidate: String? = when {
            !rootPrefix.isNullOrEmpty() -> {
                if (segments.size == 2 && segments[0] == rootPrefix) segments[1] else null
            }
            segments.size == 1 -> segments[0]
            else -> null
        }
        return if (flatCandidate != null && flatCandidate in requiredFiles) {
            TarEntryClassification.RequiredFile(flatCandidate)
        } else {
            TarEntryClassification.IgnoredOptionalFile
        }
    }

    private fun hasForbiddenPathChars(path: String): Boolean {
        if (path.isEmpty() || path.contains('\u0000') || path.contains('\\')) return true
        if (path.startsWith('/') || path.contains("//")) return true
        if (path.length >= 2 && path[0].isLetter() && path[1] == ':') return true
        return false
    }
}

object SttErrorMessages {
    fun formatCatalogError(error: CatalogError): String = when (error) {
        CatalogError.INSUFFICIENT_STORAGE ->
            "Espacio insuficiente en el dispositivo para descargar e instalar este modelo (se requieren al menos 100 MiB libres adicionales)."
        CatalogError.INVALID_URL ->
            "La dirección de descarga no es válida o no cumple con HTTPS estricto."
        CatalogError.TOO_MANY_REDIRECTS ->
            "La descarga superó el límite máximo de redirecciones permitidas."
        CatalogError.HTTP_ERROR ->
            "El servidor devolvió un error HTTP al intentar descargar el modelo."
        CatalogError.NETWORK_ERROR ->
            "Error de red o tiempo de espera agotado durante la descarga."
        CatalogError.SIZE_MISMATCH ->
            "El tamaño del archivo descargado no coincide con el esperado."
        CatalogError.CHECKSUM_MISMATCH ->
            "La verificación criptográfica SHA-256 falló; el archivo fue descartado."
        CatalogError.ARCHIVE_UNSAFE ->
            "El paquete comprimido no superó la validación de seguridad e integridad."
        CatalogError.STORAGE_IO_ERROR ->
            "No se pudo completar la lectura o escritura en el almacenamiento interno."
    }
}
