package dev.dictaai.stt

import dev.dictaai.core.stt.ArchiveExtractOutcome
import dev.dictaai.core.stt.CatalogError
import dev.dictaai.core.stt.SttArchiveExtractor
import dev.dictaai.core.stt.SttPathSanitizer
import dev.dictaai.core.stt.TarEntryClassification
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

class SafeTarBz2Extractor : SttArchiveExtractor {

    override fun extractSafe(
        archivePath: String,
        targetDir: String,
        requiredFiles: Map<String, Long>,
        maxExtractedBytes: Long,
        maxEntries: Int,
        isCancelled: () -> Boolean,
    ): ArchiveExtractOutcome {
        val archiveFile = File(archivePath)
        val target = File(targetDir)
        if (!target.exists() && !target.mkdirs() && !target.isDirectory) {
            return ArchiveExtractOutcome.Failed(CatalogError.STORAGE_IO_ERROR)
        }
        val canonicalTarget = target.canonicalFile

        val outcome = try {
            extractInternal(
                archiveFile = archiveFile,
                canonicalTarget = canonicalTarget,
                requiredFiles = requiredFiles,
                maxExtractedBytes = maxExtractedBytes,
                maxEntries = maxEntries,
                isCancelled = isCancelled,
            )
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            if (
                msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space left", ignoreCase = true) ||
                msg.contains("Not enough space", ignoreCase = true)
            ) {
                ArchiveExtractOutcome.Failed(CatalogError.INSUFFICIENT_STORAGE)
            } else {
                ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
            }
        } catch (_: Throwable) {
            ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
        }

        if (outcome is ArchiveExtractOutcome.Extracted) {
            runCatching { archiveFile.delete() }
        } else {
            cleanDirectoryContents(canonicalTarget)
        }
        return outcome
    }

    private fun extractInternal(
        archiveFile: File,
        canonicalTarget: File,
        requiredFiles: Map<String, Long>,
        maxExtractedBytes: Long,
        maxEntries: Int,
        isCancelled: () -> Boolean,
    ): ArchiveExtractOutcome {
        var entryCount = 0
        var regularFileCount = 0
        var totalBytesWritten = 0L
        var totalOptionalBytesRead = 0L
        val maxOptionalBytes = minOf(maxExtractedBytes, MAX_OPTIONAL_BYTES)
        var inferredRootPrefix: String? = null
        val seenEntries = HashSet<String>()
        val seenRequiredFlat = HashSet<String>()
        val extractedSizes = HashMap<String, Long>()
        val buffer = ByteArray(BUFFER_SIZE)

        FileInputStream(archiveFile).use { fis ->
            BufferedInputStream(fis).use { bis ->
                BZip2CompressorInputStream(bis).use { bzis ->
                    TarArchiveInputStream(bzis).use { tar ->
                        var entry: TarArchiveEntry? = tar.nextEntry
                        while (entry != null) {
                            if (isCancelled()) {
                                return ArchiveExtractOutcome.Cancelled
                            }

                            entryCount++
                            if (entryCount > maxEntries) {
                                return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                            }

                            if (entry.isSymbolicLink ||
                                entry.isLink ||
                                entry.isFIFO ||
                                entry.isCharacterDevice ||
                                entry.isBlockDevice ||
                                entry.isSparse
                            ) {
                                return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                            }
                            if (!entry.isDirectory && !entry.isFile) {
                                return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                            }

                            val entryName = entry.name
                            if (entry.isDirectory) {
                                if (!SttPathSanitizer.isSafeTarDirectoryPath(entryName)) {
                                    return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                }
                                val normalizedDir = entryName.trimEnd('/')
                                if (!seenEntries.add("D:$normalizedDir")) {
                                    return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                }
                                if (inferredRootPrefix == null) {
                                    val dirSegs = normalizedDir.split('/')
                                    if (dirSegs.size == 1) {
                                        inferredRootPrefix = dirSegs[0]
                                    }
                                }
                            } else {
                                regularFileCount++
                                if (!seenEntries.add("F:$entryName")) {
                                    return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                }
                                if (inferredRootPrefix == null) {
                                    val segs = entryName.split('/')
                                    if (segs.size >= 2 && segs[0].isNotEmpty() && segs[0] != "." && segs[0] != "..") {
                                        inferredRootPrefix = segs[0]
                                    }
                                }

                                val classification = SttPathSanitizer.normalizeTarEntryToFlatRequiredName(
                                    entryName = entryName,
                                    rootPrefix = inferredRootPrefix,
                                    requiredFiles = requiredFiles.keys,
                                )
                                when (classification) {
                                    TarEntryClassification.UnsafePath -> {
                                        return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                    }
                                    TarEntryClassification.IgnoredOptionalFile -> {
                                        val lastSeg = entryName.substringAfterLast('/')
                                        if (lastSeg in requiredFiles) {
                                            return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                        }
                                        while (true) {
                                            if (isCancelled()) {
                                                return ArchiveExtractOutcome.Cancelled
                                            }
                                            val read = tar.read(buffer)
                                            if (read == -1) break
                                            if (read > maxOptionalBytes - totalOptionalBytesRead) {
                                                return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                            }
                                            totalOptionalBytesRead += read
                                        }
                                    }
                                    is TarEntryClassification.RequiredFile -> {
                                        val flatName = classification.flatName
                                        if (!seenRequiredFlat.add(flatName)) {
                                            return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                        }

                                        val outFile = File(canonicalTarget, flatName).canonicalFile
                                        if (outFile.parentFile != canonicalTarget) {
                                            return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                        }

                                        var fileBytesWritten = 0L
                                        FileOutputStream(outFile).use { output ->
                                            while (true) {
                                                if (isCancelled()) {
                                                    return ArchiveExtractOutcome.Cancelled
                                                }
                                                val read = tar.read(buffer)
                                                if (read == -1) break
                                                if (totalBytesWritten + read > maxExtractedBytes) {
                                                    return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                                }
                                                output.write(buffer, 0, read)
                                                totalBytesWritten += read
                                                fileBytesWritten += read
                                            }
                                        }

                                        val expectedSize = requiredFiles[flatName]
                                        if (expectedSize == null || fileBytesWritten != expectedSize) {
                                            return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
                                        }
                                        extractedSizes[flatName] = fileBytesWritten
                                    }
                                }
                            }

                            entry = tar.nextEntry
                        }
                    }
                }
            }
        }

        if (isCancelled()) {
            return ArchiveExtractOutcome.Cancelled
        }
        if (regularFileCount == 0) {
            return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
        }
        for ((name, expectedSize) in requiredFiles) {
            if (extractedSizes[name] != expectedSize) {
                return ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE)
            }
        }
        return ArchiveExtractOutcome.Extracted
    }

    private fun cleanDirectoryContents(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            deleteRecursively(child)
        }
    }

    private fun deleteRecursively(file: File) {
        if (file.isDirectory) {
            val children = file.listFiles() ?: emptyArray()
            for (child in children) {
                deleteRecursively(child)
            }
        }
        file.delete()
    }

    private companion object {
        const val BUFFER_SIZE = 8 * 1024
        const val MAX_OPTIONAL_BYTES = 8L * 1024L * 1024L
    }
}
