package dev.dictaai.stt

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import dev.dictaai.core.stt.SttEngineFamily
import dev.dictaai.core.stt.SttEnginePort
import dev.dictaai.core.stt.SttModelSpec
import java.io.File
import java.util.Locale

data class SherpaModelPaths(
    val family: SttEngineFamily,
    val encoderPath: String,
    val decoderPath: String,
    val tokensPath: String,
    val whisperLanguage: String,
)

object SherpaModelPathResolver {
    fun resolve(
        spec: SttModelSpec,
        modelDir: File,
        languageCode: String,
    ): SherpaModelPaths {
        if (!modelDir.isDirectory) {
            throw IllegalStateException("Directorio de modelo inválido: ${modelDir.absolutePath}")
        }

        for (requiredName in spec.requiredFiles.keys) {
            val file = File(modelDir, requiredName)
            if (!file.exists() || !file.isFile) {
                throw IllegalStateException("Falta archivo requerido '$requiredName' en ${modelDir.absolutePath}")
            }
        }

        return when (spec.family) {
            SttEngineFamily.WHISPER -> {
                val encoderName = spec.requiredFiles.keys.firstOrNull { it.contains("encoder") }
                    ?: throw IllegalStateException("No se encontró encoder Whisper en especificación ${spec.id}")
                val decoderName = spec.requiredFiles.keys.firstOrNull { it.contains("decoder") }
                    ?: throw IllegalStateException("No se encontró decoder Whisper en especificación ${spec.id}")
                val tokensName = spec.requiredFiles.keys.firstOrNull { it.endsWith("tokens.txt") }
                    ?: throw IllegalStateException("No se encontró tokens Whisper en especificación ${spec.id}")

                val normalizedLang = languageCode.trim().lowercase(Locale.US)
                val whisperLang = if (normalizedLang.isEmpty() || normalizedLang == "auto") "" else normalizedLang

                SherpaModelPaths(
                    family = SttEngineFamily.WHISPER,
                    encoderPath = File(modelDir, encoderName).absolutePath,
                    decoderPath = File(modelDir, decoderName).absolutePath,
                    tokensPath = File(modelDir, tokensName).absolutePath,
                    whisperLanguage = whisperLang,
                )
            }

            SttEngineFamily.MOONSHINE -> {
                val encoderName = spec.requiredFiles.keys.firstOrNull { it.startsWith("encoder") }
                    ?: throw IllegalStateException("No se encontró encoder Moonshine en especificación ${spec.id}")
                val decoderName = spec.requiredFiles.keys.firstOrNull { it.startsWith("decoder") }
                    ?: throw IllegalStateException("No se encontró decoder Moonshine en especificación ${spec.id}")
                val tokensName = spec.requiredFiles.keys.firstOrNull { it == "tokens.txt" }
                    ?: throw IllegalStateException("No se encontró tokens Moonshine en especificación ${spec.id}")

                SherpaModelPaths(
                    family = SttEngineFamily.MOONSHINE,
                    encoderPath = File(modelDir, encoderName).absolutePath,
                    decoderPath = File(modelDir, decoderName).absolutePath,
                    tokensPath = File(modelDir, tokensName).absolutePath,
                    whisperLanguage = "",
                )
            }
        }
    }
}

class SherpaOnnxSttEngine : SttEnginePort {
    private val lock = Any()
    private var recognizer: OfflineRecognizer? = null
    private var loadedModelId: String? = null
    private var loadedLanguageCode: String? = null

    override fun ensureLoaded(spec: SttModelSpec, modelDir: String, languageCode: String) {
        synchronized(lock) {
            val resolved = SherpaModelPathResolver.resolve(spec, File(modelDir), languageCode)
            val cacheLangKey = if (spec.family == SttEngineFamily.MOONSHINE) "es" else resolved.whisperLanguage
            if (recognizer != null && loadedModelId == spec.id && loadedLanguageCode == cacheLangKey) {
                return
            }

            // Garantiza máximo 1 modelo cargado simultáneamente en RAM.
            releaseLocked()

            val modelConfig = when (resolved.family) {
                SttEngineFamily.WHISPER -> OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = resolved.encoderPath,
                        decoder = resolved.decoderPath,
                        language = resolved.whisperLanguage,
                        task = "transcribe",
                    ),
                    tokens = resolved.tokensPath,
                    numThreads = DEFAULT_NUM_THREADS,
                    debug = false,
                    provider = "cpu",
                )

                SttEngineFamily.MOONSHINE -> OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        encoder = resolved.encoderPath,
                        mergedDecoder = resolved.decoderPath,
                    ),
                    tokens = resolved.tokensPath,
                    numThreads = DEFAULT_NUM_THREADS,
                    debug = false,
                    provider = "cpu",
                )
            }

            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = SAMPLE_RATE_HZ,
                    featureDim = FEATURE_DIM,
                ),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search",
            )

            recognizer = OfflineRecognizer(
                assetManager = null,
                config = config,
            )
            loadedModelId = spec.id
            loadedLanguageCode = cacheLangKey
        }
    }

    override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
        synchronized(lock) {
            if (samples.isEmpty()) return ""
            val active = recognizer ?: throw IllegalStateException("Motor sherpa-onnx no cargado")
            val stream = active.createStream()
            return try {
                stream.acceptWaveform(samples, sampleRateHz)
                active.decode(stream)
                active.getResult(stream).text
            } finally {
                stream.release()
            }
        }
    }

    override fun unload() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedModelId = null
        loadedLanguageCode = null
    }

    private companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FEATURE_DIM = 80
        const val DEFAULT_NUM_THREADS = 2
    }
}
