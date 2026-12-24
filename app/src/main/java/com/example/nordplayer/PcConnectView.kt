package com.example.nordplayer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
 * Unified single-page PC connection screen (USB, Same Wi-Fi, Different Wi-Fi).
 * - Always opens first so the user sees connected session devices or pairs manually.
 * - Keeps multiple paired devices logged in within CONNECTED DEVICES during the session until
 *   either the phone or PC disconnects / blocks them.
 * - Different Wi-Fi uses a short Connection Code + 6-digit Authorization Code (no URL typing).
 * - Scrollable and IME-safe when the keyboard opens.
 */
@SuppressLint("ViewConstructor")
class PcConnectView(
    context: Context,
    private val client: PcBridgeClient,
    private val onConnected: (host: String, needsCode: Boolean) -> Unit,
    private val onClose: () -> Unit,
    private val onDisconnectedPc: (url: String, reason: String) -> Unit = { _, _ -> }
) : LinearLayout(context) {

    private var discovered = listOf<DiscoveredPc>()
    private var selectedChoice: DiscoveredPc? = null
    private val connectedBox = LinearLayout(context).apply { orientation = VERTICAL }
    private val connectedHeader = label("CONNECTED DEVICES (THIS SESSION)", 11.5f).apply {
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.rgb(46, 229, 157))
        setPadding(dp(2), dp(2), 0, dp(8))
    }
    private val nearbyBox = LinearLayout(context).apply { orientation = VERTICAL }
    private val blockedBox = LinearLayout(context).apply { orientation = VERTICAL }
    private val blockedHeader = label("BLOCKED PCS", 11.5f).apply {
        typeface = Typeface.DEFAULT_BOLD
        alpha = 0.55f
        setPadding(dp(2), dp(18), 0, dp(8))
    }
    private val scanStatus = label("Scanning USB & Same Wi-Fi…", 13f).apply {
        alpha = 0.85f
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    private val connectStatus = label("", 12.5f).apply {
        setTextColor(Color.rgb(255, 130, 145))
        visibility = View.GONE
        setPadding(dp(2), dp(8), dp(2), 0)
    }

    private lateinit var scrollView: ScrollView
    private lateinit var connectBtn: TextView

    private val prefs = context.getSharedPreferences("player_ui", Context.MODE_PRIVATE)
    private var trueBlack = prefs.getBoolean("true_black_oled", true)

    fun applyTheme(isTrueBlack: Boolean) {
        trueBlack = isTrueBlack
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
    }

    private fun cardBg(alphaColor: Int, radiusDp: Int = 14, strokeColor: Int = 0x26FFFFFF): GradientDrawable =
        rounded(if (trueBlack) Color.BLACK else alphaColor, radiusDp, strokeColor)

    private val diffConnCodeInput = EditText(context).apply {
        hint = "Connection Code (only for Different Wi-Fi)"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_NEXT
        textSize = 15f
        typeface = Typeface.MONOSPACE
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        setSingleLine(true)
        setPadding(dp(14), dp(11), dp(14), dp(11))
        background = rounded(Color.BLACK, 12, 0x38FFFFFF)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!s.isNullOrBlank() && selectedChoice != null) {
                    selectedChoice = null
                    renderChoiceList()
                }
                connectStatus.visibility = View.GONE
            }
        })
        setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) scrollToManualForm()
        }
    }

    private val pairCodeInput = EditText(context).apply {
        hint = "Enter 6-digit code"
        inputType = InputType.TYPE_CLASS_NUMBER
        imeOptions = EditorInfo.IME_ACTION_DONE
        filters = arrayOf(InputFilter.LengthFilter(6))
        textSize = 18f
        typeface = Typeface.MONOSPACE
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(Color.BLACK, 12, 0x66B026FF)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                connectStatus.visibility = View.GONE
            }
        })
        setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) scrollToManualForm()
        }
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                handleManualConnect()
                true
            } else {
                false
            }
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
        setPadding(dp(18), dp(22), dp(18), dp(12))

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val back = ImageButton(context).apply {
                setImageResource(R.drawable.ic_arrow_back)
                contentDescription = "Back"
                background = rounded(0x18FFFFFF, 22, 0x22FFFFFF)
                setPadding(dp(9), dp(9), dp(9), dp(9))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener { onClose() }
            }
            addView(back, LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(label("Connect to PC", 22f).apply { typeface = Typeface.DEFAULT_BOLD })
                addView(label("Open a connected PC, or pair a new one with code", 12f).apply { alpha = 0.65f })
            }
            addView(titles, LayoutParams(0, -2, 1f))
            val refresh = label("Scan", 13f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(206, 126, 255))
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = rounded(0x289E2BFF, 18, 0x66CE7EFF)
                setOnClickListener {
                    hideKeyboard()
                    scrollView.smoothScrollTo(0, 0)
                    verifySavedSessionsAlive()
                    startScan()
                }
            }
            addView(refresh)
        }
        addView(header, LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            setPadding(0, 0, 0, dp(20))
        }

        // 0. Saved Connected Devices in the current session (above connection choices)
        content.addView(connectedHeader)
        content.addView(connectedBox, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // 1. Available Connections (USB & Same Wi-Fi)
        content.addView(label("1. CHOOSE CONNECTION (USB / SAME WI-FI)", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), dp(2), 0, dp(8))
        })
        content.addView(scanStatus)
        content.addView(nearbyBox, LayoutParams(-1, -2))

        // 2. Single On-Page Different Wi-Fi Connection Code + 6-Digit Authorization Code Card
        content.addView(label("2. CONNECT MANUALLY", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), dp(12), 0, dp(8))
        })
        val pairCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = cardBg(0x16FFFFFF, 16, 0x33FFFFFF)

            addView(label("Different Wi-Fi Connection Code (leave empty for USB / Same Wi-Fi):", 12f).apply {
                alpha = 0.72f
                setPadding(0, 0, 0, dp(6))
            })
            addView(diffConnCodeInput, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

            addView(label("6-Digit Authorization Code from AnyVideo PC Bridge:", 12f).apply {
                alpha = 0.72f
                setPadding(0, 0, 0, dp(6))
            })
            addView(pairCodeInput, LayoutParams(-1, -2))
            addView(connectStatus, LayoutParams(-1, -2))

            connectBtn = label("Connect", 15f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = rounded(0xFF9E2BFF.toInt(), 12, 0xFFCE7EFF.toInt())
                setOnClickListener { handleManualConnect() }
            }
            addView(connectBtn, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        content.addView(pairCard, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 3. Speed Check
        content.addView(optionCard(
            icon = "⚡",
            title = "Test Connection Speed",
            sub = "Measure live Wi-Fi / USB speed in Mbps"
        ) { runSpeedCheck() }, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // 4. Blocked PCs
        content.addView(blockedHeader)
        content.addView(blockedBox, LayoutParams(-1, -2))

        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = true
            addView(content, LayoutParams(-1, -2))
            addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                val newH = bottom - top
                val oldH = oldBottom - oldTop
                if (newH > 0 && newH < oldH && (diffConnCodeInput.hasFocus() || pairCodeInput.hasFocus())) {
                    scrollToManualForm()
                }
            }
        }
        addView(scrollView, LayoutParams(-1, 0, 1f))
        renderConnectedPcs()
    }

    private fun hideKeyboard() {
        clearFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun scrollToManualForm() {
        scrollView.postDelayed({
            if (::connectBtn.isInitialized) {
                val targetY = (connectBtn.bottom + (connectBtn.parent as? View)?.top.orZero() - scrollView.height + dp(28)).coerceAtLeast(0)
                scrollView.smoothScrollTo(0, targetY)
            }
        }, 180)
    }

    private fun Int?.orZero(): Int = this ?: 0

    fun setBottomSpace(px: Int) {
        scrollView.clipToPadding = false
        scrollView.setPadding(0, 0, 0, px)
    }

    fun syncSessionUi() {
        renderConnectedPcs()
        renderChoiceList()
        renderBlockedPcs()
    }

    fun showAndScan(preFound: List<DiscoveredPc> = emptyList()) {
        // Never auto-open browser or pre-fill codes on Scan/Open
        pairCodeInput.setText("")
        diffConnCodeInput.setText("")
        selectedChoice = null
        connectStatus.visibility = View.GONE
        renderConnectedPcs()
        verifySavedSessionsAlive()
        renderBlockedPcs()
        scrollView.scrollTo(0, 0)
        scrollView.post { scrollView.scrollTo(0, 0) }
        if (preFound.isNotEmpty()) {
            renderDiscovered(preFound)
        } else {
            discovered = emptyList()
            nearbyBox.removeAllViews()
            startScan()
        }
    }

    private fun verifySavedSessionsAlive() {
        val currentSaved = client.savedConnectedPcs()
        if (currentSaved.isEmpty()) return
        thread {
            var changed = false
            for (s in currentSaved) {
                if (client.isPcBlocked(s.url, s.host)) {
                    client.forgetConnectedPc(s.url)
                    client.clearSessionToken(s.url)
                    changed = true
                    continue
                }
                val isRemote = s.url.startsWith("https://")
                val res = client.pingUrl(s.url, if (isRemote) 4000 else 2000)
                val loggedOut = res.blockedByPc || res.disconnectedByPc || (res.ok && res.pairRequired && !res.authenticated)
                if (loggedOut || !res.ok) {
                    if (loggedOut) {
                        client.clearSessionToken(s.url)
                    }
                    client.forgetConnectedPc(s.url)
                    changed = true
                }
            }
            if (changed) {
                post {
                    renderConnectedPcs()
                    renderChoiceList()
                }
            }
        }
    }

    private fun renderConnectedPcs() {
        val saved = client.savedConnectedPcs()
        connectedBox.removeAllViews()
        if (saved.isEmpty()) {
            connectedHeader.visibility = View.GONE
            connectedBox.visibility = View.GONE
            return
        }
        connectedHeader.visibility = View.VISIBLE
        connectedBox.visibility = View.VISIBLE
        for (s in saved) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = rounded(0x1E2EE59D, 14, 0x552EE59D)

                val icon = label("✓", 16f).apply {
                    setTextColor(Color.rgb(46, 229, 157))
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                }
                addView(icon, LayoutParams(dp(28), dp(28)))

                val col = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(10), 0, dp(8), 0)
                    addView(label(s.host, 14.5f).apply { typeface = Typeface.DEFAULT_BOLD })
                    addView(label("${s.modeLabel}  •  Connected in session (tap Open)", 11.5f).apply { alpha = 0.78f })
                }
                addView(col, LayoutParams(0, -2, 1f))

                val openBtn = label("Open", 12f).apply {
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.BLACK)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    background = rounded(0xFF2EE59D.toInt(), 12)
                    setOnClickListener { openSavedSession(s) }
                }
                val discBtn = label("Disconnect", 12f).apply {
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.rgb(255, 130, 145))
                    setPadding(dp(9), dp(6), dp(9), dp(6))
                    background = rounded(0x28FF5566, 12)
                    setOnClickListener {
                        thread {
                            client.disconnect(s.url)
                            post {
                                onDisconnectedPc(s.url, "Disconnected from ${s.host}")
                                renderConnectedPcs()
                                startScan()
                                Toast.makeText(context, "Disconnected ${s.host} (${s.modeLabel})", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                addView(openBtn, LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                addView(discBtn)
                setOnClickListener { openSavedSession(s) }
            }
            connectedBox.addView(row, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun openSavedSession(s: ConnectedPcSession) {
        if (client.isPcBlocked(s.url, s.host)) {
            client.forgetConnectedPc(s.url)
            renderConnectedPcs()
            showInlineError("${s.host} is blocked. Unblock it below.")
            return
        }
        connectStatus.text = "Opening ${s.host} (${s.modeLabel})…"
        connectStatus.setTextColor(Color.rgb(46, 229, 157))
        connectStatus.visibility = View.VISIBLE
        thread {
            val isRemote = s.url.startsWith("https://")
            val res = client.pingUrl(s.url, if (isRemote) 7000 else 2000)
            if (res.ok && (!res.pairRequired || res.authenticated)) {
                client.baseUrl = s.url
                client.rememberConnectedPc(s.url, res.host.ifEmpty { s.host }, s.modeLabel)
                post {
                    connectStatus.visibility = View.GONE
                    onConnected(res.host.ifEmpty { s.host }, false)
                }
            } else {
                client.forgetConnectedPc(s.url)
                if (res.disconnectedByPc || res.blockedByPc || (res.ok && res.pairRequired && !res.authenticated)) {
                    client.clearSessionToken(s.url)
                }
                post {
                    renderConnectedPcs()
                    connectStatus.setTextColor(Color.rgb(255, 130, 145))
                    val reason = when {
                        res.blockedByPc -> "${s.host} blocked this phone"
                        !res.ok -> "${s.host} (${s.modeLabel}) went offline — reconnect below"
                        else -> "${s.host} disconnected — re-enter 6-digit code below"
                    }
                    showInlineError(reason)
                }
            }
        }
    }

    private fun renderBlockedPcs() {
        val blocked = client.blockedPcs()
        blockedBox.removeAllViews()
        if (blocked.isEmpty()) {
            blockedHeader.visibility = View.GONE
            blockedBox.visibility = View.GONE
            return
        }
        blockedHeader.visibility = View.VISIBLE
        blockedBox.visibility = View.VISIBLE
        for (b in blocked) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rounded(0x1AFF5566, 14, 0x44FF5566)
                val col = LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(label(b.host, 14f).apply { typeface = Typeface.DEFAULT_BOLD })
                    addView(label("${b.url}  •  Blocked", 11.5f).apply { alpha = 0.7f })
                }
                val unblock = label("Unblock", 12.5f).apply {
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.rgb(206, 126, 255))
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = rounded(0x289E2BFF, 16, 0x66CE7EFF)
                    setOnClickListener {
                        client.unblockPc(b.url)
                        renderBlockedPcs()
                        startScan()
                    }
                }
                addView(col, LayoutParams(0, -2, 1f))
                addView(unblock)
            }
            blockedBox.addView(row, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun startScan() {
        scanStatus.text = "Scanning USB & Same Wi-Fi…"
        scanStatus.visibility = View.VISIBLE
        thread {
            val usbList = mutableListOf<DiscoveredPc>()
            val lanList = mutableListOf<DiscoveredPc>()
            val lock = Any()
            var usbDone = false
            var lanDone = false

            fun publishPartial() {
                val combined = synchronized(lock) { usbList + lanList }
                post {
                    renderDiscovered(combined, scanning = !(usbDone && lanDone))
                }
            }

            thread {
                val usb = if (!client.isPcBlocked(PcBridgeClient.DEFAULT_URL)) {
                    client.pingUrl(PcBridgeClient.DEFAULT_URL, 1200, sendToken = false)
                } else {
                    PcPing(false)
                }
                synchronized(lock) {
                    if (usb.ok && !client.isPcBlocked(PcBridgeClient.DEFAULT_URL, usb.host)) {
                        usbList += DiscoveredPc(usb.host.ifEmpty { "PC" }, PcBridgeClient.DEFAULT_URL, "USB Cable", "", usb.pcId)
                    }
                    usbDone = true
                }
                publishPartial()
            }

            thread {
                val found = client.discoverLanLaptops(1800)
                synchronized(lock) {
                    lanList += found
                    lanDone = true
                }
                publishPartial()
            }
        }
    }

    private fun renderDiscovered(list: List<DiscoveredPc>, scanning: Boolean = false) {
        discovered = list
        if (selectedChoice != null && list.none { it.url == selectedChoice?.url }) {
            selectedChoice = null
        }
        renderChoiceList(scanning)
    }

    private fun renderChoiceList(scanning: Boolean = false) {
        nearbyBox.removeAllViews()
        val available = discovered.filterNot { client.isPcAlreadyConnected(it.pcId, it.host, it.url) }
        if (selectedChoice != null && available.none { it.url == selectedChoice?.url }) {
            selectedChoice = null
        }
        if (available.isEmpty()) {
            if (!scanning) {
                scanStatus.text = if (client.savedConnectedPcs().isNotEmpty()) {
                    "No PCs found"
                } else {
                    "PC app is not running — run AnyVideo PC Bridge (.exe on Windows / App on Linux) on your PC, then tap Scan."
                }
                scanStatus.visibility = View.VISIBLE
            } else if (client.savedConnectedPcs().isNotEmpty()) {
                // Results are already shown above cleanly; hide noisy spinner while LAN finishes
                scanStatus.text = "No PCs found"
                scanStatus.visibility = View.VISIBLE
            }
            return
        }
        scanStatus.visibility = View.GONE
        for (pc in available) {
            val isSelected = selectedChoice?.url == pc.url
            val subtitle = buildString {
                append(pc.label)
                append("  •  ")
                append(if (isSelected) "Selected (enter code below)" else "Tap to select")
            }
            val card = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = if (isSelected) {
                    rounded(0x289E2BFF, 14, 0xFFCE7EFF.toInt())
                } else {
                    cardBg(0x1CFFFFFF, 14, 0x33FFFFFF)
                }
                val icon = label(if (pc.label.contains("USB")) "🔌" else "💻", 20f).apply {
                    gravity = Gravity.CENTER
                }
                addView(icon, LayoutParams(dp(36), dp(36)))
                val col = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(12), 0, dp(8), 0)
                    addView(label(pc.host, 15f).apply {
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(if (isSelected) Color.rgb(220, 160, 255) else Color.WHITE)
                    })
                    addView(label(subtitle, 12f).apply { alpha = 0.78f })
                }
                addView(col, LayoutParams(0, -2, 1f))
                val badge = label(if (isSelected) "Selected" else "Select", 12f).apply {
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rounded(if (isSelected) 0xFF9E2BFF.toInt() else 0x18FFFFFF, 12)
                }
                addView(badge)
                setOnClickListener {
                    selectedChoice = pc
                    if (diffConnCodeInput.text.isNotEmpty()) diffConnCodeInput.setText("")
                    connectStatus.visibility = View.GONE
                    renderChoiceList()
                    scrollToManualForm()
                }
            }
            nearbyBox.addView(card, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun handleManualConnect() {
        hideKeyboard()
        val code = pairCodeInput.text.toString().trim()
        if (code.length != 6) {
            val msg = if (code.isEmpty()) {
                "Enter the 6-digit code shown on your PC"
            } else {
                "Enter all 6 digits of the authorization code"
            }
            showInlineError(msg)
            pairCodeInput.requestFocus()
            return
        }

        val remoteCode = diffConnCodeInput.text.toString().trim()
        if (remoteCode.isNotEmpty()) {
            connectByConnectionCode(remoteCode, code)
            return
        }

        val chosen = selectedChoice
        if (chosen == null) {
            val available = discovered.filterNot { client.isPcAlreadyConnected(it.pcId, it.host, it.url) }
            val msg = if (available.isEmpty()) {
                if (client.savedConnectedPcs().isNotEmpty()) {
                    "Already connected above — tap Open or enter Connection Code for another PC"
                } else {
                    "No PC selected — tap Scan after starting PC Bridge, or enter Connection Code for Different Wi-Fi"
                }
            } else {
                "Select a PC above, or enter Connection Code for Different Wi-Fi"
            }
            showInlineError(msg)
            return
        }
        connectTarget(chosen.url, code, chosen.host, chosen.label, chosen.pcId)
    }

    private fun showInlineError(msg: String) {
        connectStatus.setTextColor(Color.rgb(255, 130, 145))
        connectStatus.text = msg
        connectStatus.visibility = View.VISIBLE
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    private fun runSpeedCheck() {
        val target = selectedChoice?.url
            ?: client.savedConnectedPcs().firstOrNull()?.url
        if (target != null) client.baseUrl = target
        Toast.makeText(context, "Measuring speed…", Toast.LENGTH_SHORT).show()
        thread {
            val msg = try {
                val mbps = client.measureSpeedMbps(24)
                String.format(Locale.US, "Speed: %.1f Mbps (%.1f MB/s)", mbps, mbps / 8.0)
            } catch (e: Exception) {
                "Pair & connect to a PC first to test speed (${e.message})"
            }
            post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun connectByConnectionCode(connCode: String, authCode: String) {
        connectStatus.text = "Looking up Different Wi-Fi Connection Code…"
        connectStatus.setTextColor(Color.rgb(255, 200, 70))
        connectStatus.visibility = View.VISIBLE

        thread {
            val resolved = client.resolveConnectionCode(connCode, authCode)
            if (resolved.error != null || resolved.urls.isEmpty()) {
                post {
                    showInlineError(resolved.error ?: "Invalid Connection Code")
                }
                return@thread
            }

            if (resolved.host.isNotEmpty() || resolved.pcId.isNotEmpty()) {
                val existing = client.findSavedSessionForPc(resolved.pcId, resolved.host, resolved.urls.first())
                if (existing != null) {
                    post {
                        showInlineError("Already connected to ${existing.host} (${existing.modeLabel}) — tap Open or Disconnect above")
                    }
                    return@thread
                }
            }

            var lastErr = "Cannot reach PC over Different Wi-Fi — verify Connection Code & Remote Tunnel is active on PC"
            for (candidateUrl in resolved.urls) {
                if (client.isPcBlocked(candidateUrl)) {
                    lastErr = "This PC is blocked on your phone. Unblock it below."
                    continue
                }
                var res = client.pingUrl(candidateUrl, 8000)
                if (!res.ok && !res.blockedByPc && !res.disconnectedByPc) {
                    try {
                        Thread.sleep(1200)
                    } catch (_: InterruptedException) {
                    }
                    res = client.pingUrl(candidateUrl, 8000)
                }
                if (res.blockedByPc) {
                    post { showInlineError("This phone is blocked by ${res.host.ifEmpty { "PC" }}.") }
                    return@thread
                }
                if (!res.ok) continue

                val existing = client.findSavedSessionForPc(res.pcId, res.host, candidateUrl)
                if (existing != null) {
                    post {
                        showInlineError("Already connected to ${existing.host} (${existing.modeLabel}) — tap Open or Disconnect above")
                    }
                    return@thread
                }

                if (res.pairRequired && !res.authenticated) {
                    val (pairOk, pairMsg) = client.pair(authCode, candidateUrl)
                    if (!pairOk) {
                        val err = if (pairMsg.contains("Already connected", ignoreCase = true)) {
                            pairMsg
                        } else {
                            "$pairMsg — check the 6-digit Authorization Code"
                        }
                        post { showInlineError(err) }
                        return@thread
                    }
                }
                val hostName = res.host.ifEmpty { resolved.host.ifEmpty { "Remote PC" } }
                val pcId = res.pcId.ifEmpty { resolved.pcId }
                client.baseUrl = candidateUrl
                client.rememberConnectedPc(candidateUrl, hostName, "Different Wi-Fi", pcId)
                post {
                    pairCodeInput.setText("")
                    diffConnCodeInput.setText("")
                    connectStatus.visibility = View.GONE
                    renderConnectedPcs()
                    renderChoiceList()
                    onConnected(hostName, false)
                }
                return@thread
            }
            post { showInlineError(lastErr) }
        }
    }

    private fun connectTarget(resolvedUrl: String, code: String, labelName: String, modeLabel: String, expectedPcId: String = "") {
        val existing = client.findSavedSessionForPc(expectedPcId, labelName, resolvedUrl)
        if (existing != null) {
            showInlineError("Already connected to ${existing.host} (${existing.modeLabel}) — tap Open or Disconnect above")
            return
        }
        if (client.isPcBlocked(resolvedUrl, labelName)) {
            showInlineError("$labelName is blocked. Tap Unblock below to allow it.")
            return
        }
        client.baseUrl = resolvedUrl
        connectStatus.text = "Connecting to $labelName…"
        connectStatus.setTextColor(Color.rgb(206, 126, 255))
        connectStatus.visibility = View.VISIBLE

        thread {
            val isRemote = resolvedUrl.startsWith("https://")
            var res = client.pingUrl(resolvedUrl, if (isRemote) 8000 else 2500)
            if (isRemote && !res.ok && !res.blockedByPc && !res.disconnectedByPc) {
                try {
                    Thread.sleep(1500)
                } catch (_: InterruptedException) {
                }
                res = client.pingUrl(resolvedUrl, 8000)
            }
            if (res.blockedByPc) {
                post { showInlineError("This phone is blocked by ${res.host.ifEmpty { labelName }}.") }
                return@thread
            }
            if (!res.ok) {
                post {
                    showInlineError("PC app is not running — open AnyVideo PC Bridge on your PC ($labelName)")
                }
                return@thread
            }

            if (res.pairRequired && !res.authenticated) {
                val (pairOk, pairMsg) = client.pair(code, resolvedUrl)
                post {
                    if (pairOk) {
                        val hostName = res.host.ifEmpty { labelName }
                        client.rememberConnectedPc(resolvedUrl, hostName, modeLabel, res.pcId.ifEmpty { expectedPcId })
                        pairCodeInput.setText("")
                        connectStatus.visibility = View.GONE
                        renderConnectedPcs()
                        renderChoiceList()
                        onConnected(hostName, false)
                    } else {
                        val err = if (pairMsg.contains("Already connected", ignoreCase = true)) {
                            pairMsg
                        } else {
                            "$pairMsg — check the 6-digit code"
                        }
                        showInlineError(err)
                    }
                }
                return@thread
            }

            val hostName = res.host.ifEmpty { labelName }
            client.rememberConnectedPc(resolvedUrl, hostName, modeLabel, res.pcId.ifEmpty { expectedPcId })
            post {
                pairCodeInput.setText("")
                connectStatus.visibility = View.GONE
                renderConnectedPcs()
                renderChoiceList()
                onConnected(hostName, false)
            }
        }
    }

    private fun optionCard(icon: String, title: String, sub: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = cardBg(0x16FFFFFF, 14, 0x2EFFFFFF)
            addView(label(icon, 20f).apply { gravity = Gravity.CENTER }, LayoutParams(dp(36), dp(36)))
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(12), 0, 0, 0)
                addView(label(title, 14.5f).apply { typeface = Typeface.DEFAULT_BOLD })
                addView(label(sub, 11.5f).apply { alpha = 0.68f })
            }
            addView(col, LayoutParams(0, -2, 1f))
            setOnClickListener { onClick() }
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(Color.WHITE)
    }

    private fun rounded(fill: Int, radiusDp: Int, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != 0) setStroke(dp(1), strokeColor)
    }
}
