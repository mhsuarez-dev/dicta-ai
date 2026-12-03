package dev.dictaai.core.stt

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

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

    private val operationLock = ReentrantLock()
    private val stateLock = Any()

    @Volatile
    private var transcribing: Boolean = false
    private var engineLoaded: Boolean = false
    private val cancelRequested = AtomicBoolean(false)
    private val pendingUnload = AtomicBoolean(false)

    val isBusy: Boolean
        get() = transcribing

    @Volatile
    var state: TranscriptionState = TranscriptionState.Idle
        private set

    fun transcribePending(
        languageMode: SttLanguageMode = SttLanguageMode.SPANISH,
        onProgress: ((completedChunks: Int, totalChunks: Int) -> Unit)? = null,
    ): TranscriptionOutcome {
        if (transcribing) {
            return TranscriptionOutcome.AlreadyTranscribing
        }

        operationLock.lock()
        try {
            val alreadyActive = synchronized(stateLock) {
                if (transcribing) {
                    true
                } else {
                    transcribing = true
                    cancelRequested.set(false)
                    false
                }
            }
            if (alreadyActive) {
                return TranscriptionOutcome.AlreadyTranscribing
            }

            return try {
                executeTranscribePending(languageMode, onProgress)
            } finally {
                val shouldUnload = synchronized(stateLock) {
                    transcribing = false
                    cancelRequested.set(false)
                    state = TranscriptionState.Idle
                    pendingUnload.getAndSet(false)
                }
                if (shouldUnload) {
                    runCatching { engine.unload() }
                    engineLoaded = false
                }
            }
        } finally {
            operationLock.unlock()
            if (pendingUnload.get()) {
                unloadEngine()
            }
        }
    }

    private fun executeTranscribePending(
        languageMode: SttLanguageMode,
        onProgress: ((completedChunks: Int, totalChunks: Int) -> Unit)?,
    ): TranscriptionOutcome {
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
            engineLoaded = true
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
                    val handleChunk: (Int, Int, FloatArray) -> Boolean = { chunkIndex, totalChunks, samples ->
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
                        val cleanedChunk = WhisperRepetitionCleaner.clean(decoded.trim())
                        if (cleanedChunk.isNotEmpty()) {
                            chunkTexts.add(cleanedChunk)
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

                    if (chunkSamples >= AudioPauseSegmenter.MIN_SEGMENTABLE_CHUNK_SAMPLES) {
                        AudioPauseSegmenter.readSegments(
                            pcmPath = handle.absolutePath,
                            maxSamples = maxSamples,
                            allowSplitting = spec.family == SttEngineFamily.WHISPER,
                            onSegment = handleChunk,
                        )
                    } else {
                        Pcm16ChunkReader.readChunks(
                            pcmPath = handle.absolutePath,
                            chunkSamples = chunkSamples,
                            maxSamples = maxSamples,
                            onChunk = handleChunk,
                        )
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

                val finalText = WhisperRepetitionCleaner.clean(chunkTexts.joinToString(" "))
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
    }

    fun cancelTranscription(): Boolean {
        if (!transcribing) return false
        cancelRequested.set(true)
        return true
    }

    fun unloadEngine(): Boolean {
        synchronized(stateLock) {
            pendingUnload.set(true)
            if (transcribing) {
                return false
            }
        }
        if (!operationLock.tryLock()) {
            return false
        }
        val unloaded = try {
            synchronized(stateLock) {
                if (transcribing) {
                    pendingUnload.set(true)
                    return false
                }
                pendingUnload.set(false)
            }
            if (engineLoaded) {
                runCatching { engine.unload() }
                engineLoaded = false
            }
            true
        } finally {
            operationLock.unlock()
        }
        if (pendingUnload.get()) {
            unloadEngine()
        }
        return unloaded
    }

    fun <T> withEngineUnloaded(block: () -> T): T? {
        if (transcribing) {
            return null
        }
        operationLock.lock()
        return try {
            if (transcribing) {
                return null
            }
            runCatching { engine.unload() }
            engineLoaded = false
            block()
        } finally {
            val shouldUnload = synchronized(stateLock) {
                pendingUnload.getAndSet(false)
            }
            if (shouldUnload && engineLoaded) {
                runCatching { engine.unload() }
                engineLoaded = false
            }
            operationLock.unlock()
            if (pendingUnload.get()) {
                unloadEngine()
            }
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
