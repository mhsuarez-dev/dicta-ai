package dev.dictaai.core.stt

interface SttModelLocator {
    fun resolveInstalledDir(modelId: String): String?
}

interface SttEnginePort {
    fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String)
    fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String
    fun unload()
}
