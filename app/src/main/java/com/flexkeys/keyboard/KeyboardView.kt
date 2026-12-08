package com.flexkeys.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.flexkeys.diagnostics.Diagnostics
import com.flexkeys.layout.KeyDef
import com.flexkeys.ui.MotionPolicy
import com.flexkeys.layout.KeyType
import com.flexkeys.layout.Layer
import com.flexkeys.layout.LayoutDef
import com.flexkeys.theme.Fonts
import com.flexkeys.theme.GlassTheme
import com.flexkeys.theme.Prefs
import com.flexkeys.ui.GlassHost
import com.flexkeys.ui.findGlassHost
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Custom-drawn keyboard. Lays out a [LayoutDef], draws every key as a glass panel and turns
 * touches into [Listener] calls. It knows nothing about text fields; the service decides what
 * each key does.
 */
class KeyboardView(context: Context) : View(context) {

    interface Listener {
        /** A key went down. Used for haptics and sounds. */
        fun onKeyDown(key: KeyDef)

        /**
         * Where the finger was on a letter key just before [onKey]: how far right ([fx]) and down ([fy]) of the key's
         * center, as fractions of its size (about -0.5 to 0.5). Lets autocorrect tell which neighbor a tap may have meant.
         */
        fun onKeyTouch(fx: Float, fy: Float) {}

        /** A key was tapped (or, for backspace, pressed and repeated while held). */
        fun onKey(key: KeyDef)

        /** An alternate character was picked from a long-press popup. */
        fun onText(text: String)

        /** Long press on a key. Return true to consume it; otherwise the view's default applies. */
        fun onLongPress(key: KeyDef): Boolean

        /** Horizontal swipe on the space bar moves the cursor by [steps] characters. */
        fun onCursorMove(steps: Int)

        /** Swiping left on backspace has selected [words] words before the cursor so far. */
        fun onBackspaceSwipe(words: Int) {}

        /** Holding the space bar and then dragging started a selection at the cursor. */
        fun onSelectStart() {}

        /** While selecting from the space bar, the selection's moving end moved by [steps] characters. */
        fun onCursorSelect(steps: Int) {}
        /** Space-bar drag up or down (when free cursor is on): move the cursor by whole lines. */
        fun onCursorMoveLines(lines: Int) {}

        /** The backspace swipe ended; the selected words should be deleted. */
        fun onBackspaceSwipeEnd() {}
    }

    class Key(val def: KeyDef, val cell: RectF, val visual: RectF) {
        var pressed = false
        var pressedAt = 0L
        var releasedAt = 0L
    }

    private class Pointer(var key: Key, val downX: Float, val downY: Float) {
        /** The tap was already handled (long press, repeat, popup...) so lifting does nothing. */
        var handled = false
        var repeating = false
        var cursorMode = false
        /** Space bar drag that selects text (the finger rested a moment before moving). */
        var selecting = false
        val downTime = SystemClock.uptimeMillis()
        var cursorAnchorX = downX
        var cursorAnchorY = downY
        var popup: Popup? = null
        var longPress: Runnable? = null
        /** The last place the finger was, for how close to the key's edge the tap landed. */
        var lastX = downX
        var lastY = downY
    }

    /** A long-press menu laid out as [cols] columns; more than [POPUP_ONE_ROW_MAX] options wrap to a second row. */
    private class Popup(
        val options: List<String>, val rect: RectF, val cellWidth: Float, val cellHeight: Float, val cols: Int, var selected: Int,
    ) {
        val rows: Int get() = (options.size + cols - 1) / cols

        /** The option under ([x], [y]); a finger above or below the menu counts as its top or bottom row. */
        fun indexAt(x: Float, y: Float): Int {
            val col = floor((x - rect.left) / cellWidth).toInt().coerceIn(0, cols - 1)
            val row = floor((y - rect.top) / cellHeight).toInt().coerceIn(0, rows - 1)
            return (row * cols + col).coerceAtMost(options.size - 1)
        }
    }

    var listener: Listener? = null

    private val prefs = com.flexkeys.theme.Prefs.get(context)
    private val effects = TypingEffects(resources.displayMetrics.density)

    var layout: LayoutDef? = null
        set(value) {
            if (field == value) return
            field = value
            cancelAll()
            requestLayout()
            layoutKeys()
            invalidate()
        }

    var layer: Layer = Layer.LETTERS

    var shiftState: ShiftState = ShiftState.OFF
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var enterAction: EnterAction = EnterAction.NEWLINE
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var showKeyPreview = true

    private var host: GlassHost? = null
    private val keys = ArrayList<Key>()
    private val pointers = HashMap<Int, Pointer>()
    private var previewKey: Key? = null
    private val handler = Handler(Looper.getMainLooper())
    private val offset = PointF()
    private val tmpRect = RectF()
    private val popupPath = android.graphics.Path()
    private var rowHeight = 0f

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val emblemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    // The space bar emblem is the supplied PNG (assets/emblem.png: black artwork on transparent),
    // tinted at draw time so it follows the theme's text color.
    private val emblemBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val emblemRect = RectF()
    private var emblemBitmap: Bitmap? = null
    private var emblemTried = false
    private var emblemTint = 0

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        host = findGlassHost()
        requestLayout()
    }

    override fun onDetachedFromWindow() {
        cancelAll()
        super.onDetachedFromWindow()
    }

    /** Call after the theme changed: spacing, height and fonts may all be different. */
    fun onThemeChanged() {
        requestLayout()
        layoutKeys()
        invalidate()
    }

    private val theme: GlassTheme? get() = host?.theme

    // ---- measuring and layout ----------------------------------------------------------------

    /** Every page has the same total height; the rows share it equally (4 or 5 rows). */
    private fun computeRowHeight(t: GlassTheme, rows: Int): Float =
        t.dp(BASE_ROW_DP) * t.heightScale * TOTAL_ROWS / rows.coerceAtLeast(1)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val t = theme
        val rows = layout?.rows?.size ?: 4
        val height = if (t == null) 0 else (computeRowHeight(t, rows) * rows + 2 * t.dp(VERTICAL_PAD_DP)).toInt()
        setMeasuredDimension(width, height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        layoutKeys()
    }

    /** Called after the keys were laid out again, so effects that follow the keys can update. */
    var onKeysLaidOut: (() -> Unit)? = null

    /** Calls [block] with the visible rectangle of every key, in this view's coordinates. */
    fun forEachKeyRect(block: (RectF) -> Unit) {
        for (k in keys) block(k.visual)
    }

    /** Like [forEachKeyRect], but also says what kind of key each is, so the space bar can be treated on its own. */
    fun forEachKey(block: (KeyType, RectF) -> Unit) {
        for (k in keys) block(k.def.type, k.visual)
    }

    private fun layoutKeys() {
        keys.clear()
        val def = layout ?: return
        val t = theme ?: return
        if (width <= 0) return
        rowHeight = computeRowHeight(t, def.rows.size)
        val hPad = t.dp(3f)
        val vPad = t.dp(VERTICAL_PAD_DP)
        val fullUnit = (width - 2 * hPad) / LayoutDef.UNITS
        val insetX = t.keySpacingPx / 2f
        val insetY = t.keySpacingPx / 2f + t.dp(3.5f)
        // A split keyboard leaves a gap down the middle of the letter rows, as on a tablet keyboard.
        val gap = if (prefs.splitKeys && layer == Layer.LETTERS) width * prefs.splitGap.coerceIn(8, 30) / 100f else 0f
        def.rows.forEachIndexed { r, row ->
            val half = row.units / 2f
            // The first key boundary at (or just before) the middle; a wide key across the middle
            // (the space bar) keeps its row whole.
            var run = 0f
            var splitAfter = -1
            var found = false
            row.keys.forEachIndexed { i, k ->
                run += k.width
                if (!found && run >= half - 0.5f) {
                    found = true
                    if (run <= half + 0.75f) splitAfter = i
                }
            }
            val splittable = gap > 0f && splitAfter >= 0 && splitAfter < row.keys.size - 1
            val unit = if (splittable) (width - 2 * hPad - gap) / LayoutDef.UNITS else fullUnit
            var x = hPad + (LayoutDef.UNITS - row.units) / 2f * unit
            val top = vPad + r * rowHeight
            row.keys.forEachIndexed { i, k ->
                val w = k.width * unit
                if (k.type != KeyType.SPACER) {
                    val cell = RectF(x, top, x + w, top + rowHeight)
                    val visual = RectF(cell).apply { inset(insetX, insetY) }
                    keys.add(Key(k, cell, visual))
                }
                x += w
                if (splittable && i == splitAfter) x += gap
            }
        }
        onKeysLaidOut?.invoke()
    }

    // ---- drawing --------------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        val h = host ?: return
        val t = h.theme
        h.backdropOffset(this, offset)
        applyFonts(t)
        textPaint.isFakeBoldText = prefs.xBold
        val depth = prefs.xDepth
        val blossom = prefs.xBlossom
        val now = SystemClock.uptimeMillis()
        var animating = false
        for (key in keys) {
            val p = pressProgress(key, now)
            if ((key.pressed && p < 1f) || (!key.pressed && p > 0f)) animating = true
            val glow = if (p > 0f) t.pressColor(key.visual.centerX() / width.coerceAtLeast(1), key.pressedAt) else 0
            if (key.def.type == KeyType.SPACE) {
                drawSpaceCard(canvas, key, t, p, glow)
            } else if (t.glassKeys) {
                drawGlassKeyBackground(canvas, key, t, h, p, glow)
            } else {
                h.painter.draw(canvas, key.visual, t.cornerRadiusPx, null, offset.x, offset.y, fillFor(key, t), p,
                    gradient = h.glassGradient(), gradientAlpha = t.keyGradientAlpha, pressColor = glow)
            }
            if (depth && key.def.type != KeyType.SPACE) drawDepth(canvas, key.visual, t)
            if (blossom && key.def.type == KeyType.CHAR) drawBlossom(canvas, key.visual, t)
            canvas.save()
            // Raised keys: the lettering dips a little as the key is pressed.
            if (depth) canvas.translate(0f, t.dp(1.4f) * p)
            if (KeyMotion.apply(canvas, prefs.keyMotion, key.visual, key.pressed, key.pressedAt, key.releasedAt, p, now, width)) animating = true
            // With the tilt shimmer on, lettering drifts a hair against the glass for a sense of depth.
            if (prefs.shimmer && (h.shimmerX != 0f || h.shimmerY != 0f)) {
                canvas.translate(h.shimmerX * t.dp(1.8f), h.shimmerY * t.dp(1.4f))
            }
            drawKeyContent(canvas, key, t)
            canvas.restore()
        }
        if (animating) postInvalidateOnAnimation()
    }

    private var fontKey: String? = null

    // ---- experimental: raised keys and blossom keys ----
    private val depthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var depthShader: Shader? = null
    private var depthHeight = -1f
    private var depthDark = false
    private val depthRect = RectF()
    private val blossomPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** A light top edge fading to a soft shadow at the bottom edge, so the key looks like it has thickness. */
    private fun drawDepth(canvas: Canvas, r: RectF, t: GlassTheme) {
        val h = r.height()
        if (depthShader == null || depthHeight != h || depthDark != t.dark) {
            depthHeight = h
            depthDark = t.dark
            depthShader = LinearGradient(0f, 0f, 0f, h,
                intArrayOf(GlassTheme.withAlpha(Color.WHITE, if (t.dark) 0.45f else 0.85f), 0, 0, GlassTheme.withAlpha(Color.BLACK, if (t.dark) 0.45f else 0.22f)),
                floatArrayOf(0f, 0.35f, 0.65f, 1f), Shader.TileMode.CLAMP)
        }
        val w = t.dp(1.3f)
        depthPaint.strokeWidth = w
        depthPaint.shader = depthShader
        depthRect.set(w / 2f, w / 2f, r.width() - w / 2f, h - w / 2f)
        canvas.save()
        canvas.translate(r.left, r.top)
        canvas.drawRoundRect(depthRect, t.cornerRadiusPx, t.cornerRadiusPx, depthPaint)
        canvas.restore()
    }

    /** A small faint sakura petal in the top corner of a letter key. */
    private fun drawBlossom(canvas: Canvas, r: RectF, t: GlassTheme) {
        val size = t.dp(4.5f).coerceAtMost(r.height() * 0.14f)
        blossomPaint.color = GlassTheme.withAlpha(com.flexkeys.ui.Petal.color(t.dark, 0.5f), 0.55f)
        canvas.save()
        canvas.translate(r.right - size * 2.2f, r.top + size * 2.2f)
        canvas.rotate(35f)
        canvas.scale(size, size)
        canvas.drawPath(com.flexkeys.ui.Petal.path, blossomPaint)
        canvas.restore()
    }

    // ---- the space bar as a frosted glass card ----
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardPath = Path()
    private var cardSheen: Shader? = null
    private var cardEdge: Shader? = null
    private var cardTheme: GlassTheme? = null
    private var cardW = 0f
    private var cardH = 0f

    private fun buildCard(t: GlassTheme, w: Float, h: Float) {
        cardTheme = t
        cardW = w
        cardH = h
        // A soft diagonal sheen, like brushed glass: lighter toward one corner, no color. The
        // "Space bar glass" setting (k) scales how bright it is.
        val k = t.spaceGlass
        val hi = GlassTheme.withAlpha(Color.WHITE, if (t.dark) 0.10f + 0.40f * k else 0.30f + 0.40f * k)
        val lo = GlassTheme.withAlpha(Color.WHITE, if (t.dark) 0.02f + 0.04f * k else 0.06f)
        val end = GlassTheme.withAlpha(Color.WHITE, if (t.dark) 0.05f + 0.15f * k else 0.15f + 0.20f * k)
        cardSheen = LinearGradient(0f, 0f, w, h, intArrayOf(hi, lo, end), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        // A hairline edge only: no raised rim, so it reads as a pane of glass and not a button.
        cardEdge = LinearGradient(0f, 0f, w, h,
            GlassTheme.withAlpha(Color.WHITE, if (t.dark) 0.12f + 0.45f * k else 0.45f + 0.40f * k),
            GlassTheme.withAlpha(Color.WHITE, if (t.dark) 0.03f + 0.12f * k else 0.15f), Shader.TileMode.CLAMP)
    }

    /**
     * The space bar: neutral frosted glass like a launcher search bar. The blurred background shows
     * through a dark (or light) tint, with a faint brushed sheen and only a hairline edge.
     */
    private fun drawSpaceCard(canvas: Canvas, key: Key, t: GlassTheme, pressed: Float, glow: Int) {
        val v = key.visual
        val w = v.width()
        val h = v.height()
        if (cardTheme !== t || cardW != w || cardH != h) buildCard(t, w, h)
        val r = t.cornerRadiusPx.coerceAtMost(h / 2f)
        canvas.save()
        if (pressed > 0f) {
            val sc = 1f - 0.05f * pressed
            canvas.scale(sc, sc, v.centerX(), v.centerY())
        }
        canvas.translate(v.left, v.top)
        cardPath.reset()
        cardPath.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(cardPath)
        // The sheet behind (blurred photo, tint, gradient and any animation) shows through the pane.
        cardPaint.style = Paint.Style.FILL
        cardPaint.shader = null
        val style = t.spaceStyle
        if (style == SPACE_UNDERLINE) {
            // No pane at all: a thin line under the emblem marks where the space bar is.
            cardPaint.color = GlassTheme.withAlpha(t.glassTextFill, 0.40f)
            val lineW = w * 0.46f
            val lineH = t.dp(2f)
            canvas.drawRoundRect(w / 2f - lineW / 2f, h * 0.80f, w / 2f + lineW / 2f, h * 0.80f + lineH, lineH, lineH, cardPaint)
        } else if (style != SPACE_OUTLINE) {
            if (style == SPACE_CARD) {
                cardPaint.color = if (t.dark) GlassTheme.withAlpha(0xFF101012.toInt(), 0.30f) else GlassTheme.withAlpha(Color.WHITE, 0.30f)
                canvas.drawRect(0f, 0f, w, h, cardPaint)
            }
            // A light veil over the blur makes the pane stand out; the setting controls how much.
            cardPaint.color = when (style) {
                SPACE_TINT -> GlassTheme.withAlpha(t.accent, 0.10f + 0.28f * t.spaceGlass)
                else -> GlassTheme.withAlpha(Color.WHITE, if (t.dark) 0.02f + 0.20f * t.spaceGlass else 0.10f + 0.30f * t.spaceGlass)
            }
            canvas.drawRect(0f, 0f, w, h, cardPaint)
            cardPaint.shader = cardSheen
            canvas.drawRect(0f, 0f, w, h, cardPaint)
            cardPaint.shader = null
        }
        if (pressed > 0f) {
            val press = if (glow != 0) glow else t.pressedOverlay
            cardPaint.color = GlassTheme.withAlpha(press, (press ushr 24) / 255f * pressed)
            canvas.drawRect(0f, 0f, w, h, cardPaint)
        }
        canvas.restore()

        // Faint light edge, brighter at the top left (a little stronger when it is the only outline).
        if (t.spaceStyle != SPACE_UNDERLINE) {
            val stroke = if (t.spaceStyle == SPACE_OUTLINE) t.dp(1.2f) else t.dp(0.75f)
            cardPaint.style = Paint.Style.STROKE
            cardPaint.strokeWidth = stroke
            cardPaint.shader = cardEdge
            if (t.spaceStyle == SPACE_OUTLINE) cardPaint.alpha = 255
            cardPath.reset()
            cardPath.addRoundRect(stroke / 2f, stroke / 2f, w - stroke / 2f, h - stroke / 2f, r, r, Path.Direction.CW)
            canvas.drawPath(cardPath, cardPaint)
            cardPaint.shader = null
            cardPaint.style = Paint.Style.FILL
        }
        canvas.restore()
    }

    private fun applyFonts(t: GlassTheme) {
        if (fontKey == t.fontId) return
        fontKey = t.fontId
        Fonts.apply(textPaint, context, t.fontId, 430)
        Fonts.apply(hintPaint, context, t.fontId, 500)
    }

    /**
     * Transparent style: no tile behind most keys. Only keys that carry state get one (active shift,
     * an action return key, the space bar's faint outline); a pressed key lights up softly.
     */
    private fun drawGlassKeyBackground(canvas: Canvas, key: Key, t: GlassTheme, h: GlassHost, p: Float, glow: Int) {
        val tile = when (key.def.type) {
            KeyType.ENTER -> if (enterAction == EnterAction.NEWLINE) 0 else t.accentFill
            KeyType.SPACE -> GlassTheme.withAlpha(t.keyFill, (t.keyFill ushr 24) / 255f * 0.55f)
            else -> 0
        }
        if (tile != 0) {
            h.painter.draw(canvas, key.visual, t.cornerRadiusPx, null, offset.x, offset.y, tile, p, pressColor = glow)
        } else if (p > 0f) {
            val press = if (glow != 0) glow else t.pressedOverlay
            fillPaint.color = GlassTheme.withAlpha(press, (press ushr 24) / 255f * p)
            canvas.drawRoundRect(key.visual, t.cornerRadiusPx, t.cornerRadiusPx, fillPaint)
        }
    }

    private fun emblem(): Bitmap? {
        if (!emblemTried) {
            emblemTried = true
            emblemBitmap = try {
                context.assets.open("emblem.png").use { BitmapFactory.decodeStream(it) }
            } catch (e: java.io.IOException) {
                null
            }
        }
        return emblemBitmap
    }

    /** The space bar emblem: the supplied flower artwork in white, about the height of the letters. */
    private fun drawEmblemIcon(canvas: Canvas, cx: Float, cy: Float, t: GlassTheme) {
        val bitmap = emblem() ?: return
        val size = rowHeight * 0.40f * t.fontScale.coerceIn(0.8f, 1.3f) * t.emblemScale
        emblemRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
        val color = if (t.glassKeys) t.glassTextFill else t.textColor
        if (color != emblemTint) {
            emblemTint = color
            emblemBitmapPaint.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(bitmap, null, emblemRect, emblemBitmapPaint)
    }

    /** Key lettering. In the glass style it is translucent with a bright edge and the gradient shining through. */
    private fun drawKeyText(canvas: Canvas, text: String, cx: Float, cy: Float, t: GlassTheme) {
        if (!t.glassKeys) {
            drawCentered(canvas, text, cx, cy, textPaint)
            return
        }
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        textPaint.setShadowLayer(t.dp(3f), 0f, t.dp(1.5f), t.glassTextShadow)
        textPaint.color = t.glassTextFill
        canvas.drawText(text, cx, baseline, textPaint)
        textPaint.clearShadowLayer()
        val gradient = host?.glassGradient()
        if (gradient != null && t.glassTextGradientAlpha > 0f) {
            // Draw in backdrop coordinates so this letter shows its own slice of the gradient.
            canvas.save()
            canvas.translate(-offset.x, -offset.y)
            textPaint.shader = gradient
            textPaint.alpha = (t.glassTextGradientAlpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawText(text, cx + offset.x, baseline + offset.y, textPaint)
            textPaint.shader = null
            canvas.restore()
        }
        textPaint.style = Paint.Style.STROKE
        textPaint.strokeWidth = t.dp(0.7f)
        textPaint.color = t.glassTextRim
        canvas.drawText(text, cx, baseline, textPaint)
        textPaint.style = Paint.Style.FILL
    }

    private fun pressProgress(key: Key, now: Long): Float = when {
        key.pressed -> ((now - key.pressedAt) / PRESS_MS).coerceIn(0f, 1f)
        key.releasedAt > 0L -> (1f - (now - key.releasedAt) / RELEASE_MS).coerceIn(0f, 1f)
        else -> 0f
    }

    private val shiftActive get() = shiftState != ShiftState.OFF && layer == Layer.LETTERS

    private fun fillFor(key: Key, t: GlassTheme): Int = when (key.def.type) {
        // Return is plain glass for new lines and accent-colored for actions like Search or Send.
        KeyType.ENTER -> if (enterAction == EnterAction.NEWLINE) t.specialKeyFill else t.accentFill
        KeyType.SHIFT -> t.specialKeyFill
        KeyType.CHAR, KeyType.SPACE -> t.keyFill
        else -> t.specialKeyFill
    }

    private fun labelFor(def: KeyDef): String =
        if (def.isLetter && shiftState != ShiftState.OFF && layer == Layer.LETTERS) def.output.uppercase() else def.label

    private fun drawKeyContent(canvas: Canvas, key: Key, t: GlassTheme) {
        val v = key.visual
        val cx = v.centerX()
        val cy = v.centerY()
        val iconSize = minOf(v.height() * 0.46f, v.width() * 0.6f) * t.fontScale.coerceAtMost(1.25f)
        when (key.def.type) {
            KeyType.SHIFT -> {
                val icon = when {
                    layer != Layer.LETTERS -> Icon.SHIFT
                    shiftState == ShiftState.LOCKED -> Icon.CAPS_LOCK
                    shiftState == ShiftState.ONCE -> Icon.SHIFT_ON
                    else -> Icon.SHIFT
                }
                // Caps is shown by a filled arrow, not a highlighted key.
                Icons.draw(canvas, icon, cx, cy, iconSize, t.textColor)
            }
            KeyType.BACKSPACE -> Icons.draw(canvas, Icon.BACKSPACE, cx, cy, iconSize, t.textColor)
            KeyType.ENTER -> Icons.draw(canvas, enterAction.icon, cx, cy, iconSize,
                if (enterAction == EnterAction.NEWLINE) t.textColor else t.onAccent)
            KeyType.EMOJI -> Icons.draw(canvas, Icon.EMOJI, cx, cy, iconSize, t.textColor)
            KeyType.SPACE -> when {
                t.spaceEmblem == Prefs.SPACE_EMBLEM_ICON -> drawEmblemIcon(canvas, cx, cy, t)
                t.spaceEmblem.isNotEmpty() -> {
                    emblemPaint.textSize = minOf(v.height() * 0.5f, rowHeight * 0.36f) * t.fontScale.coerceIn(0.8f, 1.3f)
                    drawCentered(canvas, t.spaceEmblem, cx, cy, emblemPaint)
                }
            }
            KeyType.LAYER -> if (key.def.label == "1234") {
                // Gboard's number pad key: digits stacked in a small square.
                textPaint.textSize = rowHeight * 0.2f * t.fontScale
                textPaint.color = t.textColor
                val gap = textPaint.textSize * 0.55f
                drawKeyText(canvas, "1 2", cx, cy - gap, t)
                drawKeyText(canvas, "3 4", cx, cy + gap, t)
            } else {
                drawLabel(canvas, key, t, v, cx, cy)
            }
            KeyType.CHAR -> drawLabel(canvas, key, t, v, cx, cy)
            KeyType.SPACER -> Unit
        }
    }

    private fun drawLabel(canvas: Canvas, key: Key, t: GlassTheme, v: RectF, cx: Float, cy: Float) {
        val label = labelFor(key.def)
        val single = label.codePointCount(0, label.length) == 1
        textPaint.textSize = rowHeight * (if (single) 0.41f else 0.28f) * t.fontScale
        textPaint.color = t.textColor
        fitText(label, v.width() * 0.85f, textPaint)
        drawKeyText(canvas, label, cx, cy, t)
        val hint = key.def.hint
        if (hint != null) {
            hintPaint.textSize = rowHeight * 0.19f * t.fontScale
            hintPaint.color = t.secondaryTextColor
            // On wide keys (a phone turned sideways) the hint stays next to its letter instead of drifting to the key's corner.
            val nearLetter = cx + textPaint.measureText(label) / 2f + hintPaint.measureText(hint) + t.dp(8f)
            canvas.drawText(hint, minOf(v.right - t.dp(5f), nearLetter), v.top + t.dp(3f) + hintPaint.textSize, hintPaint)
        }
    }

    private fun fitText(text: String, maxWidth: Float, paint: Paint) {
        val w = paint.measureText(text)
        if (w > maxWidth && w > 0f) paint.textSize = paint.textSize * maxWidth / w
    }

    private fun drawCentered(canvas: Canvas, text: String, cx: Float, cy: Float, paint: Paint) {
        val fm = paint.fontMetrics
        canvas.drawText(text, cx, cy - (fm.ascent + fm.descent) / 2f, paint)
    }

    /**
     * Draws popups and the key preview. Called by the [GlassHost] after all children, with the
     * canvas translated to this view's top-left corner, so it may draw above the view.
     */
    fun drawOverlay(canvas: Canvas) {
        val h = host ?: return
        val t = h.theme
        if (effects.active || prefs.typingEffect != TypingEffects.OFF) {
            effects.strength = prefs.effectStrength.coerceIn(0, 100) / 100f
            effects.draw(canvas, SystemClock.uptimeMillis(), width.toFloat(), height.toFloat(), t.accent)
            if (effects.active) h.invalidateOverlay()
        }
        h.backdropOffset(this, offset)
        val bubbleFill = GlassTheme.withAlpha(if (t.dark) 0xFF3A3D4A.toInt() else 0xFFFFFFFF.toInt(), 0.94f)

        val popup = pointers.values.firstNotNullOfOrNull { it.popup }
        if (popup != null) {
            // A piece of the sheet itself (blurred photo and tint), then the same tile tint the emoji panel has.
            // The same corner radius the painter ends up using (it caps at a full pill), so the highlighted option can sit concentric inside.
            val popupRadius = (t.cornerRadiusPx + t.dp(2f)).coerceAtMost(minOf(popup.rect.width(), popup.rect.height()) / 2f)
            popupPath.reset()
            popupPath.addRoundRect(popup.rect, popupRadius, popupRadius, android.graphics.Path.Direction.CW)
            canvas.save()
            canvas.clipPath(popupPath)
            canvas.translate(-offset.x, -offset.y)
            h.drawFrostedBehind(canvas, prefs.popupBlur.coerceIn(0, 100) / 100f * t.dp(POPUP_MAX_BLUR_DP))
            canvas.restore()
            val tint = GlassTheme.withAlpha(if (t.dark) Color.BLACK else Color.WHITE, prefs.popupOpacity.coerceIn(0, 100) / 100f)
            h.painter.draw(canvas, popup.rect, popupRadius, null, offset.x, offset.y, tint, rim = false)
            textPaint.textSize = rowHeight * 0.38f * t.fontScale
            popup.options.forEachIndexed { i, option ->
                val left = popup.rect.left + (i % popup.cols) * popup.cellWidth
                val top = popup.rect.top + (i / popup.cols) * popup.cellHeight
                tmpRect.set(left, top, left + popup.cellWidth, top + popup.cellHeight)
                tmpRect.inset(t.dp(3f), t.dp(4f))
                if (i == popup.selected) {
                    // Inset by the cell margin, so the highlight's corners follow the menu's own.
                    val cellRadius = (popupRadius - t.dp(3.5f)).coerceAtLeast(t.dp(4f)).coerceAtMost(minOf(tmpRect.width(), tmpRect.height()) / 2f)
                    // A tinted pane of glass with the painter's soft highlight, not a flat fill.
                    h.painter.draw(canvas, tmpRect, cellRadius, null, offset.x, offset.y, GlassTheme.withAlpha(t.accentFill, 0.62f), rim = false)
                }
                textPaint.color = if (i == popup.selected) t.onAccent else t.textColor
                drawCentered(canvas, option, tmpRect.centerX(), tmpRect.centerY(), textPaint)
            }
            return
        }

        val key = previewKey ?: return
        val v = key.visual
        val w = maxOf(v.width() * 1.25f, t.dp(46f))
        val bh = rowHeight * 1.1f
        val cx = v.centerX().coerceIn(w / 2f + t.dp(2f), width - w / 2f - t.dp(2f))
        val top = maxOf(v.top - bh - t.dp(4f), -offset.y + t.dp(2f))
        tmpRect.set(cx - w / 2f, top, cx + w / 2f, top + bh)
        h.painter.draw(canvas, tmpRect, t.cornerRadiusPx + t.dp(2f), h.backdrop, offset.x, offset.y, bubbleFill)
        textPaint.textSize = rowHeight * 0.55f * t.fontScale
        textPaint.color = t.textColor
        val label = labelFor(key.def)
        fitText(label, w * 0.85f, textPaint)
        drawCentered(canvas, label, tmpRect.centerX(), tmpRect.centerY(), textPaint)
    }

    // ---- touch ----------------------------------------------------------------------------------

    /** When the touch being handled actually happened, to measure how long it waited for the main thread. */
    private var pointerEventTime = 0L

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pointerEventTime = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                onPointerDown(event.getPointerId(i), event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) onPointerMove(event.getPointerId(i), event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                onPointerUp(event.getPointerId(i))
            }
            MotionEvent.ACTION_CANCEL -> cancelAll()
        }
        return true
    }

    private fun keyAt(x: Float, y: Float): Key? {
        keys.firstOrNull { it.cell.contains(x, y) }?.let { return it }
        // Outside every cell (edges, centered short rows): pick the nearest key.
        return keys.minByOrNull { hypot(x - it.cell.centerX(), y - it.cell.centerY()) }
    }

    /** When a key last went down; lets heavy animations rest while the user is typing. */
    @Volatile var lastKeyDownAt = 0L
        private set

    private fun onPointerDown(id: Int, x: Float, y: Float) {
        if (pointers.values.any { it.popup != null }) return
        lastKeyDownAt = SystemClock.uptimeMillis()
        if (prefs.diagnostics) {
            Diagnostics.recordInputDelay(lastKeyDownAt - pointerEventTime)
            Diagnostics.noteTyping()
        }
        // Rolling over to a new key while the previous one is still held types the previous one.
        for ((otherId, other) in pointers.entries.toList()) {
            if (other.key.def.type == KeyType.CHAR && !other.handled) onPointerUp(otherId)
        }
        val key = keyAt(x, y) ?: return
        val p = Pointer(key, x, y)
        pointers[id] = p
        press(key)
        listener?.onKeyDown(key.def)
        val style = prefs.typingEffect
        if (style != TypingEffects.OFF && !MotionPolicy.reduced(context, prefs)) {
            effects.strength = prefs.effectStrength.coerceIn(0, 100) / 100f
            theme?.let {
                effects.accent = it.accent
                effects.spotlightColors = SpotlightPalettes.colors(
                    prefs.spotlightPalette, it.accent, it.gradientColors, SpotlightPalettes.parseCustom(prefs.spotlightColors))
            }
            effects.spotlightCycle = prefs.spotlightCycle
            effects.onPress(style, key.visual.centerX(), key.visual.centerY(), rowHeight * 1.1f, SystemClock.uptimeMillis(),
                key.visual.centerX() / width.coerceAtLeast(1))
            host?.invalidateOverlay()
        }
        if (showKeyPreview && key.def.type == KeyType.CHAR) setPreview(key)
        scheduleLongPress(id, p)
    }

    private fun scheduleLongPress(id: Int, p: Pointer) {
        p.longPress?.let { handler.removeCallbacks(it) }
        val r = Runnable { onLongPressTimeout(id) }
        p.longPress = r
        // The space bar waits longer, so a rest-then-drag (select) isn't mistaken for a long press.
        val delay = when (p.key.def.type) {
            KeyType.BACKSPACE -> REPEAT_START_MS
            KeyType.SPACE -> SPACE_LONG_PRESS_MS
            else -> LONG_PRESS_MS
        }
        handler.postDelayed(r, delay)
    }

    private fun onLongPressTimeout(id: Int) {
        val p = pointers[id] ?: return
        if (p.cursorMode) return
        val def = p.key.def
        when {
            def.type == KeyType.BACKSPACE -> {
                p.handled = true
                p.repeating = true
                startRepeat(id, 0)
            }
            listener?.onLongPress(def) == true -> {
                p.handled = true
                setPreview(null)
            }
            def.type == KeyType.CHAR && def.popup.isNotEmpty() -> {
                p.handled = true
                openPopup(p)
            }
        }
    }

    private fun startRepeat(id: Int, count: Int) {
        val p = pointers[id] ?: return
        if (!p.repeating) return
        listener?.onKey(p.key.def)
        val r = Runnable { startRepeat(id, count + 1) }
        p.longPress = r
        handler.postDelayed(r, if (count > 15) REPEAT_FAST_MS else REPEAT_MS)
    }

    private fun openPopup(p: Pointer) {
        val h = host ?: return
        val t = h.theme
        h.backdropOffset(this, offset)
        val v = p.key.visual
        val options = p.key.def.popup.map {
            if (shiftState != ShiftState.OFF && layer == Layer.LETTERS) it.uppercase() else it
        }
        val n = options.size
        val cols = if (n <= POPUP_ONE_ROW_MAX) n else (n + 1) / 2
        val rows = (n + cols - 1) / cols
        var cellWidth = maxOf(v.width(), t.dp(34f))
        val maxWidth = width - t.dp(8f)
        if (cellWidth * cols > maxWidth) cellWidth = maxWidth / cols
        val w = cellWidth * cols
        val ph = rowHeight * 0.95f
        var left = v.centerX() - cellWidth / 2f
        if (left + w > width - t.dp(4f)) left = width - t.dp(4f) - w
        if (left < t.dp(4f)) left = t.dp(4f)
        val top = maxOf(v.top - ph * rows - t.dp(6f), -offset.y + t.dp(2f))
        // Start on the option right above the key, in the bottom row, so a plain release picks it.
        val col = floor((v.centerX() - left) / cellWidth).toInt().coerceIn(0, cols - 1)
        val selected = ((rows - 1) * cols + col).coerceAtMost(n - 1)
        p.popup = Popup(options, RectF(left, top, left + w, top + ph * rows), cellWidth, ph, cols, selected)
        previewKey = null
        host?.invalidateOverlay()
    }

    private fun onPointerMove(id: Int, x: Float, y: Float) {
        val p = pointers[id] ?: return
        p.lastX = x
        p.lastY = y
        val popup = p.popup
        if (popup != null) {
            val idx = popup.indexAt(x, y)
            if (idx != popup.selected) {
                popup.selected = idx
                host?.invalidateOverlay()
            }
            return
        }
        if (p.repeating || p.handled && !p.cursorMode) return
        val t = theme ?: return
        if (p.key.def.type == KeyType.BACKSPACE) {
            if (!p.cursorMode && p.downX - x > t.dp(20f)) {
                p.cursorMode = true
                p.handled = true
                p.longPress?.let { handler.removeCallbacks(it) }
            }
            if (p.cursorMode) listener?.onBackspaceSwipe(maxOf(0, ((p.downX - x) / t.dp(26f)).toInt()))
            return
        }
        if (p.key.def.type == KeyType.SPACE) {
            if (!p.cursorMode && abs(x - p.downX) > t.dp(CURSOR_SWIPE_DP)) {
                p.cursorMode = true
                p.handled = true
                p.cursorAnchorX = x
                p.cursorAnchorY = y
                p.longPress?.let { handler.removeCallbacks(it) }
                // Resting a moment on the space bar before dragging selects text instead of moving the cursor.
                p.selecting = SystemClock.uptimeMillis() - p.downTime >= SELECT_DWELL_MS
                if (p.selecting) listener?.onSelectStart()
            }
            if (p.cursorMode) {
                val stepWidth = t.dp(11f)
                val steps = ((x - p.cursorAnchorX) / stepWidth).toInt()
                if (steps != 0) {
                    p.cursorAnchorX += steps * stepWidth
                    if (p.selecting) listener?.onCursorSelect(steps) else listener?.onCursorMove(steps)
                }
                if (prefs.freeCursor && !p.selecting) {
                    val lineHeight = t.dp(26f)
                    val lines = ((y - p.cursorAnchorY) / lineHeight).toInt()
                    if (lines != 0) {
                        p.cursorAnchorY += lines * lineHeight
                        listener?.onCursorMoveLines(lines)
                    }
                }
            }
            return
        }
        // Sliding a finger across character keys moves the press to the key under it.
        if (p.key.def.type != KeyType.CHAR) return
        // A swipe down on a key types the symbol shown in its corner.
        val hint = p.key.def.hint
        if (hint != null && !p.handled && y - p.downY > t.dp(SWIPE_DOWN_DP) && y - p.downY > 1.5f * abs(x - p.downX)) {
            p.handled = true
            p.longPress?.let { handler.removeCallbacks(it) }
            setPreview(null)
            listener?.onText(hint)
            return
        }
        val k = keyAt(x, y) ?: return
        // Fast typing makes the thumb roll sideways a little while it lifts, so a press only moves to the
        // next key after a deliberate pause and a clear distance past the edge of the first one.
        val margin = p.key.cell.width() * SLIDE_MARGIN
        val pastEdge = x < p.key.cell.left - margin || x > p.key.cell.right + margin
        if (k !== p.key && k.def.type == KeyType.CHAR && pastEdge && SystemClock.uptimeMillis() - p.downTime > SLIDE_AFTER_MS) {
            release(p.key)
            p.key = k
            press(k)
            if (showKeyPreview) setPreview(k)
            scheduleLongPress(id, p)
        }
    }

    private fun onPointerUp(id: Int) {
        val p = pointers.remove(id) ?: return
        p.longPress?.let { handler.removeCallbacks(it) }
        p.repeating = false
        release(p.key)
        if (previewKey === p.key) setPreview(null)
        val popup = p.popup
        when {
            popup != null -> {
                p.popup = null
                host?.invalidateOverlay()
                listener?.onText(popup.options[popup.selected])
            }
            p.cursorMode && p.key.def.type == KeyType.BACKSPACE -> listener?.onBackspaceSwipeEnd()
            !p.handled -> {
                if (p.key.def.type == KeyType.CHAR && p.key.def.isLetter) {
                    val c = p.key.cell
                    if (c.width() > 0f && c.height() > 0f) {
                        listener?.onKeyTouch((p.lastX - c.centerX()) / c.width(), (p.lastY - c.centerY()) / c.height())
                    }
                }
                listener?.onKey(p.key.def)
            }
        }
    }

    fun cancelAll() {
        for (p in pointers.values) {
            p.longPress?.let { handler.removeCallbacks(it) }
            p.repeating = false
            release(p.key)
        }
        pointers.clear()
        previewKey = null
        host?.invalidateOverlay()
    }

    private fun press(key: Key) {
        key.pressed = true
        key.pressedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    private fun release(key: Key) {
        if (!key.pressed) return
        key.pressed = false
        key.releasedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    private fun setPreview(key: Key?) {
        if (previewKey === key) return
        previewKey = key
        host?.invalidateOverlay()
    }

    private companion object {
        const val BASE_ROW_DP = 54f
        /** Total key area in units of one 54dp row: the same as five rows at 86%. */
        const val TOTAL_ROWS = 4.3f
        const val VERTICAL_PAD_DP = 4f
        const val PRESS_MS = 70f
        const val RELEASE_MS = 200f
        const val LONG_PRESS_MS = 380L
        /** Long-press menus with more options than this wrap to two rows. */
        const val POPUP_ONE_ROW_MAX = 8
        /** The long-press menu blurs what is behind it by up to this much. */
        const val POPUP_MAX_BLUR_DP = 14f
        /** How far down a swipe on a key must go to type its corner symbol. */
        const val SWIPE_DOWN_DP = 40f
        const val SPACE_CARD = 0
        const val SPACE_OUTLINE = 1
        const val SPACE_CLEAR = 2
        const val SPACE_UNDERLINE = 3
        const val SPACE_TINT = 4
        /** How far a space bar drag goes before it starts moving the cursor. */
        const val CURSOR_SWIPE_DP = 22f
        const val SLIDE_MARGIN = 0.3f
        const val SLIDE_AFTER_MS = 140L
        const val SPACE_LONG_PRESS_MS = 750L
        /** Resting this long on the space bar before dragging starts selecting. */
        const val SELECT_DWELL_MS = 300L
        const val REPEAT_START_MS = 420L
        const val REPEAT_MS = 60L
        const val REPEAT_FAST_MS = 30L
    }
}
