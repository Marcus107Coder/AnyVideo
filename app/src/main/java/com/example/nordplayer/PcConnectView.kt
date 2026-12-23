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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Clean, zero-URL full-screen PC Connect screen:
 * 1) Shows nearby PCs on Same Wi-Fi / USB automatically
 * 2) Connects via short PC # + 6-digit Pairing Code (no URLs!)
 * 3) Dedicated 1-tap USB Cable/Tethering and Different Wi-Fi options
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
    private val scanStatus = label("Scanning Same Wi-Fi & USB…", 12.5f).apply {
        setTextColor(Color.rgb(255, 179, 0))
        setPadding(0, dp(2), 0, dp(6))
    }

    private val pcNumInput = EditText(context).apply {
        hint = "PC # (e.g. 169)"
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(3))
        textSize = 17f
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = rounded(0x1EFFFFFF, 12, 0x33FFFFFF)
    }

    private val pairCodeInput = EditText(context).apply {
        hint = "6-Digit Code"
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(6))
        textSize = 17f
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = rounded(0x1EFFFFFF, 12, 0x33FFFFFF)
    }

    private val scrollView: ScrollView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(14, 12, 20))

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val back = label("←", 16f).apply {
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = rounded(0x33FFFFFF, 24)
                setOnClickListener { onClose() }
            }
            addView(back, LayoutParams(-2, -2).apply { marginEnd = dp(10) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(label("Connect to PC", 22f).apply { typeface = Typeface.DEFAULT_BOLD })
                addView(label("Pick a PC or enter your pairing code", 12f).apply { alpha = 0.65f })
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

        // Section 1: Auto-discovered nearby PCs
        content.addView(label("NEARBY PCS", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), 0, 0, dp(6))
        })
        content.addView(scanStatus)
        content.addView(nearbyBox, LayoutParams(-1, -2))

        // Section 2: Quick Code Connect (Same Wi-Fi — zero URLs)
        content.addView(label("CONNECT WITH CODE (SAME WI-FI)", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), dp(18), 0, dp(8))
        })
        val codeCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(0x16FFFFFF, 16, 0x26FFFFFF)

            addView(label("Shown in AnyVideo PC Bridge on your laptop:", 12f).apply {
                alpha = 0.7f
                setPadding(0, 0, 0, dp(10))
            })
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(pcNumInput, LayoutParams(0, -2, 0.42f).apply { marginEnd = dp(8) })
                addView(pairCodeInput, LayoutParams(0, -2, 0.58f))
            }
            addView(row, LayoutParams(-1, -2))

            val connectBtn = label("Connect over Wi-Fi", 15f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.BLACK)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = rounded(0xFFFFB300.toInt(), 12)
                setOnClickListener { connectByCodeInputs() }
            }
            addView(connectBtn, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        content.addView(codeCard, LayoutParams(-1, -2))

        // Section 3: Other simple ways
        content.addView(label("MORE OPTIONS", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), dp(18), 0, dp(8))
        })

        content.addView(optionCard(
            icon = "🔌",
            title = "USB Cable / USB Tethering",
            sub = "Plug in USB (works over Tethering without USB Debugging)"
        ) { connectUsbOrTether() }, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        content.addView(optionCard(
            icon = "🌐",
            title = "Different Wi-Fi / Mobile Data",
            sub = "Stream away from home via Tailscale or Remote Share"
        ) { promptRemoteConnect() }, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        content.addView(optionCard(
            icon = "⚡",
            title = "Test Connection Speed",
            sub = "Check real Wi-Fi / USB throughput in Mbps"
        ) { runSpeedCheck() }, LayoutParams(-1, -2))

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
        prefillKnownInputs()
        if (preFound.isNotEmpty()) {
            renderDiscovered(preFound)
        } else {
            startScan()
        }
    }

    private fun prefillKnownInputs() {
        val saved = client.baseUrl
        if (saved != PcBridgeClient.DEFAULT_URL) {
            val hostPart = saved.removePrefix("http://").removePrefix("https://").substringBefore(':')
            val o = hostPart.substringAfterLast('.')
            if (o.toIntOrNull() in 1..254 && pcNumInput.text.isNullOrEmpty()) {
                pcNumInput.setText(o)
            }
        }
        val code = client.getPairCode()
        if (code.isNotEmpty() && pairCodeInput.text.isNullOrEmpty()) {
            pairCodeInput.setText(code)
        }
    }

    private fun startScan() {
        scanStatus.text = "Scanning Same Wi-Fi & USB…"
        scanStatus.visibility = View.VISIBLE
        thread {
            val found = client.discoverLanLaptops(1800)
            val usb = client.pingUrl(PcBridgeClient.DEFAULT_URL, 450)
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
            scanStatus.text = "No PC found on Wi-Fi yet — enter PC # + Code below or tap Scan."
            return
        }
        scanStatus.visibility = View.GONE
        if (list.size == 1 && list[0].quickId.isNotEmpty() && pcNumInput.text.isNullOrBlank()) {
            pcNumInput.setText(list[0].quickId)
        }
        for (pc in list) {
            val icon = if (pc.url == PcBridgeClient.DEFAULT_URL) "🔌" else "💻"
            val qTag = if (pc.quickId.isNotEmpty()) "  •  PC #${pc.quickId}" else ""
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
                    addView(label("${pc.label}$qTag  •  Tap to open", 12f).apply { alpha = 0.75f })
                }
                addView(col, LayoutParams(0, -2, 1f))
                setOnClickListener {
                    connectTarget(pc.url, pairCodeInput.text.toString().trim(), pc.host)
                }
            }
            nearbyBox.addView(card, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun connectByCodeInputs() {
        var pcNum = pcNumInput.text.toString().trim()
        val code = pairCodeInput.text.toString().trim()
        if (pcNum.isEmpty() && discovered.size == 1 && discovered[0].quickId.isNotEmpty()) {
            pcNum = discovered[0].quickId
            pcNumInput.setText(pcNum)
        }
        if (pcNum.isEmpty()) {
            Toast.makeText(context, "Enter the PC # shown on your laptop (or tap a nearby PC above)", Toast.LENGTH_LONG).show()
            return
        }
        val target = client.resolveTargetUrl(pcNum)
        connectTarget(target, code, "PC #$pcNum")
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
            val tether = client.discoverLanLaptops(1500).firstOrNull { it.label.contains("Tether", true) }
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
                    "No USB Bridge found. Turn on USB Tethering or run AnyVideo-PC-Bridge.exe on your PC.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun promptRemoteConnect() {
        val hostBox = EditText(context).apply {
            hint = "Tailscale IP (100.x.y.z) or Remote Share Name"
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
            addView(label("Use Tailscale (best for 4K) or Cloudflare Remote Share from the PC tray menu:", 12f).apply {
                alpha = 0.75f
                setPadding(0, 0, 0, dp(8))
            })
            addView(hostBox)
            addView(codeBox)
        }
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Different Wi-Fi / Remote")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val raw = hostBox.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                val resolved = client.resolveTargetUrl(raw)
                connectTarget(resolved, codeBox.text.toString().trim(), raw)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runSpeedCheck() {
        val pcNum = pcNumInput.text.toString().trim()
        val target = if (pcNum.isNotEmpty()) client.resolveTargetUrl(pcNum) else client.baseUrl
        val code = pairCodeInput.text.toString().trim()
        client.baseUrl = target
        if (code.isNotEmpty()) client.setPairCode(code, target)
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
