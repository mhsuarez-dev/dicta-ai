package dev.dictaai.overlay

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import dev.dictaai.core.dictation.ClipboardFallbackPort
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ClipboardClearScheduler(
    private val readCurrentClip: () -> String?,
    private val clearClip: () -> Unit,
    private val scheduleTask: (delayMs: Long, action: () -> Unit) -> Any?,
    private val cancelTask: (handle: Any?) -> Unit,
) {
    private val lock = Any()
    private var pendingHandle: Any? = null
    private var pendingExpectedText: String? = null
    private var generation: Long = 0L

    fun onFallbackCopied(
        expectedText: String,
        delayMs: Long = DEFAULT_CLEAR_DELAY_MS,
    ) {
        val previousHandle: Any?
        val token: Long
        synchronized(lock) {
            previousHandle = pendingHandle
            pendingHandle = null
            pendingExpectedText = expectedText
            token = ++generation
        }
        if (previousHandle != null) {
            runCatching { cancelTask(previousHandle) }
        }
        val newHandle = scheduleTask(delayMs) {
            executeIfCurrent(token, expectedText)
        }
        synchronized(lock) {
            if (generation == token) {
                pendingHandle = newHandle
            } else if (newHandle != null) {
                runCatching { cancelTask(newHandle) }
            }
        }
    }

    fun cancelPendingOnly() {
        val handle: Any?
        synchronized(lock) {
            generation++
            handle = pendingHandle
            pendingHandle = null
            pendingExpectedText = null
        }
        if (handle != null) {
            runCatching { cancelTask(handle) }
        }
    }

    fun onServiceStopping() {
        val handle: Any?
        val expected: String?
        synchronized(lock) {
            generation++
            handle = pendingHandle
            expected = pendingExpectedText
            pendingHandle = null
            pendingExpectedText = null
        }
        if (handle != null) {
            runCatching { cancelTask(handle) }
        }
        if (expected != null) {
            clearIfMatchingOrUnreadable(expected)
        }
    }

    private fun executeIfCurrent(
        token: Long,
        expectedText: String,
    ) {
        val shouldClear = synchronized(lock) {
            if (generation != token || pendingExpectedText != expectedText) {
                false
            } else {
                pendingHandle = null
                pendingExpectedText = null
                true
            }
        }
        if (shouldClear) {
            clearIfMatchingOrUnreadable(expectedText)
        }
    }

    private fun clearIfMatchingOrUnreadable(expectedText: String) {
        val current = runCatching { readCurrentClip() }.getOrNull()
        if (current == null || current == expectedText) {
            runCatching { clearClip() }
        }
    }

    companion object {
        const val DEFAULT_CLEAR_DELAY_MS: Long = 15_000L
    }
}

class AndroidClipboardFallback(
    context: Context,
) : ClipboardFallbackPort {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val clipboardManager: ClipboardManager?
        get() = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    private val scheduler = ClipboardClearScheduler(
        readCurrentClip = {
            runCatching {
                val clip = clipboardManager?.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0)?.text?.toString()
                } else {
                    null
                }
            }.getOrNull()
        },
        clearClip = {
            runCatching {
                val manager = clipboardManager ?: return@runCatching
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    manager.clearPrimaryClip()
                } else {
                    manager.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        },
        scheduleTask = { delayMs, action ->
            val runnable = Runnable { action() }
            mainHandler.postDelayed(runnable, delayMs)
            runnable
        },
        cancelTask = { handle ->
            val runnable = handle as? Runnable ?: return@ClipboardClearScheduler
            mainHandler.removeCallbacks(runnable)
        },
    )

    override fun copySensitive(text: String) {
        val writeClip = {
            runCatching {
                val manager = clipboardManager ?: return@runCatching
                val clip = ClipData.newPlainText("dicta-ai", text)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                manager.setPrimaryClip(clip)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            writeClip()
            return
        }
        val latch = CountDownLatch(1)
        val posted = mainHandler.post {
            try {
                writeClip()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching {
                latch.await(COPY_MAIN_LOOPER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    override fun scheduleClearAfter(
        delayMs: Long,
        expectedText: String,
    ) {
        scheduler.onFallbackCopied(expectedText = expectedText, delayMs = delayMs)
    }

    override fun cancelPendingClear() {
        scheduler.cancelPendingOnly()
    }

    fun onServiceStopping() {
        scheduler.onServiceStopping()
    }

    private companion object {
        const val COPY_MAIN_LOOPER_TIMEOUT_MS: Long = 1_500L
    }
}
