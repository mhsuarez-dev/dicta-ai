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
import kotlin.math.hypot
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

object OverlayAppearancePolicy {
    const val MIN_IDLE_OPACITY: Float = 0.15f
    const val DEFAULT_IDLE_OPACITY: Float = 0.40f
    const val MAX_IDLE_OPACITY: Float = 1.0f

    fun clampIdleOpacity(value: Float): Float =
        if (value.isNaN() || value.isInfinite()) {
            DEFAULT_IDLE_OPACITY
        } else {
            value.coerceIn(MIN_IDLE_OPACITY, MAX_IDLE_OPACITY)
        }

    fun effectiveAlpha(
        isIdle: Boolean,
        isDragging: Boolean,
        configuredIdleOpacity: Float,
    ): Float = if (isIdle && !isDragging) {
        clampIdleOpacity(configuredIdleOpacity)
    } else {
        MAX_IDLE_OPACITY
    }
}

object DismissZoneGeometry {
    fun buildDismissZoneFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    fun isInsideDismissZone(
        buttonCenterX: Float,
        buttonCenterY: Float,
        zoneCenterX: Float,
        zoneCenterY: Float,
        radiusPx: Float,
    ): Boolean {
        if (radiusPx < 0f ||
            buttonCenterX.isNaN() ||
            buttonCenterY.isNaN() ||
            zoneCenterX.isNaN() ||
            zoneCenterY.isNaN() ||
            radiusPx.isNaN()
        ) {
            return false
        }
        val dx = buttonCenterX - zoneCenterX
        val dy = buttonCenterY - zoneCenterY
        return hypot(dx, dy) <= radiusPx
    }
}

object OverlayTranscribingPolicy {
    const val STEP_INTERVAL_MS: Long = 1_200L

    fun shouldDispatchPrimaryTap(state: FloatingDictationState): Boolean =
        state !is FloatingDictationState.Transcribing

    fun dynamicLabel(
        stepIndex: Int,
        labels: List<String>,
    ): String {
        if (labels.isEmpty()) return ""
        val safeIndex = ((stepIndex % labels.size) + labels.size) % labels.size
        return labels[safeIndex]
    }

    fun shouldRelayoutRecordingTick(
        prevState: FloatingDictationState?,
        nextState: FloatingDictationState,
    ): Boolean = !(
        prevState is FloatingDictationState.Recording &&
            nextState is FloatingDictationState.Recording &&
            prevState.warningFiveMin == nextState.warningFiveMin
        )
}

enum class CancelTapOutcome {
    ARMED,
    IGNORED_DEBOUNCE,
    CONFIRMED,
}

class CancelConfirmationPolicy(
    private val minConfirmDelayMs: Long = MIN_CONFIRM_DELAY_MS,
    private val confirmWindowMs: Long = CONFIRM_WINDOW_MS,
) {
    private var armedAtMs: Long? = null

    fun onCancelTap(nowMs: Long): CancelTapOutcome {
        val armedAt = armedAtMs
        if (armedAt == null) {
            armedAtMs = nowMs
            return CancelTapOutcome.ARMED
        }
        val elapsed = nowMs - armedAt
        if (elapsed < 0L || elapsed > confirmWindowMs) {
            armedAtMs = nowMs
            return CancelTapOutcome.ARMED
        }
        if (elapsed < minConfirmDelayMs) {
            return CancelTapOutcome.IGNORED_DEBOUNCE
        }
        armedAtMs = null
        return CancelTapOutcome.CONFIRMED
    }

    fun reset() {
        armedAtMs = null
    }

    companion object {
        const val MIN_CONFIRM_DELAY_MS: Long = 300L
        const val CONFIRM_WINDOW_MS: Long = 3_000L
    }
}

class FloatingDictationService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var overlayView: LinearLayout? = null
    private var primaryLabel: TextView? = null
    private var cancelButton: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var dismissView: TextView? = null
    private var dismissLayoutParams: WindowManager.LayoutParams? = null
    private var stateJob: Job? = null

    private var recordingStartedAtMs: Long = 0L
    private var lastObservedState: FloatingDictationState? = null
    private var currentIdleOpacity: Float = OverlayAppearancePolicy.DEFAULT_IDLE_OPACITY
    private var isDragging: Boolean = false
    private var isDismissHighlighted: Boolean = false
    private var transcribingStepIndex: Int = 0
    private val cancelConfirmationPolicy = CancelConfirmationPolicy()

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

    private val transcribingLabelRunnable = object : Runnable {
        override fun run() {
            if (lastObservedState !is FloatingDictationState.Transcribing) return
            transcribingStepIndex++
            val label = primaryLabel ?: return
            val container = overlayView ?: return
            val params = layoutParams ?: return
            label.text = OverlayTranscribingPolicy.dynamicLabel(
                stepIndex = transcribingStepIndex,
                labels = transcribingLabels(),
            )
            clampParamsToSafeBounds(params, container)
            runCatching { windowManager?.updateViewLayout(container, params) }
            mainHandler.postDelayed(this, OverlayTranscribingPolicy.STEP_INTERVAL_MS)
        }
    }

    private val resetCancelConfirmRunnable = Runnable {
        resetCancelConfirmation()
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

        currentIdleOpacity = OverlayAppearancePolicy.clampIdleOpacity(
            DictaSessionController.uiState.value.floatingIdleOpacity,
        )
        if (overlayView == null) {
            attachOverlayView()
        }
        DictaSessionController.setFloatingServiceRunning(true)

        if (stateJob == null) {
            stateJob = serviceScope.launch {
                DictaSessionController.uiState.collect { uiState ->
                    currentIdleOpacity = OverlayAppearancePolicy.clampIdleOpacity(uiState.floatingIdleOpacity)
                    renderFloatingState(uiState.floatingState)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clampAndUpdateOverlayPosition()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(transcribingLabelRunnable)
        resetCancelConfirmation()
        stateJob?.cancel()
        stateJob = null
        serviceScope.cancel()
        isDragging = false
        hideDismissZone()
        removeOverlayView()
        DictaSessionController.setFloatingServiceRunning(false)
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlayView() {
        val wm = windowManager ?: return
        val density = resources.displayMetrics.density
        val idleSizePx = (IDLE_CIRCLE_DP * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            background = buildIdleCircleDrawable()
            elevation = 8 * density
            alpha = OverlayAppearancePolicy.effectiveAlpha(
                isIdle = true,
                isDragging = false,
                configuredIdleOpacity = currentIdleOpacity,
            )
        }

        val primary = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, IDLE_ICON_SP)
            gravity = Gravity.CENTER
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
                when (cancelConfirmationPolicy.onCancelTap(SystemClock.elapsedRealtime())) {
                    CancelTapOutcome.ARMED -> {
                        text = getString(R.string.floating_cancel_confirm_label)
                        mainHandler.removeCallbacks(resetCancelConfirmRunnable)
                        mainHandler.postDelayed(
                            resetCancelConfirmRunnable,
                            CancelConfirmationPolicy.CONFIRM_WINDOW_MS,
                        )
                        this@FloatingDictationService.layoutParams?.let { activeParams ->
                            clampParamsToSafeBounds(activeParams, container)
                            runCatching { wm.updateViewLayout(container, activeParams) }
                            container.post { clampAndUpdateOverlayPosition() }
                        }
                    }

                    CancelTapOutcome.IGNORED_DEBOUNCE -> Unit

                    CancelTapOutcome.CONFIRMED -> {
                        resetCancelConfirmation()
                        DictaSessionController.onGlobalCancelRecording()
                    }
                }
            }
        }

        container.addView(primary)
        container.addView(cancelBtn)

        val safeBounds = computeSafeBounds()
        val params = WindowManager.LayoutParams(
            idleSizePx,
            idleSizePx,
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

        val dragOrTapListener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                        container.alpha = OverlayAppearancePolicy.effectiveAlpha(
                            isIdle = lastObservedState is FloatingDictationState.Idle,
                            isDragging = true,
                            configuredIdleOpacity = currentIdleOpacity,
                        )
                        showDismissZone()
                    }
                    if (isDragging) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        clampParamsToSafeBounds(params, container)
                        runCatching { wm.updateViewLayout(container, params) }
                        updateDismissZoneForButtonPosition(params, container)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        val droppedInDismissZone = isButtonInsideDismissZone(params, container)
                        isDragging = false
                        hideDismissZone()
                        if (droppedInDismissZone) {
                            stopSelf()
                        } else {
                            clampParamsToSafeBounds(params, container)
                            runCatching { wm.updateViewLayout(container, params) }
                            container.alpha = OverlayAppearancePolicy.effectiveAlpha(
                                isIdle = lastObservedState is FloatingDictationState.Idle,
                                isDragging = false,
                                configuredIdleOpacity = currentIdleOpacity,
                            )
                        }
                    } else {
                        val currentState = lastObservedState ?: FloatingDictationState.Idle
                        if (OverlayTranscribingPolicy.shouldDispatchPrimaryTap(currentState)) {
                            DictaSessionController.onGlobalPrimaryTap()
                        }
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    hideDismissZone()
                    container.alpha = OverlayAppearancePolicy.effectiveAlpha(
                        isIdle = lastObservedState is FloatingDictationState.Idle,
                        isDragging = false,
                        configuredIdleOpacity = currentIdleOpacity,
                    )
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

    private fun showDismissZone() {
        val wm = windowManager ?: return
        if (dismissView != null) return

        val density = resources.displayMetrics.density
        val zoneSize = (DISMISS_ZONE_DP * density).toInt()
        val dismissParams = WindowManager.LayoutParams(
            zoneSize,
            zoneSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            DismissZoneGeometry.buildDismissZoneFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        positionDismissParams(dismissParams, zoneSize)

        val view = TextView(this).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            background = buildDismissZoneDrawable(highlighted = false)
            elevation = 10 * density
            contentDescription = getString(R.string.floating_dismiss_zone_cd)
        }

        val added = runCatching {
            wm.addView(view, dismissParams)
            true
        }.getOrDefault(false)

        if (added) {
            dismissView = view
            dismissLayoutParams = dismissParams
            isDismissHighlighted = false
        }
    }

    private fun hideDismissZone() {
        val wm = windowManager
        val view = dismissView
        dismissView = null
        dismissLayoutParams = null
        isDismissHighlighted = false
        if (wm != null && view != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun positionDismissParams(
        dismissParams: WindowManager.LayoutParams,
        zoneSize: Int,
    ) {
        val density = resources.displayMetrics.density
        val safeBounds = computeSafeBounds()
        dismissParams.x = (safeBounds.left + safeBounds.right - zoneSize) / 2
        dismissParams.y = (safeBounds.bottom - zoneSize - (20 * density).toInt())
            .coerceAtLeast(safeBounds.top)
    }

    private fun isButtonInsideDismissZone(
        buttonParams: WindowManager.LayoutParams,
        buttonView: View,
    ): Boolean {
        val dParams = dismissLayoutParams ?: return false
        val density = resources.displayMetrics.density
        val fallbackSize = (IDLE_CIRCLE_DP * density).toInt()
        val btnWidth = buttonView.width.takeIf { it > 0 }
            ?: buttonParams.width.takeIf { it > 0 }
            ?: fallbackSize
        val btnHeight = buttonView.height.takeIf { it > 0 }
            ?: buttonParams.height.takeIf { it > 0 }
            ?: fallbackSize
        val buttonCenterX = buttonParams.x + btnWidth / 2f
        val buttonCenterY = buttonParams.y + btnHeight / 2f

        val zoneSize = dParams.width.takeIf { it > 0 } ?: (DISMISS_ZONE_DP * density).toInt()
        val zoneCenterX = dParams.x + zoneSize / 2f
        val zoneCenterY = dParams.y + zoneSize / 2f
        val radiusPx = zoneSize * 0.9f

        return DismissZoneGeometry.isInsideDismissZone(
            buttonCenterX = buttonCenterX,
            buttonCenterY = buttonCenterY,
            zoneCenterX = zoneCenterX,
            zoneCenterY = zoneCenterY,
            radiusPx = radiusPx,
        )
    }

    private fun updateDismissZoneForButtonPosition(
        buttonParams: WindowManager.LayoutParams,
        buttonView: View,
    ) {
        if (dismissView == null) return
        val inside = isButtonInsideDismissZone(buttonParams, buttonView)
        updateDismissZoneHighlight(inside)
    }

    private fun updateDismissZoneHighlight(highlighted: Boolean) {
        if (isDismissHighlighted == highlighted) return
        isDismissHighlighted = highlighted
        val view = dismissView ?: return
        view.background = buildDismissZoneDrawable(highlighted)
        val scale = if (highlighted) 1.18f else 1.0f
        view.scaleX = scale
        view.scaleY = scale
    }

    private fun removeOverlayView() {
        hideDismissZone()
        isDragging = false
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

    private fun transcribingLabels(): List<String> = listOf(
        getString(R.string.floating_transcribing_label),
        getString(R.string.floating_transcribing_step_processing),
        getString(R.string.floating_transcribing_step_almost_ready),
    )

    private fun resetCancelConfirmation() {
        mainHandler.removeCallbacks(resetCancelConfirmRunnable)
        cancelConfirmationPolicy.reset()
        val btn = cancelButton ?: return
        if (btn.text != "✕") {
            btn.text = "✕"
            val container = overlayView
            val params = layoutParams
            if (container != null && params != null) {
                clampParamsToSafeBounds(params, container)
                runCatching { windowManager?.updateViewLayout(container, params) }
            }
        }
    }

    private fun renderFloatingState(state: FloatingDictationState) {
        val prevState = lastObservedState
        val wasRecording = prevState is FloatingDictationState.Recording
        val wasTranscribing = prevState is FloatingDictationState.Transcribing
        val samePhase = (prevState is FloatingDictationState.Recording && state is FloatingDictationState.Recording) ||
            (prevState is FloatingDictationState.Transcribing && state is FloatingDictationState.Transcribing) ||
            (prevState == state)
        lastObservedState = state

        if (!samePhase) {
            resetCancelConfirmation()
        }

        val container = overlayView ?: return
        val label = primaryLabel ?: return
        val cancelBtn = cancelButton ?: return
        val params = layoutParams ?: return
        if (state is FloatingDictationState.Recording &&
            !OverlayTranscribingPolicy.shouldRelayoutRecordingTick(prevState, state)
        ) {
            label.text = getString(
                R.string.floating_recording_label,
                formatElapsed(state.elapsedMs),
            )
            return
        }

        val density = resources.displayMetrics.density
        val padH = (14 * density).toInt()
        val padV = (10 * density).toInt()

        when (state) {
            FloatingDictationState.Idle -> {
                mainHandler.removeCallbacks(tickRunnable)
                mainHandler.removeCallbacks(transcribingLabelRunnable)
                transcribingStepIndex = 0
                val idleSizePx = (IDLE_CIRCLE_DP * density).toInt()
                params.width = idleSizePx
                params.height = idleSizePx
                container.gravity = Gravity.CENTER
                container.setPadding(0, 0, 0, 0)
                container.background = buildIdleCircleDrawable()
                label.gravity = Gravity.CENTER
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, IDLE_ICON_SP)
                label.text = getString(R.string.floating_idle_label)
                cancelBtn.visibility = View.GONE
                container.alpha = OverlayAppearancePolicy.effectiveAlpha(
                    isIdle = true,
                    isDragging = isDragging,
                    configuredIdleOpacity = currentIdleOpacity,
                )
            }

            is FloatingDictationState.Recording -> {
                mainHandler.removeCallbacks(transcribingLabelRunnable)
                transcribingStepIndex = 0
                if (!wasRecording) {
                    recordingStartedAtMs = SystemClock.elapsedRealtime() - state.elapsedMs
                    mainHandler.removeCallbacks(tickRunnable)
                    mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
                }
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.height = WindowManager.LayoutParams.WRAP_CONTENT
                container.gravity = Gravity.CENTER_VERTICAL
                container.setPadding(padH, padV, padH, padV)
                val bgColor = if (state.warningFiveMin) COLOR_WARNING else COLOR_RECORDING
                container.background = buildPillDrawable(bgColor)
                label.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                label.text = getString(
                    R.string.floating_recording_label,
                    formatElapsed(state.elapsedMs),
                )
                cancelBtn.visibility = View.VISIBLE
                container.alpha = OverlayAppearancePolicy.effectiveAlpha(
                    isIdle = false,
                    isDragging = isDragging,
                    configuredIdleOpacity = currentIdleOpacity,
                )
            }

            is FloatingDictationState.Transcribing -> {
                mainHandler.removeCallbacks(tickRunnable)
                if (!wasTranscribing) {
                    transcribingStepIndex = 0
                    mainHandler.removeCallbacks(transcribingLabelRunnable)
                    mainHandler.postDelayed(
                        transcribingLabelRunnable,
                        OverlayTranscribingPolicy.STEP_INTERVAL_MS,
                    )
                }
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.height = WindowManager.LayoutParams.WRAP_CONTENT
                container.gravity = Gravity.CENTER_VERTICAL
                container.setPadding(padH, padV, padH, padV)
                container.background = buildPillDrawable(COLOR_TRANSCRIBING)
                label.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                label.text = OverlayTranscribingPolicy.dynamicLabel(
                    stepIndex = transcribingStepIndex,
                    labels = transcribingLabels(),
                )
                cancelBtn.visibility = View.VISIBLE
                container.alpha = OverlayAppearancePolicy.effectiveAlpha(
                    isIdle = false,
                    isDragging = isDragging,
                    configuredIdleOpacity = currentIdleOpacity,
                )
            }

            is FloatingDictationState.Notice -> {
                mainHandler.removeCallbacks(tickRunnable)
                mainHandler.removeCallbacks(transcribingLabelRunnable)
                transcribingStepIndex = 0
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.height = WindowManager.LayoutParams.WRAP_CONTENT
                container.gravity = Gravity.CENTER_VERTICAL
                container.setPadding(padH, padV, padH, padV)
                val bgColor = if (state.isError) COLOR_ERROR else COLOR_NOTICE
                container.background = buildPillDrawable(bgColor)
                label.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                label.text = state.message
                cancelBtn.visibility = View.GONE
                container.alpha = OverlayAppearancePolicy.effectiveAlpha(
                    isIdle = false,
                    isDragging = isDragging,
                    configuredIdleOpacity = currentIdleOpacity,
                )
            }
        }
        clampParamsToSafeBounds(params, container)
        runCatching { windowManager?.updateViewLayout(container, params) }
        container.post { clampAndUpdateOverlayPosition() }
    }

    private fun clampAndUpdateOverlayPosition() {
        val wm = windowManager ?: return
        val view = overlayView ?: return
        val params = layoutParams ?: return
        clampParamsToSafeBounds(params, view)
        runCatching { wm.updateViewLayout(view, params) }

        val dView = dismissView
        val dParams = dismissLayoutParams
        if (dView != null && dParams != null) {
            val zoneSize = dParams.width.takeIf { it > 0 }
                ?: (DISMISS_ZONE_DP * resources.displayMetrics.density).toInt()
            positionDismissParams(dParams, zoneSize)
            runCatching { wm.updateViewLayout(dView, dParams) }
        }
    }

    private fun clampParamsToSafeBounds(
        params: WindowManager.LayoutParams,
        view: View,
    ) {
        val safeBounds = computeSafeBounds()
        val width = if (params.width > 0) params.width else view.width.takeIf { it > 0 } ?: 160
        val height = if (params.height > 0) params.height else view.height.takeIf { it > 0 } ?: 64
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

    private fun buildIdleCircleDrawable(): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_IDLE)
            setStroke((1.5f * density).toInt().coerceAtLeast(1), COLOR_IDLE_BORDER)
        }
    }

    private fun buildDismissZoneDrawable(highlighted: Boolean): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (highlighted) COLOR_DISMISS_ACTIVE else COLOR_DISMISS_IDLE)
            setStroke(
                (2f * density).toInt().coerceAtLeast(1),
                if (highlighted) Color.WHITE else COLOR_DISMISS_BORDER,
            )
        }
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
        private const val IDLE_CIRCLE_DP = 42f
        private const val IDLE_ICON_SP = 18f
        private const val DISMISS_ZONE_DP = 56f

        private const val COLOR_IDLE = 0xE61F2937.toInt()
        private const val COLOR_IDLE_BORDER = 0x66FFFFFF
        private const val COLOR_DISMISS_IDLE = 0xCC1F2937.toInt()
        private const val COLOR_DISMISS_BORDER = 0x99FFFFFF.toInt()
        private const val COLOR_DISMISS_ACTIVE = 0xFFDC2626.toInt()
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
