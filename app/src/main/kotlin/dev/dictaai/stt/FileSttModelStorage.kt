package dev.dictaai.stt

import dev.dictaai.core.stt.DiskModelState
import dev.dictaai.core.stt.EmbeddedSttManifest
import dev.dictaai.core.stt.SttModelLocator
import dev.dictaai.core.stt.SttModelSpec
import dev.dictaai.core.stt.SttModelStorage
import dev.dictaai.core.stt.SttPathSanitizer
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class FileSttModelStorage(private val filesDir: File) : SttModelStorage, SttModelLocator {

    private val rootDir = File(filesDir, "stt_models")
    private val stagingRootDir = File(rootDir, ".staging")
    private val activeModelFile = File(rootDir, "active_model.txt")
    private val activeModelTmpFile = File(rootDir, ".active_model.tmp")

    override fun availableBytes(): Long {
        val probe = when {
            rootDir.exists() -> rootDir
            filesDir.exists() -> filesDir
            else -> filesDir.parentFile ?: filesDir
        }
        return probe.usableSpace
    }

    override fun inspectModel(spec: SttModelSpec): DiskModelState {
        val modelDir = safeChild(rootDir, spec.id)
        if (!modelDir.exists()) return DiskModelState.NOT_INSTALLED
        if (!modelDir.isDirectory) return DiskModelState.CORRUPTED
        for ((fileName, expectedSize) in spec.requiredFiles) {
            val file = File(modelDir, fileName)
            if (!file.exists() || !file.isFile || file.length() != expectedSize) {
                return DiskModelState.CORRUPTED
            }
        }
        return DiskModelState.INSTALLED
    }

    override fun prepareStagingDir(modelId: String): String {
        val stagingDir = safeChild(stagingRootDir, modelId)
        if (!stagingRootDir.exists() && !stagingRootDir.mkdirs() && !stagingRootDir.isDirectory) {
            throw IOException("No se pudo crear la carpeta de staging")
        }
        if (stagingDir.exists() && !deleteRecursively(stagingDir)) {
            throw IOException("No se pudo limpiar staging previo")
        }
        if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
            throw IOException("No se pudo crear el directorio de staging")
        }
        return stagingDir.absolutePath
    }

    override fun commitStaged(spec: SttModelSpec): Boolean {
        val stagingDir = safeChild(stagingRootDir, spec.id)
        val targetDir = safeChild(rootDir, spec.id)
        if (!stagingDir.isDirectory) return false

        for ((fileName, expectedSize) in spec.requiredFiles) {
            val stagedFile = File(stagingDir, fileName)
            if (!stagedFile.exists() || !stagedFile.isFile || stagedFile.length() != expectedSize) {
                return false
            }
        }

        if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory) {
            return false
        }

        val backupDir = File(rootDir, ".${spec.id}.old")
        if (backupDir.exists() && !deleteRecursively(backupDir)) {
            return false
        }

        val hadExisting = targetDir.exists()
        if (hadExisting && !moveAtomicWithFallback(targetDir, backupDir)) {
            return false
        }

        val movedStaging = try {
            moveAtomicWithFallback(stagingDir, targetDir)
        } catch (e: IOException) {
            if (hadExisting && backupDir.exists()) {
                runCatching { moveAtomicWithFallback(backupDir, targetDir) }
            }
            throw e
        }
        if (!movedStaging) {
            if (hadExisting && backupDir.exists()) {
                moveAtomicWithFallback(backupDir, targetDir)
            }
            return false
        }

        if (backupDir.exists()) {
            deleteRecursively(backupDir)
        }
        return inspectModel(spec) == DiskModelState.INSTALLED
    }

    override fun deleteStaging(modelId: String): Boolean {
        val stagingDir = safeChild(stagingRootDir, modelId)
        if (!stagingDir.exists()) return true
        return deleteRecursively(stagingDir)
    }

    override fun purgeStaging(): Int {
        if (!stagingRootDir.exists()) return 0
        val children = stagingRootDir.listFiles() ?: return 0
        var count = 0
        for (child in children) {
            count += countAndDelete(child)
        }
        return count
    }

    override fun deleteModel(modelId: String): Boolean {
        val targetDir = safeChild(rootDir, modelId)
        if (!targetDir.exists()) return false
        return deleteRecursively(targetDir)
    }

    override fun readActiveModelId(): String? {
        if (!activeModelFile.exists() || !activeModelFile.isFile) return null
        return runCatching {
            activeModelFile.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    override fun writeActiveModelId(modelId: String?) {
        if (modelId == null) {
            if (activeModelFile.exists()) activeModelFile.delete()
            if (activeModelTmpFile.exists()) activeModelTmpFile.delete()
            return
        }
        require(SttPathSanitizer.isValidModelId(modelId)) { "modelId inválido" }
        if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory) {
            throw IOException("No se pudo crear el directorio raíz de modelos")
        }
        activeModelTmpFile.writeText(modelId, Charsets.UTF_8)
        if (!moveAtomicWithFallback(activeModelTmpFile, activeModelFile)) {
            activeModelTmpFile.delete()
            throw IOException("No se pudo persistir el modelo activo")
        }
    }

    override fun resolveInstalledDir(modelId: String): String? {
        if (!SttPathSanitizer.isValidModelId(modelId)) return null
        val spec = EmbeddedSttManifest.findById(modelId) ?: return null
        if (inspectModel(spec) != DiskModelState.INSTALLED) return null
        val modelDir = runCatching { safeChild(rootDir, spec.id) }.getOrNull() ?: return null
        return if (modelDir.isDirectory) modelDir.absolutePath else null
    }

    private fun safeChild(parent: File, modelId: String): File {
        require(SttPathSanitizer.isValidModelId(modelId)) { "modelId inválido" }
        val canonicalParent = parent.canonicalFile
        val target = File(canonicalParent, modelId).canonicalFile
        val prefix = canonicalParent.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        require(target.path.startsWith(prefix)) { "Ruta fuera del directorio permitido" }
        return target
    }

    private fun moveAtomicWithFallback(source: File, target: File): Boolean {
        return try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            moveWithReplaceFallback(source, target)
        } catch (_: UnsupportedOperationException) {
            moveWithReplaceFallback(source, target)
        }
    }

    private fun moveWithReplaceFallback(source: File, target: File): Boolean {
        return try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: UnsupportedOperationException) {
            source.renameTo(target)
        }
    }

    private fun deleteRecursively(file: File): Boolean {
        if (file.isDirectory) {
            val children = file.listFiles() ?: emptyArray()
            for (child in children) {
                if (!deleteRecursively(child)) return false
            }
        }
        return file.delete() || !file.exists()
    }

    private fun countAndDelete(file: File): Int {
        var count = 0
        if (file.isDirectory) {
            val children = file.listFiles() ?: emptyArray()
            for (child in children) {
                count += countAndDelete(child)
            }
        }
        if (file.delete()) {
            count++
        }
        return count
    }
}
