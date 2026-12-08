package com.flexkeys.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/** A color wheel (hue around, saturation outward) with a brightness bar underneath. Pair it with a hex field via [onColorChanged] and [color]. */
class ColorWheelView(context: Context) : View(context) {
    var onColorChanged: ((Int) -> Unit)? = null

    private val hsv = floatArrayOf(300f, 0.6f, 1f)
    var color: Int
        get() = Color.HSVToColor(hsv)
        set(value) {
            Color.colorToHSV(value or 0xFF000000.toInt(), hsv)
            invalidate()
        }

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * d; color = Color.WHITE }
    private val bar = RectF()
    private var cx = 0f
    private var cy = 0f
    private var radius = 0f
    private var drag = 0 // 1 wheel, 2 brightness bar

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (min(w.toFloat() * 0.6f, 190f * d) + 48f * d).toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val wheelH = h - 48f * d
        radius = min(w / 2f - 10f * d, wheelH / 2f - 6f * d)
        cx = w / 2f
        cy = wheelH / 2f
        bar.set(20f * d, h - 32f * d, w - 20f * d, h - 10f * d)
    }

    override fun onDraw(canvas: Canvas) {
        val hues = IntArray(13) { Color.HSVToColor(floatArrayOf((it * 30f) % 360f, 1f, 1f)) }
        paint.shader = SweepGradient(cx, cy, hues, null)
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = RadialGradient(cx, cy, radius, Color.WHITE, 0x00FFFFFF, Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null
        paint.color = Color.argb(((1f - hsv[2]) * 255f).toInt(), 0, 0, 0)
        canvas.drawCircle(cx, cy, radius, paint)
        // Selector on the wheel.
        val a = Math.toRadians(hsv[0].toDouble())
        val sx = cx + (Math.cos(a) * hsv[1] * radius).toFloat()
        val sy = cy + (Math.sin(a) * hsv[1] * radius).toFloat()
        paint.color = color
        canvas.drawCircle(sx, sy, 9f * d, paint)
        canvas.drawCircle(sx, sy, 9f * d, ring)
        // Brightness bar.
        val full = Color.HSVToColor(floatArrayOf(hsv[0], hsv[1], 1f))
        paint.shader = LinearGradient(bar.left, 0f, bar.right, 0f, Color.BLACK, full, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(bar, bar.height() / 2f, bar.height() / 2f, paint)
        paint.shader = null
        val bx = bar.left + hsv[2] * bar.width()
        paint.color = color
        canvas.drawCircle(bx, bar.centerY(), 11f * d, paint)
        canvas.drawCircle(bx, bar.centerY(), 11f * d, ring)
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drag = when {
                    e.y >= bar.top - 10f * d -> 2
                    hypot(e.x - cx, e.y - cy) <= radius + 12f * d -> 1
                    else -> 0
                }
                // Touches beside the wheel are left alone, so the dialog can scroll from there.
                if (drag == 0) return false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { drag = 0; return true }
        }
        if (drag == 1) {
            val dx = e.x - cx
            val dy = e.y - cy
            var deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
            if (deg < 0) deg += 360f
            hsv[0] = deg
            hsv[1] = (hypot(dx, dy) / radius).coerceIn(0f, 1f)
        } else if (drag == 2) {
            hsv[2] = ((e.x - bar.left) / bar.width()).coerceIn(0f, 1f)
        }
        invalidate()
        onColorChanged?.invoke(color)
        return true
    }
}
