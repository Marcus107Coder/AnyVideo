package com.example.nordplayer

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView

/**
 * Brave-browser-style floating rotate suggestion button shown in the bottom-left corner
 * ONLY when Android system Auto-Rotate is locked and the user physically tilts the device
 * into a different orientation (portrait <-> landscape / reverse-landscape).
 * Auto-hides after 4 seconds if untouched and hides immediately on tap.
 */
class BraveRotateButton(
    context: Context,
    private val onApplyOrientation: (requestedOrientation: Int) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var suggestedOrientation: Int? = null
    private val hideRunnable = Runnable { hide() }

    val view: ImageButton = ImageButton(context).apply {
        setImageResource(R.drawable.ic_rotate)
        contentDescription = "Rotate screen to match device"
        setColorFilter(Color.WHITE)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(context, 10), dp(context, 10), dp(context, 10), dp(context, 10))
        elevation = dp(context, 14).toFloat()
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xDD000000.toInt())
            setStroke(dp(context, 1).coerceAtLeast(1), Color.rgb(206, 126, 255))
        }
        visibility = View.GONE
        alpha = 0f
        setOnClickListener {
            val target = suggestedOrientation ?: return@setOnClickListener
            hide()
            onApplyOrientation(target)
        }
    }

    fun layoutParams(context: Context, bottomMarginPx: Int, startMarginPx: Int): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(
            dp(context, 42),
            dp(context, 42),
            Gravity.BOTTOM or Gravity.START
        ).apply {
            leftMargin = startMarginPx
            bottomMargin = bottomMarginPx
        }

    fun suggest(orientation: Int) {
        if (orientation == suggestedOrientation && view.visibility == View.VISIBLE) {
            scheduleAutoHide()
            return
        }
        suggestedOrientation = orientation
        view.contentDescription = when (orientation) {
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE -> "Rotate to reverse landscape"
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> "Rotate to landscape"
            else -> "Rotate to portrait"
        }
        view.animate().cancel()
        view.bringToFront()
        if (view.visibility != View.VISIBLE) {
            view.visibility = View.VISIBLE
            view.alpha = 0f
            view.scaleX = 0.85f
            view.scaleY = 0.85f
            view.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(160L)
                .start()
        } else {
            view.alpha = 1f
            view.scaleX = 1f
            view.scaleY = 1f
        }
        scheduleAutoHide()
    }

    fun updateBottomMargin(bottomMarginPx: Int, startMarginPx: Int) {
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.bottomMargin != bottomMarginPx || lp.leftMargin != startMarginPx) {
            lp.bottomMargin = bottomMarginPx
            lp.leftMargin = startMarginPx
            view.layoutParams = lp
        }
    }

    fun hide() {
        handler.removeCallbacks(hideRunnable)
        suggestedOrientation = null
        if (view.visibility == View.VISIBLE) {
            view.animate().cancel()
            view.animate()
                .alpha(0f)
                .scaleX(0.85f)
                .scaleY(0.85f)
                .setDuration(140L)
                .withEndAction {
                    if (view.alpha < 0.05f) view.visibility = View.GONE
                }
                .start()
        }
    }

    fun dispose() {
        handler.removeCallbacks(hideRunnable)
        view.animate().cancel()
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, 4000L)
    }

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()
}
