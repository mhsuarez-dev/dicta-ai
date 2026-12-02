package dev.dictaai.stt

import dev.dictaai.core.stt.DiskModelState
import dev.dictaai.core.stt.EmbeddedSttManifest
import dev.dictaai.core.stt.SttArtifactSpec
import dev.dictaai.core.stt.SttDeliveryFormat
import dev.dictaai.core.stt.SttEngineFamily
import dev.dictaai.core.stt.SttModelSpec
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileSttModelStorageTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun stagingCommitAtomicoReemplazoCorruptoYPurgadoSinTocarInstalados() {
        val filesDir = tempDir.newFolder("files")
        val storage = FileSttModelStorage(filesDir)
        val spec = testModelSpec("whisper-tiny", mapOf("a.onnx" to 5L, "b.txt" to 3L))
        val otherSpec = testModelSpec("whisper-base", mapOf("c.onnx" to 4L))

        assertTrue(storage.availableBytes() > 0L)
        assertEquals(DiskModelState.NOT_INSTALLED, storage.inspectModel(spec))

        // Instalar modelo hermano para verificar que purgeStaging y delete no lo tocan
        val otherStaging = File(storage.prepareStagingDir(otherSpec.id))
        File(otherStaging, "c.onnx").writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(storage.commitStaged(otherSpec))
        assertEquals(DiskModelState.INSTALLED, storage.inspectModel(otherSpec))

        // Crear carpeta previa corrupta del modelo objetivo
        val modelDir = File(filesDir, "stt_models/${spec.id}").apply { mkdirs() }
        File(modelDir, "basura.bin").writeBytes(byteArrayOf(9, 9))
        assertEquals(DiskModelState.CORRUPTED, storage.inspectModel(spec))

        // Preparar staging en filesDir/stt_models/.staging/ y hacer commit atomico
        val stagingPath = storage.prepareStagingDir(spec.id)
        val stagingDir = File(stagingPath)
        val expectedStagingRoot = File(filesDir, "stt_models/.staging").canonicalFile
        assertEquals(expectedStagingRoot, stagingDir.parentFile?.canonicalFile)

        File(stagingDir, "a.onnx").writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        File(stagingDir, "b.txt").writeBytes(byteArrayOf(6, 7, 8))
        assertTrue(storage.commitStaged(spec))

        assertEquals(DiskModelState.INSTALLED, storage.inspectModel(spec))
        assertFalse(stagingDir.exists())
        assertFalse(File(modelDir, "basura.bin").exists())

        // Crear residuos huerfanos en .staging/ y verificar purgeStaging sin tocar instalados
        val orphanDir = File(expectedStagingRoot, "huerfano").apply { mkdirs() }
        File(orphanDir, "parcial.tmp").writeBytes(byteArrayOf(1, 2))
        assertTrue(storage.purgeStaging() >= 1)
        assertFalse(orphanDir.exists())
        assertEquals(DiskModelState.INSTALLED, storage.inspectModel(spec))
        assertEquals(DiskModelState.INSTALLED, storage.inspectModel(otherSpec))

        // deleteStaging y deleteModel
        val tempStaging = File(storage.prepareStagingDir("whisper-small"))
        File(tempStaging, "partial.onnx").writeBytes(byteArrayOf(1))
        assertTrue(storage.deleteStaging("whisper-small"))
        assertFalse(tempStaging.exists())

        assertTrue(storage.deleteModel(spec.id))
        assertEquals(DiskModelState.NOT_INSTALLED, storage.inspectModel(spec))
        assertEquals(DiskModelState.INSTALLED, storage.inspectModel(otherSpec))
    }

    @Test
    fun inspectModelDetectaCorrupcionPorTamanoArchivoFaltanteOCarpetaComoArchivoRegular() {
        val filesDir = tempDir.newFolder("files")
        val storage = FileSttModelStorage(filesDir)
        val spec = testModelSpec("whisper-tiny", mapOf("a.onnx" to 5L, "b.txt" to 3L))
        val modelPath = File(filesDir, "stt_models/${spec.id}")

        // Falta un archivo
        modelPath.mkdirs()
        File(modelPath, "a.onnx").writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        assertEquals(DiskModelState.CORRUPTED, storage.inspectModel(spec))

        // Tamano size - 1
        File(modelPath, "b.txt").writeBytes(byteArrayOf(1, 2))
        assertEquals(DiskModelState.CORRUPTED, storage.inspectModel(spec))

        // Tamano size + 1
        File(modelPath, "b.txt").writeBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals(DiskModelState.CORRUPTED, storage.inspectModel(spec))

        // Tamano exacto
        File(modelPath, "b.txt").writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(DiskModelState.INSTALLED, storage.inspectModel(spec))

        // <modelId> como archivo regular en lugar de directorio -> CORRUPTED
        assertTrue(storage.deleteModel(spec.id))
        modelPath.parentFile?.mkdirs()
        modelPath.writeText("no soy directorio")
        assertEquals(DiskModelState.CORRUPTED, storage.inspectModel(spec))
    }

    @Test
    fun activeModelIdAtomicoConTrimYRechazoPathTraversalSinTocarHermanos() {
        val filesDir = tempDir.newFolder("files")
        val storage = FileSttModelStorage(filesDir)

        assertNull(storage.readActiveModelId())

        storage.writeActiveModelId("whisper-tiny")
        assertEquals("whisper-tiny", storage.readActiveModelId())

        val sttRoot = File(filesDir, "stt_models")
        val leftovers = sttRoot.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftovers.isEmpty())

        // Trim al leer active_model.txt con espacios/saltos de linea
        File(sttRoot, "active_model.txt").writeText("  whisper-base \n")
        assertEquals("whisper-base", storage.readActiveModelId())

        File(sttRoot, "active_model.txt").writeText("   \n")
        assertNull(storage.readActiveModelId())

        storage.writeActiveModelId("whisper-tiny")
        storage.writeActiveModelId(null)
        assertNull(storage.readActiveModelId())

        // Rechazo de path traversal sin tocar archivos hermanos
        val secretFile = File(filesDir, "secret").apply { writeText("intacto") }
        val invalidIds = listOf("../secret", "foo/bar", "..", ".", "", "A-B")
        for (invalidId in invalidIds) {
            assertThrows(IllegalArgumentException::class.java) {
                storage.prepareStagingDir(invalidId)
            }
            val deleteModelOutcome = runCatching { storage.deleteModel(invalidId) }
            assertTrue(
                deleteModelOutcome.exceptionOrNull() is IllegalArgumentException ||
                    deleteModelOutcome.getOrNull() == false,
            )
            val deleteStagingOutcome = runCatching { storage.deleteStaging(invalidId) }
            assertTrue(
                deleteStagingOutcome.exceptionOrNull() is IllegalArgumentException ||
                    deleteStagingOutcome.getOrNull() == false,
            )
            val fakeSpec = EmbeddedSttManifest.models.first().copy(id = invalidId)
            val inspectOutcome = runCatching { storage.inspectModel(fakeSpec) }
            assertTrue(
                inspectOutcome.exceptionOrNull() is IllegalArgumentException ||
                    inspectOutcome.getOrNull() == DiskModelState.NOT_INSTALLED,
            )
        }
        assertTrue(secretFile.exists())
        assertEquals("intacto", secretFile.readText())
    }

    private fun testModelSpec(id: String, requiredFiles: Map<String, Long>): SttModelSpec {
        val total = requiredFiles.values.sum()
        return SttModelSpec(
            id = id,
            displayName = id,
            family = SttEngineFamily.WHISPER,
            deliveryFormat = SttDeliveryFormat.DIRECT_FILES,
            languages = listOf("es"),
            licenseName = "MIT",
            licenseNotice = null,
            artifacts = requiredFiles.map { (name, bytes) ->
                SttArtifactSpec(
                    relativeName = name,
                    url = "https://example.invalid/$id/$name",
                    expectedBytes = bytes,
                    sha256Hex = "0".repeat(64),
                )
            },
            requiredFiles = requiredFiles,
            downloadBytes = total,
            diskRequiredBytes = total,
        )
    }
}
