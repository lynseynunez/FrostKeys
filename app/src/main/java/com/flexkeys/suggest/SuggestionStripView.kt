package com.flexkeys.suggest

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.LinearGradient
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import com.flexkeys.keyboard.Icon
import com.flexkeys.keyboard.Icons
import com.flexkeys.theme.Fonts
import com.flexkeys.theme.Prefs
import com.flexkeys.ui.GlassHost
import com.flexkeys.ui.findGlassHost

/**
 * The glass bar above the keys. Shows up to three suggestions, or a toolbar (clipboard, emoji,
 * one-handed, settings, hide) when there is nothing to suggest or the menu button is tapped.
 */
class SuggestionStripView(context: Context) : View(context) {

    enum class Action(val icon: Icon, val label: String) {
        CLIPBOARD(Icon.CLIPBOARD, "Clipboard"),
        EMOJI(Icon.EMOJI, "Emoji"),
        GIF(Icon.GIF, "GIFs"),
        TRANSLATE(Icon.TRANSLATE, "Translate"),
        MIC(Icon.MIC, "Voice"),
        PHRASES(Icon.PHRASES, "Phrases"),
        FANCY(Icon.FANCY, "Fancy text"),
        AI(Icon.AI, "AI rewrite"),
        STICKERS(Icon.STICKER, "Stickers"),
        QUICK(Icon.QUICK, "Quick insert"),
        TEXT_TOOLS(Icon.TEXT_TOOLS, "Text tools"),
        LOOK(Icon.SLIDERS, "Appearance"),
        SETTINGS(Icon.SETTINGS, "Settings"),
        HIDE(Icon.HIDE, "Hide"),
    }

    private val prefs = Prefs.get(context)
    private var cachedItems = ""
    private var cachedActions = ToolbarItems.defaults
    /** The actions in the top row, as chosen in the menu. */
    private val toolbarActions: List<Action>
        get() {
            val saved = prefs.toolbarItems
            if (saved != cachedItems) {
                cachedItems = saved
                cachedActions = ToolbarItems.parse(saved)
            }
            return cachedActions
        }

    interface Listener {
        fun onSuggestionPicked(index: Int, text: String)
        fun onSuggestionLongPressed(text: String)
        fun onAction(action: Action)
        fun onStripTouched()
        /** The four-dot button was tapped: open or close the tools menu. */
        fun onMenuTapped()
        /** A toolbar button was held. Only some actions (clipboard) do something different. */
        fun onActionLongPressed(action: Action) {}
    }

    var listener: Listener? = null

    var suggestions: Suggestions = Suggestions.EMPTY
        set(value) {
            field = value
            if (value.slots.isNotEmpty()) toolbarOpen = false
            invalidate()
        }

    /** Highlights the toolbar button of the panel that is currently open. */
    var activeAction: Action? = null
        set(value) {
            field = value
            toolbarOpen = value != null
            invalidate()
        }

    /** True while the tools menu is open: the button becomes a back arrow. */
    var menuOpen = false
        set(value) {
            field = value
            invalidate()
        }

    private var toolbarOpen = false
    private val showingToolbar get() = toolbarOpen || menuOpen || suggestions.slots.isEmpty()

    private var host: GlassHost? = null
    private val offset = PointF()
    private val barRect = RectF()
    private val tmp = RectF()
    private val handler = Handler(Looper.getMainLooper())
    private var pressedTarget = NONE
    private var longPressFired = false
    private val longPress = Runnable {
        val idx = pressedTarget
        if (!showingToolbar && idx in suggestions.slots.indices) {
            longPressFired = true
            listener?.onSuggestionLongPressed(suggestions.slots[idx])
        } else if (showingToolbar && idx >= TOOLBAR) {
            toolbarActions.getOrNull(idx - TOOLBAR)?.takeIf { it == Action.CLIPBOARD }?.let {
                longPressFired = true
                listener?.onActionLongPressed(it)
            }
        } else if (idx == MENU) {
            longPressFired = true
            cycleBacking()
        }
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif-medium", Typeface.BOLD)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        host = findGlassHost()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val scale = host?.theme?.heightScale?.coerceIn(0.85f, 1.15f) ?: 1f
        // A floating bar has a clear strip of space under it, where the app shows between the bar and the keyboard's glass.
        val gap = if (floating) FLOAT_GAP_DP * density else 0f
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (HEIGHT_DP * density * scale + gap).toInt())
    }

    private val style get() = prefs.barStyle

    /** For the straddle style: how far down the strip the middle of the bar is, where the keyboard's glass begins. */
    fun barCenterY(): Float = (dp(4f) + (height - dp(2f))) / 2f
    private val floating get() = style in STYLE_ISLAND..STYLE_DOCK
    private val gapPx get() = if (floating) dp(FLOAT_GAP_DP) else 0f
    private val sideInset get() = when (style) {
        STYLE_ISLAND -> maxOf(dp(5f), width * 0.11f)
        STYLE_DOCK -> dp(18f)
        STYLE_STRADDLE -> dp(12f)
        else -> dp(5f)
    }
    /** Space between the menu button and the rest in the split style. */
    private val splitGap get() = if (style == STYLE_SPLIT) dp(6f) else 0f
    private fun contentLeftEdge() = sideInset + menuWidth + splitGap

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var rimShader: Shader? = null
    private var rimHeight = -1f
    private var rimDark = false

    /** A soft shadow under a floating pane, drawn as a few faint layers so it works on every Android version. */
    private fun drawShadow(canvas: Canvas, r: RectF, radius: Float, strength: Float) {
        for (i in 4 downTo 1) {
            shadowPaint.color = android.graphics.Color.argb((strength * 255f * (0.16f / i)).toInt().coerceIn(0, 255), 0, 0, 0)
            val grow = dp(1.6f) * i
            canvas.drawRoundRect(r.left - grow * 0.6f, r.top + grow * 0.5f, r.right + grow * 0.6f, r.bottom + grow * 1.5f, radius + grow, radius + grow, shadowPaint)
        }
    }

    /** A thin bright edge along the top fading down, so a pane looks lit from above. */
    private fun drawRim(canvas: Canvas, r: RectF, radius: Float, dark: Boolean) {
        if (rimShader == null || rimHeight != r.height() || rimDark != dark) {
            rimHeight = r.height()
            rimDark = dark
            rimShader = LinearGradient(0f, 0f, 0f, r.height(),
                intArrayOf(com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.WHITE, if (dark) 0.50f else 0.9f), 0, 0,
                    com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.WHITE, if (dark) 0.10f else 0.3f)),
                floatArrayOf(0f, 0.4f, 0.7f, 1f), Shader.TileMode.CLAMP)
        }
        val w = dp(1.2f)
        rimPaint.strokeWidth = w
        rimPaint.shader = rimShader
        canvas.save()
        canvas.translate(r.left, r.top)
        canvas.drawRoundRect(w / 2f, w / 2f, r.width() - w / 2f, r.height() - w / 2f, radius, radius, rimPaint)
        canvas.restore()
    }

    private val customFill get() = prefs.barFill != com.flexkeys.suggest.BarFill.OFF && !prefs.barKeyLook
    private val hsvTmp = FloatArray(3)
    /** A color with its saturation scaled by the bar's saturation setting. */
    private fun tone(c: Int): Int {
        val k = prefs.barSaturation.coerceIn(0, 100) / 100f
        if (k >= 1f) return c
        android.graphics.Color.colorToHSV(c, hsvTmp)
        hsvTmp[1] *= k
        return android.graphics.Color.HSVToColor(android.graphics.Color.alpha(c), hsvTmp)
    }
    private val barColors get() = intArrayOf(tone(prefs.barColor1), tone(prefs.barColor2), tone(prefs.barColor3))
    private val clockStart = android.os.SystemClock.uptimeMillis()
    private fun seconds() = (android.os.SystemClock.uptimeMillis() - clockStart) / 1000f

    /** While drawing split capsules, the whole bar's shape: both capsules take their glow from one shared band. */
    private var fillGeo: RectF? = null

    private fun pane(canvas: Canvas, h: GlassHost, r: RectF, tint: Int, shadow: Float, rimOn: Boolean = true) {
        val radius = r.height() / 2f * (if (customFill) prefs.barRound.coerceIn(0, 100) / 100f else 1f)
        if (prefs.barKeyLook) { keyboardLook(canvas, h, r, h.theme.dark); return }
        if (customFill) { halo(canvas, h, r, radius, shadow); return }
        if (prefs.barStyle != 0 && prefs.barFill == BarFill.OFF) { milkyGlass(canvas, h, r, h.theme.dark); return }
        if (shadow > 0f) drawShadow(canvas, r, radius, shadow)
        h.painter.draw(canvas, r, radius, null, offset.x, offset.y, tint, 0f)
        if (rimOn) drawRim(canvas, r, radius, h.theme.dark)
    }

    private val lookPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lookClip = android.graphics.Path()
    private val lookRect = RectF()

    /** The bar made of exactly the keyboard's own glass: the same blurred photo, tint and gradient as the sheet below, so it looks like a piece of it. */
    private fun keyboardLook(canvas: Canvas, h: GlassHost, r: RectF, dark: Boolean) {
        val radius = r.height() / 2f * (prefs.barRound.coerceIn(0, 100) / 100f)
        canvas.save()
        lookClip.reset()
        lookClip.addRoundRect(r, radius, radius, android.graphics.Path.Direction.CW)
        canvas.clipPath(lookClip)
        canvas.translate(-offset.x, -offset.y)
        lookRect.set(r.left + offset.x, r.top + offset.y, r.right + offset.x, r.bottom + offset.y)
        h.backdrop.drawBlurred(canvas, 0f, 0f)
        lookPaint.style = Paint.Style.FILL
        lookPaint.shader = null
        lookPaint.color = h.theme.sheetTint
        canvas.drawRect(lookRect, lookPaint)
        h.glassGradient()?.let {
            lookPaint.shader = it
            lookPaint.alpha = (h.theme.sheetGradientAlpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawRect(lookRect, lookPaint)
            lookPaint.shader = null
        }
        // Everything else the keyboard glass does: grain, the glass animation and the tilt shimmer.
        h.drawSheetGrain(canvas, lookRect)
        h.drawSheetEffects(canvas, lookRect, false)
        canvas.restore()
        if (h.glassAnimating) postInvalidateDelayed(66L)
        BarFill.drawEdge(canvas, r, radius, prefs.barEdge.coerceAtLeast(20), dp(0.9f))
    }

    /** Glass like the message field in Sakuri Messages: the blurred backdrop, a milky white wash a touch brighter at the top, and a soft fading edge. No dark veil, no hard rim. */
    private fun milkyGlass(canvas: Canvas, h: GlassHost, r: RectF, dark: Boolean) {
        val radius = r.height() / 2f * (prefs.barRound.coerceIn(0, 100) / 100f)
        h.painter.draw(canvas, r, radius, null, offset.x, offset.y, 0, 0f)
        if (prefs.barMatch) photoLayer(canvas, h, r, radius)
        val top = if (dark) 0.17f else 0.45f
        val bottom = if (dark) 0.09f else 0.30f
        if (prefs.barGlassTint > 0) BarFill.drawPlain(canvas, r, radius, prefs.barColor1, null, prefs.barGlassTint / 100f * 0.7f)
        BarFill.drawWash(canvas, r, radius, top, bottom)
        BarFill.drawEdge(canvas, r, radius, prefs.barEdge, dp(0.9f))
    }

    /** The keyboard's own blurred background photo, continuing up into the bar (the photo only, never the keys), faded to the chosen strength. */
    private val photoClip = android.graphics.Path()
    private fun photoLayer(canvas: Canvas, h: GlassHost, r: RectF, radius: Float) {
        val a = (prefs.barPhotoAmount.coerceIn(5, 100) / 100f * 255f).toInt()
        val save = canvas.saveLayerAlpha(r.left, r.top, r.right, r.bottom, a)
        photoClip.reset()
        photoClip.addRoundRect(r, radius, radius, android.graphics.Path.Direction.CW)
        canvas.clipPath(photoClip)
        // The sheet's own background (the blurred photo), drawn in backdrop coordinates so it lines up with the keyboard below.
        canvas.translate(-offset.x, -offset.y)
        h.drawSheetBackground(canvas)
        canvas.restoreToCount(save)
    }

    /** The bar fill, the same options as the sent bubbles in Sakuri Messages: halo glow, frosted halo, gradient or solid, at a chosen opacity. */
    private fun halo(canvas: Canvas, h: GlassHost, r: RectF, radius: Float, shadow: Float) {
        val fill = prefs.barFill
        val colors = barColors
        val opacity = prefs.barOpacity.coerceIn(10, 100) / 100f
        val strength = prefs.barStrength.coerceIn(30, 100) / 100f
        val seed = prefs.barSeed
        val spread = prefs.barSpread.coerceIn(40, 300) / 100f
        val size = prefs.barGlowSize.coerceIn(10, 250) / 100f
        val geo = fillGeo ?: r
        val speed = BarFill.motionSpeed(prefs.barMotion)
        // A soft colored lift under the bar (never a black drop shadow), only while the fill is solid enough to need one.
        for (i in 3 downTo 1) {
            shadowPaint.color = android.graphics.Color.argb((shadow * opacity * 255f * (0.10f / i)).toInt().coerceIn(0, 255),
                android.graphics.Color.red(colors[1]), android.graphics.Color.green(colors[1]), android.graphics.Color.blue(colors[1]))
            val grow = dp(2.2f) * i
            canvas.drawRoundRect(r.left - grow * 0.5f, r.top + grow * 0.6f, r.right + grow * 0.5f, r.bottom + grow * 1.6f, radius + grow, radius + grow, shadowPaint)
        }
        if (fill == BarFill.FROSTED) {
            h.painter.draw(canvas, r, radius, null, offset.x, offset.y, com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.BLACK, 0.20f), 0f)
            if (prefs.barMatch) photoLayer(canvas, h, r, radius)
            val tint = BarFill.tintCurve(prefs.barTint.coerceIn(10, 90))
            BarFill.drawHalo(canvas, r, radius, colors, (strength * tint * opacity).coerceAtMost(1f), tint * opacity, seconds(), speed, true, seed, spread, geo, tone(prefs.barBase), size)
        } else {
            // Below full opacity the fill lays over the keyboard's own glass, so it reads as tinted glass.
            if (opacity < 1f) h.painter.draw(canvas, r, radius, null, offset.x, offset.y, com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.BLACK, 0.20f), 0f)
            when (fill) {
                BarFill.SOLID -> { BarFill.drawPlain(canvas, r, radius, colors[0], null, opacity, geo); if (prefs.barMatch) photoLayer(canvas, h, r, radius) }
                BarFill.GRADIENT -> { BarFill.drawPlain(canvas, r, radius, colors[0], colors[1], opacity, geo); if (prefs.barMatch) photoLayer(canvas, h, r, radius) }
                else -> BarFill.drawHalo(canvas, r, radius, colors, strength * opacity, opacity, seconds(), speed, false, seed, spread, geo, tone(prefs.barBase), size,
                    mid = if (prefs.barMatch) ({ photoLayer(canvas, h, r, radius) }) else null)
            }
        }
        BarFill.drawEdge(canvas, r, radius, prefs.barEdge, dp(0.9f))
        val glyph = when (prefs.barDeco) { 1 -> "\uD83C\uDF38"; 2 -> "\u2726"; 3 -> "\u2665"; else -> "" }
        if (glyph.isNotEmpty()) BarFill.drawDecoration(canvas, glyph, r.right - dp(6f) + dp(prefs.barDecoX.toFloat()), r.top + dp(9f) + dp(prefs.barDecoY.toFloat()), dp(15f))
        if (prefs.barMotion > 0) postInvalidateOnAnimation()
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private val menuWidth get() = height - gapPx

    override fun onDraw(canvas: Canvas) {
        drawBar(canvas)
        drawBackingLabel(canvas)
    }

    /** The app this strip is shown in; what sits behind the bar is remembered per app. */
    var appPackage: String = ""
        set(value) { if (field != value) { field = value; invalidate(); (host as? View)?.invalidate() } }

    private val backingPaint = Paint()
    private var backingLabel = ""
    private var backingLabelUntil = 0L

    /** The color painted behind the bar (and the keyboard's curved top corners) in this app, or null for transparent. The keyboard view paints it. */
    fun backingColor(): Int? {
        if (style == STYLE_IN_KEYBOARD) return null
        val h = host ?: return null
        return BarBacking.color(BarBacking.get(prefs.barBackings, appPackage), h.theme.baseBottom)
    }

    /** Long-press on the menu button: the next choice for this app. */
    private fun cycleBacking() {
        if (appPackage.isEmpty() || style == STYLE_IN_KEYBOARD) {
            backingLabel = if (style == STYLE_IN_KEYBOARD) "Floating bar styles only" else "Unknown app"
        } else {
            val next = (BarBacking.get(prefs.barBackings, appPackage) + 1) % BarBacking.names.size
            prefs.barBackings = BarBacking.set(prefs.barBackings, appPackage, next)
            backingLabel = "Behind the bar in this app: ${BarBacking.names[next]}"
        }
        backingLabelUntil = android.os.SystemClock.uptimeMillis() + 1800L
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        invalidate()
        (host as? View)?.invalidate()
        postInvalidateDelayed(1850L)
    }

    private fun drawBackingLabel(canvas: Canvas) {
        if (android.os.SystemClock.uptimeMillis() > backingLabelUntil || backingLabel.isEmpty()) return
        textPaint.color = android.graphics.Color.WHITE
        textPaint.textSize = dp(13f)
        textPaint.typeface = regular
        val w = textPaint.measureText(backingLabel) + dp(24f)
        val h = dp(30f)
        tmp.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        fillPaint.color = 0xE6101018.toInt()
        canvas.drawRoundRect(tmp, h / 2f, h / 2f, fillPaint)
        val fm = textPaint.fontMetrics
        canvas.drawText(backingLabel, tmp.centerX(), tmp.centerY() - (fm.ascent + fm.descent) / 2f, textPaint)
    }

    private fun drawBar(canvas: Canvas) {
        val h = host ?: return
        val t = h.theme
        h.backdropOffset(this, offset)
        // The strip sits directly on the keyboard's glass sheet, like iOS.
        val inset = sideInset
        barRect.set(inset, dp(4f), width - inset, height - gapPx - dp(2f))
        val veil = com.flexkeys.theme.GlassTheme.withAlpha(if (t.dark) android.graphics.Color.BLACK else android.graphics.Color.WHITE, 0.24f)
        when (style) {
            // In the keyboard: nothing is drawn unless a bar fill is chosen, then the bar becomes a pill inside the keyboard.
            STYLE_IN_KEYBOARD -> if (customFill) pane(canvas, h, barRect, veil, 0.6f)
            STYLE_CLASSIC -> if (customFill) pane(canvas, h, barRect, veil, 0.6f) else h.painter.draw(canvas, barRect, barRect.height() * 0.5f, null, offset.x, offset.y, veil, 0f)
            STYLE_ISLAND -> pane(canvas, h, barRect, veil, 0.9f)
            // Straddle: the bar sits across the keyboard's top edge, so it needs a firmer tint to read over both the app and the glass.
            STYLE_STRADDLE -> pane(canvas, h, barRect,
                com.flexkeys.theme.GlassTheme.withAlpha(if (t.dark) android.graphics.Color.BLACK else android.graphics.Color.WHITE, 0.38f), 1f)
            STYLE_SPLIT -> {
                // Two capsules: the menu button, and everything else. They share one fill band, so a halo flows across both.
                fillGeo = barRect
                tmp.set(barRect.left, barRect.top, barRect.left + menuWidth, barRect.bottom)
                pane(canvas, h, tmp, veil, 0.7f)
                tmp.set(contentLeftEdge(), barRect.top, barRect.right, barRect.bottom)
                pane(canvas, h, tmp, veil, 0.7f)
                fillGeo = null
            }
            STYLE_DOCK -> pane(canvas, h, barRect,
                com.flexkeys.theme.GlassTheme.withAlpha(if (t.dark) android.graphics.Color.BLACK else android.graphics.Color.WHITE, 0.45f), 1.2f, rimOn = false)
        }

        val iconSize = barRect.height() * 0.5f
        // On a colored halo fill the writing is white, whatever the keyboard's own text color is.
        val fg = if (customFill) (if (prefs.barSoftIcons) com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.WHITE, 0.86f) else android.graphics.Color.WHITE) else t.textColor
        val fg2 = if (customFill) com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.WHITE, if (prefs.barSoftIcons) 0.6f else 0.78f) else t.secondaryTextColor
        // Menu button on the left.
        tmp.set(barRect.left, barRect.top, barRect.left + menuWidth, barRect.bottom)
        drawPressed(canvas, MENU, tmp)
        Icons.draw(canvas, if (menuOpen) Icon.ARROW_LEFT else Icon.MENU,
            tmp.centerX(), tmp.centerY(), iconSize * 0.9f, fg2)

        val contentLeft = contentLeftEdge()
        val contentWidth = barRect.right - contentLeft - dp(6f)
        if (showingToolbar) {
            val actions = toolbarActions
            val slot = contentWidth / actions.size
            actions.forEachIndexed { i, action ->
                tmp.set(contentLeft + i * slot, barRect.top, contentLeft + (i + 1) * slot, barRect.bottom)
                if (action == activeAction) {
                    fillPaint.color = t.accentSoft
                    val r = tmp.height() * 0.42f
                    canvas.drawCircle(tmp.centerX(), tmp.centerY(), r, fillPaint)
                }
                drawPressed(canvas, TOOLBAR + i, tmp)
                if (style == STYLE_DOCK && pressedTarget == TOOLBAR + i) {
                    // The tool under your thumb lifts and grows, with a small dot under it.
                    Icons.draw(canvas, action.icon, tmp.centerX(), tmp.centerY() - dp(5f), iconSize * 1.28f, fg)
                    fillPaint.color = t.accent
                    canvas.drawCircle(tmp.centerX(), barRect.bottom - dp(5f), dp(2f), fillPaint)
                } else {
                    Icons.draw(canvas, action.icon, tmp.centerX(), tmp.centerY(), iconSize, fg)
                }
            }
            return
        }

        val slots = suggestions.slots
        val count = 3
        val slot = contentWidth / count
        dividerPaint.color = if (customFill) com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.WHITE, 0.25f) else t.divider
        dividerPaint.strokeWidth = dp(1f)
        for (i in 0 until count) {
            tmp.set(contentLeft + i * slot, barRect.top, contentLeft + (i + 1) * slot, barRect.bottom)
            if (i > 0) canvas.drawLine(tmp.left, tmp.top + dp(10f), tmp.left, tmp.bottom - dp(10f), dividerPaint)
            val word = slots.getOrNull(i) ?: continue
            val highlighted = i == suggestions.highlighted || i == suggestions.clipIndex || i == suggestions.calcIndex || i == suggestions.learnIndex
            if (highlighted) {
                fillPaint.color = if (customFill) com.flexkeys.theme.GlassTheme.withAlpha(android.graphics.Color.WHITE, 0.22f) else t.accentSoft
                val pill = RectF(tmp).apply { inset(dp(4f), dp(5f)) }
                canvas.drawRoundRect(pill, pill.height() / 2f, pill.height() / 2f, fillPaint)
            }
            drawPressed(canvas, i, tmp)
            Fonts.apply(textPaint, context, t.fontId, if (highlighted || (suggestions.highlighted < 0 && i == 1)) 620 else 440)
            textPaint.textSize = barRect.height() * 0.40f * t.fontScale.coerceIn(0.8f, 1.3f) * prefs.suggestionFontPercent.coerceIn(50, 130) / 100f
            textPaint.color = if (highlighted || i == 1) fg else fg2
            val label = if (i == suggestions.typedIndex && suggestions.correction != null) "“$word”" else word
            val shown = TextUtils.ellipsize(label, textPaint, tmp.width() - dp(10f), TextUtils.TruncateAt.END).toString()
            val fm = textPaint.fontMetrics
            canvas.drawText(shown, tmp.centerX(), tmp.centerY() - (fm.ascent + fm.descent) / 2f, textPaint)
        }
    }

    private fun drawPressed(canvas: Canvas, target: Int, rect: RectF) {
        if (target != pressedTarget) return
        val t = host?.theme ?: return
        fillPaint.color = t.pressedOverlay
        val r = RectF(rect).apply { inset(dp(3f), dp(4f)) }
        canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, fillPaint)
    }

    private fun targetAt(x: Float): Int {
        val left = sideInset
        if (x < left + menuWidth) return MENU
        val contentLeft = contentLeftEdge()
        val contentWidth = width - sideInset - contentLeft - dp(6f)
        return if (showingToolbar) {
            val n = toolbarActions.size
            TOOLBAR + ((x - contentLeft) / (contentWidth / n)).toInt().coerceIn(0, n - 1)
        } else {
            ((x - contentLeft) / (contentWidth / 3)).toInt().coerceIn(0, 2)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedTarget = targetAt(event.x)
                longPressFired = false
                listener?.onStripTouched()
                handler.postDelayed(longPress, 500L)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                val target = pressedTarget
                pressedTarget = NONE
                invalidate()
                if (!longPressFired && target == targetAt(event.x)) fire(target)
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                pressedTarget = NONE
                invalidate()
            }
        }
        return true
    }

    private fun fire(target: Int) {
        when {
            target == MENU -> listener?.onMenuTapped()
            target >= TOOLBAR -> {
                val action = toolbarActions[target - TOOLBAR]
                listener?.onAction(action)
            }
            !showingToolbar -> suggestions.slots.getOrNull(target)?.let { listener?.onSuggestionPicked(target, it) }
        }
    }

    private companion object {
        const val HEIGHT_DP = 46f
        const val FLOAT_GAP_DP = 10f
        const val STYLE_IN_KEYBOARD = 0
        const val STYLE_CLASSIC = 1
        const val STYLE_ISLAND = 2
        const val STYLE_SPLIT = 3
        const val STYLE_DOCK = 4
        const val STYLE_STRADDLE = 5
        const val NONE = -1
        const val MENU = -2
        const val TOOLBAR = 100
    }
}
