package com.example.nordplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Checks GitHub Releases with a dedicated Updates card UI and persisted Auto-Update toggle. */
object Updates {
    private const val API = "https://api.github.com/repos/Marcus107Coder/AnyVideo/releases/latest"
    private const val PAGE = "https://github.com/Marcus107Coder/AnyVideo/releases/latest"
    private const val KEY = "auto_update_check"

    private fun prefs(c: Context) = c.getSharedPreferences("player_ui", Context.MODE_PRIVATE)

    fun isAutoCheckEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY, false)

    private fun setAutoCheckEnabled(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean(KEY, enabled).apply()
    }

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    private fun rounded(c: Context, bg: Int, radiusDp: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(bg)
        cornerRadius = dp(c, radiusDp).toFloat()
        if (stroke != 0) setStroke(dp(c, 1).coerceAtLeast(1), stroke)
    }

    private fun parts(v: String) = v.trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }

    private fun isNewer(a: String, b: String): Boolean {
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    private fun installedVersion(c: Context): Pair<String, Long> {
        return try {
            val pi = c.packageManager.getPackageInfo(c.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            (pi.versionName ?: "1.3") to code
        } catch (_: Exception) {
            "1.3" to 1L
        }
    }

    private fun fetchLatestTag(): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "AnyVideo-Android")
            }
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                .optString("tag_name")
                .takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    fun check(activity: Activity, quiet: Boolean) {
        if (quiet && !isAutoCheckEnabled(activity)) return
        thread {
            val latest = fetchLatestTag()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val (mine, _) = installedVersion(activity)
                if (latest != null && isNewer(latest, mine)) {
                    val dlg = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                        .setTitle("Update available")
                        .setMessage("AnyVideo v${latest.trimStart('v', 'V')} is available (installed: v$mine).")
                        .setPositiveButton("Open download page") { _, _ ->
                            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAGE)))
                        }
                        .setNegativeButton("Later", null)
                        .create()
                    dlg.show()
                    dlg.window?.setBackgroundDrawable(rounded(activity, Color.BLACK, 18, 0x44CE7EFF))
                } else if (!quiet) {
                    val msg = if (latest == null) "Could not check GitHub for updates" else "You have the latest version (v$mine)"
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun showSettings(activity: Activity) {
        val (mine, buildCode) = installedVersion(activity)
        lateinit var dlg: AlertDialog

        val accent = Color.rgb(206, 126, 255)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(activity, Color.BLACK, 20, 0x44CE7EFF)
            setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 18))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "Updates"
                textSize = 19f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(activity).apply {
                text = "✕"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = rounded(activity, 0x1EFFFFFF, 16)
                setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
                setOnClickListener { dlg.dismiss() }
            })
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(activity, 12) })

        val verCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(activity, 0x12FFFFFF, 14, 0x26FFFFFF)
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            addView(TextView(activity).apply {
                text = "Installed version: v$mine (Build $buildCode)"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
        }
        val statusText = TextView(activity).apply {
            text = "Checking GitHub Releases…"
            textSize = 12.5f
            setTextColor(0xB8FFFFFF.toInt())
            setPadding(0, dp(activity, 4), 0, 0)
        }
        verCard.addView(statusText)
        root.addView(verCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(activity, 12) })

        val downloadBtn = TextView(activity).apply {
            text = "Download Latest Release"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(activity, Color.rgb(46, 229, 157), 12)
            setTextColor(Color.BLACK)
            setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 14), dp(activity, 11))
            visibility = View.GONE
            setOnClickListener {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAGE)))
            }
        }

        val checkBtn = TextView(activity).apply {
            text = "Check for Updates"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(activity, Color.rgb(158, 43, 255), 12, accent)
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
        }

        fun runQuery() {
            checkBtn.isEnabled = false
            checkBtn.text = "Checking…"
            statusText.text = "Checking GitHub Releases…"
            statusText.setTextColor(0xB8FFFFFF.toInt())
            thread {
                val latest = fetchLatestTag()
                activity.runOnUiThread {
                    if (!dlg.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    checkBtn.isEnabled = true
                    checkBtn.text = "Check for Updates"
                    when {
                        latest == null -> {
                            statusText.text = "Status: Could not reach GitHub Releases"
                            statusText.setTextColor(Color.rgb(255, 130, 145))
                        }
                        isNewer(latest, mine) -> {
                            val clean = latest.trimStart('v', 'V')
                            statusText.text = "Update available: v$clean (newer than v$mine)"
                            statusText.setTextColor(Color.rgb(46, 229, 157))
                            downloadBtn.text = "Open Download Page (v$clean)"
                            downloadBtn.visibility = View.VISIBLE
                        }
                        else -> {
                            statusText.text = "Up to date: v${latest.trimStart('v', 'V')} is latest"
                            statusText.setTextColor(accent)
                            downloadBtn.visibility = View.GONE
                        }
                    }
                }
            }
        }

        checkBtn.setOnClickListener { runQuery() }
        root.addView(checkBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(activity, 8) })
        root.addView(downloadBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(activity, 12) })

        val autoPill = TextView(activity).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(activity, 12), dp(activity, 5), dp(activity, 12), dp(activity, 5))
        }
        fun refreshAutoUi() {
            val on = isAutoCheckEnabled(activity)
            autoPill.text = if (on) "ON" else "OFF"
            autoPill.setTextColor(if (on) Color.WHITE else 0xAAFFFFFF.toInt())
            autoPill.background = if (on) {
                rounded(activity, Color.rgb(158, 43, 255), 12, accent)
            } else {
                rounded(activity, 0x1EFFFFFF, 12, 0x33FFFFFF)
            }
        }
        refreshAutoUi()
        val autoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(activity, 0x10FFFFFF, 14, 0x26FFFFFF)
            setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 14), dp(activity, 11))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Auto-Update"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                })
                addView(TextView(activity).apply {
                    text = "Check GitHub quietly when AnyVideo opens"
                    textSize = 11.5f
                    setTextColor(0x99FFFFFF.toInt())
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(autoPill)
            setOnClickListener {
                setAutoCheckEnabled(activity, !isAutoCheckEnabled(activity))
                refreshAutoUi()
            }
        }
        root.addView(autoRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(activity, 10) })

        root.addView(TextView(activity).apply {
            text = "View All Releases on GitHub →"
            textSize = 12.5f
            setTextColor(accent)
            gravity = Gravity.CENTER
            setPadding(0, dp(activity, 4), 0, 0)
            setOnClickListener {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAGE)))
            }
        })

        dlg = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
            .setView(root)
            .create()
        dlg.show()
        dlg.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        runQuery()
    }
}
