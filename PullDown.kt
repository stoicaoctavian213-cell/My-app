package com.apple.siri.clean

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.animation.DecelerateInterpolator

/** Общая геометрия: и «капля» жеста, и поле Siri встают ровно в одно место. */
object PullGeo {
    const val BAR_H = 58f      // dp
    const val MARGIN = 12f     // dp

    fun statusBar(c: Context): Int {
        val id = c.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) c.resources.getDimensionPixelSize(id) else (36 * c.resources.displayMetrics.density).toInt()
    }

    fun barTop(c: Context): Float = statusBar(c) + 4 * c.resources.displayMetrics.density

    /** Центр и радиус выреза камеры (Xiaomi 11T: точка по центру). */
    @Suppress("DEPRECATION")
    fun hole(c: Context): Triple<Float, Float, Float> {
        val wm = c.getSystemService(WindowManager::class.java)
        val size = android.graphics.Point().also { wm.defaultDisplay.getRealSize(it) }
        val sb = statusBar(c).toFloat()
        if (Build.VERSION.SDK_INT >= 29) {
            val r = wm.defaultDisplay.cutout?.boundingRects
                ?.firstOrNull { it.top < sb && kotlin.math.abs(it.exactCenterX() - size.x / 2f) < size.x * 0.1f }
            if (r != null) {
                val rad = kotlin.math.min(r.width() / 2f, sb * 0.32f)
                // прямоугольник выреза может начинаться от края экрана, поэтому считаем от нижней границы
                return Triple(r.exactCenterX(), r.bottom - rad, rad)
            }
        }
        return Triple(size.x / 2f, sb / 2f, sb * 0.28f)
    }
}

/**
 * Жест «потянуть сверху по центру»: прозрачная зона над камерой + рисунок жидкой капли.
 * Работает поверх любого приложения через службу спецвозможностей Siri.
 */
object PullDown {
    private val main = Handler(Looper.getMainLooper())
    private var svc: AccessibilityService? = null
    private var strip: View? = null
    private var drip: DripView? = null
    private val timeout = Runnable { dismissDrip() }

    private fun wm() = svc?.getSystemService(WindowManager::class.java)
    private fun dp(v: Float) = v * (svc?.resources?.displayMetrics?.density ?: 2.75f)

    fun attach(s: AccessibilityService) {
        detach()
        svc = s
        update(s.resources.configuration)
    }

    /** В альбомной ориентации (игры, видео) зону убираем. */
    fun update(cfg: Configuration) {
        removeStrip()
        val s = svc ?: return
        if (cfg.orientation == Configuration.ORIENTATION_LANDSCAPE) return
        val v = View(s)
        var startY = 0f
        var p = 0f
        var armed = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = e.rawY; p = 0f; armed = false
                    val locked = s.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                    if (!locked) showDrip()
                }
                MotionEvent.ACTION_MOVE -> {
                    p = ((e.rawY - startY) / dp(170f)).coerceIn(0f, 1f)
                    drip?.set(p, 0f)
                    if (p > 0.45f && !armed) { armed = true; v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                    if (p < 0.45f) armed = false
                }
                MotionEvent.ACTION_UP -> if (armed) open(p) else retract(p)
                MotionEvent.ACTION_CANCEL -> retract(p)
            }
            true
        }
        val lp = params(dp(130f).toInt(), PullGeo.statusBar(s), touch = true)
        try { wm()?.addView(v, lp); strip = v } catch (_: Exception) {}
    }

    fun detach() {
        dismissDrip()
        removeStrip()
        svc = null
    }

    private fun removeStrip() {
        strip?.let { try { wm()?.removeView(it) } catch (_: Exception) {} }
        strip = null
    }

    private fun params(w: Int, h: Int, touch: Boolean) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (touch) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
    }

    private fun showDrip() {
        val s = svc ?: return
        dismissDrip()
        val v = DripView(s)
        try {
            wm()?.addView(v, params(WindowManager.LayoutParams.MATCH_PARENT, (PullGeo.barTop(s) + dp(200f)).toInt(), false))
            drip = v
        } catch (_: Exception) {}
    }

    fun dismissDrip() {
        main.removeCallbacks(timeout)
        drip?.let { try { wm()?.removeView(it) } catch (_: Exception) {} }
        drip = null
    }

    private fun anim(from: Float, to: Float, ms: Long, step: (Float) -> Unit, end: () -> Unit) {
        ValueAnimator.ofFloat(from, to).apply {
            duration = ms
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { step(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = end()
            })
            start()
        }
    }

    private fun retract(p: Float) {
        val v = drip ?: return
        anim(p, 0f, 220, { v.set(it, 0f) }) { if (drip === v) dismissDrip() }
    }

    private fun open(p: Float) {
        val s = svc ?: return
        val v = drip ?: return
        anim(0f, 1f, 300, { v.set(p + (1f - p) * it, it) }) {
            try {
                s.startActivity(
                    Intent(s, SiriOverlayActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        .putExtra("type", true).putExtra("pulled", true)
                )
                main.postDelayed(timeout, 1500)
            } catch (_: Exception) { dismissDrip() }
        }
    }
}

/** p — насколько вытянута капля (0..1), q — насколько она растеклась в поле поиска (0..1). */
private class DripView(c: Context) : View(c) {
    private var p = 0f
    private var q = 0f
    private val d = c.resources.displayMetrics.density
    private val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF5000000.toInt() }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 2f * c.resources.displayMetrics.density }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF9A9AA2.toInt(); textSize = 18 * d }

    fun set(progress: Float, spread: Float) { p = progress; q = spread; invalidate() }

    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

    override fun onDraw(canvas: Canvas) {
        if (p <= 0.01f) return
        val (hx, hy, hr) = PullGeo.hole(context)
        val barTop = PullGeo.barTop(context)
        val barH = PullGeo.BAR_H * d
        val m = PullGeo.MARGIN * d
        val e = p * p * (3 - 2 * p)

        val w = mix(mix(hr * 2, barH * 2.2f, e), width - 2 * m, q)
        val h = mix(hr * 2, barH, e)
        val cy = mix(hy, barTop + barH / 2, e)
        val cx = mix(hx, width / 2f, q)
        val blob = RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)

        // «шейка», соединяющая камеру и каплю; истончается и рвётся
        val neck = hr * (1f - ((e - 0.15f) / 0.7f).coerceIn(0f, 1f))
        if (neck > 0.5f && blob.top > hy) {
            val mid = (hy + blob.top) / 2
            val path = Path().apply {
                moveTo(hx - hr, hy)
                quadTo(hx - neck * 0.35f, mid, hx - hr * 1.5f, blob.top + h * 0.2f)
                lineTo(hx + hr * 1.5f, blob.top + h * 0.2f)
                quadTo(hx + neck * 0.35f, mid, hx + hr, hy)
                close()
            }
            canvas.drawPath(path, black)
        }
        canvas.drawCircle(hx, hy, hr, black)
        canvas.drawRoundRect(blob, h / 2, h / 2, black)

        // Кромка как у стекла Siri: холодный белый ободок и тонкая радужная линия по нижнему краю
        rim.shader = null
        rim.color = 0xFFDCEBFF.toInt()
        for ((sw, a) in listOf(8f to 18, 3f to 48, 1.2f to 190)) {
            rim.strokeWidth = sw * d
            rim.alpha = (a * e).toInt()
            canvas.drawRoundRect(blob, h / 2, h / 2, rim)
        }
        if (e > 0.3f) {
            val x0 = blob.left + h * 0.55f
            val x1 = blob.right - h * 0.55f
            if (x1 > x0 + 4f) {
                line.shader = LinearGradient(
                    x0, 0f, x1, 0f,
                    intArrayOf(0xFF2F6BFF.toInt(), 0xFF33C6FF.toInt(), 0xFFB44CFF.toInt(), 0xFFFF2D55.toInt(), 0xFFFF8C00.toInt()),
                    null, Shader.TileMode.CLAMP
                )
                line.alpha = (170 * ((e - 0.3f) / 0.7f).coerceIn(0f, 1f)).toInt()
                canvas.drawLine(x0, blob.bottom - 3f * d, x1, blob.bottom - 3f * d, line)
            }
        }
        if (q > 0.5f) {
            text.alpha = ((q - 0.5f) * 2 * 255).toInt()
            canvas.drawText("Search or Ask", blob.left + 24 * d, cy - (text.ascent() + text.descent()) / 2, text)
        }
    }
}
