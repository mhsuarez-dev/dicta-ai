package dev.dictaai.core.stt

import dev.dictaai.core.audio.AudioCaptureController
import dev.dictaai.core.audio.CaptureState
import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

    private class LiveSession(
        val audioId: String,
        val spec: SttModelSpec,
        val effectiveLanguage: String,
    ) {
        val chunkTexts = mutableListOf<String>()
        var committedSampleOffset: Int = 0
        var processedChunksCount: Int = 0

        @Volatile
        var cancelled: Boolean = false

        @Volatile
        var failed: Boolean = false

        @Volatile
        var backpressureTripped: Boolean = false
    }

    private data class ResolvedModel(
        val spec: SttModelSpec,
        val modelDir: String,
        val effectiveLanguage: String,
        val fallbackNotice: String?,
    )

    private val operationLock = ReentrantLock()
    private val stateLock = Any()
    private val liveLock = Any()

    @Volatile
    private var transcribing: Boolean = false
    private var engineLoaded: Boolean = false
    private val cancelRequested = AtomicBoolean(false)
    private val pendingUnload = AtomicBoolean(false)
    private val queuedLiveChunks = AtomicInteger(0)

    @Volatile
    private var activeLiveSession: LiveSession? = null

    val isBusy: Boolean
        get() = transcribing

    @Volatile
    var state: TranscriptionState = TranscriptionState.Idle
        private set

    fun warmupActiveModel(languageMode: SttLanguageMode = SttLanguageMode.SPANISH): Boolean {
        if (transcribing || pendingUnload.get()) {
            return false
        }
        if (!operationLock.tryLock()) {
            return false
        }
        return try {
            if (transcribing || pendingUnload.get()) {
                return false
            }
            val resolved = resolveActiveModel(languageMode) ?: return false
            try {
                engine.ensureLoaded(resolved.spec, resolved.modelDir, resolved.effectiveLanguage)
                engineLoaded = true
                true
            } catch (_: Throwable) {
                false
            }
        } finally {
            operationLock.unlock()
        }
    }

    fun beginLiveSession(
        audioId: String,
        languageMode: SttLanguageMode = SttLanguageMode.SPANISH,
    ): SttEngineFamily? {
        val resolved = resolveActiveModel(languageMode)
        if (resolved == null) {
            cancelLiveSession()
            return null
        }
        synchronized(liveLock) {
            activeLiveSession?.cancelled = true
            activeLiveSession = LiveSession(
                audioId = audioId,
                spec = resolved.spec,
                effectiveLanguage = resolved.effectiveLanguage,
            )
        }
        return resolved.spec.family
    }

    fun warmupAndBeginLiveSession(
        audioId: String,
        languageMode: SttLanguageMode = SttLanguageMode.SPANISH,
    ): SttEngineFamily? {
        val family = beginLiveSession(audioId, languageMode) ?: return null
        warmupActiveModel(languageMode)
        return family
    }

    fun submitLiveChunk(
        audioId: String,
        samples: FloatArray,
        endSampleOffset: Int,
    ): Boolean {
        if (samples.isEmpty() || endSampleOffset <= 0 || transcribing) {
            return false
        }
        val session = synchronized(liveLock) { activeLiveSession } ?: return false
        if (session.audioId != audioId ||
            session.cancelled ||
            session.failed ||
            session.backpressureTripped ||
            endSampleOffset <= session.committedSampleOffset
        ) {
            return false
        }

        val queued = queuedLiveChunks.incrementAndGet()
        if (queued > MAX_QUEUED_LIVE_CHUNKS) {
            session.backpressureTripped = true
            queuedLiveChunks.decrementAndGet()
            return false
        }

        return try {
            operationLock.lock()
            try {
                val isStillValid = synchronized(liveLock) {
                    activeLiveSession === session &&
                        !session.cancelled &&
                        !session.failed &&
                        !transcribing
                }
                if (!isStillValid) {
                    return false
                }

                val snapshot = catalogController.snapshot()
                if (snapshot.activeModelId != session.spec.id) {
                    synchronized(liveLock) { session.failed = true }
                    return false
                }
                val item = snapshot.models.firstOrNull { it.spec.id == session.spec.id }
                if (item == null || item.status != ModelInstallStatus.Installed) {
                    synchronized(liveLock) { session.failed = true }
                    return false
                }
                val modelDir = modelLocator.resolveInstalledDir(session.spec.id) ?: run {
                    synchronized(liveLock) { session.failed = true }
                    return false
                }

                try {
                    engine.ensureLoaded(session.spec, modelDir, session.effectiveLanguage)
                    engineLoaded = true
                } catch (_: Throwable) {
                    synchronized(liveLock) { session.failed = true }
                    return false
                }

                if (session.cancelled) {
                    return false
                }

                val decoded = try {
                    engine.transcribeChunk(samples, EXPECTED_SAMPLE_RATE_HZ)
                } catch (_: Throwable) {
                    synchronized(liveLock) { session.failed = true }
                    return false
                }

                if (session.cancelled) {
                    return false
                }

                val cleaned = WhisperRepetitionCleaner.clean(decoded.trim())
                synchronized(liveLock) {
                    if (activeLiveSession !== session || session.cancelled || session.failed) {
                        return false
                    }
                    if (cleaned.isNotEmpty()) {
                        session.chunkTexts.add(cleaned)
                    }
                    session.processedChunksCount++
                    if (endSampleOffset > session.committedSampleOffset) {
                        session.committedSampleOffset = endSampleOffset
                    }
                }
                true
            } finally {
                operationLock.unlock()
            }
        } finally {
            queuedLiveChunks.decrementAndGet()
        }
    }

    fun cancelLiveSession() {
        synchronized(liveLock) {
            activeLiveSession?.cancelled = true
            activeLiveSession = null
        }
    }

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
        val finalizeStartMs = clockMs()
        val completed = captureController.state as? CaptureState.Completed
            ?: run {
                cancelLiveSession()
                return TranscriptionOutcome.NoAudioPending
            }

        val format = completed.handle.format
        if (format.sampleRateHz != EXPECTED_SAMPLE_RATE_HZ ||
            format.channels != EXPECTED_CHANNELS ||
            format.bitsPerSample != EXPECTED_BITS_PER_SAMPLE
        ) {
            cancelLiveSession()
            return TranscriptionOutcome.Failed(TranscriptionError.INVALID_AUDIO)
        }

        val snapshot = catalogController.snapshot()
        val activeModelId = snapshot.activeModelId
            ?: run {
                cancelLiveSession()
                return TranscriptionOutcome.Failed(TranscriptionError.NO_ACTIVE_MODEL)
            }

        val catalogItem = snapshot.models.firstOrNull { it.spec.id == activeModelId }
        if (catalogItem == null || catalogItem.status != ModelInstallStatus.Installed) {
            cancelLiveSession()
            return TranscriptionOutcome.Failed(TranscriptionError.MODEL_NOT_READY)
        }

        val modelDir = modelLocator.resolveInstalledDir(activeModelId)
            ?: run {
                cancelLiveSession()
                return TranscriptionOutcome.Failed(TranscriptionError.MODEL_NOT_READY)
            }

        val spec = catalogItem.spec
        val (effectiveLanguage, fallbackNotice) = resolveLanguage(spec, languageMode)

        val (initialChunks, startSampleOffset, liveChunksCount) = synchronized(liveLock) {
            val session = activeLiveSession
            activeLiveSession = null
            if (session != null &&
                !session.cancelled &&
                !session.failed &&
                session.audioId == completed.handle.audioId &&
                session.spec.id == spec.id &&
                session.effectiveLanguage == effectiveLanguage &&
                session.committedSampleOffset > 0
            ) {
                Triple(
                    session.chunkTexts.toList(),
                    session.committedSampleOffset,
                    session.processedChunksCount,
                )
            } else {
                session?.cancelled = true
                Triple(emptyList<String>(), 0, 0)
            }
        }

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
                val chunkTexts = initialChunks.toMutableList()
                var tailChunksCount = 0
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
                        tailChunksCount++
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

                    if (startSampleOffset == 0 && chunkSamples < AudioPauseSegmenter.MIN_SEGMENTABLE_CHUNK_SAMPLES) {
                        Pcm16ChunkReader.readChunks(
                            pcmPath = handle.absolutePath,
                            chunkSamples = chunkSamples,
                            maxSamples = maxSamples,
                            onChunk = handleChunk,
                        )
                    } else {
                        AudioPauseSegmenter.readSegments(
                            pcmPath = handle.absolutePath,
                            maxSamples = maxSamples,
                            allowSplitting = true,
                            startSampleOffset = startSampleOffset,
                            maxSegmentSamples = maxSegmentSamplesForFamily(spec.family),
                            onSegment = handleChunk,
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
                val finalizeDurationMs = (now - finalizeStartMs).coerceAtLeast(0L)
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
                    liveChunksCount = liveChunksCount,
                    tailChunksCount = tailChunksCount,
                    finalizeDurationMs = finalizeDurationMs,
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
        cancelLiveSession()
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
        cancelLiveSession()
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

    private fun resolveActiveModel(languageMode: SttLanguageMode): ResolvedModel? {
        val snapshot = catalogController.snapshot()
        val activeModelId = snapshot.activeModelId ?: return null
        val catalogItem = snapshot.models.firstOrNull { it.spec.id == activeModelId } ?: return null
        if (catalogItem.status != ModelInstallStatus.Installed) {
            return null
        }
        val modelDir = modelLocator.resolveInstalledDir(activeModelId) ?: return null
        val (effectiveLanguage, fallbackNotice) = resolveLanguage(catalogItem.spec, languageMode)
        return ResolvedModel(
            spec = catalogItem.spec,
            modelDir = modelDir,
            effectiveLanguage = effectiveLanguage,
            fallbackNotice = fallbackNotice,
        )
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

    private fun maxSegmentSamplesForFamily(family: SttEngineFamily): Int = when (family) {
        SttEngineFamily.MOONSHINE -> 12 * EXPECTED_SAMPLE_RATE_HZ
        SttEngineFamily.WHISPER -> AudioPauseSegmenter.HARD_MAX_SAMPLES
    }

    companion object {
        const val MAX_QUEUED_LIVE_CHUNKS = 4
        private const val EXPECTED_SAMPLE_RATE_HZ = 16_000
        private const val EXPECTED_CHANNELS = 1
        private const val EXPECTED_BITS_PER_SAMPLE = 16
        private const val MOONSHINE_ES_FALLBACK_NOTICE =
            "Moonshine solo soporta español; transcribiendo en español."
    }
}

