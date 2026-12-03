package dev.dictaai.accessibility

import android.text.InputType
import dev.dictaai.core.dictation.TargetFieldFingerprint
import dev.dictaai.core.dictation.TargetFieldSnapshot

data class RawNodeInfo(
    val isEditable: Boolean,
    val isPassword: Boolean,
    val inputType: Int,
    val packageName: String?,
    val windowId: Int,
    val viewIdResourceName: String?,
    val className: String?,
    val boundsKey: String,
    val text: String?,
    val selectionStart: Int,
    val selectionEnd: Int,
    val isShowingHintText: Boolean,
    val supportsPasteAction: Boolean = false,
)

object NodeFieldInspector {

    private val WEB_BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "com.microsoft.emmx",
        "com.brave.browser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.sec.android.app.sbrowser",
        "com.vivaldi.browser",
        "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser",
        "com.ecosia.android",
        "app.vanadium.browser",
    )

    fun isWebInsertionEnvironment(
        packageName: String?,
        className: String?,
    ): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg in WEB_BROWSER_PACKAGES) return true

        val cls = className?.trim().orEmpty()
        return cls.contains("WebView", ignoreCase = true)
    }

    fun isSensitiveInputType(
        inputType: Int,
        isPasswordFlag: Boolean,
    ): Boolean {
        if (isPasswordFlag) return true

        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION

        return when (inputClass) {
            InputType.TYPE_CLASS_NUMBER -> {
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            }

            InputType.TYPE_CLASS_TEXT, 0 -> {
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            }

            else -> false
        }
    }

    fun inspect(raw: RawNodeInfo?): TargetFieldSnapshot? {
        if (raw == null) return null

        val sensitive = isSensitiveInputType(raw.inputType, raw.isPassword)
        val pkg = raw.packageName?.trim().orEmpty()
        val webEnv = isWebInsertionEnvironment(pkg, raw.className)
        val fingerprint = if (pkg.isEmpty()) {
            null
        } else {
            val fieldKey = raw.viewIdResourceName
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: if (webEnv) {
                    "web:${raw.className.orEmpty()}"
                } else {
                    "${raw.className.orEmpty()}@${raw.boundsKey}"
                }
            TargetFieldFingerprint(
                packageName = pkg,
                windowId = raw.windowId,
                fieldKey = fieldKey,
            )
        }

        val exposeText = raw.isEditable && !sensitive
        return TargetFieldSnapshot(
            isEditable = raw.isEditable,
            isSensitive = sensitive,
            fingerprint = fingerprint,
            existingText = if (exposeText) raw.text else null,
            selectionStart = if (exposeText) raw.selectionStart else -1,
            selectionEnd = if (exposeText) raw.selectionEnd else -1,
            isShowingHintText = if (exposeText) raw.isShowingHintText else false,
            preferPasteInsertion = !sensitive && (webEnv || raw.supportsPasteAction),
        )
    }
}
