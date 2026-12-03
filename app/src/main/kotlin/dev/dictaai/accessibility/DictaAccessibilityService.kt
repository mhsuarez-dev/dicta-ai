package dev.dictaai.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.dictaai.core.dictation.TargetFieldFingerprint
import dev.dictaai.core.dictation.TargetFieldSnapshot
import dev.dictaai.core.dictation.TargetFocusPort
import dev.dictaai.session.DictaSessionController
import java.util.concurrent.atomic.AtomicInteger

enum class AccessibilityConnectionStatus {
    CONNECTED,
    ENABLED_BUT_DISCONNECTED,
    DISABLED,
}

data class AccessibilityDiagnostics(
    val isConnected: Boolean,
    val enabledInManager: Boolean,
    val enabledInSettings: Boolean,
    val createCount: Int = 0,
    val connectedCount: Int = 0,
    val unbindCount: Int = 0,
    val destroyCount: Int = 0,
) {
    val status: AccessibilityConnectionStatus
        get() = AccessibilityStatusResolver.resolve(
            isConnected = isConnected,
            enabledInManager = enabledInManager,
            enabledInSettings = enabledInSettings,
        )

    fun compactSummary(): String =
        "acc=${status.name} conn=$isConnected mgr=$enabledInManager set=$enabledInSettings " +
            "c=$createCount sc=$connectedCount ub=$unbindCount d=$destroyCount"
}

object AccessibilityStatusResolver {
    fun resolve(
        isConnected: Boolean,
        enabledInManager: Boolean,
        enabledInSettings: Boolean,
    ): AccessibilityConnectionStatus = when {
        isConnected -> AccessibilityConnectionStatus.CONNECTED
        enabledInManager || enabledInSettings -> AccessibilityConnectionStatus.ENABLED_BUT_DISCONNECTED
        else -> AccessibilityConnectionStatus.DISABLED
    }

    fun isReadyForFloating(status: AccessibilityConnectionStatus): Boolean =
        status == AccessibilityConnectionStatus.CONNECTED
}

internal interface FocusedNodeAdapter {
    fun refresh(): Boolean
    fun extractRawInfo(): RawNodeInfo
    fun performPaste(): Boolean
    fun performSetText(newText: String, cursorEnd: Int): Boolean
}

internal object AccessibilityNodeActionPolicy {
    fun pasteAtCursorWithRefresh(
        node: FocusedNodeAdapter,
        expected: TargetFieldFingerprint,
    ): Boolean {
        val refreshed = runCatching { node.refresh() }.getOrDefault(false)
        if (!refreshed) {
            return false
        }
        val snapshot = NodeFieldInspector.inspect(node.extractRawInfo()) ?: return false
        if (!snapshot.isEditable ||
            snapshot.isSensitive ||
            snapshot.fingerprint == null ||
            snapshot.fingerprint != expected
        ) {
            return false
        }
        return runCatching { node.performPaste() }.getOrDefault(false)
    }

    fun insertTextWithRefresh(
        node: FocusedNodeAdapter,
        expected: TargetFieldFingerprint,
        newText: String,
        cursorEnd: Int,
    ): Boolean {
        val refreshed = runCatching { node.refresh() }.getOrDefault(false)
        if (!refreshed) {
            return false
        }
        val snapshot = NodeFieldInspector.inspect(node.extractRawInfo()) ?: return false
        if (!snapshot.isEditable ||
            snapshot.isSensitive ||
            snapshot.fingerprint == null ||
            snapshot.fingerprint != expected
        ) {
            return false
        }
        return runCatching { node.performSetText(newText, cursorEnd) }.getOrDefault(false)
    }
}

class DictaAccessibilityService : AccessibilityService() {

    override fun onCreate() {
        super.onCreate()
        createCount.incrementAndGet()
        activeInstance = this
        DictaSessionController.ensureInitialized(applicationContext)
        DictaSessionController.onAccessibilityServiceChanged(active = true)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connectedCount.incrementAndGet()
        activeInstance = this
        DictaSessionController.ensureInitialized(applicationContext)
        DictaSessionController.onAccessibilityServiceChanged(active = true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No se leen ni registran eventos ni contenido de pantalla en segundo plano.
        if (activeInstance !== this) {
            activeInstance = this
            DictaSessionController.onAccessibilityServiceChanged(active = true)
        }
    }

    override fun onInterrupt() {
        // Sin estado transitorio que limpiar al interrumpir feedback.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        unbindCount.incrementAndGet()
        if (activeInstance === this) {
            activeInstance = null
        }
        DictaSessionController.onAccessibilityServiceChanged(active = false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        destroyCount.incrementAndGet()
        if (activeInstance === this) {
            activeInstance = null
        }
        DictaSessionController.onAccessibilityServiceChanged(active = false)
        super.onDestroy()
    }

    private fun findFocusedInputNode(): AccessibilityNodeInfo? {
        val serviceFocused = runCatching {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (serviceFocused != null) {
            return resolveEditableNode(serviceFocused)
        }

        val appWindows = runCatching { windows }.getOrNull().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.isFocused || it.isActive }

        for (window in appWindows) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (focused != null) {
                if (focused !== root) {
                    recycleCompat(root)
                }
                return resolveEditableNode(focused)
            }
            recycleCompat(root)
        }

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val fallbackFocused = runCatching { activeRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (fallbackFocused !== activeRoot) {
            recycleCompat(activeRoot)
        }
        return fallbackFocused?.let { resolveEditableNode(it) }
    }

    private fun resolveEditableNode(focused: AccessibilityNodeInfo): AccessibilityNodeInfo {
        if (focused.isEditable || NodeFieldInspector.isSensitiveInputType(focused.inputType, focused.isPassword)) {
            return focused
        }
        var current: AccessibilityNodeInfo = focused
        val intermediate = mutableListOf<AccessibilityNodeInfo>()
        for (depth in 0 until 2) {
            val parent = runCatching { current.parent }.getOrNull() ?: break
            if (parent === current) {
                break
            }
            if (NodeFieldInspector.isSensitiveInputType(parent.inputType, parent.isPassword)) {
                recycleCompat(parent)
                intermediate.forEach { recycleCompat(it) }
                return focused
            }
            if (parent.isEditable) {
                recycleCompat(focused)
                intermediate.forEach { recycleCompat(it) }
                return parent
            }
            intermediate.add(parent)
            current = parent
        }
        intermediate.forEach { recycleCompat(it) }
        return focused
    }

    internal fun readFocusedFieldSnapshot(): TargetFieldSnapshot? {
        val focused = findFocusedInputNode() ?: return null
        try {
            val raw = extractRawNodeInfo(focused)
            return NodeFieldInspector.inspect(raw)
        } finally {
            recycleCompat(focused)
        }
    }

    private fun createNodeAdapter(focused: AccessibilityNodeInfo): FocusedNodeAdapter =
        object : FocusedNodeAdapter {
            override fun refresh(): Boolean =
                runCatching { focused.refresh() }.getOrDefault(false)

            override fun extractRawInfo(): RawNodeInfo =
                extractRawNodeInfo(focused)

            override fun performPaste(): Boolean =
                runCatching {
                    focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }.getOrDefault(false)

            override fun performSetText(newText: String, cursorEnd: Int): Boolean {
                val setTextArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
                }
                val textSet = runCatching {
                    focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs)
                }.getOrDefault(false)

                if (!textSet) {
                    return false
                }

                val clampedCursor = cursorEnd.coerceIn(0, newText.length)
                val selectionArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, clampedCursor)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, clampedCursor)
                }
                runCatching {
                    focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
                }
                return true
            }
        }

    internal fun performInsertText(
        expected: TargetFieldFingerprint,
        newText: String,
        cursorEnd: Int,
    ): Boolean {
        val focused = findFocusedInputNode() ?: return false
        return try {
            AccessibilityNodeActionPolicy.insertTextWithRefresh(
                node = createNodeAdapter(focused),
                expected = expected,
                newText = newText,
                cursorEnd = cursorEnd,
            )
        } finally {
            recycleCompat(focused)
        }
    }

    internal fun performPasteAtCursor(expected: TargetFieldFingerprint): Boolean {
        val focused = findFocusedInputNode() ?: return false
        return try {
            AccessibilityNodeActionPolicy.pasteAtCursorWithRefresh(
                node = createNodeAdapter(focused),
                expected = expected,
            )
        } finally {
            recycleCompat(focused)
        }
    }

    private fun extractRawNodeInfo(node: AccessibilityNodeInfo): RawNodeInfo {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val inputType = node.inputType
        val isPassword = node.isPassword
        val isEditable = node.isEditable
        val sensitive = NodeFieldInspector.isSensitiveInputType(inputType, isPassword)
        val exposeText = isEditable && !sensitive
        val isHint = if (exposeText && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.isShowingHintText
        } else {
            false
        }
        val supportsPaste = runCatching {
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }
        }.getOrDefault(false)

        return RawNodeInfo(
            isEditable = isEditable,
            isPassword = isPassword,
            inputType = inputType,
            packageName = node.packageName?.toString(),
            windowId = node.windowId,
            viewIdResourceName = node.viewIdResourceName,
            className = node.className?.toString(),
            boundsKey = "${rect.left},${rect.top},${rect.right},${rect.bottom}",
            text = if (exposeText) node.text?.toString() else null,
            selectionStart = if (exposeText) node.textSelectionStart else -1,
            selectionEnd = if (exposeText) node.textSelectionEnd else -1,
            isShowingHintText = isHint,
            supportsPasteAction = supportsPaste,
        )
    }

    private fun recycleCompat(node: AccessibilityNodeInfo?) {
        if (node == null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    companion object : TargetFocusPort {
        @Volatile
        private var activeInstance: DictaAccessibilityService? = null

        private val createCount = AtomicInteger(0)
        private val connectedCount = AtomicInteger(0)
        private val unbindCount = AtomicInteger(0)
        private val destroyCount = AtomicInteger(0)

        override fun currentFocusedField(): TargetFieldSnapshot? {
            return activeInstance?.readFocusedFieldSnapshot()
        }

        override fun isAccessibilityActive(): Boolean {
            return activeInstance != null
        }

        override fun insertText(
            expected: TargetFieldFingerprint,
            newText: String,
            cursorEnd: Int,
        ): Boolean {
            return activeInstance?.performInsertText(expected, newText, cursorEnd) ?: false
        }

        override fun pasteAtCursor(expected: TargetFieldFingerprint): Boolean {
            return activeInstance?.performPasteAtCursor(expected) ?: false
        }

        fun inspectDiagnostics(context: Context): AccessibilityDiagnostics {
            val isConnected = activeInstance != null
            val expectedComponent = ComponentName(context, DictaAccessibilityService::class.java)
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val enabledInManager = runCatching {
                am?.getEnabledAccessibilityServiceList(
                    AccessibilityServiceInfo.FEEDBACK_ALL_MASK,
                )?.any { info ->
                    val svcInfo = info.resolveInfo?.serviceInfo ?: return@any false
                    svcInfo.packageName == expectedComponent.packageName &&
                        svcInfo.name == expectedComponent.className
                } == true
            }.getOrDefault(false)

            val rawSetting = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
            }.getOrNull().orEmpty()

            val enabledInSettings = if (rawSetting.isBlank()) {
                false
            } else {
                val flatShort = expectedComponent.flattenToShortString()
                val flatFull = expectedComponent.flattenToString()
                rawSetting.split(':').any { entry ->
                    entry.equals(flatShort, ignoreCase = true) ||
                        entry.equals(flatFull, ignoreCase = true)
                }
            }

            return AccessibilityDiagnostics(
                isConnected = isConnected,
                enabledInManager = enabledInManager,
                enabledInSettings = enabledInSettings,
                createCount = createCount.get(),
                connectedCount = connectedCount.get(),
                unbindCount = unbindCount.get(),
                destroyCount = destroyCount.get(),
            )
        }

        fun isEnabled(context: Context): Boolean {
            return AccessibilityStatusResolver.isReadyForFloating(inspectDiagnostics(context).status)
        }
    }
}
