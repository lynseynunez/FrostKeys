package com.flexkeys.suggest

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.sin

/**
 * The suggestion bar's optional "halo" fill, the same recipe as the sent chat bubbles in Sakuri Messages:
 * a base color with soft radial glows of three colors laid over it, an optional frosted wash, and a soft
 * light-catching edge instead of a hard outline.
 */
object BarFill {
    const val OFF = 0
    const val HALO = 1
    const val FROSTED = 2
    const val GRADIENT = 3
    const val SOLID = 4

    /** One glow: position and size as fractions of the shape, which of the three colors, and its strength. */
    class Blob(val cx: Float, val cy: Float, val radius: Float, val colorIndex: Int, val alpha: Float)

    /** The same seed always gives the same layout, so the bar doesn't change between redraws. */
    fun layout(seed: Int): List<Blob> {
        val random = java.util.Random(seed.toLong() * 7919L + 13L)
        val order = mutableListOf(0, 1, 2).apply { shuffle(random) }
        return List(4) { i ->
            if (i < 3) Blob((i + 0.5f) / 3f + (random.nextFloat() - 0.5f) * 0.16f, 0.5f + (random.nextFloat() - 0.5f) * 0.9f,
                0.42f + random.nextFloat() * 0.3f, order[i], 0.85f + random.nextFloat() * 0.15f)
            else Blob(-0.15f + random.nextFloat() * 1.3f, -0.15f + random.nextFloat() * 1.3f,
                0.4f + random.nextFloat() * 0.3f, order[random.nextInt(3)], 0.6f + random.nextFloat() * 0.2f)
        }
    }

    fun motionSpeed(level: Int): Float = when (level) { 1 -> 0.35f; 2 -> 0.7f; 3 -> 1.3f; else -> 0f }

    private var blobSeed = 7
    private var blobs = layout(7)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /**
     * Paints the halo over [r] (clipped to the rounded shape). [strength] and [base] are 0..1; [seconds] drives the drift.
     * For the frosted fill the caller has already drawn the blurred backdrop, so [base] is low and the glows lighter.
     */
    fun drawHalo(canvas: Canvas, r: RectF, radius: Float, colors: IntArray, strength: Float, base: Float, seconds: Float, speed: Float, frosted: Boolean, seed: Int = 7, spread: Float = 1f, geo: RectF = r, baseColor: Int = colors[0], size: Float = 1f, mid: (() -> Unit)? = null) {
        if (seed != blobSeed) { blobSeed = seed; blobs = layout(seed) }
        canvas.save()
        clip.reset()
        clip.addRoundRect(r, radius, radius, Path.Direction.CW)
        canvas.clipPath(clip)
        paint.shader = null
        paint.color = withAlpha(baseColor, base)
        canvas.drawRect(r, paint)
        mid?.invoke()
        val reach = maxOf(geo.width(), geo.height())
        for ((k, b) in blobs.withIndex()) {
            val phase = b.cx * 9f + b.cy * 5f + k * 1.7f
            val t = seconds * speed
            val dx = if (speed > 0f) sin(t * (0.6f + 0.22f * k) + phase) * 0.22f else 0f
            val dy = if (speed > 0f) cos(t * (0.5f + 0.19f * k) + phase * 1.3f) * 0.3f else 0f
            val swell = if (speed > 0f) 1f + 0.14f * sin(t * 0.8f + phase) else 1f
            val cx = geo.left + geo.width() * (0.5f + (b.cx + dx - 0.5f) * spread)
            val cy = geo.top + geo.height() * (b.cy + dy)
            // The Compose version's glows reach further than their nominal radius looks; 0.55 matches what Messages shows.
            val rad = (reach * b.radius * swell * 0.55f * size).coerceAtLeast(1f)
            val c = colors[b.colorIndex]
            paint.shader = RadialGradient(cx, cy, rad, withAlpha(c, (b.alpha * strength).coerceIn(0f, 1f)), withAlpha(c, 0f), Shader.TileMode.CLAMP)
            canvas.drawRect(r, paint)
        }
        if (frosted) {
            // The milky top wash glass has, so frost reads as frost.
            paint.shader = LinearGradient(0f, r.top, 0f, r.bottom, withAlpha(Color.WHITE, 0.15f), withAlpha(Color.WHITE, 0.07f), Shader.TileMode.CLAMP)
            canvas.drawRect(r, paint)
        }
        paint.shader = null
        canvas.restore()
    }

    /** A white wash, brighter at the top, clipped to the rounded shape (the milky part of glass). */
    fun drawWash(canvas: Canvas, r: RectF, radius: Float, top: Float, bottom: Float) {
        canvas.save()
        clip.reset()
        clip.addRoundRect(r, radius, radius, Path.Direction.CW)
        canvas.clipPath(clip)
        paint.shader = LinearGradient(0f, r.top, 0f, r.bottom, withAlpha(Color.WHITE, top), withAlpha(Color.WHITE, bottom), Shader.TileMode.CLAMP)
        canvas.drawRect(r, paint)
        paint.shader = null
        canvas.restore()
    }

    /** A plain color or a two-color diagonal gradient, clipped to the rounded shape. */
    fun drawPlain(canvas: Canvas, r: RectF, radius: Float, c1: Int, c2: Int?, alpha: Float, geo: RectF = r) {
        canvas.save()
        clip.reset()
        clip.addRoundRect(r, radius, radius, Path.Direction.CW)
        canvas.clipPath(clip)
        paint.shader = if (c2 == null) null else LinearGradient(geo.left, geo.top, geo.right, geo.bottom, withAlpha(c1, alpha), withAlpha(c2, alpha), Shader.TileMode.CLAMP)
        paint.color = withAlpha(c1, alpha)
        canvas.drawRect(r, paint)
        paint.shader = null
        canvas.restore()
    }

    /** A small glyph pinned to the bar's top right corner, like the sakura on a sent bubble. */
    fun drawDecoration(canvas: Canvas, glyph: String, cx: Float, cy: Float, sizePx: Float) {
        paint.shader = null
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = sizePx
        val fm = paint.fontMetrics
        canvas.drawText(glyph, cx, cy - (fm.ascent + fm.descent) / 2f, paint)
    }

    /** The thin edge that catches light in one corner and fades, in place of a hard outline. [percent] is 0..100 (50 = full). */
    fun drawEdge(canvas: Canvas, r: RectF, radius: Float, percent: Int, strokePx: Float) {
        val e = percent / 50f
        if (e <= 0f) return
        edgePaint.strokeWidth = strokePx
        edgePaint.shader = LinearGradient(r.left, r.top, r.right, r.bottom,
            intArrayOf(withAlpha(Color.WHITE, (0.40f * e).coerceIn(0f, 1f)), withAlpha(Color.WHITE, (0.05f * e).coerceIn(0f, 1f)), withAlpha(Color.WHITE, (0.15f * e).coerceIn(0f, 1f))),
            null, Shader.TileMode.CLAMP)
        val h = strokePx / 2f
        canvas.drawRoundRect(r.left + h, r.top + h, r.right - h, r.bottom - h, radius, radius, edgePaint)
        edgePaint.shader = null
    }

    /** Color-over-frost strength: always visible at the low end, nearly solid at the top. */
    fun tintCurve(percent: Int): Float = percent / 100f * 0.9f + 0.05f

    private fun withAlpha(c: Int, a: Float) = (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255f).toInt() shl 24)
}
