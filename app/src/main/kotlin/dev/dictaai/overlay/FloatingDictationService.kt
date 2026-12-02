package dev.dictaai.overlay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.dictaai.MainActivity
import dev.dictaai.R
import dev.dictaai.core.dictation.FloatingDictationState
import dev.dictaai.session.DictaSessionController
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

object OverlayWindowConfig {
    fun buildLayoutFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
}

class FloatingDictationService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var overlayView: LinearLayout? = null
    private var primaryLabel: TextView? = null
    private var cancelButton: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var stateJob: Job? = null

    private var recordingStartedAtMs: Long = 0L
    private var lastObservedState: FloatingDictationState? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (lastObservedState !is FloatingDictationState.Recording) return
            val elapsed = (SystemClock.elapsedRealtime() - recordingStartedAtMs).coerceAtLeast(0L)
            val updated = DictaSessionController.onGlobalCaptureTick(elapsed)
            if (updated is FloatingDictationState.Recording) {
                mainHandler.postDelayed(this, TICK_INTERVAL_MS)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DictaSessionController.ensureInitialized(applicationContext)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic || !Settings.canDrawOverlays(this)) {
            DictaSessionController.setFloatingServiceRunning(false)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val startedForeground = runCatching {
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgType)
        }.isSuccess

        if (!startedForeground) {
            DictaSessionController.setFloatingServiceRunning(false)
            stopSelf()
            return START_NOT_STICKY
        }

        if (overlayView == null) {
            attachOverlayView()
        }
        DictaSessionController.setFloatingServiceRunning(true)

        if (stateJob == null) {
            stateJob = serviceScope.launch {
                DictaSessionController.uiState.collect { uiState ->
                    renderFloatingState(uiState.floatingState)
                }
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clampAndUpdateOverlayPosition()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(tickRunnable)
        stateJob?.cancel()
        stateJob = null
        serviceScope.cancel()
        removeOverlayView()
        DictaSessionController.setFloatingServiceRunning(false)
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlayView() {
        val wm = windowManager ?: return
        val density = resources.displayMetrics.density
        val padH = (14 * density).toInt()
        val padV = (10 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
            background = buildPillDrawable(COLOR_IDLE)
            elevation = 8 * density
        }

        val primary = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (220 * density).toInt()
            text = getString(R.string.floating_idle_label)
        }

        val cancelBtn = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            text = "✕"
            setPadding((12 * density).toInt(), 0, (2 * density).toInt(), 0)
            visibility = View.GONE
            contentDescription = getString(R.string.floating_cancel_cd)
            setOnClickListener {
                DictaSessionController.onGlobalCancelRecording()
            }
        }

        container.addView(primary)
        container.addView(cancelBtn)

        val safeBounds = computeSafeBounds()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            OverlayWindowConfig.buildLayoutFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safeBounds.left + (16 * density).toInt()
            y = safeBounds.top + (120 * density).toInt()
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragging = false

        val dragOrTapListener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        clampParamsToSafeBounds(params, container)
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        DictaSessionController.onGlobalPrimaryTap()
                    }
                    true
                }

                else -> false
            }
        }

        container.setOnTouchListener(dragOrTapListener)
        primary.setOnTouchListener(dragOrTapListener)
        container.setOnApplyWindowInsetsListener { _, insets ->
            clampAndUpdateOverlayPosition()
            insets
        }

        val added = runCatching {
            wm.addView(container, params)
            true
        }.getOrDefault(false)

        if (added) {
            overlayView = container
            primaryLabel = primary
            cancelButton = cancelBtn
            layoutParams = params
            container.post { clampAndUpdateOverlayPosition() }
        }
    }

    private fun removeOverlayView() {
        val wm = windowManager
        val view = overlayView
        overlayView = null
        primaryLabel = null
        cancelButton = null
        layoutParams = null
        if (wm != null && view != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun renderFloatingState(state: FloatingDictationState) {
        val wasRecording = lastObservedState is FloatingDictationState.Recording
        lastObservedState = state

        val container = overlayView ?: return
        val label = primaryLabel ?: return
        val cancelBtn = cancelButton ?: return

        when (state) {
            FloatingDictationState.Idle -> {
                mainHandler.removeCallbacks(tickRunnable)
                container.background = buildPillDrawable(COLOR_IDLE)
                label.text = getString(R.string.floating_idle_label)
                cancelBtn.visibility = View.GONE
            }

            is FloatingDictationState.Recording -> {
                if (!wasRecording) {
                    recordingStartedAtMs = SystemClock.elapsedRealtime() - state.elapsedMs
                    mainHandler.removeCallbacks(tickRunnable)
                    mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
                }
                val bgColor = if (state.warningFiveMin) COLOR_WARNING else COLOR_RECORDING
                container.background = buildPillDrawable(bgColor)
                label.text = getString(
                    R.string.floating_recording_label,
                    formatElapsed(state.elapsedMs),
                )
                cancelBtn.visibility = View.VISIBLE
            }

            FloatingDictationState.Transcribing -> {
                mainHandler.removeCallbacks(tickRunnable)
                container.background = buildPillDrawable(COLOR_TRANSCRIBING)
                label.text = getString(R.string.floating_transcribing_label)
                cancelBtn.visibility = View.GONE
            }

            is FloatingDictationState.Notice -> {
                mainHandler.removeCallbacks(tickRunnable)
                val bgColor = if (state.isError) COLOR_ERROR else COLOR_NOTICE
                container.background = buildPillDrawable(bgColor)
                label.text = state.message
                cancelBtn.visibility = View.GONE
            }
        }
        container.post { clampAndUpdateOverlayPosition() }
    }

    private fun clampAndUpdateOverlayPosition() {
        val wm = windowManager ?: return
        val view = overlayView ?: return
        val params = layoutParams ?: return
        clampParamsToSafeBounds(params, view)
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun clampParamsToSafeBounds(
        params: WindowManager.LayoutParams,
        view: View,
    ) {
        val safeBounds = computeSafeBounds()
        val width = view.width.takeIf { it > 0 } ?: 160
        val height = view.height.takeIf { it > 0 } ?: 64
        val minX = safeBounds.left
        val maxX = (safeBounds.right - width).coerceAtLeast(minX)
        val minY = safeBounds.top
        val maxY = (safeBounds.bottom - height).coerceAtLeast(minY)
        params.x = params.x.coerceIn(minX, maxX)
        params.y = params.y.coerceIn(minY, maxY)
    }

    private fun computeSafeBounds(): Rect {
        val wm = windowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val bounds = Rect(metrics.bounds)
            val insets = metrics.windowInsets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.ime() or
                    WindowInsets.Type.displayCutout(),
            )
            return Rect(
                bounds.left + insets.left,
                bounds.top + insets.top,
                (bounds.right - insets.right).coerceAtLeast(bounds.left + insets.left + 1),
                (bounds.bottom - insets.bottom).coerceAtLeast(bounds.top + insets.top + 1),
            )
        }
        val dm: DisplayMetrics = resources.displayMetrics
        val marginTop = (32 * dm.density).toInt()
        val marginBottom = (48 * dm.density).toInt()
        return Rect(
            0,
            marginTop,
            dm.widthPixels,
            (dm.heightPixels - marginBottom).coerceAtLeast(marginTop + 1),
        )
    }

    private fun buildPillDrawable(color: Int): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24 * density
            setColor(color)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.floating_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.floating_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, FloatingDictationService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.floating_notification_title))
            .setContentText(getString(R.string.floating_notification_text))
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.floating_notification_stop), stopPending)
            .build()
    }

    private fun formatElapsed(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs / 1_000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    companion object {
        const val ACTION_STOP = "dev.dictaai.action.STOP_FLOATING"
        private const val CHANNEL_ID = "dicta_floating_channel"
        private const val NOTIFICATION_ID = 3001
        private const val TICK_INTERVAL_MS = 100L

        private const val COLOR_IDLE = 0xE61F2937.toInt()
        private const val COLOR_RECORDING = 0xE6DC2626.toInt()
        private const val COLOR_WARNING = 0xE6D97706.toInt()
        private const val COLOR_TRANSCRIBING = 0xE62563EB.toInt()
        private const val COLOR_NOTICE = 0xE60F766E.toInt()
        private const val COLOR_ERROR = 0xE6991B1B.toInt()

        fun start(context: Context) {
            val intent = Intent(context, FloatingDictationService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingDictationService::class.java))
        }
    }
}
