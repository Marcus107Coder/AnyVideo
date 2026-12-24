package com.example.nordplayer

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Simple zero-URL PC Connect screen:
 * 1) Auto-shows nearby PCs on Same Wi-Fi / USB
 * 2) Single 6-digit Code box to connect without any IP, PC #, or URL
 * 3) Optional USB Cable / Tethering and Different Wi-Fi (Remote Link) cards
 */
@SuppressLint("ViewConstructor")
class PcConnectView(
    context: Context,
    private val client: PcBridgeClient,
    private val onConnected: (host: String, needsCode: Boolean) -> Unit,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private var discovered = listOf<DiscoveredPc>()
    private val nearbyBox = LinearLayout(context).apply { orientation = VERTICAL }
    private val scanStatus = label("Scanning Wi-Fi & USB…", 12.5f).apply {
        setTextColor(Color.rgb(255, 179, 0))
        setPadding(0, dp(2), 0, dp(6))
    }

    private val pairCodeInput = EditText(context).apply {
        hint = "Enter 6-digit code"
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(6))
        textSize = 18f
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(13), dp(14), dp(13))
        background = rounded(0x1EFFFFFF, 12, 0x33FFFFFF)
    }

    private val scrollView: ScrollView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(14, 12, 20))

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val back = ImageButton(context).apply {
                setImageResource(R.drawable.ic_arrow_back)
                contentDescription = "Back"
                background = rounded(0x26FFFFFF, 24)
                setPadding(dp(9), dp(9), dp(9), dp(9))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener { onClose() }
            }
            addView(back, LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(label("Connect to PC", 22f).apply { typeface = Typeface.DEFAULT_BOLD })
                addView(label("Tap a PC or enter its 6-digit code", 12f).apply { alpha = 0.65f })
            }
            addView(titles, LayoutParams(0, -2, 1f))
            val scanBtn = label("Scan", 13.5f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(255, 179, 0))
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = rounded(0x28FFB300, 20, 0x66FFB300)
                setOnClickListener { startScan() }
            }
            addView(scanBtn)
        }
        addView(header, LayoutParams(-1, -2))

        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(14), 0, dp(24))
        }

        // 1. Nearby PCs (auto-discovered on Wi-Fi / USB)
        content.addView(label("NEARBY PCS", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), 0, 0, dp(6))
        })
        content.addView(scanStatus)
        content.addView(nearbyBox, LayoutParams(-1, -2))

        // 2. Simple 1-Code Connect
        content.addView(label("CONNECT WITH CODE", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), dp(18), 0, dp(8))
        })
        val codeCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(0x16FFFFFF, 16, 0x26FFFFFF)

            addView(label("Type the 6-digit code shown on your PC:", 12.5f).apply {
                alpha = 0.75f
                setPadding(0, 0, 0, dp(10))
            })
            addView(pairCodeInput, LayoutParams(-1, -2))

            val connectBtn = label("Connect", 15f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.BLACK)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = rounded(0xFFFFB300.toInt(), 12)
                setOnClickListener { connectByCodeOnly() }
            }
            addView(connectBtn, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        content.addView(codeCard, LayoutParams(-1, -2))

        // 3. Other simple options
        content.addView(label("OTHER OPTIONS", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), dp(18), 0, dp(8))
        })

        content.addView(optionCard(
            icon = "🔌",
            title = "Connect via USB",
            sub = "Plugged-in USB cable or USB Tethering"
        ) { connectUsbOrTether() }, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        content.addView(optionCard(
            icon = "🌐",
            title = "Different Wi-Fi",
            sub = "Connect using a Remote Share Link + 6-digit code"
        ) { promptRemoteConnect() }, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        content.addView(optionCard(
            icon = "⚡",
            title = "Test Connection Speed",
            sub = "Measure live Wi-Fi / USB speed in Mbps"
        ) { runSpeedCheck() }, LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        content.addView(label(
            "Note: AnyVideo PC Bridge must be running on your PC so your phone can read its files " +
                "(enable Auto-Start once on PC so it runs automatically in the background).",
            11.5f
        ).apply {
            alpha = 0.55f
            setPadding(dp(4), 0, dp(4), 0)
        })

        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(content, LayoutParams(-1, -2))
        }
        addView(scrollView, LayoutParams(-1, 0, 1f))
    }

    fun setBottomSpace(px: Int) {
        scrollView.clipToPadding = false
        scrollView.setPadding(0, 0, 0, px)
    }

    fun showAndScan(preFound: List<DiscoveredPc> = emptyList()) {
        val code = client.getPairCode()
        if (code.isNotEmpty() && pairCodeInput.text.isNullOrEmpty()) {
            pairCodeInput.setText(code)
        }
        if (preFound.isNotEmpty()) {
            renderDiscovered(preFound)
        } else {
            startScan()
        }
    }

    private fun startScan() {
        scanStatus.text = "Scanning Wi-Fi & USB…"
        scanStatus.visibility = View.VISIBLE
        thread {
            val found = client.discoverLanLaptops(2200)
            val usb = client.pingUrl(PcBridgeClient.DEFAULT_URL, 500)
            val combined = buildList {
                if (usb.ok) add(DiscoveredPc(usb.host.ifEmpty { "PC" }, PcBridgeClient.DEFAULT_URL, "USB Cable", ""))
                addAll(found)
            }
            post {
                renderDiscovered(combined)
            }
        }
    }

    private fun renderDiscovered(list: List<DiscoveredPc>) {
        discovered = list
        nearbyBox.removeAllViews()
        if (list.isEmpty()) {
            scanStatus.text = "No PC found yet. Start AnyVideo PC Bridge on your PC, then tap Scan."
            return
        }
        scanStatus.visibility = View.GONE
        for (pc in list) {
            val icon = if (pc.url == PcBridgeClient.DEFAULT_URL) "🔌" else "💻"
            val card = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(0x24FFB300, 14, 0x66FFB300)
                addView(label(icon, 22f).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, 0, dp(12), 0)
                })
                val col = LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(label(pc.host, 16f).apply { typeface = Typeface.DEFAULT_BOLD })
                    addView(label("${pc.label}  •  Tap to connect", 12f).apply { alpha = 0.75f })
                }
                addView(col, LayoutParams(0, -2, 1f))
                setOnClickListener {
                    connectTarget(pc.url, pairCodeInput.text.toString().trim(), pc.host)
                }
            }
            nearbyBox.addView(card, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun connectByCodeOnly() {
        val code = pairCodeInput.text.toString().trim()
        if (code.isEmpty()) {
            Toast.makeText(context, "Enter the 6-digit code shown on your PC", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(context, "Connecting with code…", Toast.LENGTH_SHORT).show()
        thread {
            val (ok, msg) = client.connectWithCodeOnly(code, discovered)
            post {
                if (ok) {
                    onConnected(msg, false)
                } else {
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun connectUsbOrTether() {
        Toast.makeText(context, "Checking USB connection…", Toast.LENGTH_SHORT).show()
        thread {
            val usb = client.pingUrl(PcBridgeClient.DEFAULT_URL, 600)
            if (usb.ok) {
                client.baseUrl = PcBridgeClient.DEFAULT_URL
                post { onConnected(usb.host.ifEmpty { "PC (USB)" }, false) }
                return@thread
            }
            val tether = client.discoverLanLaptops(1800).firstOrNull { it.label.contains("Tether", true) }
            if (tether != null) {
                val p = client.pingUrl(tether.url, 600)
                if (p.ok) {
                    client.baseUrl = tether.url
                    post { onConnected(p.host.ifEmpty { tether.host }, p.pairRequired && !p.authenticated) }
                    return@thread
                }
            }
            post {
                Toast.makeText(
                    context,
                    "No USB Bridge found. Run AnyVideo PC Bridge on your PC (and enable USB Tethering if no debugging).",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun promptRemoteConnect() {
        val linkBox = EditText(context).apply {
            hint = "Remote Share Link"
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
        }
        val codeBox = EditText(context).apply {
            hint = "6-Digit Code"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
            val saved = pairCodeInput.text.toString().trim()
            if (saved.isNotEmpty()) setText(saved)
        }
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(22), dp(10), dp(22), 0)
            addView(label("Paste your Remote Share link and 6-digit code:", 12f).apply {
                alpha = 0.75f
                setPadding(0, 0, 0, dp(8))
            })
            addView(linkBox)
            addView(codeBox)
        }
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Different Wi-Fi")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val raw = linkBox.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                val resolved = client.resolveTargetUrl(raw)
                connectTarget(resolved, codeBox.text.toString().trim(), "Remote PC")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runSpeedCheck() {
        Toast.makeText(context, "Measuring speed…", Toast.LENGTH_SHORT).show()
        thread {
            val msg = try {
                val mbps = client.measureSpeedMbps(24)
                String.format(Locale.US, "Speed: %.1f Mbps (%.1f MB/s)", mbps, mbps / 8.0)
            } catch (e: Exception) {
                "Connect to a PC first to test speed (${e.message})"
            }
            post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun connectTarget(resolvedUrl: String, code: String, labelName: String) {
        client.baseUrl = resolvedUrl
        if (code.isNotEmpty()) client.setPairCode(code, resolvedUrl)
        Toast.makeText(context, "Connecting to $labelName…", Toast.LENGTH_SHORT).show()
        thread {
            val res = client.pingUrl(resolvedUrl, 1600)
            if (res.ok && res.pairRequired && !res.authenticated && code.isNotEmpty()) {
                val (pairOk, pairMsg) = client.pair(code)
                if (pairOk) {
                    post { onConnected(res.host.ifEmpty { labelName }, false) }
                    return@thread
                } else {
                    post {
                        Toast.makeText(context, "$pairMsg — check the 6-digit code", Toast.LENGTH_SHORT).show()
                    }
                    return@thread
                }
            }
            post {
                if (res.ok) {
                    onConnected(res.host.ifEmpty { labelName }, res.pairRequired && !res.authenticated)
                } else {
                    Toast.makeText(
                        context,
                        "Couldn't reach $labelName. Make sure AnyVideo PC Bridge is running on that PC.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun optionCard(icon: String, title: String, sub: String, action: () -> Unit) =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(0x16FFFFFF, 14, 0x22FFFFFF)
            addView(label(icon, 20f).apply { setPadding(0, 0, dp(12), 0) })
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(label(title, 14.5f).apply { typeface = Typeface.DEFAULT_BOLD })
                addView(label(sub, 11.5f).apply { alpha = 0.65f })
            }
            addView(col, LayoutParams(0, -2, 1f))
            setOnClickListener { action() }
        }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
    }

    private fun rounded(color: Int, radius: Int, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        if (strokeColor != 0) setStroke(dp(1), strokeColor)
        cornerRadius = dp(radius).toFloat()
    }
}
