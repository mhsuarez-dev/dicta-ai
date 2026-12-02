package dev.dictaai.core.stt

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class OfflineTranscriptionController(
    private val captureController: AudioCaptureController,
    private val catalogController: SttCatalogController,
    private val modelLocator: SttModelLocator,
    private val engine: SttEnginePort,
    private val historyRepository: DictationHistoryRepository,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val chunkSamples: Int = Pcm16ChunkReader.DEFAULT_CHUNK_SAMPLES,
    private val maxSamples: Int = Pcm16ChunkReader.DEFAULT_MAX_SAMPLES,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private class CancelledAbortException : RuntimeException()
    private class DecodeAbortException : RuntimeException()

    private val busy = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    val isBusy: Boolean
        get() = busy.get()

    @Volatile
    var state: TranscriptionState = TranscriptionState.Idle
        private set

    fun transcribePending(
        languageMode: SttLanguageMode = SttLanguageMode.SPANISH,
        onProgress: ((completedChunks: Int, totalChunks: Int) -> Unit)? = null,
    ): TranscriptionOutcome {
        if (!busy.compareAndSet(false, true)) {
            return TranscriptionOutcome.AlreadyTranscribing
        }
        cancelRequested.set(false)

        try {
            val completed = captureController.state as? CaptureState.Completed
                ?: return TranscriptionOutcome.NoAudioPending

            val format = completed.handle.format
            if (format.sampleRateHz != EXPECTED_SAMPLE_RATE_HZ ||
                format.channels != EXPECTED_CHANNELS ||
                format.bitsPerSample != EXPECTED_BITS_PER_SAMPLE
            ) {
                return TranscriptionOutcome.Failed(TranscriptionError.INVALID_AUDIO)
            }

            val snapshot = catalogController.snapshot()
            val activeModelId = snapshot.activeModelId
                ?: return TranscriptionOutcome.Failed(TranscriptionError.NO_ACTIVE_MODEL)

            val catalogItem = snapshot.models.firstOrNull { it.spec.id == activeModelId }
            if (catalogItem == null || catalogItem.status != ModelInstallStatus.Installed) {
                return TranscriptionOutcome.Failed(TranscriptionError.MODEL_NOT_READY)
            }

            val modelDir = modelLocator.resolveInstalledDir(activeModelId)
                ?: return TranscriptionOutcome.Failed(TranscriptionError.MODEL_NOT_READY)

            val spec = catalogItem.spec
            val (effectiveLanguage, fallbackNotice) = resolveLanguage(spec, languageMode)

            state = TranscriptionState.Transcribing(modelId = spec.id)

            try {
                engine.ensureLoaded(spec, modelDir, effectiveLanguage)
            } catch (_: Throwable) {
                return TranscriptionOutcome.Failed(TranscriptionError.ENGINE_LOAD_FAILED)
            }

            if (cancelRequested.get()) {
                return TranscriptionOutcome.Cancelled
            }

            return try {
                captureController.consumeAndDelete { handle ->
                    val chunkTexts = mutableListOf<String>()
                    try {
                        Pcm16ChunkReader.readChunks(
                            pcmPath = handle.absolutePath,
                            chunkSamples = chunkSamples,
                            maxSamples = maxSamples,
                        ) { chunkIndex, totalChunks, samples ->
                            if (cancelRequested.get()) {
                                throw CancelledAbortException()
                            }
                            state = TranscriptionState.Transcribing(
                                modelId = spec.id,
                                completedChunks = chunkIndex,
                                totalChunks = totalChunks,
                            )
                            val decoded = try {
                                engine.transcribeChunk(samples, EXPECTED_SAMPLE_RATE_HZ)
                            } catch (_: Throwable) {
                                throw DecodeAbortException()
                            }
                            val trimmed = decoded.trim()
                            if (trimmed.isNotEmpty()) {
                                chunkTexts.add(trimmed)
                            }
                            val done = chunkIndex + 1
                            state = TranscriptionState.Transcribing(
                                modelId = spec.id,
                                completedChunks = done,
                                totalChunks = totalChunks,
                            )
                            onProgress?.invoke(done, totalChunks)
                            if (cancelRequested.get()) {
                                throw CancelledAbortException()
                            }
                            true
                        }
                    } catch (e: CancelledAbortException) {
                        throw e
                    } catch (e: DecodeAbortException) {
                        throw e
                    } catch (_: Throwable) {
                        throw DecodeAbortException()
                    }

                    if (cancelRequested.get()) {
                        throw CancelledAbortException()
                    }

                    val finalText = chunkTexts.joinToString(" ")
                    if (finalText.isBlank()) {
                        return@consumeAndDelete TranscriptionOutcome.NoSpeechDetected(
                            languageFallbackNotice = fallbackNotice,
                        )
                    }

                    val now = clockMs()
                    val entry = DictationEntry(
                        id = idGenerator(),
                        finalText = finalText,
                        engineName = spec.id,
                        languageCode = effectiveLanguage,
                        createdAtEpochMs = now,
                        updatedAtEpochMs = now,
                    )
                    val historySaved = runCatching {
                        historyRepository.save(entry)
                    }.isSuccess

                    TranscriptionOutcome.Completed(
                        text = finalText,
                        modelId = spec.id,
                        effectiveLanguageCode = effectiveLanguage,
                        historySaved = historySaved,
                        languageFallbackNotice = fallbackNotice,
                    )
                }
            } catch (_: CancelledAbortException) {
                TranscriptionOutcome.Cancelled
            } catch (_: DecodeAbortException) {
                TranscriptionOutcome.Failed(TranscriptionError.DECODE_FAILED)
            }
        } finally {
            cancelRequested.set(false)
            state = TranscriptionState.Idle
            busy.set(false)
        }
    }

    fun cancelTranscription(): Boolean {
        if (!busy.get()) return false
        cancelRequested.set(true)
        return true
    }

    fun unloadEngine(): Boolean {
        if (!busy.compareAndSet(false, true)) {
            return false
        }
        return try {
            runCatching { engine.unload() }
            true
        } finally {
            busy.set(false)
        }
    }

    private fun resolveLanguage(
        spec: SttModelSpec,
        languageMode: SttLanguageMode,
    ): Pair<String, String?> {
        if (spec.family == SttEngineFamily.MOONSHINE && languageMode != SttLanguageMode.SPANISH) {
            return "es" to MOONSHINE_ES_FALLBACK_NOTICE
        }
        return languageMode.code to null
    }

    private companion object {
        const val EXPECTED_SAMPLE_RATE_HZ = 16_000
        const val EXPECTED_CHANNELS = 1
        const val EXPECTED_BITS_PER_SAMPLE = 16
        const val MOONSHINE_ES_FALLBACK_NOTICE =
            "Moonshine solo soporta español; transcribiendo en español."
    }
}
