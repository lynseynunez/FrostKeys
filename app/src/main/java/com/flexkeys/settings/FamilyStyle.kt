package com.flexkeys.settings

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.flexkeys.keyboard.Icon
import com.flexkeys.keyboard.Icons

/*
 * The pieces of the settings look shared with the other Sakuri apps (Messages, Calendar): line icons, cards that open and
 * close in place, a soft bounce on tap, and dialogs that frost and dim what is behind them.
 */

/** A line icon from the keyboard's icon set, drawn in one color. */
class LineIconView(context: Context, private val icon: Icon, var color: Int) : View(context) {
    override fun onDraw(canvas: Canvas) {
        Icons.draw(canvas, icon, width / 2f, height / 2f, minOf(width, height) * 0.58f, color)
    }
}

/** Presses shrink a row a little and let it spring back, without taking over the tap itself. */
@SuppressLint("ClickableViewAccessibility")
fun View.bounceOnPress() {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(OvershootInterpolator(2.2f)).start()
        }
        false
    }
}

/**
 * A settings card that starts closed: a title and a chevron, and its settings underneath once opened. The settings are
 * built the first time it opens. [onToggled] tells the page that the card was opened or closed, to remember it.
 */
@SuppressLint("ViewConstructor")
class CollapsibleCard(
    context: Context,
    val title: String,
    private val palette: SettingsPalette,
    private val build: LinearLayout.() -> Unit,
    private val onToggled: (String, Boolean) -> Unit,
) : LinearLayout(context) {

    private val chevron = TextView(context)
    private val body = LinearLayout(context)
    private var built = false
    var isOpen = false
        private set

    private fun dp(v: Float) = (v * resources.displayMetrics.density + 0.5f).toInt()

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(28f).toFloat()
            setColor(palette.card)
            setStroke(dp(1f), palette.cardBorder)
        }
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), dp(16f), dp(18f), dp(16f))
            isClickable = true
            setOnClickListener { setOpen(!isOpen, notify = true) }
            bounceOnPress()
        }
        header.addView(TextView(context).apply {
            text = title
            setTextColor(palette.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        chevron.apply {
            text = "›"
            setTextColor(palette.secondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        }
        header.addView(chevron)
        addView(header)
        body.orientation = VERTICAL
        body.setPadding(dp(20f), 0, dp(20f), dp(16f))
        body.visibility = GONE
        addView(body)
    }

    fun setOpen(open: Boolean, notify: Boolean = false, animate: Boolean = true) {
        if (open == isOpen) return
        isOpen = open
        if (open && !built) {
            built = true
            body.build()
        }
        body.visibility = if (open) VISIBLE else GONE
        if (animate) chevron.animate().rotation(if (open) 90f else 0f).setDuration(180).start() else chevron.rotation = if (open) 90f else 0f
        if (notify) onToggled(title, open)
    }
}

/** An alert dialog in the family look: dark violet glass, frosted and dimmed behind it on Android 12 and newer. */
class FamilyDialogBuilder(context: Context) : AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert) {
    override fun create(): AlertDialog {
        val dialog = super.create()
        dialog.setOnShowListener {
            val d = context.resources.displayMetrics.density
            dialog.window?.let { w ->
                w.setBackgroundDrawable(GradientDrawable().apply {
                    cornerRadius = 28f * d
                    setColor(0xF2141122.toInt())
                })
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val a = w.attributes
                a.dimAmount = 0.55f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    a.blurBehindRadius = (24 * d).toInt()
                }
                w.attributes = a
            }
            for (which in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
                dialog.getButton(which)?.setTextColor(0xFFFFA9C7.toInt())
            }
        }
        return dialog
    }
}
