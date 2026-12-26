package com.example.nordplayer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.EnumMap
import java.util.Locale
import kotlin.concurrent.thread

/**
 * QR-Only unified PC connection screen (USB Cable, Same Wi-Fi, Different Wi-Fi / Remote Tunnel).
 * - Automatically starts a lightweight embedded Camera2 + ZXing QR scanner on open.
 * - Immediately pauses and releases Camera2 hardware when leaving or when a QR succeeds.
 * - Deduplicates USB Cable (127.0.0.1) + USB Tethering (RNDIS) into one USB entry per PC.
 */
@SuppressLint("ViewConstructor")
class PcConnectView(
    context: Context,
    private val client: PcBridgeClient,
    private val onConnected: (host: String, needsCode: Boolean) -> Unit,
    private val onClose: () -> Unit,
    private val onDisconnectedPc: (url: String, reason: String) -> Unit = { _, _ -> },
    private val onRequestCameraPermission: () -> Unit = {}
) : LinearLayout(context) {

    private var discovered = listOf<DiscoveredPc>()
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
        setTextColor(Color.rgb(206, 126, 255))
        visibility = View.GONE
        setPadding(dp(2), dp(8), dp(2), 0)
    }

    private lateinit var scrollView: ScrollView
    private lateinit var cameraTexture: TextureView
    private lateinit var cameraPermOverlay: LinearLayout
    private lateinit var cameraHintLabel: TextView
    private lateinit var cameraToggleBtn: TextView

    private val prefs = context.getSharedPreferences("player_ui", Context.MODE_PRIVATE)
    private var trueBlack = prefs.getBoolean("true_black_oled", true)

    // Embedded Camera2 + ZXing state
    private val cameraLock = Any()
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSize: Size = Size(640, 480)
    private var sensorOrientation = 90
    @Volatile private var wantCameraActive = false
    @Volatile private var qrHandlingBusy = false
    @Volatile private var lastDecodeMs = 0L
    private var lastCameraStateLog = ""

    private val qrReader = QRCodeReader()
    private val qrHints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
        put(DecodeHintType.TRY_HARDER, true)
    }

    fun applyTheme(isTrueBlack: Boolean) {
        trueBlack = isTrueBlack
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
    }

    private fun cardBg(alphaColor: Int, radiusDp: Int = 14, strokeColor: Int = 0x26FFFFFF): GradientDrawable =
        rounded(if (trueBlack) Color.BLACK else alphaColor, radiusDp, strokeColor)

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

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
                setOnClickListener {
                    stopCameraScanner()
                    onClose()
                }
            }
            addView(back, LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(label("Connect to PC", 22f).apply { typeface = Typeface.DEFAULT_BOLD })
                addView(label("Point camera at the QR code in AnyVideo PC Bridge", 12f).apply { alpha = 0.65f })
            }
            addView(titles, LayoutParams(0, -2, 1f))
            val refresh = label("Scan", 13f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(206, 126, 255))
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = rounded(0x289E2BFF, 18, 0x66CE7EFF)
                setOnClickListener {
                    scrollView.smoothScrollTo(0, 0)
                    verifySavedSessionsAlive()
                    startScan()
                    resumeCameraIfVisible()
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

        // 0. Saved Connected Devices in the current session
        content.addView(connectedHeader)
        content.addView(connectedBox, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // 1. Live Embedded QR Scanner Card (QR-only pairing)
        val qrHeaderRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(8))
            addView(label("SCAN PC QR CODE (USB / WI-FI / REMOTE)", 11.5f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(206, 126, 255))
            }, LayoutParams(0, -2, 1f))
            cameraToggleBtn = label("Pause Camera", 11.5f).apply {
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(206, 126, 255))
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = rounded(0x229E2BFF, 12, 0x55CE7EFF)
                setOnClickListener {
                    if (wantCameraActive) {
                        stopCameraScanner()
                        cameraHintLabel.text = "Camera paused — tap Resume Camera to scan QR"
                    } else {
                        qrHandlingBusy = false
                        connectStatus.visibility = View.GONE
                        startCameraScanner()
                    }
                }
            }
            addView(cameraToggleBtn)
        }
        content.addView(qrHeaderRow)

        val qrCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardBg(0x16FFFFFF, 16, 0x44CE7EFF)
        }

        cameraTexture = TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    if (wantCameraActive && visibility == View.VISIBLE) {
                        openCameraInternal()
                    }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    configurePreviewTransform(w, h)
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    closeCameraHardwareOnly()
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }

        val reticle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), 0xAA2EE59D.toInt())
                cornerRadius = dp(14).toFloat()
            }
        }

        val grantBtn = label("Allow Camera Access", 13.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = rounded(0xFF9E2BFF.toInt(), 14, 0xFFCE7EFF.toInt())
            setOnClickListener { onRequestCameraPermission() }
        }
        cameraPermOverlay = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xDD000000.toInt())
            setPadding(dp(18), dp(18), dp(18), dp(18))
            addView(label("Camera permission required for QR pairing", 13.5f).apply {
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(10))
            })
            addView(grantBtn)
            visibility = View.GONE
        }

        val camViewport = FrameLayout(context).apply {
            background = rounded(Color.BLACK, 14, 0x55CE7EFF)
            clipToOutline = true
            addView(cameraTexture, FrameLayout.LayoutParams(-1, -1))
            addView(reticle, FrameLayout.LayoutParams(dp(164), dp(164), Gravity.CENTER))
            addView(cameraPermOverlay, FrameLayout.LayoutParams(-1, -1))
        }
        qrCard.addView(camViewport, LayoutParams(-1, dp(224)))

        cameraHintLabel = label("Starting camera scanner…", 12.5f).apply {
            alpha = 0.8f
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(9), dp(4), dp(2))
        }
        qrCard.addView(cameraHintLabel)
        qrCard.addView(connectStatus, LayoutParams(-1, -2))
        content.addView(qrCard, LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // 2. Discovered PCs (USB & Same Wi-Fi, deduplicated)
        content.addView(label("DISCOVERED PCS ON USB / SAME WI-FI", 11.5f).apply {
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.55f
            setPadding(dp(2), dp(2), 0, dp(8))
        })
        content.addView(scanStatus)
        content.addView(nearbyBox, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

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
        }
        addView(scrollView, LayoutParams(-1, 0, 1f))
        renderConnectedPcs()
    }

    override fun onDetachedFromWindow() {
        stopCameraScanner()
        super.onDetachedFromWindow()
    }

    fun setBottomSpace(px: Int) {
        scrollView.clipToPadding = false
        scrollView.setPadding(0, 0, 0, px)
    }

    fun syncSessionUi() {
        renderConnectedPcs()
        renderChoiceList()
        renderBlockedPcs()
    }

    fun onCameraPermissionResult(granted: Boolean) {
        if (visibility != View.VISIBLE) return
        if (granted) {
            cameraPermOverlay.visibility = View.GONE
            startCameraScanner()
        } else {
            wantCameraActive = false
            cameraToggleBtn.text = "Retry Camera"
            cameraPermOverlay.visibility = View.VISIBLE
            cameraHintLabel.text = "Camera permission needed — allow Camera access to scan PC QR"
        }
    }

    fun resumeCameraIfVisible() {
        if (visibility == View.VISIBLE && !qrHandlingBusy) {
            startCameraScanner()
        }
    }

    fun showAndScan(preFound: List<DiscoveredPc> = emptyList()) {
        qrHandlingBusy = false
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
        startCameraScanner()
    }

    fun startCameraScanner() {
        if (visibility != View.VISIBLE) return
        if (!hasCameraPermission()) {
            wantCameraActive = false
            cameraPermOverlay.visibility = View.VISIBLE
            cameraToggleBtn.text = "Enable Camera"
            cameraHintLabel.text = "Grant Camera permission to scan the PC QR code"
            onRequestCameraPermission()
            return
        }
        cameraPermOverlay.visibility = View.GONE
        wantCameraActive = true
        cameraToggleBtn.text = "Pause Camera"
        cameraHintLabel.text = "Align the PC QR code inside the frame"
        if (cameraTexture.isAvailable) {
            openCameraInternal()
        }
    }

    fun stopCameraScanner() {
        wantCameraActive = false
        if (::cameraToggleBtn.isInitialized) cameraToggleBtn.text = "Resume Camera"
        closeCameraHardwareOnly()
    }

    private fun ensureCameraThread(): Handler {
        synchronized(cameraLock) {
            val cur = cameraThread
            val ch = cameraHandler
            if (cur != null && cur.isAlive && ch != null) return ch
            val ht = HandlerThread("AnyVideoQrCam").apply { start() }
            val h = Handler(ht.looper)
            cameraThread = ht
            cameraHandler = h
            return h
        }
    }

    private fun closeCameraHardwareOnly() {
        synchronized(cameraLock) {
            try {
                captureSession?.close()
            } catch (_: Exception) {
            }
            captureSession = null
            try {
                cameraDevice?.close()
            } catch (_: Exception) {
            }
            cameraDevice = null
            try {
                imageReader?.close()
            } catch (_: Exception) {
            }
            imageReader = null
            try {
                cameraThread?.quitSafely()
            } catch (_: Exception) {
            }
            cameraThread = null
            cameraHandler = null
        }
        if (lastCameraStateLog != "closed") {
            lastCameraStateLog = "closed"
            Log.i("AnyVideo", "qr Camera2 released")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal() {
        if (!wantCameraActive || !hasCameraPermission() || visibility != View.VISIBLE) return
        synchronized(cameraLock) {
            if (cameraDevice != null) return
        }
        try {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var backId: String? = null
            for (id in mgr.cameraIdList) {
                val cc = mgr.getCameraCharacteristics(id)
                if (cc.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    backId = id
                    sensorOrientation = cc.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    break
                }
            }
            val camId = backId ?: mgr.cameraIdList.firstOrNull()
            if (camId == null) {
                post { cameraHintLabel.text = "No camera hardware detected" }
                return
            }
            if (backId == null) {
                sensorOrientation = mgr.getCameraCharacteristics(camId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            }
            val map = mgr.getCameraCharacteristics(camId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            previewSize = sizes
                .filter { it.width in 480..1280 && it.height in 360..960 }
                .minByOrNull { kotlin.math.abs(it.width * it.height - 640 * 480) }
                ?: sizes.firstOrNull()
                ?: Size(640, 480)

            val handler = ensureCameraThread()
            val reader = ImageReader.newInstance(previewSize.width, previewSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try {
                        processCameraFrame(img)
                    } finally {
                        try { img.close() } catch (_: Exception) { }
                    }
                }, handler)
            }
            synchronized(cameraLock) { imageReader = reader }

            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(dev: CameraDevice) {
                    val active = synchronized(cameraLock) {
                        if (!wantCameraActive || visibility != View.VISIBLE || !cameraTexture.isAvailable) {
                            false
                        } else {
                            cameraDevice = dev
                            true
                        }
                    }
                    if (!active) {
                        try { dev.close() } catch (_: Exception) {}
                        return
                    }
                    lastCameraStateLog = "opened"
                    Log.i("AnyVideo", "qr Camera2 opened (${previewSize.width}x${previewSize.height})")
                    post { configurePreviewTransform(cameraTexture.width, cameraTexture.height) }
                    createCaptureSession(dev, reader, handler)
                }

                override fun onDisconnected(dev: CameraDevice) {
                    try { dev.close() } catch (_: Exception) {}
                    closeCameraHardwareOnly()
                }

                override fun onError(dev: CameraDevice, error: Int) {
                    try { dev.close() } catch (_: Exception) {}
                    closeCameraHardwareOnly()
                    post { cameraHintLabel.text = "Camera error ($error) — tap Resume Camera" }
                }
            }, handler)
        } catch (e: Exception) {
            Log.w("AnyVideo", "qr Camera2 open failed: ${e.message}")
            post { cameraHintLabel.text = "Could not start camera: ${e.message}" }
        }
    }

    private fun createCaptureSession(dev: CameraDevice, reader: ImageReader, handler: Handler) {
        val st = cameraTexture.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(st)
        val analysisSurface = reader.surface
        try {
            val reqBuilder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(analysisSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(previewSurface, analysisSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    synchronized(cameraLock) {
                        if (!wantCameraActive || cameraDevice !== dev) {
                            try { session.close() } catch (_: Exception) {}
                            return
                        }
                        captureSession = session
                    }
                    try {
                        session.setRepeatingRequest(reqBuilder.build(), null, handler)
                    } catch (_: Exception) {
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    post { cameraHintLabel.text = "Camera preview configuration failed" }
                }
            }, handler)
        } catch (_: Exception) {
        }
    }

    private fun configurePreviewTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0 || !::cameraTexture.isInitialized) return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        val rot = if (Build.VERSION.SDK_INT >= 30) context.display?.rotation ?: Surface.ROTATION_0
        else wm.defaultDisplay.rotation
        val m = Matrix()
        val cx = viewW / 2f
        val cy = viewH / 2f
        val bufW = previewSize.height.toFloat()
        val bufH = previewSize.width.toFloat()
        val scale = maxOf(viewW / bufW, viewH / bufH)
        m.setScale(bufW * scale / viewW, bufH * scale / viewH, cx, cy)
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            m.postRotate(90f * (rot - 2), cx, cy)
        }
        cameraTexture.setTransform(m)
    }

    private fun processCameraFrame(img: Image) {
        if (!wantCameraActive || qrHandlingBusy) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDecodeMs < 140L) return
        lastDecodeMs = now

        val yPlane = img.planes.firstOrNull() ?: return
        val w = img.width
        val h = img.height
        val buf = yPlane.buffer
        val rowStride = yPlane.rowStride
        val yBytes = ByteArray(w * h)
        if (rowStride == w) {
            buf.get(yBytes, 0, yBytes.size)
        } else {
            val rowBuf = ByteArray(rowStride)
            for (r in 0 until h) {
                buf.position(r * rowStride)
                val copyLen = minOf(w, buf.remaining())
                buf.get(rowBuf, 0, rowLen(r, h, rowStride, w, copyLen))
                System.arraycopy(rowBuf, 0, yBytes, r * w, w)
            }
        }

        val text = decodeQrLuminance(yBytes, w, h) ?: return
        if (!text.startsWith("AV2.")) return
        qrHandlingBusy = true
        post {
            stopCameraScanner()
            cameraHintLabel.text = "QR scanned — connecting…"
            connectByToken(text)
        }
    }

    private fun rowLen(r: Int, h: Int, rowStride: Int, w: Int, rem: Int): Int =
        if (r == h - 1) minOf(w, rem) else minOf(rowStride, rem)

    internal fun decodeQrLuminance(yData: ByteArray, w: Int, h: Int): String? {
        fun tryDecode(src: PlanarYUVLuminanceSource): String? {
            qrReader.reset()
            return try {
                qrReader.decode(BinaryBitmap(HybridBinarizer(src)), qrHints).text
            } catch (_: Exception) {
                try {
                    qrReader.reset()
                    qrReader.decode(BinaryBitmap(GlobalHistogramBinarizer(src)), qrHints).text
                } catch (_: Exception) {
                    null
                }
            }
        }
        val primary = PlanarYUVLuminanceSource(yData, w, h, 0, 0, w, h, false)
        return tryDecode(primary)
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
                    if (loggedOut) client.clearSessionToken(s.url)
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
        stopCameraScanner()
        connectStatus.text = "Opening ${s.host} (${s.modeLabel})…"
        connectStatus.setTextColor(Color.rgb(46, 229, 157))
        connectStatus.visibility = View.VISIBLE
        thread {
            val isRemote = s.url.startsWith("https://")
            var res = client.pingUrl(s.url, if (isRemote) 7000 else 2000)
            var activeUrl = s.url
            if (!res.ok && !res.blockedByPc && !res.disconnectedByPc) {
                client.failoverSessionUrl(s.url)?.let { rec ->
                    res = rec
                    activeUrl = client.baseUrl
                }
            }
            if (res.ok && (!res.pairRequired || res.authenticated)) {
                client.baseUrl = activeUrl
                client.rememberConnectedPc(activeUrl, res.host.ifEmpty { s.host }, s.modeLabel, res.pcId.ifEmpty { s.pcId }, s.fallbackUrls)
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
                    val reason = when {
                        res.blockedByPc -> "${s.host} blocked this phone"
                        !res.ok -> "${s.host} (${s.modeLabel}) went offline — scan QR to reconnect"
                        else -> "${s.host} disconnected — scan current QR to pair"
                    }
                    showInlineError(reason)
                    startCameraScanner()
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
                val combined = synchronized(lock) { PcBridgeClient.deduplicateDiscoveredPcs(usbList + lanList) }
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
                        usbList += DiscoveredPc(
                            host = usb.host.ifEmpty { "PC" },
                            url = PcBridgeClient.DEFAULT_URL,
                            label = "USB Cable",
                            quickId = "",
                            pcId = usb.pcId,
                            instanceId = usb.instanceId
                        )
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
        renderChoiceList(scanning)
    }

    private fun renderChoiceList(scanning: Boolean = false) {
        nearbyBox.removeAllViews()
        val available = discovered.filterNot { client.isPcAlreadyConnected(it.pcId, it.host, it.url) }
        if (available.isEmpty()) {
            if (!scanning) {
                scanStatus.text = if (client.savedConnectedPcs().isNotEmpty()) {
                    "No other PCs found"
                } else {
                    "PC app is not running — run AnyVideo PC Bridge on your PC, then tap Scan."
                }
                scanStatus.visibility = View.VISIBLE
            }
            return
        }
        scanStatus.visibility = View.GONE
        for (pc in available) {
            val card = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = cardBg(0x16FFFFFF, 14, 0x26FFFFFF)

                val icon = label(if (pc.label.contains("USB")) "🔌" else "💻", 20f).apply {
                    gravity = Gravity.CENTER
                }
                addView(icon, LayoutParams(dp(36), dp(36)))
                val col = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(12), 0, 0, 0)
                    addView(label(pc.host, 15f).apply { typeface = Typeface.DEFAULT_BOLD })
                    addView(label("${pc.label}  •  Ready — scan QR above to pair", 12f).apply { alpha = 0.72f })
                }
                addView(col, LayoutParams(0, -2, 1f))
                setOnClickListener {
                    scrollView.smoothScrollTo(0, 0)
                    cameraHintLabel.text = "Point camera at the QR code on ${pc.host}"
                    resumeCameraIfVisible()
                }
            }
            nearbyBox.addView(card, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun showInlineError(msg: String) {
        connectStatus.setTextColor(Color.rgb(255, 130, 145))
        connectStatus.text = msg
        connectStatus.visibility = View.VISIBLE
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    private fun runSpeedCheck() {
        val target = client.savedConnectedPcs().firstOrNull()?.url
            ?: discovered.firstOrNull()?.url
        if (target != null) client.baseUrl = target
        Toast.makeText(context, "Measuring speed…", Toast.LENGTH_SHORT).show()
        thread {
            val msg = try {
                val mbps = client.measureSpeedMbps(24)
                String.format(Locale.US, "Speed: %.1f Mbps (%.1f MB/s)", mbps, mbps / 8.0)
            } catch (e: Exception) {
                "Pair & connect via QR first to test speed (${e.message})"
            }
            post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun connectByToken(token: String) {
        connectStatus.text = "Connecting via QR…"
        connectStatus.setTextColor(Color.rgb(206, 126, 255))
        connectStatus.visibility = View.VISIBLE

        thread {
            val resolved = client.parsePairingToken(token)
            if (resolved.error != null || resolved.urls.isEmpty()) {
                post {
                    qrHandlingBusy = false
                    showInlineError(resolved.error ?: "Invalid QR code")
                    startCameraScanner()
                }
                return@thread
            }

            if (resolved.host.isNotEmpty() || resolved.pcId.isNotEmpty()) {
                val existing = client.findSavedSessionForPc(resolved.pcId, resolved.host, resolved.urls.first())
                if (existing != null) {
                    post {
                        qrHandlingBusy = false
                        showInlineError("Already connected to ${existing.host} (${existing.modeLabel}) — tap Open or Disconnect above")
                    }
                    return@thread
                }
            }

            // Build ordered transport list: prefer USB Cable (127.0.0.1 if pcId matches) -> USB Tethering / LAN -> Different Wi-Fi Tunnel
            val candidates = linkedSetOf<String>()
            val usbPing = if (!client.isPcBlocked(PcBridgeClient.DEFAULT_URL)) {
                client.pingUrl(PcBridgeClient.DEFAULT_URL, 900, sendToken = false)
            } else {
                PcPing(false)
            }
            if (usbPing.ok && (resolved.pcId.isBlank() || usbPing.pcId.equals(resolved.pcId, ignoreCase = true))) {
                candidates += PcBridgeClient.DEFAULT_URL
            }
            discovered.filter { resolved.pcId.isBlank() || it.pcId.equals(resolved.pcId, ignoreCase = true) }
                .forEach { d ->
                    candidates += d.url
                    candidates.addAll(d.fallbackUrls)
                }
            candidates.addAll(resolved.urls)

            var lastErr = "Cannot reach ${resolved.host.ifEmpty { "PC" }}. Ensure PC Bridge is running; for Different Wi-Fi, start Remote Tunnel."
            for (candidateUrl in candidates) {
                if (client.isPcBlocked(candidateUrl)) {
                    lastErr = "This PC is blocked on your phone. Unblock it below."
                    continue
                }
                val isUsb = candidateUrl.contains("127.0.0.1")
                val isRemote = candidateUrl.startsWith("https://") || candidateUrl.startsWith("http://100.")
                val timeout = if (isRemote) 8000 else if (isUsb) 1500 else 2200
                var res = client.pingUrl(candidateUrl, timeout)
                if (!res.ok && !res.blockedByPc && !res.disconnectedByPc && isRemote) {
                    try {
                        Thread.sleep(1200)
                    } catch (_: InterruptedException) {
                    }
                    res = client.pingUrl(candidateUrl, timeout)
                }
                if (res.blockedByPc) {
                    post {
                        qrHandlingBusy = false
                        showInlineError("This phone is blocked by ${res.host.ifEmpty { "PC" }}.")
                    }
                    return@thread
                }
                if (!res.ok) continue
                if (resolved.pcId.isNotBlank() && res.pcId.isNotBlank() && !res.pcId.equals(resolved.pcId, ignoreCase = true)) {
                    continue
                }

                val existing = client.findSavedSessionForPc(res.pcId, res.host, candidateUrl)
                if (existing != null) {
                    post {
                        qrHandlingBusy = false
                        showInlineError("Already connected to ${existing.host} (${existing.modeLabel}) — tap Open or Disconnect above")
                    }
                    return@thread
                }

                if (res.pairRequired && !res.authenticated) {
                    val (pairOk, pairMsg) = client.pairWithQrSecret(resolved.secret, candidateUrl)
                    if (!pairOk) {
                        post {
                            qrHandlingBusy = false
                            val err = if (pairMsg.contains("Already connected", ignoreCase = true)) pairMsg
                            else "$pairMsg. Point camera at the new QR code."
                            showInlineError(err)
                            startCameraScanner()
                        }
                        return@thread
                    }
                }
                val hostName = res.host.ifEmpty { resolved.host.ifEmpty { "PC" } }
                val pcId = res.pcId.ifEmpty { resolved.pcId }
                val modeLbl = when {
                    isUsb -> "USB Cable"
                    res.mode.contains("USB", ignoreCase = true) -> "USB Tethering"
                    isRemote -> "Different Wi-Fi"
                    else -> "Same Wi-Fi"
                }
                val fallbacks = candidates.filter { !it.equals(candidateUrl, ignoreCase = true) && !it.startsWith("https://") }
                client.baseUrl = candidateUrl
                client.rememberConnectedPc(candidateUrl, hostName, modeLbl, pcId, fallbacks)
                post {
                    qrHandlingBusy = false
                    connectStatus.visibility = View.GONE
                    renderConnectedPcs()
                    renderChoiceList()
                    onConnected(hostName, false)
                }
                return@thread
            }
            post {
                qrHandlingBusy = false
                showInlineError(lastErr)
                startCameraScanner()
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

    private fun rounded(color: Int, radius: Int, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (strokeColor != 0) setStroke(dp(1), strokeColor)
    }
}
