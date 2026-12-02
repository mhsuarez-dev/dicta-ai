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
import dev.dictaai.core.dictation.TargetFieldFingerprint
import dev.dictaai.core.dictation.TargetFieldSnapshot
import dev.dictaai.core.dictation.TargetFocusPort
import dev.dictaai.session.DictaSessionController

class DictaAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        DictaSessionController.ensureInitialized(applicationContext)
        DictaSessionController.onAccessibilityServiceChanged(active = true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No se leen ni registran eventos ni contenido de pantalla en segundo plano.
    }

    override fun onInterrupt() {
        // Sin estado transitorio que limpiar al interrumpir feedback.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (activeInstance === this) {
            activeInstance = null
        }
        DictaSessionController.onAccessibilityServiceChanged(active = false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        DictaSessionController.onAccessibilityServiceChanged(active = false)
        super.onDestroy()
    }

    internal fun readFocusedFieldSnapshot(): TargetFieldSnapshot? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        try {
            if (focused == null) return null
            val raw = extractRawNodeInfo(focused)
            return NodeFieldInspector.inspect(raw)
        } finally {
            recycleCompat(focused)
            recycleCompat(root)
        }
    }

    internal fun performInsertText(
        expected: TargetFieldFingerprint,
        newText: String,
        cursorEnd: Int,
    ): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return false
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        try {
            if (focused == null) return false
            val snapshot = NodeFieldInspector.inspect(extractRawNodeInfo(focused))
                ?: return false

            if (!snapshot.isEditable ||
                snapshot.isSensitive ||
                snapshot.fingerprint == null ||
                snapshot.fingerprint != expected
            ) {
                return false
            }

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
        } finally {
            recycleCompat(focused)
            recycleCompat(root)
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

        fun isEnabled(context: Context): Boolean {
            if (activeInstance != null) return true
            val expectedComponent = ComponentName(context, DictaAccessibilityService::class.java)
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val enabledByManager = am?.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK,
            )?.any { info ->
                val svcInfo = info.resolveInfo?.serviceInfo ?: return@any false
                svcInfo.packageName == expectedComponent.packageName &&
                    svcInfo.name == expectedComponent.className
            } == true
            if (enabledByManager) return true

            val rawSetting = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
            }.getOrNull().orEmpty()
            if (rawSetting.isBlank()) return false

            val flatShort = expectedComponent.flattenToShortString()
            val flatFull = expectedComponent.flattenToString()
            return rawSetting.split(':').any { entry ->
                entry.equals(flatShort, ignoreCase = true) ||
                    entry.equals(flatFull, ignoreCase = true)
            }
        }
    }
}
