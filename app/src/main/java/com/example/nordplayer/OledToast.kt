package com.example.nordplayer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * Pure OLED black (#000000) floating pill toast overlay with a subtle #242424 border.
 * Replaces platform Toast.makeText(...) so notifications never flash grey/white on OLED screens.
 */
object OledToast {
    const val LENGTH_SHORT = 0
    const val LENGTH_LONG = 1

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostRef: WeakReference<FrameLayout>? = null
    private var pillRef: WeakReference<TextView>? = null
    private var hideRunnable: Runnable? = null

    fun attach(host: FrameLayout) {
        hostRef = WeakReference(host)
        pillRef = null
    }

    fun detach(host: FrameLayout) {
        if (hostRef?.get() === host) {
            hideRunnable?.let { mainHandler.removeCallbacks(it) }
            hideRunnable = null
            pillRef?.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
            pillRef = null
            hostRef = null
        }
    }

    fun show(context: Context, message: CharSequence, duration: Int = LENGTH_SHORT) {
        val text = message.toString().trim()
        if (text.isEmpty()) return
        val run = Runnable {
            val host = hostRef?.get() ?: findActivity(context)?.window?.decorView as? FrameLayout
            if (host == null) return@Runnable
            val pill = getOrCreatePill(host)
            pill.text = text
            pill.animate().cancel()
            hideRunnable?.let { mainHandler.removeCallbacks(it) }
            pill.bringToFront()
            if (pill.visibility != View.VISIBLE || pill.alpha < 0.95f) {
                pill.visibility = View.VISIBLE
                pill.alpha = 0f
                pill.translationY = dp(host.context, 8).toFloat()
                pill.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(160L)
                    .start()
            } else {
                pill.alpha = 1f
                pill.translationY = 0f
            }
            val delayMs = if (duration == LENGTH_LONG) 3200L else 1900L
            val r = Runnable {
                val p = pillRef?.get() ?: return@Runnable
                p.animate()
                    .alpha(0f)
                    .translationY(dp(p.context, 6).toFloat())
                    .setDuration(180L)
                    .withEndAction {
                        if (p.alpha < 0.05f) p.visibility = View.GONE
                    }
                    .start()
            }
            hideRunnable = r
            mainHandler.postDelayed(r, delayMs)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else mainHandler.post(run)
    }

    private fun getOrCreatePill(host: FrameLayout): TextView {
        val existing = pillRef?.get()
        if (existing != null && existing.parent === host) return existing
        existing?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val ctx = host.context
        val tv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            elevation = dp(ctx, 18).toFloat()
            setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10))
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                setStroke(dp(ctx, 1).coerceAtLeast(1), Color.rgb(0x24, 0x24, 0x24))
                cornerRadius = dp(ctx, 22).toFloat()
            }
            visibility = View.GONE
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            leftMargin = dp(ctx, 24)
            rightMargin = dp(ctx, 24)
            bottomMargin = dp(ctx, 84)
        }
        host.addView(tv, lp)
        pillRef = WeakReference(tv)
        return tv
    }

    private fun findActivity(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
