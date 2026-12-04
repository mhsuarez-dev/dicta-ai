package dev.dictaai.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import dev.dictaai.core.audio.AudioRecorderPort
import dev.dictaai.core.audio.EndOfSpeechDetector
import dev.dictaai.core.audio.EphemeralAudioHandle
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AndroidAudioRecorder(
    private val context: Context,
    private val onAudioFocusLost: () -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val silenceTimeoutMsProvider: () -> Long = { 0L },
    private val onSilenceDetected: () -> Unit = {},
    private val onPcm16Chunk: (String, ByteArray, Int, Long) -> Unit = { _, _, _, _ -> },
    private val onCaptureStarting: (String) -> Unit = {},
) : AudioRecorderPort {

    private class RecordingSession(
        val record: AudioRecord,
    ) {
        val lock = Any()
        val recording = AtomicBoolean(true)
        var thread: Thread? = null
        var stopRequested = false
        var readerFinished = false
        var released = false

        fun tryRelease(fromReaderFinally: Boolean) {
            val shouldRelease = synchronized(lock) {
                if (fromReaderFinally) {
                    readerFinished = true
                } else {
                    stopRequested = true
                }
                if (!released && stopRequested && (readerFinished || thread?.isAlive != true)) {
                    released = true
                    true
                } else {
                    false
                }
            }
            if (shouldRelease) {
                runCatching { record.release() }
            }
        }
    }

    private val writeError = AtomicReference<Throwable?>(null)
    @Volatile
    private var activeSession: RecordingSession? = null
    private var focusRequest: AudioFocusRequest? = null
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (activeSession?.recording?.get() != true) return@OnAudioFocusChangeListener
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> onAudioFocusLost()
        }
    }

    override fun start(handle: EphemeralAudioHandle) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("Permiso RECORD_AUDIO requerido")
        }

        val minBuffer = AudioRecord.getMinBufferSize(
            handle.format.sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            throw IllegalStateException("Buffer inválido para AudioRecord: $minBuffer")
        }
        val bufferSize = maxOf(minBuffer, 4096)

        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            handle.format.sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("No se pudo inicializar AudioRecord")
        }

        try {
            requestFocus()
        } catch (t: Throwable) {
            record.release()
            throw t
        }
        writeError.set(null)

        try {
            record.startRecording()
        } catch (t: Throwable) {
            abandonFocus()
            record.release()
            throw t
        }

        val timeoutMs = silenceTimeoutMsProvider().coerceAtLeast(0L)
        val endOfSpeechDetector = if (timeoutMs > 0L) {
            EndOfSpeechDetector(
                sampleRateHz = handle.format.sampleRateHz,
                silenceTimeoutMs = timeoutMs,
            )
        } else {
            null
        }
        val session = RecordingSession(record)
        activeSession = session
        val thread = Thread({
            val buffer = ByteArray(bufferSize)
            var silenceNotified = false
            var totalBytesWritten = 0L
            var pendingError: Throwable? = null
            try {
                FileOutputStream(handle.absolutePath).use { output ->
                    while (session.recording.get()) {
                        val read = record.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            output.write(buffer, 0, read)
                            totalBytesWritten += read
                            runCatching { onPcm16Chunk(handle.audioId, buffer, read, totalBytesWritten) }
                            if (!silenceNotified &&
                                endOfSpeechDetector != null &&
                                endOfSpeechDetector.onPcm16Chunk(buffer, read)
                            ) {
                                silenceNotified = true
                                runCatching { onSilenceDetected() }
                            }
                        } else if (read < 0 && session.recording.get()) {
                            throw IllegalStateException("Error AudioRecord.read: $read")
                        }
                    }
                    output.flush()
                }
            } catch (t: Throwable) {
                if (session.recording.compareAndSet(true, false)) {
                    writeError.compareAndSet(null, t)
                    runCatching { record.stop() }
                    pendingError = t
                }
            } finally {
                session.tryRelease(fromReaderFinally = true)
            }
            pendingError?.let { err ->
                runCatching { onError(err) }
            }
        }, "dicta-audio-reader")
        session.thread = thread
        runCatching { onCaptureStarting(handle.audioId) }
        thread.start()
    }

    override fun stop() {
        val session = activeSession
        activeSession = null
        session?.recording?.set(false)

        try {
            if (session != null) {
                runCatching { session.record.stop() }
                val thread = session.thread
                if (thread != null && thread !== Thread.currentThread()) {
                    thread.join(2_000L)
                    if (thread.isAlive) {
                        thread.interrupt()
                        thread.join(500L)
                    }
                }
                session.tryRelease(fromReaderFinally = false)
            }
        } finally {
            abandonFocus()
        }

        writeError.getAndSet(null)?.let { throw it }
    }

    private fun requestFocus() {
        val manager = audioManager ?: throw IllegalStateException("AudioManager no disponible")
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        val result = manager.requestAudioFocus(request)
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            throw IllegalStateException("AudioFocus denegado: $result")
        }
        focusRequest = request
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        audioManager?.abandonAudioFocusRequest(request)
    }
}
