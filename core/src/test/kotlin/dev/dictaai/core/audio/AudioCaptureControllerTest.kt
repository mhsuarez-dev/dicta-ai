package dev.dictaai.core.audio

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AudioCaptureControllerTest {

    @Test
    fun `descarta y borra audio si stop ocurre en 499 ms y conserva en 500 ms exactos`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        assertEquals(CaptureState.Idle, controller.state)

        val shortStart = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(499L)
        val shortStop = controller.stop()

        assertEquals(CaptureState.Discarded(DiscardReason.TOO_SHORT), shortStop)
        assertEquals(CaptureState.Discarded(DiscardReason.TOO_SHORT), controller.state)
        assertFalse(store.exists(shortStart.audioId))
        assertEquals(1, recorder.stopCalls)

        val validStart = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(500L)
        val validStop = controller.stop()

        val expectedHandle = store.resolve(validStart.audioId)
        val expectedCompleted = CaptureState.Completed(
            handle = expectedHandle,
            durationMs = 500L,
            stopReason = StopReason.USER_STOP,
        )
        assertEquals(expectedCompleted, validStop)
        assertEquals(expectedCompleted, controller.state)
        assertTrue(store.exists(validStart.audioId))
        assertEquals(
            AudioFormatSpec(sampleRateHz = 16_000, channels = 1, bitsPerSample = 16),
            expectedHandle.format,
        )
        assertEquals(2, recorder.stopCalls)
    }

    @Test
    fun `activa aviso previo exactamente a los 270000 ms y corta automaticamente en 300000 ms acotando exceso`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val started = controller.start(hasMicPermission = true) as CaptureStartResult.Started

        assertEquals(
            CaptureState.Recording(started.audioId, 269_999L, warningActive = false),
            controller.onTick(269_999L),
        )
        assertEquals(
            CaptureState.Recording(started.audioId, 270_000L, warningActive = true),
            controller.onTick(270_000L),
        )
        assertEquals(
            CaptureState.Recording(started.audioId, 299_999L, warningActive = true),
            controller.onTick(299_999L),
        )
        assertEquals(0, recorder.stopCalls)

        val cappedStop = controller.onTick(300_001L)
        val expectedCompleted = CaptureState.Completed(
            handle = store.resolve(started.audioId),
            durationMs = 300_000L,
            stopReason = StopReason.MAX_DURATION_REACHED,
        )
        assertEquals(expectedCompleted, cappedStop)
        assertEquals(expectedCompleted, controller.state)
        assertEquals(1, recorder.stopCalls)
        assertTrue(store.exists(started.audioId))
    }

    @Test
    fun `pierde AudioFocus conserva audio desde 500 ms y descarta borrando si es menor a 500 ms`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val shortStart = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(499L)
        val shortFocusLoss = controller.onAudioFocusLost()

        assertEquals(CaptureState.Discarded(DiscardReason.TOO_SHORT), shortFocusLoss)
        assertEquals(CaptureState.Discarded(DiscardReason.TOO_SHORT), controller.state)
        assertFalse(store.exists(shortStart.audioId))
        assertEquals(1, recorder.stopCalls)

        val validStart = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(500L)
        val validFocusLoss = controller.onAudioFocusLost()

        val expectedCompleted = CaptureState.Completed(
            handle = store.resolve(validStart.audioId),
            durationMs = 500L,
            stopReason = StopReason.AUDIO_FOCUS_LOST,
        )
        assertEquals(expectedCompleted, validFocusLoss)
        assertEquals(expectedCompleted, controller.state)
        assertTrue(store.exists(validStart.audioId))
        assertEquals(2, recorder.stopCalls)
    }

    @Test
    fun `consumeAndDelete conserva audio en fallo del consumidor para reintentar y borra al tener exito o en discardPending`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val first = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(1_200L)
        val firstCompleted = controller.stop() as CaptureState.Completed

        assertThrows(RuntimeException::class.java) {
            controller.consumeAndDelete<String> {
                throw RuntimeException("fallo temporal de STT")
            }
        }
        assertTrue(store.exists(first.audioId))
        assertEquals(firstCompleted, controller.state)

        val result = controller.consumeAndDelete { handle -> "transcrito:${handle.audioId}" }
        assertEquals("transcrito:${first.audioId}", result)
        assertFalse(store.exists(first.audioId))
        assertEquals(CaptureState.Idle, controller.state)

        val second = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(800L)
        val secondCompleted = controller.stop() as CaptureState.Completed

        assertThrows(RuntimeException::class.java) {
            controller.consumeAndDelete<Unit> {
                throw RuntimeException("fallo definitivo")
            }
        }
        assertTrue(store.exists(second.audioId))
        assertEquals(secondCompleted, controller.state)

        val discardedState = controller.discardPending()
        assertEquals(CaptureState.Idle, discardedState)
        assertEquals(CaptureState.Idle, controller.state)
        assertFalse(store.exists(second.audioId))
    }

    @Test
    fun `cancel detiene grabacion borra archivo efimero y permite reiniciar desde Discarded o Failed`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val first = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(1_000L)
        val cancelResult = controller.cancel()

        assertEquals(CaptureState.Discarded(DiscardReason.USER_CANCELLED), cancelResult)
        assertEquals(CaptureState.Discarded(DiscardReason.USER_CANCELLED), controller.state)
        assertEquals(1, recorder.stopCalls)
        assertFalse(store.exists(first.audioId))

        val restartFromDiscarded = controller.start(hasMicPermission = true)
        assertTrue(restartFromDiscarded is CaptureStartResult.Started)
        controller.cancel()

        val failedStart = controller.start(hasMicPermission = false)
        assertEquals(CaptureStartResult.Failed(CaptureError.PERMISSION_DENIED), failedStart)
        assertEquals(CaptureState.Failed(CaptureError.PERMISSION_DENIED), controller.state)

        val restartFromFailed = controller.start(hasMicPermission = true)
        assertTrue(restartFromFailed is CaptureStartResult.Started)
        assertTrue(controller.state is CaptureState.Recording)
    }

    @Test
    fun `bloquea doble grabacion simultanea y bloquea nuevo inicio mientras exista audio Completed sin consumir`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val started = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(600L)

        val concurrentStart = controller.start(hasMicPermission = true)
        assertEquals(CaptureStartResult.AlreadyRecording, concurrentStart)
        assertEquals(1, store.createdIds.size)
        assertEquals(1, recorder.startCalls)
        assertEquals(
            CaptureState.Recording(started.audioId, 600L, warningActive = false),
            controller.state,
        )

        val completed = controller.stop() as CaptureState.Completed
        val pendingStart = controller.start(hasMicPermission = true)

        assertEquals(CaptureStartResult.PendingAudioUnconsumed, pendingStart)
        assertEquals(1, store.createdIds.size)
        assertTrue(store.exists(started.audioId))
        assertEquals(completed, controller.state)
    }

    @Test
    fun `ignora ticks negativos o regresivos sin retroceder duracion ni corromper limites`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val started = controller.start(hasMicPermission = true) as CaptureStartResult.Started

        assertEquals(
            CaptureState.Recording(started.audioId, 0L, warningActive = false),
            controller.onTick(-1L),
        )
        assertEquals(
            CaptureState.Recording(started.audioId, 2_000L, warningActive = false),
            controller.onTick(2_000L),
        )
        assertEquals(
            CaptureState.Recording(started.audioId, 2_000L, warningActive = false),
            controller.onTick(1_500L),
        )
        assertEquals(
            CaptureState.Recording(started.audioId, 2_000L, warningActive = false),
            controller.onTick(400L),
        )

        val stopped = controller.stop() as CaptureState.Completed
        assertEquals(2_000L, stopped.durationMs)
        assertEquals(StopReason.USER_STOP, stopped.stopReason)
    }

    @Test
    fun `rechaza inicio sin permiso o con 20971519 bytes libres sin crear archivo y permite con 20971520 bytes`() {
        val store = FakeEphemeralAudioStore(freeBytes = 20_971_519L)
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val noPermission = controller.start(hasMicPermission = false)
        assertEquals(CaptureStartResult.Failed(CaptureError.PERMISSION_DENIED), noPermission)
        assertEquals(CaptureState.Failed(CaptureError.PERMISSION_DENIED), controller.state)
        assertTrue(store.createdIds.isEmpty())
        assertEquals(0, recorder.startCalls)

        val insufficientStorage = controller.start(hasMicPermission = true)
        assertEquals(CaptureStartResult.Failed(CaptureError.INSUFFICIENT_STORAGE), insufficientStorage)
        assertEquals(CaptureState.Failed(CaptureError.INSUFFICIENT_STORAGE), controller.state)
        assertTrue(store.createdIds.isEmpty())
        assertEquals(0, recorder.startCalls)

        store.freeBytes = 20_971_520L
        val allowed = controller.start(hasMicPermission = true)
        assertTrue(allowed is CaptureStartResult.Started)
        val startedId = (allowed as CaptureStartResult.Started).audioId
        assertEquals(
            CaptureState.Recording(startedId, 0L, warningActive = false),
            controller.state,
        )
        assertEquals(1, store.createdIds.size)
        assertTrue(store.exists(startedId))
        assertEquals(1, recorder.startCalls)
    }

    @Test
    fun `borra archivo parcial y pasa a Failed si el grabador falla al iniciar o al detener`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort().apply {
            startFailure = IllegalStateException("mic ocupado")
        }
        val controller = AudioCaptureController(store, recorder)

        val startError = controller.start(hasMicPermission = true)
        assertEquals(CaptureStartResult.Failed(CaptureError.RECORDER_ERROR), startError)
        assertEquals(CaptureState.Failed(CaptureError.RECORDER_ERROR), controller.state)
        assertTrue(store.activeIds().isEmpty())

        recorder.startFailure = null
        recorder.stopFailure = IOException("error de escritura")
        assertTrue(controller.start(hasMicPermission = true) is CaptureStartResult.Started)
        controller.onTick(1_000L)

        val stopIoError = controller.stop()
        assertEquals(CaptureState.Failed(CaptureError.STORAGE_IO_ERROR), stopIoError)
        assertEquals(CaptureState.Failed(CaptureError.STORAGE_IO_ERROR), controller.state)
        assertTrue(store.activeIds().isEmpty())

        recorder.stopFailure = IllegalStateException("fallo al detener grabador")
        assertTrue(controller.start(hasMicPermission = true) is CaptureStartResult.Started)
        controller.onTick(1_000L)

        val stopRecorderError = controller.stop()
        assertEquals(CaptureState.Failed(CaptureError.RECORDER_ERROR), stopRecorderError)
        assertEquals(CaptureState.Failed(CaptureError.RECORDER_ERROR), controller.state)
        assertTrue(store.activeIds().isEmpty())
    }

    @Test
    fun `corta automaticamente en el borde exacto de 300000 ms`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val started = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        val exactStop = controller.onTick(300_000L)

        val expectedCompleted = CaptureState.Completed(
            handle = store.resolve(started.audioId),
            durationMs = 300_000L,
            stopReason = StopReason.MAX_DURATION_REACHED,
        )
        assertEquals(expectedCompleted, exactStop)
        assertEquals(expectedCompleted, controller.state)
        assertEquals(1, recorder.stopCalls)
        assertTrue(store.exists(started.audioId))
    }

    @Test
    fun `fallo IOException en store create pasa a Failed STORAGE_IO_ERROR sin iniciar grabador`() {
        val store = FakeEphemeralAudioStore().apply {
            createFailure = IOException("no se pudo crear archivo")
        }
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val result = controller.start(hasMicPermission = true)

        assertEquals(CaptureStartResult.Failed(CaptureError.STORAGE_IO_ERROR), result)
        assertEquals(CaptureState.Failed(CaptureError.STORAGE_IO_ERROR), controller.state)
        assertEquals(0, recorder.startCalls)
    }

    @Test
    fun `onRecorderError en medio de grabacion detiene grabador borra parcial y pasa a Failed`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val first = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(1_500L)
        controller.onRecorderError(IOException("disco lleno"))

        assertEquals(1, recorder.stopCalls)
        assertFalse(store.exists(first.audioId))
        assertTrue(store.activeIds().isEmpty())
        assertEquals(CaptureState.Failed(CaptureError.STORAGE_IO_ERROR), controller.state)

        val second = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(2_000L)
        controller.onRecorderError(IllegalStateException("mic fail"))

        assertEquals(2, recorder.stopCalls)
        assertFalse(store.exists(second.audioId))
        assertTrue(store.activeIds().isEmpty())
        assertEquals(CaptureState.Failed(CaptureError.RECORDER_ERROR), controller.state)
    }

    @Test
    fun `consumeAndDelete bloquea doble consumo concurrente difiere discardPending y usa purgeOrphans si delete falla`() {
        val store = FakeEphemeralAudioStore()
        val recorder = FakeAudioRecorderPort()
        val controller = AudioCaptureController(store, recorder)

        val first = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(1_000L)
        controller.stop()

        assertThrows(RuntimeException::class.java) {
            controller.consumeAndDelete<Unit> { handle ->
                assertThrows(IllegalStateException::class.java) {
                    controller.consumeAndDelete { "reentrante" }
                }
                controller.discardPending()
                assertTrue(store.exists(handle.audioId))
                throw RuntimeException("fallo dentro del consumidor")
            }
        }
        assertFalse(store.exists(first.audioId))
        assertEquals(CaptureState.Idle, controller.state)

        val second = controller.start(hasMicPermission = true) as CaptureStartResult.Started
        controller.onTick(1_200L)
        controller.stop()
        store.deleteReturnsFalse = true

        val output = controller.consumeAndDelete { handle -> "ok:${handle.audioId}" }
        assertEquals("ok:${second.audioId}", output)
        assertTrue(store.purgeOrphansCalls >= 1)
        assertEquals(CaptureState.Idle, controller.state)
    }

    private class FakeEphemeralAudioStore(
        var freeBytes: Long = 100_000_000L,
    ) : EphemeralAudioStore {
        private var nextSeq = 1
        private val files = linkedMapOf<String, EphemeralAudioHandle>()
        val createdIds = mutableListOf<String>()
        var createFailure: Throwable? = null
        var deleteReturnsFalse: Boolean = false
        var purgeOrphansCalls: Int = 0

        override fun create(): EphemeralAudioHandle {
            createFailure?.let { throw it }
            val id = "audio-${nextSeq++}"
            val handle = EphemeralAudioHandle(
                audioId = id,
                absolutePath = "/tmp/ephemeral_audio/$id.pcm",
                format = AudioFormatSpec(),
            )
            files[id] = handle
            createdIds.add(id)
            return handle
        }

        override fun resolve(audioId: String): EphemeralAudioHandle {
            return files[audioId] ?: throw IllegalArgumentException("Audio no encontrado: $audioId")
        }

        override fun delete(audioId: String): Boolean {
            if (deleteReturnsFalse) return false
            return files.remove(audioId) != null
        }

        override fun availableBytes(): Long = freeBytes

        override fun purgeOrphans(): Int {
            purgeOrphansCalls++
            val count = files.size
            files.clear()
            return count
        }

        fun exists(audioId: String): Boolean = files.containsKey(audioId)

        fun activeIds(): Set<String> = files.keys.toSet()
    }

    private class FakeAudioRecorderPort : AudioRecorderPort {
        var startCalls = 0
        var stopCalls = 0
        var startFailure: Throwable? = null
        var stopFailure: Throwable? = null

        override fun start(handle: EphemeralAudioHandle) {
            startCalls++
            startFailure?.let { throw it }
        }

        override fun stop() {
            stopCalls++
            stopFailure?.let { throw it }
        }
    }
}
