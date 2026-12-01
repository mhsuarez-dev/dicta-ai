package dev.dictaai.audio

import dev.dictaai.core.audio.AudioFormatSpec
import dev.dictaai.core.audio.EphemeralAudioHandle
import dev.dictaai.core.audio.EphemeralAudioStore
import java.io.File
import java.io.IOException
import java.util.UUID

class FileEphemeralAudioStore(private val cacheDir: File) : EphemeralAudioStore {

    private val baseDir = File(cacheDir, "ephemeral_audio")

    override fun create(): EphemeralAudioHandle {
        if (!baseDir.exists() && !baseDir.mkdirs() && !baseDir.isDirectory) {
            throw IOException("No se pudo crear la carpeta ephemeral_audio")
        }
        val audioId = UUID.randomUUID().toString()
        val target = safeFileFor(audioId)
        if (!target.createNewFile() && !target.isFile) {
            throw IOException("No se pudo crear el archivo efímero $audioId")
        }
        return EphemeralAudioHandle(
            audioId = audioId,
            absolutePath = target.absolutePath,
            format = AudioFormatSpec(),
        )
    }

    override fun resolve(audioId: String): EphemeralAudioHandle {
        val target = safeFileFor(audioId)
        return EphemeralAudioHandle(
            audioId = audioId,
            absolutePath = target.absolutePath,
            format = AudioFormatSpec(),
        )
    }

    override fun delete(audioId: String): Boolean {
        val target = safeFileFor(audioId)
        return target.exists() && target.delete()
    }

    override fun availableBytes(): Long {
        val probe = if (baseDir.exists()) baseDir else cacheDir
        return probe.usableSpace
    }

    override fun purgeOrphans(): Int {
        if (!baseDir.exists()) return 0
        return deleteChildrenRecursively(baseDir)
    }

    private fun deleteChildrenRecursively(dir: File): Int {
        val children = dir.listFiles() ?: return 0
        var deleted = 0
        for (child in children) {
            if (child.isDirectory) {
                deleted += deleteChildrenRecursively(child)
                child.delete()
            } else if (child.delete()) {
                deleted++
            }
        }
        return deleted
    }

    private fun safeFileFor(audioId: String): File {
        require(VALID_ID_REGEX.matches(audioId)) { "audioId inválido" }
        val canonicalBase = baseDir.canonicalFile
        val target = File(canonicalBase, "$audioId.pcm").canonicalFile
        val basePrefix = canonicalBase.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        require(target.path.startsWith(basePrefix)) { "Ruta fuera de ephemeral_audio" }
        return target
    }

    private companion object {
        val VALID_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")
    }
}
