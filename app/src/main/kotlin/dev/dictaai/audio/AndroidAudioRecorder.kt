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
import dev.dictaai.core.audio.EphemeralAudioHandle
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AndroidAudioRecorder(
    private val context: Context,
    private val onAudioFocusLost: () -> Unit,
) : AudioRecorderPort {

    private val recording = AtomicBoolean(false)
    private val writeError = AtomicReference<Throwable?>(null)
    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null
    private var focusRequest: AudioFocusRequest? = null
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (!recording.get()) return@OnAudioFocusChangeListener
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

        requestFocus()
        writeError.set(null)
        recording.set(true)

        try {
            record.startRecording()
        } catch (t: Throwable) {
            recording.set(false)
            abandonFocus()
            record.release()
            throw t
        }

        audioRecord = record
        readerThread = Thread({
            val buffer = ByteArray(bufferSize)
            try {
                FileOutputStream(handle.absolutePath).use { output ->
                    while (recording.get()) {
                        val read = record.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            output.write(buffer, 0, read)
                        } else if (read < 0 && recording.get()) {
                            writeError.compareAndSet(null, IllegalStateException("Error AudioRecord.read: $read"))
                            break
                        }
                    }
                    output.flush()
                }
            } catch (e: IOException) {
                writeError.compareAndSet(null, e)
            }
        }, "dicta-audio-reader").apply { start() }
    }

    override fun stop() {
        recording.set(false)
        val record = audioRecord
        audioRecord = null
        val thread = readerThread
        readerThread = null

        try {
            if (record != null) {
                runCatching { record.stop() }
                thread?.join(1_000L)
                record.release()
            }
        } finally {
            abandonFocus()
        }

        writeError.getAndSet(null)?.let { throw it }
    }

    private fun requestFocus() {
        val manager = audioManager ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = request
        manager.requestAudioFocus(request)
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        audioManager?.abandonAudioFocusRequest(request)
    }
}
