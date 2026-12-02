package dev.dictaai.core.stt

interface SttModelStorage {
    fun availableBytes(): Long
    fun inspectModel(spec: SttModelSpec): DiskModelState
    fun prepareStagingDir(modelId: String): String
    fun commitStaged(spec: SttModelSpec): Boolean
    fun deleteStaging(modelId: String): Boolean
    fun purgeStaging(): Int
    fun deleteModel(modelId: String): Boolean
    fun readActiveModelId(): String?
    fun writeActiveModelId(modelId: String?)
}

interface SttArtifactDownloader {
    fun downloadVerified(
        artifact: SttArtifactSpec,
        destinationPath: String,
        maxRedirects: Int = 5,
        isCancelled: () -> Boolean,
        onRegisterCancel: (CancellableHandle) -> Unit = {},
        onBytesRead: (Long) -> Unit = {},
    ): ArtifactDownloadOutcome
}

interface SttArchiveExtractor {
    fun extractSafe(
        archivePath: String,
        targetDir: String,
        requiredFiles: Map<String, Long>,
        maxExtractedBytes: Long,
        maxEntries: Int,
        isCancelled: () -> Boolean,
    ): ArchiveExtractOutcome
}
