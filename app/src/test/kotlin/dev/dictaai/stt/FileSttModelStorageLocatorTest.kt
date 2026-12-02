package dev.dictaai.stt

import dev.dictaai.core.stt.EmbeddedSttManifest
import dev.dictaai.core.stt.SttModelLocator
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileSttModelStorageLocatorTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun resolveInstalledDirRetornaRutaCuandoInstaladoYNullSiFaltaBorradoOInvalido() {
        val filesDir = tempDir.newFolder("files")
        val storage = FileSttModelStorage(filesDir)
        val locator: SttModelLocator = storage

        // No instalado
        assertNull(locator.resolveInstalledDir("whisper-tiny"))
        assertNull(locator.resolveInstalledDir("whisper-base"))

        // Id invalido / path traversal -> null sin crash
        assertNull(locator.resolveInstalledDir("../etc"))
        assertNull(locator.resolveInstalledDir(""))
        assertNull(locator.resolveInstalledDir("modelo-desconocido"))

        // Instalar whisper-tiny con sus archivos requeridos exactos
        val spec = EmbeddedSttManifest.findById("whisper-tiny")!!
        val stagingDir = File(storage.prepareStagingDir(spec.id))
        for ((fileName, expectedSize) in spec.requiredFiles) {
            val file = File(stagingDir, fileName)
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(expectedSize)
            }
        }
        assertTrue(storage.commitStaged(spec))

        val resolvedPath = locator.resolveInstalledDir("whisper-tiny")
        assertNotNull(resolvedPath)
        val expectedDir = File(filesDir, "stt_models/whisper-tiny").canonicalFile
        assertEquals(expectedDir, File(resolvedPath!!).canonicalFile)

        // Borrado en disco -> vuelve a retornar null
        assertTrue(expectedDir.deleteRecursively())
        assertNull(locator.resolveInstalledDir("whisper-tiny"))
    }
}
