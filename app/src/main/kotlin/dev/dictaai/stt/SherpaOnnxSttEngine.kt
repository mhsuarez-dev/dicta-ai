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

interface SherpaRecognizerHandle {
    fun decode(samples: FloatArray, sampleRateHz: Int): String
    fun release()
}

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
            throw IllegalStateException("Directorio de modelo inválido para ${spec.id}")
        }

        for (requiredName in spec.requiredFiles.keys) {
            val file = File(modelDir, requiredName)
            if (!file.exists() || !file.isFile) {
                throw IllegalStateException("Falta archivo requerido '$requiredName' para modelo ${spec.id}")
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

private const val SHERPA_SAMPLE_RATE_HZ = 16_000
private const val SHERPA_FEATURE_DIM = 80

private fun createNativeRecognizer(paths: SherpaModelPaths): SherpaRecognizerHandle {
    val numThreads = SherpaOnnxSttEngine.resolveThreadCount()
    val modelConfig = when (paths.family) {
        SttEngineFamily.WHISPER -> OfflineModelConfig(
            whisper = OfflineWhisperModelConfig(
                encoder = paths.encoderPath,
                decoder = paths.decoderPath,
                language = paths.whisperLanguage,
                task = "transcribe",
            ),
            tokens = paths.tokensPath,
            numThreads = numThreads,
            debug = false,
            provider = "cpu",
        )

        SttEngineFamily.MOONSHINE -> OfflineModelConfig(
            moonshine = OfflineMoonshineModelConfig(
                encoder = paths.encoderPath,
                mergedDecoder = paths.decoderPath,
            ),
            tokens = paths.tokensPath,
            numThreads = numThreads,
            debug = false,
            provider = "cpu",
        )
    }

    val config = OfflineRecognizerConfig(
        featConfig = FeatureConfig(
            sampleRate = SHERPA_SAMPLE_RATE_HZ,
            featureDim = SHERPA_FEATURE_DIM,
        ),
        modelConfig = modelConfig,
        decodingMethod = "greedy_search",
    )

    val nativeRecognizer = OfflineRecognizer(
        assetManager = null,
        config = config,
    )

    return object : SherpaRecognizerHandle {
        override fun decode(samples: FloatArray, sampleRateHz: Int): String {
            val stream = nativeRecognizer.createStream()
            return try {
                stream.acceptWaveform(samples, sampleRateHz)
                nativeRecognizer.decode(stream)
                nativeRecognizer.getResult(stream).text
            } finally {
                stream.release()
            }
        }

        override fun release() {
            nativeRecognizer.release()
        }
    }
}

class SherpaOnnxSttEngine(
    private val recognizerFactory: (SherpaModelPaths) -> SherpaRecognizerHandle = ::createNativeRecognizer,
) : SttEnginePort {
    private val lock = Any()
    private var recognizer: SherpaRecognizerHandle? = null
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

            recognizer = recognizerFactory(resolved)
            loadedModelId = spec.id
            loadedLanguageCode = cacheLangKey
        }
    }

    override fun transcribeChunk(samples: FloatArray, sampleRateHz: Int): String {
        synchronized(lock) {
            if (samples.isEmpty()) return ""
            val active = recognizer ?: throw IllegalStateException("Motor sherpa-onnx no cargado")
            return active.decode(samples, sampleRateHz)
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

    companion object {
        const val MIN_THREADS = 1
        const val MAX_THREADS = 4

        fun resolveThreadCount(
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): Int = availableProcessors.coerceIn(MIN_THREADS, MAX_THREADS)
    }
}
