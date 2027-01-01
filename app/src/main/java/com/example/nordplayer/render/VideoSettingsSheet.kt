package com.example.nordplayer.render

import android.app.Activity
import android.app.AlertDialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Tone mapping controls, applied to the running video at once. HDR/SDR is chosen on the player. */
object VideoSettingsSheet {
    private val ACCENT = Color.rgb(206, 126, 255)
    private val CARD = Color.rgb(0x14, 0x14, 0x14)
    private val IDLE = Color.rgb(0x0A, 0x0A, 0x0A)
    private val BORDER = Color.rgb(0x2E, 0x2E, 0x2E)
    private val DIM_TEXT = Color.rgb(0x9A, 0x9A, 0xA4)

    /** @param status one line saying what the current video is doing right now */
    fun show(activity: Activity, status: String, onChanged: (VideoSettings) -> Unit) {
        var current = VideoSettings.load(activity)
        lateinit var dialog: AlertDialog
        val refreshers = mutableListOf<() -> Unit>()

        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
        fun rounded(bg: Int, radius: Int, stroke: Int = 0) = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(radius).toFloat()
            if (stroke != 0) setStroke(dp(1).coerceAtLeast(1), stroke)
        }
        fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        body.addView(
            text(status, 11.5f, Color.rgb(80, 240, 255)),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        )
        fun <T> choice(title: String, note: String, options: List<Pair<T, String>>, get: () -> T, set: (T) -> Unit) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CARD, 14, BORDER)
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            card.addView(text(title, 13f, Color.WHITE, true))
            card.addView(text(note, 11f, DIM_TEXT), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
            val row = LinearLayout(activity)
            val pills = options.mapIndexed { i, (value, label) ->
                val pill = text(label, 11.5f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(3), dp(8), dp(3), dp(8))
                    setOnClickListener {
                        set(value)
                        VideoSettings.save(activity, current)
                        onChanged(current)
                        refreshers.forEach { it() }
                    }
                }
                row.addView(pill, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(6) })
                value to pill
            }
            card.addView(row)
            body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
            refreshers += {
                for ((value, pill) in pills) {
                    val on = value == get()
                    pill.setTextColor(if (on) Color.BLACK else Color.WHITE)
                    pill.background = if (on) rounded(ACCENT, 10, Color.WHITE) else rounded(IDLE, 10, BORDER)
                }
            }
        }

        choice("Look", "Contrast and colour. All videos",
            Look.entries.map { it to it.label }, { current.look }) { current = current.copy(look = it) }
        choice("Brightness", "Mid tones, without clipping. All videos",
            Brightness.entries.map { it to it.label }, { current.brightness }) { current = current.copy(brightness = it) }
        choice("HDR highlights", "HDR playback. Stronger highlights dim the rest slightly",
            Highlights.entries.map { it to it.label }, { current.highlights }) { current = current.copy(highlights = it) }
        choice("Shadows", "Lift dark areas",
            Shadows.entries.map { it to it.label }, { current.shadows }) { current = current.copy(shadows = it) }
        choice("Sharpness", "Edge sharpening",
            Sharpness.entries.map { it to it.label }, { current.sharpness }) { current = current.copy(sharpness = it) }
        refreshers.forEach { it() }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.argb(0xF2, 0, 0, 0), 20, Color.rgb(0x2A, 0x2A, 0x2A))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        root.addView(text("Picture Settings", 17f, Color.WHITE, true))
        root.addView(
            ScrollView(activity).apply { addView(body) },
            LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) }
        )
        root.addView(text("Done", 13f, Color.BLACK, true).apply {
            gravity = Gravity.CENTER
            background = rounded(ACCENT, 12, Color.WHITE)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        dialog = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
            .setView(root)
            .create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        val metrics = activity.resources.displayMetrics
        val landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        root.minimumHeight = (metrics.heightPixels * if (landscape) 0.96f else 0.5f).toInt()
        dialog.window?.apply {
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
            setDimAmount(0f)
            setGravity(if (landscape) Gravity.END else Gravity.BOTTOM)
            setLayout(
                (metrics.widthPixels * if (landscape) 0.44f else 0.96f).toInt(),
                (metrics.heightPixels * if (landscape) 0.98f else 0.52f).toInt()
            )
        }
    }
}
