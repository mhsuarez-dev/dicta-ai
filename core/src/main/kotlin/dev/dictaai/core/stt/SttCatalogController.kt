package dev.dictaai.core.stt

import java.io.File
import java.io.IOException

class SttCatalogController(
    private val storage: SttModelStorage,
    private val downloader: SttArtifactDownloader,
    private val extractor: SttArchiveExtractor,
    private val policy: SttCatalogPolicy = SttCatalogPolicy(),
    private val models: List<SttModelSpec> = EmbeddedSttManifest.models,
) {
    private enum class DownloadStage {
        NONE,
        DOWNLOADING,
        VERIFYING,
    }

    private val lock = Any()
    private var activeDownloadModelId: String? = null
    private var activeDownloadStage: DownloadStage = DownloadStage.NONE
    private var bytesDownloaded: Long = 0L
    private var totalDownloadBytes: Long = 0L
    private var cancelRequested: Boolean = false
    private var currentCancelHandle: CancellableHandle? = null

    fun snapshot(): SttCatalogSnapshot = synchronized(lock) {
        buildSnapshotLocked(sanitizeActiveOnDisk = false)
    }

    fun refreshIntegrity(): SttCatalogSnapshot = synchronized(lock) {
        if (activeDownloadModelId == null) {
            runCatching { storage.purgeStaging() }
        }
        buildSnapshotLocked(sanitizeActiveOnDisk = true)
    }

    fun startDownload(
        modelId: String,
        onMeteredNetwork: Boolean,
        meteredConfirmed: Boolean,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): DownloadStartResult {
        val spec = synchronized(lock) {
            val found = findSpec(modelId) ?: return DownloadStartResult.ModelNotFound
            val currentDownloading = activeDownloadModelId
            if (currentDownloading != null) {
                return DownloadStartResult.AlreadyDownloading(currentDownloading)
            }
            if (storage.inspectModel(found) == DiskModelState.INSTALLED) {
                return DownloadStartResult.AlreadyInstalled
            }
            if (onMeteredNetwork && !meteredConfirmed) {
                return DownloadStartResult.MeteredConfirmationRequired
            }
            val requiredSpace = found.diskRequiredBytes + policy.minFreeMarginBytes
            if (storage.availableBytes() < requiredSpace) {
                return DownloadStartResult.Failed(CatalogError.INSUFFICIENT_STORAGE)
            }

            activeDownloadModelId = found.id
            activeDownloadStage = DownloadStage.DOWNLOADING
            bytesDownloaded = 0L
            totalDownloadBytes = found.downloadBytes
            cancelRequested = false
            currentCancelHandle = null
            found
        }

        var succeeded = false
        try {
            val stagingDirPath = try {
                storage.prepareStagingDir(spec.id)
            } catch (e: IOException) {
                return DownloadStartResult.Failed(mapIoException(e))
            } catch (_: Throwable) {
                return DownloadStartResult.Failed(CatalogError.STORAGE_IO_ERROR)
            }

            var completedBytes = 0L
            for (artifact in spec.artifacts) {
                if (isCancelRequested()) {
                    return DownloadStartResult.Cancelled
                }

                val destinationPath = File(stagingDirPath, artifact.relativeName).path
                val outcome = try {
                    downloader.downloadVerified(
                        artifact = artifact,
                        destinationPath = destinationPath,
                        maxRedirects = policy.maxRedirects,
                        isCancelled = { isCancelRequested() },
                        onRegisterCancel = { handle ->
                            val cancelImmediately = synchronized(lock) {
                                currentCancelHandle = handle
                                cancelRequested
                            }
                            if (cancelImmediately) {
                                runCatching { handle.cancel() }
                            }
                        },
                        onBytesRead = { readForArtifact ->
                            val totalRead = completedBytes + readForArtifact
                            synchronized(lock) {
                                bytesDownloaded = totalRead
                            }
                            onProgress?.invoke(totalRead, spec.downloadBytes)
                        },
                    )
                } catch (e: IOException) {
                    ArtifactDownloadOutcome.Failed(mapIoException(e))
                } catch (_: Throwable) {
                    ArtifactDownloadOutcome.Failed(CatalogError.NETWORK_ERROR)
                } finally {
                    synchronized(lock) {
                        currentCancelHandle = null
                    }
                }

                when (outcome) {
                    ArtifactDownloadOutcome.Verified -> {
                        completedBytes += artifact.expectedBytes
                    }
                    ArtifactDownloadOutcome.Cancelled -> return DownloadStartResult.Cancelled
                    is ArtifactDownloadOutcome.Failed -> return DownloadStartResult.Failed(outcome.error)
                }
            }

            if (isCancelRequested()) {
                return DownloadStartResult.Cancelled
            }

            if (spec.deliveryFormat == SttDeliveryFormat.TAR_BZ2) {
                synchronized(lock) {
                    if (cancelRequested) {
                        return DownloadStartResult.Cancelled
                    }
                    activeDownloadStage = DownloadStage.VERIFYING
                }

                val archivePath = File(stagingDirPath, spec.artifacts.single().relativeName).path
                val extractOutcome = try {
                    extractor.extractSafe(
                        archivePath = archivePath,
                        targetDir = stagingDirPath,
                        requiredFiles = spec.requiredFiles,
                        maxExtractedBytes = spec.maxExtractedBytes,
                        maxEntries = spec.maxArchiveEntries,
                        isCancelled = { isCancelRequested() },
                    )
                } catch (e: IOException) {
                    ArchiveExtractOutcome.Failed(mapIoException(e))
                } catch (_: Throwable) {
                    ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                }

                when (extractOutcome) {
                    ArchiveExtractOutcome.Extracted -> Unit
                    ArchiveExtractOutcome.Cancelled -> return DownloadStartResult.Cancelled
                    is ArchiveExtractOutcome.Failed -> return DownloadStartResult.Failed(extractOutcome.error)
                }
            }

            if (isCancelRequested()) {
                return DownloadStartResult.Cancelled
            }

            val committed = try {
                storage.commitStaged(spec)
            } catch (e: IOException) {
                return DownloadStartResult.Failed(mapIoException(e))
            } catch (_: Throwable) {
                return DownloadStartResult.Failed(CatalogError.STORAGE_IO_ERROR)
            }

            if (!committed) {
                return DownloadStartResult.Failed(CatalogError.STORAGE_IO_ERROR)
            }

            succeeded = true
            return DownloadStartResult.Completed(spec.id)
        } finally {
            if (!succeeded) {
                runCatching { storage.deleteStaging(spec.id) }
            }
            synchronized(lock) {
                if (activeDownloadModelId == spec.id) {
                    activeDownloadModelId = null
                    activeDownloadStage = DownloadStage.NONE
                    bytesDownloaded = 0L
                    totalDownloadBytes = 0L
                    cancelRequested = false
                    currentCancelHandle = null
                }
            }
        }
    }

    fun cancelDownload(): Boolean {
        val handle = synchronized(lock) {
            if (activeDownloadModelId == null) return false
            cancelRequested = true
            currentCancelHandle
        }
        runCatching { handle?.cancel() }
        return true
    }

    fun selectActiveModel(modelId: String): SelectModelResult = synchronized(lock) {
        val spec = findSpec(modelId) ?: return SelectModelResult.ModelNotFound
        if (activeDownloadModelId == spec.id) {
            return SelectModelResult.BusyDownloading
        }
        when (storage.inspectModel(spec)) {
            DiskModelState.NOT_INSTALLED -> SelectModelResult.NotInstalled
            DiskModelState.CORRUPTED -> {
                if (readNormalizedActiveId() == spec.id) {
                    runCatching { storage.writeActiveModelId(null) }
                }
                SelectModelResult.ModelCorrupted
            }
            DiskModelState.INSTALLED -> {
                storage.writeActiveModelId(spec.id)
                SelectModelResult.Selected(spec.id)
            }
        }
    }

    fun deleteModel(modelId: String): DeleteModelResult = synchronized(lock) {
        val spec = findSpec(modelId) ?: return DeleteModelResult.ModelNotFound
        if (activeDownloadModelId == spec.id) {
            return DeleteModelResult.BlockedWhileDownloading
        }
        if (storage.inspectModel(spec) == DiskModelState.NOT_INSTALLED) {
            return DeleteModelResult.NotInstalled
        }
        val deleted = try {
            storage.deleteModel(spec.id)
        } catch (_: Throwable) {
            return DeleteModelResult.StorageError
        }
        if (!deleted) {
            return DeleteModelResult.StorageError
        }
        if (readNormalizedActiveId() == spec.id) {
            runCatching { storage.writeActiveModelId(null) }
        }
        DeleteModelResult.Deleted(spec.id)
    }

    private fun buildSnapshotLocked(sanitizeActiveOnDisk: Boolean): SttCatalogSnapshot {
        val rawActiveId = readNormalizedActiveId()
        val statuses = models.associate { spec ->
            val status = if (spec.id == activeDownloadModelId) {
                if (activeDownloadStage == DownloadStage.VERIFYING) {
                    ModelInstallStatus.Verifying
                } else {
                    ModelInstallStatus.Downloading(bytesDownloaded, totalDownloadBytes)
                }
            } else {
                when (storage.inspectModel(spec)) {
                    DiskModelState.INSTALLED -> ModelInstallStatus.Installed
                    DiskModelState.CORRUPTED -> ModelInstallStatus.Corrupted
                    DiskModelState.NOT_INSTALLED -> ModelInstallStatus.NotInstalled
                }
            }
            spec.id to status
        }

        val validActiveId = rawActiveId?.takeIf { candidate ->
            SttPathSanitizer.isValidModelId(candidate) &&
                statuses[candidate] == ModelInstallStatus.Installed
        }

        if (sanitizeActiveOnDisk && rawActiveId != null && validActiveId == null) {
            if (activeDownloadModelId != rawActiveId) {
                runCatching { storage.writeActiveModelId(null) }
            }
        }

        val items = models.map { spec ->
            val status = statuses.getValue(spec.id)
            SttModelCatalogItem(
                spec = spec,
                status = status,
                isActive = validActiveId == spec.id && status == ModelInstallStatus.Installed,
            )
        }
        return SttCatalogSnapshot(
            models = items,
            activeModelId = validActiveId,
        )
    }

    private fun findSpec(modelId: String): SttModelSpec? {
        if (!SttPathSanitizer.isValidModelId(modelId)) return null
        return models.firstOrNull { it.id == modelId }
    }

    private fun readNormalizedActiveId(): String? =
        storage.readActiveModelId()?.trim()?.takeIf { it.isNotEmpty() }

    private fun isCancelRequested(): Boolean = synchronized(lock) { cancelRequested }

    private fun mapIoException(e: IOException): CatalogError {
        val msg = e.message.orEmpty()
        return if (
            msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space left", ignoreCase = true) ||
            msg.contains("Not enough space", ignoreCase = true)
        ) {
            CatalogError.INSUFFICIENT_STORAGE
        } else {
            CatalogError.STORAGE_IO_ERROR
        }
    }
}
