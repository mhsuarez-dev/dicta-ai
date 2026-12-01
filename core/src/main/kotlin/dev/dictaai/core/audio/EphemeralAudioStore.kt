package dev.dictaai.core.audio

interface EphemeralAudioStore {
    fun create(): EphemeralAudioHandle
    fun resolve(audioId: String): EphemeralAudioHandle
    fun delete(audioId: String): Boolean
    fun availableBytes(): Long
    fun purgeOrphans(): Int
}
