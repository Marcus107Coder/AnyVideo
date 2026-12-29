package com.example.nordplayer.render

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * Direct 1-tap pure OLED black (#000000) Video / madVR Settings sheet with #141414 section cards,
 * side-by-side segmented pills, and a smooth draggable Target Peak Nits slider (100-400 nits, step 10).
 * Every tap or drag persists immediately and updates the live shader with zero extra Apply clicks.
 */
object VideoSettingsSheet {
    private val ACCENT = Color.rgb(206, 126, 255)
    private val CARD_BG = Color.rgb(0x14, 0x14, 0x14)
    private val PILL_IDLE_BG = Color.rgb(0x0A, 0x0A, 0x0A)
    private val PILL_IDLE_BORDER = Color.rgb(0x2E, 0x2E, 0x2E)

    fun show(
        activity: Activity,
        onChanged: (MadvrSettings) -> Unit
    ) {
        var current = MadvrSettings.load(activity)
        lateinit var dlg: AlertDialog

        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
        fun rounded(bg: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 1) = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != 0) setStroke(dp(strokeDp).coerceAtLeast(1), stroke)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.BLACK, 20, Color.rgb(0x2A, 0x2A, 0x2A))
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        // Header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "Video / madVR Settings"
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(activity).apply {
                text = "✕"
                textSize = 15f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = rounded(Color.rgb(0x22, 0x22, 0x22), 16)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setOnClickListener { dlg.dismiss() }
            })
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val scrollBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun makeSectionCard(title: String, badgeText: String? = null): Pair<LinearLayout, TextView?> {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CARD_BG, 14, Color.rgb(0x24, 0x24, 0x24))
                setPadding(dp(13), dp(11), dp(13), dp(12))
            }
            var badgeView: TextView? = null
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(activity).apply {
                    text = title
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.rgb(0xCC, 0xCC, 0xCC))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (badgeText != null) {
                    badgeView = TextView(activity).apply {
                        text = badgeText
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(ACCENT)
                        background = rounded(0x24CE7EFF, 10, 0x66CE7EFF)
                        setPadding(dp(9), dp(2), dp(9), dp(2))
                    }
                    addView(badgeView)
                }
            }
            card.addView(top, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) })
            scrollBody.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            return card to badgeView
        }

        fun <T> addSegmentedRow(
            title: String,
            options: List<Pair<T, String>>,
            selected: () -> T,
            onPick: (T) -> Unit
        ): () -> Unit {
            val (card, _) = makeSectionCard(title)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val pills = mutableListOf<Pair<T, TextView>>()
            fun refresh() {
                val sel = selected()
                for ((valKey, tv) in pills) {
                    val active = valKey == sel
                    tv.setTextColor(if (active) Color.BLACK else Color.WHITE)
                    tv.background = if (active) {
                        rounded(ACCENT, 11, Color.WHITE)
                    } else {
                        rounded(PILL_IDLE_BG, 11, PILL_IDLE_BORDER)
                    }
                }
            }
            options.forEachIndexed { idx, (optVal, optLabel) ->
                val pill = TextView(activity).apply {
                    text = optLabel
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(6), dp(9), dp(6), dp(9))
                    setOnClickListener {
                        onPick(optVal)
                        refresh()
                    }
                }
                pills += optVal to pill
                row.addView(pill, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (idx > 0) marginStart = dp(7)
                })
            }
            card.addView(row, LinearLayout.LayoutParams(-1, -2))
            refresh()
            return ::refresh
        }

        fun persistAndEmit(updated: MadvrSettings) {
            current = updated
            MadvrSettings.save(activity, updated)
            onChanged(updated)
        }

        val refreshOutput = addSegmentedRow(
            "OUTPUT MODE",
            listOf(
                OutputMode.AUTO to "Auto",
                OutputMode.NATIVE_HDR to "Native HDR",
                OutputMode.CUSTOM_SDR to "Custom SDR"
            ),
            selected = { current.outputMode },
            onPick = { persistAndEmit(current.copy(outputMode = it)) }
        )
        val refreshBit = addSegmentedRow(
            "BIT DEPTH / PRECISION",
            listOf(
                BitDepthMode.AUTO to "Auto",
                BitDepthMode.TEN_BIT to "10-bit",
                BitDepthMode.EIGHT_BIT to "8-bit"
            ),
            selected = { current.bitDepthMode },
            onPick = { persistAndEmit(current.copy(bitDepthMode = it)) }
        )
        val refreshQuality = addSegmentedRow(
            "QUALITY PRESET",
            listOf(
                QualityPreset.LOW to "Low",
                QualityPreset.MEDIUM to "Medium",
                QualityPreset.HIGH to "High"
            ),
            selected = { current.qualityPreset },
            onPick = { persistAndEmit(current.copy(qualityPreset = it)) }
        )
        val refreshLook = addSegmentedRow(
            "TONE-MAP LOOK",
            listOf(
                ToneMapLook.NATURAL to "Natural",
                ToneMapLook.BALANCED to "Balanced",
                ToneMapLook.PUNCHY to "Punchy"
            ),
            selected = { current.toneMapLook },
            onPick = { persistAndEmit(current.copy(toneMapLook = it)) }
        )

        // Target Peak Nits Slider (100..400, step 10, default 200)
        val (nitsCard, nitsBadge) = makeSectionCard("TARGET PEAK NITS", "${current.targetPeakNits} nits")
        val nitsSeekBar = SeekBar(activity).apply {
            max = 30 // (400 - 100) / 10
            progress = ((current.targetPeakNits - 100) / 10).coerceIn(0, 30)
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    val nits = (100 + prog * 10).coerceIn(100, 400)
                    nitsBadge?.text = "$nits nits"
                    if (fromUser) persistAndEmit(current.copy(targetPeakNits = nits))
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val rangeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(TextView(activity).apply {
                text = "100 nits"
                textSize = 11f
                setTextColor(0x88FFFFFF.toInt())
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(activity).apply {
                text = "400 nits"
                textSize = 11f
                setTextColor(0x88FFFFFF.toInt())
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        nitsCard.addView(nitsSeekBar, LinearLayout.LayoutParams(-1, -2))
        nitsCard.addView(rangeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            addView(scrollBody, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Footer: Reset Defaults + Done
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "Reset Defaults"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(255, 130, 145))
                gravity = Gravity.CENTER
                background = rounded(Color.rgb(0x1C, 0x10, 0x14), 12, 0x44FF5566)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener {
                    val def = MadvrSettings()
                    persistAndEmit(def)
                    refreshOutput()
                    refreshBit()
                    refreshQuality()
                    refreshLook()
                    nitsSeekBar.progress = ((def.targetPeakNits - 100) / 10).coerceIn(0, 30)
                    nitsBadge?.text = "${def.targetPeakNits} nits"
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(TextView(activity).apply {
                text = "Done"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.BLACK)
                gravity = Gravity.CENTER
                background = rounded(ACCENT, 12, Color.WHITE)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener { dlg.dismiss() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        dlg = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
            .setView(root)
            .setCancelable(true)
            .create()
        dlg.setCanceledOnTouchOutside(true)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
            setDimAmount(0.55f)
            setGravity(Gravity.BOTTOM)
            setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.96f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }
}
