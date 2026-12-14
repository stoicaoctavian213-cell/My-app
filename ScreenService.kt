package com.apple.siri.clean

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Display
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * «Глаза» Siri: настоящий скриншот экрана и его текст, без долгого нажатия питания и без запроса записи экрана.
 * Работает как служба спецвозможностей (Android 11+), поэтому видит экран и при вызове голосом «Привет, Сири».
 */
class SiriAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: SiriAccessibilityService? = null

        fun enabled(ctx: Context): Boolean = instance != null ||
            (Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.contains(ctx.packageName + "/") == true)
    }

    override fun onServiceConnected() { instance = this; PullDown.attach(this) }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        PullDown.update(newConfig)
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: android.content.Intent?): Boolean { if (instance === this) { instance = null; PullDown.detach() }; return super.onUnbind(intent) }
    override fun onDestroy() { if (instance === this) { instance = null; PullDown.detach() }; super.onDestroy() }

    /** Скриншот всего экрана (в том числе поверх чужого приложения). null — если система отказала. */
    suspend fun capture(): Bitmap? = suspendCancellableCoroutine { cont ->
        if (android.os.Build.VERSION.SDK_INT < 30) { cont.resume(null); return@suspendCancellableCoroutine }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = try {
                        val hb = result.hardwareBuffer
                        val b = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        hb.close()
                        b
                    } catch (e: Exception) { null }
                    if (cont.isActive) cont.resume(bmp)
                }
                override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
            })
        } catch (e: Exception) { if (cont.isActive) cont.resume(null) }
    }

    /** Поле ввода (или выделенный текст) в чужом приложении: полный текст и границы выделения. */
    class Field(val node: AccessibilityNodeInfo, val full: String, val selStart: Int, val selEnd: Int, val editable: Boolean) {
        val selected: String
            get() = if (selStart >= 0 && selEnd > selStart && selEnd <= full.length) full.substring(selStart, selEnd) else ""
    }

    /**
     * Что сейчас редактирует пользователь под окном Siri: поле с выделением, иначе любой выделенный текст, иначе всё поле.
     * Пароли пропускаются.
     */
    fun currentField(): Field? {
        var focused: Field? = null
        var anySel: Field? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 60) return
            if (!n.isPassword && n.isVisibleToUser) {
                val raw = if (n.isShowingHintText) "" else n.text?.toString().orEmpty()
                val s0 = n.textSelectionStart
                val e0 = n.textSelectionEnd
                if (n.isEditable && n.isFocused && focused == null) focused = Field(n, raw, s0, e0, true)
                else if (anySel == null && s0 >= 0 && e0 > s0 && e0 <= raw.length) anySel = Field(n, raw, s0, e0, n.isEditable)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        try {
            val wins = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.sortedByDescending { it.layer }
            for (w in wins) {
                val root = w.root ?: continue
                if (root.packageName?.toString() == packageName) continue
                walk(root, 0)
                if (focused != null) break
            }
        } catch (_: Exception) {}
        val f = focused
        val a = anySel
        return when {
            f != null && f.selected.isNotEmpty() -> f
            a != null -> a
            f != null && f.full.isNotEmpty() -> f
            else -> null
        }
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean = try {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    } catch (e: Exception) { false }

    /** Заменяет выделенный фрагмент (или весь текст поля, если ничего не выделено). */
    fun replace(f: Field, newText: String): Boolean {
        if (!f.editable) return false
        val full = if (f.selected.isNotEmpty()) f.full.substring(0, f.selStart) + newText + f.full.substring(f.selEnd) else newText
        return setText(f.node, full)
    }

    /** Текст чужого окна (не нашего оверлея) и название приложения. */
    fun screenText(): Pair<String, String> {
        val out = LinkedHashSet<String>()
        var total = 0
        var app = ""
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 60 || total > 6000 || !n.isVisibleToUser) return
            val pass = n.isPassword
            if (!pass) {
                val piece = (n.text?.toString()?.trim().orEmpty()).ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
                if (piece.isNotEmpty() && piece.length < 2000 && out.add(piece)) total += piece.length
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        try {
            val wins = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.sortedBy { it.layer }.reversed()
            for (w in wins) {
                val root = w.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == packageName) continue
                app = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (e: Exception) { pkg }
                walk(root, 0)
                break
            }
        } catch (_: Exception) {}
        return out.joinToString("\n") to app
    }
}
