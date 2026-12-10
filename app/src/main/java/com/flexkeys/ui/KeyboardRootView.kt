package com.flexkeys.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.os.Build
import android.view.WindowInsets
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.PointF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import com.flexkeys.clipboard.ClipboardPanel
import com.flexkeys.phrases.PhrasesPanel
import com.flexkeys.stickers.StickerPanel
import com.flexkeys.texttools.TextToolsBar
import com.flexkeys.suggest.MenuPanel
import com.flexkeys.suggest.QuickInsertPanel
import com.flexkeys.gif.GifPanel
import com.flexkeys.ai.AiBar
import com.flexkeys.fancy.FancyBar
import com.flexkeys.look.LookBar
import com.flexkeys.translate.TranslateBar
import com.flexkeys.translate.TranslateListener
import com.flexkeys.emoji.EmojiIndex
import com.flexkeys.emoji.EmojiPanel
import com.flexkeys.emoji.EmojiSearchBar
import com.flexkeys.keyboard.KeyboardView
import com.flexkeys.layout.KeyDef
import com.flexkeys.layout.KeyType
import com.flexkeys.suggest.SuggestionStripView
import com.flexkeys.theme.BackgroundImageStore
import com.flexkeys.theme.GlassBackdrop
import com.flexkeys.theme.GlassPainter
import com.flexkeys.theme.GlassTheme
import com.flexkeys.theme.RefractionShader
import com.flexkeys.theme.Prefs

/**
 * Top-level keyboard view, used both by the input method and by the live preview in the
 * settings app. Draws the shared backdrop, hosts the keyboard and draws its popups on top.
 */
class KeyboardRootView(context: Context, initialTheme: GlassTheme) : LinearLayout(context), GlassHost {

    override var theme: GlassTheme = initialTheme
        private set
    override val backdrop = GlassBackdrop().apply { setTheme(initialTheme) }
    override val painter = GlassPainter(initialTheme)

    val strip = SuggestionStripView(context)
    val keyboardView = KeyboardView(context)

    /** Holds the keyboard row and, on top of it, the emoji and clipboard panels. */
    private val content = PanelFrame(context).apply { clipChildren = false; clipToPadding = false }
    private val keyboardRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        clipChildren = false
        clipToPadding = false
    }

    /** Receives emoji, clipboard pastes and panel navigation from the panels. */
    interface PanelListener : EmojiPanel.Listener, ClipboardPanel.Listener, MenuPanel.Listener, PhrasesPanel.Listener, StickerPanel.Listener, GifPanel.Listener, QuickInsertPanel.Listener, TranslateListener, ToolListener

    enum class Panel { NONE, EMOJI, CLIPBOARD, GIF, PHRASES, MENU, STICKERS, QUICK }

    /** The GIF search being shown or typed (kept while the GIF panel is closed and reopened). */
    private var gifQuery = ""
    var gifSearching = false
        private set

    /** The translator, shown in place of the suggestion strip while it is open. */
    private val translateBar = TranslateBar(
        context,
        onInsert = { text ->
            panelListener?.onTranslateInsert(text)
            endTranslate()
        },
        onClose = { endTranslate() },
    )
    private val fancyBar = FancyBar(
        context,
        onInsert = { text ->
            panelListener?.onToolInsert(text)
            endTool()
        },
        onClose = { endTool() },
    )

    private val lookBar = LookBar(context) { endTool() }

    private val textToolsBar = TextToolsBar(
        context,
        sourceProvider = { panelListener?.toolSource(wholeField = true) ?: ToolSource("", false) },
        onReplace = { text, whole ->
            panelListener?.onToolReplace(text, whole)
            endTool()
        },
        onClose = { endTool() },
    )

    private val aiBar = AiBar(
        context,
        sourceProvider = { panelListener?.toolSource(wholeField = true) ?: ToolSource("", false) },
        onReplace = { text, whole ->
            panelListener?.onToolReplace(text, whole)
            endTool()
        },
        onClose = { endTool() },
    )

    /** The tool bar (translator, fancy text...) currently replacing the suggestion strip, if any. */
    private var activeTool: ToolBar? = null
    val translating get() = activeTool != null

    /** Replaces the suggestion strip while searching emoji. */
    private val emojiSearchBar = EmojiSearchBar(
        context,
        onPick = { emoji ->
            EmojiIndex.addRecent(Prefs.get(context), emoji)
            panelListener?.onEmoji(emoji)
        },
        onClose = { if (gifSearching) endGifSearch(submit = false) else setEmojiSearch(false) },
    )
    var emojiSearching = false
        private set

    /** Set by the input method, whose glass continues behind the navigation bar. */
    var extendBehindNavigationBar = false

    var panelListener: PanelListener? = null
    var panel: Panel = Panel.NONE
        private set
    private var panelView: View? = null

    private var gradient: Shader? = null

    private fun rebuildGradient() {
        gradient = if (width <= 0 || height <= 0 || theme.gradientStrength <= 0f) null else {
            LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), theme.gradientColors,
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        }
    }

    override fun glassGradient(): Shader? = gradient

    // ---- tilt shimmer: a soft highlight that slides across the glass as the phone moves ----
    private val shimmerPrefs = Prefs.get(context)
    /** True for a moment after each key press: heavy redraws wait so typing stays smooth. */
    private val typingBusy get() = android.os.SystemClock.uptimeMillis() - keyboardView.lastKeyDownAt < 450L

    private var lastTiltDraw = 0L

    private val tilt = TiltSensor(context) {
        // While typing, effects keep moving but redraw about half as often, so keys stay responsive.
        val now = android.os.SystemClock.uptimeMillis()
        if (!typingBusy || now - lastTiltDraw >= 66L) {
            lastTiltDraw = now
            invalidate()
            keyboardView.invalidate()
        }
    }
    private val glassAnimation = GlassAnimation()

    private val shimmerMatrix = android.graphics.Matrix()
    private val shimmerShader = LinearGradient(-0.5f, 0f, 0.5f, 0f,
        intArrayOf(0x00FFFFFF, 0xFFFFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** True when animations should rest to save battery. */
    private val saving get() = (shimmerPrefs.batterySaver && PowerState.isLow(context)) || MotionPolicy.reduced(context, shimmerPrefs)

    /** The sheet's sliding highlight and the lettering drift. */
    private val shimmerOn get() = shimmerPrefs.shimmer && !saving

    /** Anything that needs the tilt readings. */
    private val tiltWanted get() = shimmerPrefs.shimmer && !saving
    private val shimmerAmount get() = shimmerPrefs.shimmerStrength.coerceIn(0, 100) / 100f

    override val shimmerX: Float get() = if (tiltWanted) tilt.x * shimmerAmount else 0f
    override val shimmerY: Float get() = if (tiltWanted) tilt.y * shimmerAmount else 0f

    /** The sensor only runs while the keyboard is on screen and the setting is on. */
    private fun syncShimmer() {
        val animationFollowsTilt = shimmerPrefs.glassAnimation != GlassAnimation.OFF && shimmerPrefs.animationTilt && !saving
        if ((tiltWanted || animationFollowsTilt) && isShown) tilt.start() else tilt.stop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncShimmer()
        if (visibility == VISIBLE) refreshRefraction()
    }

    override fun onDetachedFromWindow() {
        tilt.stop()
        super.onDetachedFromWindow()
    }

    private val sheetPath = Path()
    private val sheetRect = RectF()
    private val sheetPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        keyboardView.onKeysLaidOut = { post { updateRefraction() } }
        orientation = VERTICAL
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        addView(translateBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        translateBar.visibility = View.GONE
        addView(fancyBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        fancyBar.visibility = View.GONE
        addView(textToolsBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        textToolsBar.visibility = View.GONE
        addView(lookBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        lookBar.visibility = View.GONE
        addView(aiBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        aiBar.visibility = View.GONE
        addView(emojiSearchBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        emojiSearchBar.visibility = View.GONE
        addView(strip, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(keyboardRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        keyboardRow.addView(keyboardView, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // In the input method the glass extends behind the navigation bar; keep the keys above it.
        setOnApplyWindowInsetsListener { _, insets ->
            if (!extendBehindNavigationBar) return@setOnApplyWindowInsetsListener insets
            val bottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            bottomPadding = bottom
            applyPaddings()
            insets
        }
    }

    /**
     * Sizes every panel to exactly the height of the keys, so the emoji grid or clipboard list
     * never makes the keyboard taller.
     */
    private class PanelFrame(context: Context) : FrameLayout(context) {
        private companion object {
            const val GIF_HEIGHT_FACTOR = 1.45f
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val keys = getChildAt(0)
            if (keys == null) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            measureChild(keys, widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val width = MeasureSpec.getSize(widthMeasureSpec)
            var height = keys.measuredHeight
            for (i in 1 until childCount) {
                val child = getChildAt(i)
                // The GIF grid gets extra height: there is a lot to browse and scroll through.
                val h = if (child is GifPanel) (keys.measuredHeight * GIF_HEIGHT_FACTOR).toInt() else keys.measuredHeight
                child.measure(
                    MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
                )
                height = maxOf(height, h)
            }
            setMeasuredDimension(width, height)
        }
    }

    /** Shows the emoji or clipboard panel in place of the keys, or goes back to the keys. */
    fun showPanel(newPanel: Panel) {
        if (newPanel == panel) return
        keyboardView.cancelAll()
        panelView?.let { content.removeView(it) }
        panelView = null
        val l = panelListener
        if (newPanel != Panel.NONE && l != null) {
            val view = when (newPanel) {
                Panel.EMOJI -> EmojiPanel(context, l)
                Panel.GIF -> GifPanel(context, l, gifQuery)
                Panel.PHRASES -> PhrasesPanel(context, l)
                Panel.STICKERS -> StickerPanel(context, l)
                Panel.MENU -> MenuPanel(context, l) { strip.invalidate() }
                Panel.QUICK -> QuickInsertPanel(context, l)
                else -> ClipboardPanel(context, l)
            }
            content.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            panelView = view
            panel = newPanel
            if (layoutPrefs.xSpring) {
                // Experimental: the panel rises into place with a small overshoot.
                view.alpha = 0f
                view.translationY = theme.dp(28f)
                view.animate().alpha(1f).translationY(0f).setDuration(320L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.4f)).start()
            }
        } else {
            panel = Panel.NONE
        }
        keyboardRow.visibility = if (panel == Panel.NONE) View.VISIBLE else View.INVISIBLE
        strip.activeAction = when (panel) {
            Panel.EMOJI -> SuggestionStripView.Action.EMOJI
            Panel.CLIPBOARD -> SuggestionStripView.Action.CLIPBOARD
            Panel.GIF -> SuggestionStripView.Action.GIF
            Panel.PHRASES -> SuggestionStripView.Action.PHRASES
            Panel.STICKERS -> SuggestionStripView.Action.STICKERS
            Panel.QUICK -> SuggestionStripView.Action.QUICK
            Panel.MENU -> null
            Panel.NONE -> null
        }
        strip.menuOpen = panel == Panel.MENU
        updateRefraction()
        invalidate()
    }

    /**
     * Emoji search: the keys stay visible and type into the search bar. Closing the search
     * returns to the emoji panel.
     */
    fun setEmojiSearch(on: Boolean) {
        if (on == emojiSearching) return
        emojiSearching = on
        emojiSearchBar.setQuery("")
        emojiSearchBar.visibility = if (on) View.VISIBLE else View.GONE
        strip.visibility = if (on) View.GONE else View.VISIBLE
        showPanel(if (on) Panel.NONE else Panel.EMOJI)
    }

    /** GIF search: type on the keys, press return, and the GIF panel reopens with the results. */
    fun startGifSearch() {
        if (gifSearching) return
        gifSearching = true
        emojiSearchBar.setGifMode(true)
        emojiSearchBar.setQuery(gifQuery)
        emojiSearchBar.visibility = View.VISIBLE
        strip.visibility = View.GONE
        showPanel(Panel.NONE)
    }

    private fun endGifSearch(submit: Boolean) {
        if (!gifSearching) return
        if (submit) gifQuery = emojiSearchBar.query.trim()
        gifSearching = false
        emojiSearchBar.setGifMode(false)
        emojiSearchBar.visibility = View.GONE
        strip.visibility = View.VISIBLE
        showPanel(Panel.GIF)
    }

    /** Opens the translator: type on the keys (or paste a copied message) to translate. */
    fun startTranslate() = startTool(translateBar)

    fun endTranslate() {
        if (activeTool === translateBar) endTool()
    }

    /** Opens fancy text, starting from [text] (the user's selection, possibly empty). */
    fun startFancy(text: String) {
        startTool(fancyBar)
        fancyBar.start(text)
    }

    /** Opens the live look controls above the keys. */
    fun startLook() = startTool(lookBar)

    /** Called after the text field changed, so AI rewrite can pick up what was typed. */
    fun refreshTools() {
        if (activeTool === aiBar) aiBar.refreshSource()
        if (activeTool === textToolsBar) textToolsBar.refreshSource()
    }

    /** Opens the text tools on [source]: the selection, or the whole field when nothing is selected. */
    fun startTextTools(source: ToolSource) {
        startTool(textToolsBar)
        textToolsBar.start(source.text, source.isSelection)
    }

    /** Opens AI rewrite on [source]: the selection, or the whole field when nothing is selected. */
    fun startAi(source: ToolSource) {
        startTool(aiBar)
        aiBar.start(source.text, source.isSelection)
    }

    private fun startTool(bar: ToolBar) {
        if (activeTool === bar) return
        if (activeTool != null) endTool()
        cancelEmojiSearch()
        showPanel(Panel.NONE)
        activeTool = bar
        bar.reset()
        (bar as View).visibility = View.VISIBLE
        strip.visibility = View.GONE
    }

    fun endTool() {
        val bar = activeTool ?: return
        activeTool = null
        bar.reset()
        (bar as View).visibility = View.GONE
        strip.visibility = View.VISIBLE
    }

    private fun routeKeyToTool(bar: ToolBar, key: KeyDef, shifted: Boolean): Boolean {
        val q = bar.query
        when (key.type) {
            KeyType.CHAR -> bar.setQuery(q + if (key.isLetter && shifted) key.output.uppercase() else key.output)
            KeyType.SPACE -> bar.setQuery("$q ")
            KeyType.BACKSPACE -> if (q.isNotEmpty()) bar.setQuery(q.dropLast(1))
            KeyType.ENTER -> bar.onEnter()
            KeyType.EMOJI -> endTool()
            else -> return false
        }
        return true
    }

    /** Leaves any emoji or GIF search without opening a panel (e.g. a new text field). */
    fun cancelEmojiSearch() {
        endTool()
        if (gifSearching) {
            gifSearching = false
            emojiSearchBar.setGifMode(false)
        }
        if (!emojiSearching && emojiSearchBar.visibility != View.VISIBLE) return
        emojiSearching = false
        emojiSearchBar.visibility = View.GONE
        strip.visibility = View.VISIBLE
    }

    /** While searching emoji, typed keys edit the query. Returns true if the key was used. */
    fun routeKeyToSearch(key: KeyDef, shifted: Boolean): Boolean {
        activeTool?.let {
            if (it.capturesTyping) return routeKeyToTool(it, key, shifted)
            if (key.type == KeyType.EMOJI) endTool()
            return false
        }
        if (!emojiSearching && !gifSearching) return false
        val q = emojiSearchBar.query
        when (key.type) {
            KeyType.CHAR -> emojiSearchBar.setQuery(q + if (key.isLetter && shifted) key.output.uppercase() else key.output)
            KeyType.SPACE -> emojiSearchBar.setQuery("$q ")
            KeyType.BACKSPACE -> if (q.isNotEmpty()) emojiSearchBar.setQuery(q.dropLast(1))
            KeyType.ENTER -> if (gifSearching) {
                endGifSearch(submit = true)
            } else {
                val first = emojiSearchBar.firstResult()
                if (first != null) emojiSearchBar.setQuery("").also {
                    EmojiIndex.addRecent(Prefs.get(context), first)
                    panelListener?.onEmoji(first)
                } else {
                    setEmojiSearch(false)
                }
            }
            KeyType.EMOJI -> if (gifSearching) endGifSearch(submit = false) else setEmojiSearch(false)
            else -> return false
        }
        return true
    }

    /** Popup characters while searching emoji. */
    fun routeTextToSearch(text: String): Boolean {
        activeTool?.let {
            if (!it.capturesTyping) return false
            it.setQuery(it.query + text)
            return true
        }
        if (!emojiSearching && !gifSearching) return false
        emojiSearchBar.setQuery(emojiSearchBar.query + text)
        return true
    }

    fun applyTheme(newTheme: GlassTheme) {
        theme = newTheme
        painter.theme = newTheme
        backdrop.setTheme(newTheme)
        rebuildGradient()
        translateBar.restyle()
        fancyBar.restyle()
        aiBar.restyle()
        lookBar.restyle()
        textToolsBar.restyle()
        applyPaddings()
        keyboardView.onThemeChanged()
        updateRefraction()
        strip.requestLayout()
        invalidateTree(this)
    }

    private var photoRequest = 0

    /** Loads the background photo (if any) off the main thread and redraws when ready. */
    fun reloadPhoto() {
        val request = ++photoRequest
        val app = context.applicationContext
        val maxDim = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        loader.execute {
            val bitmap = BackgroundImageStore.load(app, maxDim)
            post {
                if (request != photoRequest) {
                    bitmap?.recycle()
                    return@post
                }
                // The previous bitmap is not recycled: an already recorded display list may
                // still reference it. It is garbage collected once nothing draws it.
                backdrop.setPhoto(bitmap)
                invalidateTree(this)
            }
        }
    }

    private fun invalidateTree(view: View) {
        view.invalidate()
        if (view is ViewGroup) for (i in 0 until view.childCount) invalidateTree(view.getChildAt(i))
    }

    // ---- keyboard width and position (useful on tablets and foldables) ----
    /** Pushes the key rectangles to the backdrop so refraction bends the background around each key. */
    private fun updateRefraction() {
        if (Build.VERSION.SDK_INT < 33) return
        val showingKeys = panel == Panel.NONE && keyboardView.isShown
        // With refraction on every key is liquid glass; with it off the space bar can still be.
        val onlySpace = !layoutPrefs.refraction
        if ((onlySpace && !layoutPrefs.liquidSpace) || !showingKeys) {
            backdrop.setRefraction(false, FloatArray(0), 0, 0f, 0f, 0f)
            redrawRefraction()
            return
        }
        val offset = PointF()
        backdropOffset(keyboardView, offset)
        val rects = FloatArray(RefractionShader.MAX_RECTS * 4)
        var n = 0
        var minSide = Float.MAX_VALUE
        keyboardView.forEachKey { type, r ->
            if (n < RefractionShader.MAX_RECTS && (!onlySpace || type == com.flexkeys.layout.KeyType.SPACE)) {
                rects[n * 4] = r.left + offset.x
                rects[n * 4 + 1] = r.top + offset.y
                rects[n * 4 + 2] = r.right + offset.x
                rects[n * 4 + 3] = r.bottom + offset.y
                n++
                minSide = minOf(minSide, r.width(), r.height())
            }
        }
        if (n == 0) {
            // The keys are not laid out yet: try again in a moment instead of leaving refraction off.
            backdrop.setRefraction(false, rects, 0, 0f, 0f, 0f)
            redrawRefraction()
            postDelayed({ if (refractionRetries++ < 5) updateRefraction() }, 120L)
            return
        }
        refractionRetries = 0
        val lens = layoutPrefs.refractionStyle == 2
        val droplet = layoutPrefs.refractionStyle == 0 || lens
        // The droplet look reaches further in and bends a bit less, so it reads as a smooth lens, not a ring.
        val bevel = (minSide * (if (droplet) 0.46f else 0.34f)).coerceAtLeast(theme.dp(6f))
        val s = layoutPrefs.refractionStrength.coerceIn(0, 100) / 100f
        val bend = bevel * (if (droplet) 0.10f + 0.55f * s else 0.15f + 0.75f * s)
        backdrop.setRefraction(true, rects, n, theme.cornerRadiusPx.coerceAtMost(minSide / 2f), bevel, bend, droplet, lens)
        redrawRefraction()
    }

    private var refractionRetries = 0

    /**
     * Brings the refraction back after the keyboard was hidden and shown again (for example when switching apps). While it
     * was hidden the keys count as not shown, which turns the effect off, and nothing else turns it on again until the
     * layout changes.
     */
    fun refreshRefraction() {
        refractionRetries = 0
        post { updateRefraction() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshRefraction()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) refreshRefraction()
    }

    /** Redraws now and on the next two frames, so a changed effect always shows without waiting for a key press. */
    private fun redrawRefraction() {
        com.flexkeys.diagnostics.Diagnostics.noteRefraction(backdrop.refractionStatus())
        invalidate()
        postInvalidateOnAnimation()
        postDelayed({ invalidate() }, 50L)
    }

    private var bottomPadding = 0
    private val layoutPrefs = Prefs.get(context)

    /**
     * The share of the screen width the keyboard uses. Auto uses the whole width on a phone, upright or sideways,
     * and on a tablet stops at about [AUTO_MAX_WIDTH_DP] so the keys stay a comfortable size.
     */
    private fun widthFraction(totalWidthPx: Int): Float = when (layoutPrefs.keyboardWidth) {
        0 -> 1f
        1 -> 0.85f
        2 -> 0.70f
        3 -> 0.55f
        else -> {
            val widthDp = totalWidthPx / resources.displayMetrics.density
            if (resources.configuration.smallestScreenWidthDp < 600 || widthDp <= 0f) 1f
            else (AUTO_MAX_WIDTH_DP / widthDp).coerceIn(0.5f, 1f)
        }
    }

    /** Sets the side padding that gives the keyboard its width and position, and the bottom padding for the nav bar. */
    private fun applyPaddings(totalWidth: Int = width) {
        if (totalWidth <= 0) return
        val extra = (totalWidth * (1f - widthFraction(totalWidth))).toInt().coerceAtLeast(0)
        val left = when (layoutPrefs.keyboardPosition) {
            1 -> 0
            2 -> extra
            else -> extra / 2
        }
        val right = extra - left
        if (paddingLeft != left || paddingRight != right || paddingBottom != bottomPadding) setPadding(left, 0, right, bottomPadding)
    }

    /** Paddings are settled before the children are measured, so the keys always get the narrowed width. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        applyPaddings(MeasureSpec.getSize(widthMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyPaddings()
        post { updateRefraction() }
        backdrop.setSize(w, h)
        rebuildGradient()
        invalidateTree(this)
    }

    /** The whole keyboard is one sheet of frosted glass with rounded top corners. */
    override fun onDraw(canvas: Canvas) {
        val radius = theme.dp(SHEET_RADIUS_DP)
        // A floating suggestion bar hovers above the glass: the keyboard's sheet begins below it.
        val barStyle = layoutPrefs.barStyle
        val sheetTop = when {
            strip.visibility != View.VISIBLE || strip.height <= 0 -> 0f
            barStyle in 2..4 -> strip.bottom.toFloat()
            // Straddle: the glass begins in the middle of the bar, so the bar sits half over the app and half over the keyboard.
            barStyle == 5 -> strip.top + strip.barCenterY()
            else -> 0f
        }
        sheetRect.set(paddingLeft.toFloat(), sheetTop, (width - paddingRight).toFloat(), height + radius)
        sheetPath.reset()
        sheetPath.addRoundRect(sheetRect, radius, radius, Path.Direction.CW)
        // The per-app backing: behind the floating bar and the sheet's curved top corners, so the app's own window color doesn't peek through.
        if (sheetTop > 0f) strip.backingColor()?.let {
            sheetBackingPaint.color = it
            canvas.drawRect(0f, strip.top.toFloat(), width.toFloat(), sheetTop + radius, sheetBackingPaint)
        }
        val depth = layoutPrefs.sheetDepth && sheetTop > 0f
        if (depth) drawSheetShadow(canvas, radius)
        canvas.save()
        canvas.clipPath(sheetPath)
        drawSheetBackground(canvas)
        drawSheetEffects(canvas, sheetRect, true)
        canvas.restore()
        if (depth) drawSheetRim(canvas, radius)
    }

    private val sheetBackingPaint = Paint()
    private val depthPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val depthPath = Path()

    /** A soft shadow along the sheet's curved top edge, in faint layers so it works on every Android version. */
    private fun drawSheetShadow(canvas: Canvas, radius: Float) {
        depthPaint.shader = null
        depthPaint.style = Paint.Style.FILL
        for (n in 4 downTo 1) {
            depthPaint.color = Color.argb((255f * 0.13f / n).toInt(), 0, 0, 0)
            val grow = theme.dp(1.8f) * n
            canvas.drawRoundRect(sheetRect.left - grow * 0.4f, sheetRect.top - grow, sheetRect.right + grow * 0.4f, sheetRect.bottom, radius + grow * 0.6f, radius + grow * 0.6f, depthPaint)
        }
    }

    /** The same light the floating bar has: a bright thin rim along the top that fades as it curves down, and a faint glow just inside it. */
    private fun drawSheetRim(canvas: Canvas, radius: Float) {
        val h = radius * 2f
        val top = sheetRect.top
        canvas.save()
        canvas.clipRect(sheetRect.left, top - theme.dp(2f), sheetRect.right, top + h)
        // Inner glow.
        canvas.save()
        canvas.clipPath(sheetPath)
        depthPaint.style = Paint.Style.FILL
        depthPaint.shader = LinearGradient(0f, top, 0f, top + theme.dp(18f), Color.argb(if (theme.dark) 34 else 70, 255, 255, 255), 0, Shader.TileMode.CLAMP)
        canvas.drawRect(sheetRect.left, top, sheetRect.right, top + theme.dp(18f), depthPaint)
        canvas.restore()
        // Rim.
        val w = theme.dp(1.2f)
        depthPaint.style = Paint.Style.STROKE
        depthPaint.strokeWidth = w
        depthPaint.shader = LinearGradient(0f, top, 0f, top + h,
            intArrayOf(Color.argb(if (theme.dark) 128 else 230, 255, 255, 255), Color.argb(if (theme.dark) 26 else 76, 255, 255, 255), 0),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        depthPath.reset()
        depthPath.addRoundRect(sheetRect.left + w / 2f, top + w / 2f, sheetRect.right - w / 2f, sheetRect.bottom, radius, radius, Path.Direction.CW)
        canvas.drawPath(depthPath, depthPaint)
        depthPaint.shader = null
        canvas.restore()
    }



    /**
     * The living part of the glass: the glass animation and the tilt shimmer, drawn over [area] (backdrop coordinates, the caller clips).
     * [advance] is true for the sheet itself, which also steps the animation clock; a floating bar passes false and just paints the current frame.
     */
    override fun drawSheetEffects(canvas: Canvas, area: RectF, advance: Boolean) {
        val animStyle = shimmerPrefs.glassAnimation
        if (animStyle != GlassAnimation.OFF && isShown && !saving) {
            if (advance) {
                glassAnimation.energy = if (typingBusy) 1f else 0f
                glassAnimation.tick(android.os.SystemClock.uptimeMillis(), shimmerPrefs.animationSpeed.coerceIn(0, 100) / 100f)
            }
            glassAnimation.draw(canvas, animStyle, width.toFloat(), height.toFloat(),
                shimmerPrefs.animationIntensity.coerceIn(0, 100) / 100f, theme,
                if (shimmerPrefs.animationTilt) tilt.x else 0f, if (shimmerPrefs.animationTilt) tilt.y else 0f)
            // About 30 frames a second is smooth enough for slow motion and easy on the battery; about 15 while typing.
            if (advance) postInvalidateDelayed(if (typingBusy) 66L else 33L)
        } else if (advance) {
            glassAnimation.pause()
        }
        if (advance) syncShimmer()
        if (shimmerOn && tilt.running) {
            // A wide, soft band of light whose position follows the tilt.
            val bandWidth = width * 0.8f
            val centerX = width * (0.5f + 0.6f * tilt.x * shimmerAmount.coerceAtLeast(0.2f)) - tilt.y * width * 0.1f
            shimmerMatrix.setScale(bandWidth, bandWidth)
            shimmerMatrix.postRotate(24f)
            shimmerMatrix.postTranslate(centerX, height * 0.4f)
            shimmerShader.setLocalMatrix(shimmerMatrix)
            shimmerPaint.shader = shimmerShader
            shimmerPaint.alpha = (255f * (if (theme.dark) 0.16f else 0.30f) * shimmerAmount).toInt().coerceIn(0, 255)
            canvas.drawRect(area, shimmerPaint)
        }
    }

    override fun drawSheetGrain(canvas: Canvas, area: RectF) = drawGrain(canvas, area)

    override val glassAnimating: Boolean get() = shimmerPrefs.glassAnimation != GlassAnimation.OFF && isShown && !saving

    override fun drawSheetBackground(canvas: Canvas) {
        backdrop.drawBlurred(canvas, 0f, 0f)
        sheetPaint.style = Paint.Style.FILL
        sheetPaint.color = theme.sheetTint
        canvas.drawRect(sheetRect, sheetPaint)
        gradient?.let {
            sheetPaint.shader = it
            sheetPaint.alpha = (theme.sheetGradientAlpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawRect(sheetRect, sheetPaint)
            sheetPaint.shader = null
        }
        drawGrain(canvas, sheetRect)
    }

    private var grainShader: Shader? = null
    private val grainPaint = Paint()

    /** Fine film grain over the glass, from the Sakuri launcher's look. Nothing is drawn at 0. */
    private fun drawGrain(canvas: Canvas, area: RectF) {
        val amount = layoutPrefs.grain.coerceIn(0, 100)
        if (amount == 0) return
        val shader = grainShader ?: run {
            val size = 96
            val px = IntArray(size * size)
            val rnd = java.util.Random(7)
            for (i in px.indices) {
                val v = rnd.nextInt(256)
                px[i] = Color.argb(255, v, v, v)
            }
            BitmapShader(Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                .also { grainShader = it }
        }
        grainPaint.shader = shader
        grainPaint.alpha = (amount * 0.3f).toInt().coerceIn(0, 255) // at most about 12% strength
        canvas.drawRect(area, grainPaint)
    }

    private var frostNode: Any? = null // a RenderNode, typed as Any to keep this class loadable on older Android

    @android.annotation.TargetApi(Build.VERSION_CODES.S)
    override fun drawFrostedBehind(canvas: Canvas, blurPx: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canvas.isHardwareAccelerated || width <= 0 || height <= 0) {
            drawSheetBackground(canvas)
            return
        }
        try {
            val node = (frostNode as? android.graphics.RenderNode) ?: android.graphics.RenderNode("FlexKeysFrost").also { frostNode = it }
            node.setPosition(0, 0, width, height)
            val rec = node.beginRecording(width, height)
            try {
                drawSheetBackground(rec)
                super.dispatchDraw(rec) // the keys, without the overlay
            } finally {
                node.endRecording()
            }
            node.setRenderEffect(if (blurPx >= 0.5f) android.graphics.RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP) else null)
            canvas.drawRenderNode(node)
        } catch (e: Throwable) {
            drawSheetBackground(canvas)
        }
    }

    private val overlayOffset = PointF()

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (keyboardView.isShown && panel == Panel.NONE) {
            backdropOffset(keyboardView, overlayOffset)
            canvas.save()
            canvas.translate(overlayOffset.x, overlayOffset.y)
            keyboardView.drawOverlay(canvas)
            canvas.restore()
        }
    }

    override fun backdropOffset(view: View, out: PointF) {
        var x = 0f
        var y = 0f
        var v: View? = view
        while (v != null && v !== this) {
            x += v.left + v.translationX
            y += v.top + v.translationY
            val parent = v.parent as? View ?: break
            x -= parent.scrollX
            y -= parent.scrollY
            v = parent
        }
        out.set(x, y)
    }

    override fun invalidateOverlay() = invalidate()

    fun release() {
        photoRequest++
        backdrop.setPhoto(null)
        backdrop.release()
    }

    companion object {
        const val SHEET_RADIUS_DP = 26f
        /** On a tablet the automatic keyboard width stops at about this many dp. */
        const val AUTO_MAX_WIDTH_DP = 700f
        private val loader: ExecutorService = Executors.newSingleThreadExecutor()
    }
}
