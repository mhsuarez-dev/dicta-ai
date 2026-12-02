package dev.dictaai.stt

import dev.dictaai.core.stt.ArchiveExtractOutcome
import dev.dictaai.core.stt.CatalogError
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafeTarBz2ExtractorTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun extraePaqueteLegitimoTipoMoonshineConOpcionalesHasta16EntradasYLimiteExactoDeBytes() {
        val root = "sherpa-onnx-moonshine-base-es-quantized-2026-02-27"
        val encoderBytes = "encoder-data-123456".toByteArray()
        val decoderBytes = "decoder-data-abcdefghij".toByteArray()
        val tokensBytes = "hola\n0\nmundo\n1\n".toByteArray()
        val licenseBytes = "Moonshine AI Community License\n".toByteArray()

        val requiredFiles = mapOf(
            "encoder_model.ort" to encoderBytes.size.toLong(),
            "decoder_model_merged.ort" to decoderBytes.size.toLong(),
            "tokens.txt" to tokensBytes.size.toLong(),
            "LICENSE" to licenseBytes.size.toLong(),
        )
        val totalRequiredBytes = requiredFiles.values.sum()

        // 1 dir raiz + 4 requeridos + 11 opcionales = 16 entradas exactas (inclusivo)
        val entries = buildList {
            add(TarSpecEntry.Dir("$root/"))
            add(TarSpecEntry.File("$root/encoder_model.ort", encoderBytes))
            add(TarSpecEntry.File("$root/decoder_model_merged.ort", decoderBytes))
            add(TarSpecEntry.File("$root/tokens.txt", tokensBytes))
            add(TarSpecEntry.File("$root/LICENSE", licenseBytes))
            repeat(11) { idx ->
                add(TarSpecEntry.File("$root/optional_$idx.md", "nota $idx".toByteArray()))
            }
        }
        assertEquals(16, entries.size)

        val archive = tempDir.newFile("moonshine-valid.tar.bz2")
        writeTarBz2(archive, entries)

        val targetDir = tempDir.newFolder("target-ok")
        val extractor = SafeTarBz2Extractor()

        val outcome = extractor.extractSafe(
            archivePath = archive.absolutePath,
            targetDir = targetDir.absolutePath,
            requiredFiles = requiredFiles,
            maxExtractedBytes = totalRequiredBytes,
            maxEntries = 16,
            isCancelled = { false },
        )

        assertEquals(ArchiveExtractOutcome.Extracted, outcome)
        assertArrayEquals(encoderBytes, File(targetDir, "encoder_model.ort").readBytes())
        assertArrayEquals(decoderBytes, File(targetDir, "decoder_model_merged.ort").readBytes())
        assertArrayEquals(tokensBytes, File(targetDir, "tokens.txt").readBytes())
        assertArrayEquals(licenseBytes, File(targetDir, "LICENSE").readBytes())
        assertFalse(File(targetDir, "optional_0.md").exists())
        assertFalse(File(targetDir, root).exists())
    }

    @Test
    fun rechazaEntradasHostilesTarBombDuplicadosTarVacioTamanosInvalidosYLimpiaTargetDir() {
        val extractor = SafeTarBz2Extractor()
        val req = mapOf("model.ort" to 10L)
        val validBytes = ByteArray(10) { 7 }

        // 1. Path traversal ../escape.txt
        assertUnsafeAndClean(
            extractor = extractor,
            name = "traversal",
            entries = listOf(
                TarSpecEntry.File("pkg/model.ort", validBytes),
                TarSpecEntry.File("../escape.txt", "pwn".toByteArray()),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )
        assertFalse(File(tempDir.root, "escape.txt").exists())

        // 2. Ruta absoluta /etc/passwd
        assertUnsafeAndClean(
            extractor = extractor,
            name = "absolute",
            entries = listOf(
                TarSpecEntry.File("pkg/model.ort", validBytes),
                TarSpecEntry.File("/etc/passwd", "root:x:0:0".toByteArray()),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 3. Symlink
        assertUnsafeAndClean(
            extractor = extractor,
            name = "symlink",
            entries = listOf(
                TarSpecEntry.Link("pkg/model.ort", "/etc/passwd", TarConstants.LF_SYMLINK),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 4. Hardlink
        assertUnsafeAndClean(
            extractor = extractor,
            name = "hardlink",
            entries = listOf(
                TarSpecEntry.Link("pkg/model.ort", "other", TarConstants.LF_LINK),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 5. Excede maxEntries (17 entradas cuando limite es 16)
        val seventeenEntries = buildList {
            add(TarSpecEntry.File("pkg/model.ort", validBytes))
            repeat(16) { idx -> add(TarSpecEntry.File("pkg/extra_$idx.txt", byteArrayOf(1))) }
        }
        assertUnsafeAndClean(
            extractor = extractor,
            name = "too-many-entries",
            entries = seventeenEntries,
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 6. Tar-bomb: excede maxExtractedBytes + 1 bytes reales escritos
        assertUnsafeAndClean(
            extractor = extractor,
            name = "tar-bomb",
            entries = listOf(
                TarSpecEntry.File("pkg/model.ort", validBytes),
                TarSpecEntry.File("pkg/extra.bin", ByteArray(20)),
            ),
            requiredFiles = mapOf("model.ort" to 10L),
            maxExtractedBytes = 9L,
            maxEntries = 16,
        )

        // 7. Entradas duplicadas / colision por aplanado
        assertUnsafeAndClean(
            extractor = extractor,
            name = "duplicate-flat",
            entries = listOf(
                TarSpecEntry.File("pkg/model.ort", validBytes),
                TarSpecEntry.File("pkg/model.ort", validBytes),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 8. Tar vacio (0 archivos regulares)
        assertUnsafeAndClean(
            extractor = extractor,
            name = "empty-tar",
            entries = emptyList(),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 9. Archivo requerido con tamano distinto al esperado
        assertUnsafeAndClean(
            extractor = extractor,
            name = "size-mismatch",
            entries = listOf(
                TarSpecEntry.File("pkg/model.ort", ByteArray(9)),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 10. Cancelacion durante extraccion -> Cancelled y limpia targetDir
        val cancelArchive = tempDir.newFile("cancel.tar.bz2")
        writeTarBz2(cancelArchive, listOf(TarSpecEntry.File("pkg/model.ort", validBytes)))
        val cancelTarget = tempDir.newFolder("target-cancel")
        val cancelled = AtomicBoolean(true)
        val cancelOutcome = extractor.extractSafe(
            archivePath = cancelArchive.absolutePath,
            targetDir = cancelTarget.absolutePath,
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
            isCancelled = { cancelled.get() },
        )
        assertEquals(ArchiveExtractOutcome.Cancelled, cancelOutcome)
        assertTrue(cancelTarget.listFiles().isNullOrEmpty())

        // 11. Entrada directorio traversal ../evil/ junto con pkg/model.ort
        assertUnsafeAndClean(
            extractor = extractor,
            name = "dir-traversal",
            entries = listOf(
                TarSpecEntry.Dir("../evil/"),
                TarSpecEntry.File("pkg/model.ort", validBytes),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )
        assertFalse(File(tempDir.root, "evil").exists())

        // 12. Colision de archivo requerido oculto en subdirectorio: pkg/model.ort + pkg/sub/model.ort
        assertUnsafeAndClean(
            extractor = extractor,
            name = "nested-required-collision",
            entries = listOf(
                TarSpecEntry.File("pkg/model.ort", validBytes),
                TarSpecEntry.File("pkg/sub/model.ort", validBytes),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 13. Bomba en entrada opcional: pkg/extra.bin excede maxOptionalBytes = minOf(maxExtractedBytes, 8 MiB)
        assertUnsafeAndClean(
            extractor = extractor,
            name = "optional-bomb",
            entries = listOf(
                TarSpecEntry.File("pkg/model.ort", validBytes),
                TarSpecEntry.File("pkg/extra.bin", ByteArray(128) { 3 }),
            ),
            requiredFiles = req,
            maxExtractedBytes = 64L,
            maxEntries = 16,
        )

        // 14. Entradas especiales LF_FIFO y LF_CHR
        assertUnsafeAndClean(
            extractor = extractor,
            name = "special-fifo",
            entries = listOf(
                TarSpecEntry.Special("pkg/pipe", TarConstants.LF_FIFO),
                TarSpecEntry.File("pkg/model.ort", validBytes),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )
        assertUnsafeAndClean(
            extractor = extractor,
            name = "special-chr",
            entries = listOf(
                TarSpecEntry.Special("pkg/devnull", TarConstants.LF_CHR),
                TarSpecEntry.File("pkg/model.ort", validBytes),
            ),
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
        )

        // 15. Archivo .tar.bz2 corrupto / truncado -> ARCHIVE_UNSAFE y limpia targetDir
        val validSourceArchive = tempDir.newFile("valid-to-truncate.tar.bz2")
        writeTarBz2(validSourceArchive, listOf(TarSpecEntry.File("pkg/model.ort", validBytes)))
        val fullBytes = validSourceArchive.readBytes()
        val truncatedArchive = tempDir.newFile("truncated.tar.bz2")
        truncatedArchive.writeBytes(fullBytes.copyOf(fullBytes.size / 2))
        val truncatedTarget = tempDir.newFolder("target-truncated")
        val truncatedOutcome = extractor.extractSafe(
            archivePath = truncatedArchive.absolutePath,
            targetDir = truncatedTarget.absolutePath,
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
            isCancelled = { false },
        )
        assertEquals(ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE), truncatedOutcome)
        assertTrue(truncatedTarget.listFiles().isNullOrEmpty())

        val garbageArchive = tempDir.newFile("garbage.tar.bz2")
        garbageArchive.writeBytes("not-a-bzip2-archive-at-all".toByteArray())
        val garbageTarget = tempDir.newFolder("target-garbage")
        val garbageOutcome = extractor.extractSafe(
            archivePath = garbageArchive.absolutePath,
            targetDir = garbageTarget.absolutePath,
            requiredFiles = req,
            maxExtractedBytes = 1024L,
            maxEntries = 16,
            isCancelled = { false },
        )
        assertEquals(ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE), garbageOutcome)
        assertTrue(garbageTarget.listFiles().isNullOrEmpty())
    }

    private fun assertUnsafeAndClean(
        extractor: SafeTarBz2Extractor,
        name: String,
        entries: List<TarSpecEntry>,
        requiredFiles: Map<String, Long>,
        maxExtractedBytes: Long,
        maxEntries: Int,
    ) {
        val archive = tempDir.newFile("$name.tar.bz2")
        writeTarBz2(archive, entries)
        val targetDir = tempDir.newFolder("target-$name")

        val outcome = extractor.extractSafe(
            archivePath = archive.absolutePath,
            targetDir = targetDir.absolutePath,
            requiredFiles = requiredFiles,
            maxExtractedBytes = maxExtractedBytes,
            maxEntries = maxEntries,
            isCancelled = { false },
        )

        assertEquals("Caso $name debio devolver ARCHIVE_UNSAFE", ArchiveExtractOutcome.Failed(CatalogError.ARCHIVE_UNSAFE), outcome)
        assertTrue(
            "Caso $name debio limpiar targetDir",
            targetDir.listFiles().isNullOrEmpty(),
        )
    }

    private sealed interface TarSpecEntry {
        data class Dir(val name: String) : TarSpecEntry
        data class File(val name: String, val content: ByteArray) : TarSpecEntry
        data class Link(val name: String, val linkTarget: String, val linkType: Byte) : TarSpecEntry
        data class Special(val name: String, val entryType: Byte) : TarSpecEntry
    }

    private fun writeTarBz2(dest: File, entries: List<TarSpecEntry>) {
        FileOutputStream(dest).use { fos ->
            BufferedOutputStream(fos).use { bos ->
                BZip2CompressorOutputStream(bos).use { bzos ->
                    TarArchiveOutputStream(bzos).use { tar ->
                        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                        for (spec in entries) {
                            when (spec) {
                                is TarSpecEntry.Dir -> {
                                    val entry = TarArchiveEntry(spec.name, true)
                                    tar.putArchiveEntry(entry)
                                    tar.closeArchiveEntry()
                                }
                                is TarSpecEntry.File -> {
                                    val entry = TarArchiveEntry(spec.name, true)
                                    entry.size = spec.content.size.toLong()
                                    tar.putArchiveEntry(entry)
                                    tar.write(spec.content)
                                    tar.closeArchiveEntry()
                                }
                                is TarSpecEntry.Link -> {
                                    val entry = TarArchiveEntry(spec.name, spec.linkType)
                                    entry.linkName = spec.linkTarget
                                    tar.putArchiveEntry(entry)
                                    tar.closeArchiveEntry()
                                }
                                is TarSpecEntry.Special -> {
                                    val entry = TarArchiveEntry(spec.name, spec.entryType)
                                    tar.putArchiveEntry(entry)
                                    tar.closeArchiveEntry()
                                }
                            }
                        }
                        tar.finish()
                    }
                }
            }
        }
    }
}
