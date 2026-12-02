package dev.dictaai.audio

import dev.dictaai.core.audio.AudioFormatSpec
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileEphemeralAudioStoreTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun creaArchivoEnSubcarpetaEphemeralAudioReportaEspacioYBorraEnDisco() {
        val cacheDir = tempDir.newFolder("cache")
        val store = FileEphemeralAudioStore(cacheDir)

        val handle = store.create()
        val createdFile = File(handle.absolutePath)
        val expectedDir = File(cacheDir, "ephemeral_audio").canonicalFile

        assertTrue(createdFile.exists())
        assertTrue(createdFile.isFile)
        assertEquals(expectedDir, createdFile.parentFile?.canonicalFile)
        assertEquals("${handle.audioId}.pcm", createdFile.name)
        assertEquals(AudioFormatSpec(), handle.format)
        assertTrue(store.availableBytes() > 0L)

        val resolved = store.resolve(handle.audioId)
        assertEquals(handle.audioId, resolved.audioId)
        assertEquals(createdFile.canonicalPath, File(resolved.absolutePath).canonicalPath)

        assertTrue(store.delete(handle.audioId))
        assertFalse(createdFile.exists())
        assertFalse(store.delete(handle.audioId))
    }

    @Test
    fun rechazaAudioIdConPathTraversalOCaracteresInvalidosSinTocarArchivosExternos() {
        val cacheDir = tempDir.newFolder("cache")
        val store = FileEphemeralAudioStore(cacheDir)
        val externalFile = File(cacheDir, "secreto.pcm").apply {
            writeText("datos sensibles")
        }

        val invalidIds = listOf("../secreto.pcm", "../../x", "sub/a.pcm", "", ".")
        for (invalidId in invalidIds) {
            assertThrows(IllegalArgumentException::class.java) {
                store.resolve(invalidId)
            }
            assertThrows(IllegalArgumentException::class.java) {
                store.delete(invalidId)
            }
        }

        assertTrue(externalFile.exists())
        assertEquals("datos sensibles", externalFile.readText())
    }

    @Test
    fun purgeOrphansEliminaResiduosEnEphemeralAudioSinTocarCacheDirHermano() {
        val cacheDir = tempDir.newFolder("cache")
        val store = FileEphemeralAudioStore(cacheDir)
        val ephemeralDir = File(cacheDir, "ephemeral_audio").apply { mkdirs() }
        val orphanFile1 = File(ephemeralDir, "huerfano1.pcm").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val nestedDir = File(ephemeralDir, "anidado").apply { mkdirs() }
        val orphanFile2 = File(nestedDir, "huerfano2.pcm").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }
        val siblingFile = File(cacheDir, "otro-cache.dat").apply {
            writeText("conservar")
        }

        val deletedCount = store.purgeOrphans()

        assertTrue(deletedCount >= 2)
        assertFalse(orphanFile1.exists())
        assertFalse(orphanFile2.exists())
        assertFalse(nestedDir.exists())
        assertEquals(0, ephemeralDir.listFiles()?.size ?: 0)
        assertTrue(siblingFile.exists())
        assertEquals("conservar", siblingFile.readText())
    }
}
