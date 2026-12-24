package com.example.nordplayer

import android.Manifest
import android.app.PendingIntent
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.util.TypedValue
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageButton
import androidx.core.content.ContextCompat
import androidx.media3.common.VideoSize
import kotlin.math.hypot
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.PictureInPictureParams
import android.app.PictureInPictureUiState
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.Rect
import android.os.PowerManager
import android.util.Rational
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.ProgressBar
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaMetadata
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import android.content.pm.ActivityInfo
import android.database.ContentObserver
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaCodecList
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import java.nio.ByteBuffer
import java.util.ArrayList
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "AnyVideo"
private const val PIP_ACTION = "com.example.nordplayer.PIP"
private const val MSG_RELEASE_VIDEO_CODEC = 10001
private val ACCENT = Color.rgb(255, 179, 0)

@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var audio: AudioManager
    private lateinit var topBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hud: TextView
    private lateinit var library: LibraryView
    private lateinit var pcClient: PcBridgeClient
    private lateinit var pcBrowser: PcBrowserView
    private lateinit var pcConnect: PcConnectView
    private var pcConnected = false
    private var pcAuthenticated = true
    private var pcHostName = ""
    private var pcPollRunning = false
    private val pcPollTask = object : Runnable {
        override fun run() {
            if (!pcPollRunning) return
            if (current == null || mini) {
                thread {
                    val res = pcClient.ping(900)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        if (res.blockedByPc || res.disconnectedByPc) {
                            pcConnected = false
                            pcAuthenticated = false
                            library.setPcConnected(false)
                            if (pcBrowser.visibility == View.VISIBLE) {
                                handlePcSessionEnded(
                                    if (res.blockedByPc) "This phone is blocked by PC"
                                    else "Disconnected by PC"
                                )
                            }
                        } else {
                            pcConnected = res.ok
                            pcAuthenticated = !res.pairRequired || res.authenticated
                            pcHostName = res.host
                            library.setPcConnected(res.ok, res.host)
                        }
                    }
                }
            }
            root.postDelayed(this, 3000)
        }
    }
    private val askAccess =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            library.refresh(hasVideoAccess(), hasAudioAccess())
        }
    private val uploadPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { pcBrowser.uploadFileToCurrentFolder(it) }
        }
    private val pcBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (pcConnect.visibility == View.VISIBLE) {
                pcConnect.visibility = View.GONE
                syncBackCallbacks()
                library.refresh(hasVideoAccess(), hasAudioAccess())
            } else {
                pcBrowser.navigateBack()
            }
        }
    }
    private var mini = false
    private var miniAnimating = false
    private var wasMiniBeforePip = false
    private var lastBrowserWasPc = false
    private var manualOrientation: Int? = null
    private var lastMediaSource: MediaSource? = null
    private var lastSelfBrightnessWriteMs = 0L
    private var brightnessRangeLogged = false
    private val settingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val key = uri?.lastPathSegment ?: ""
            when (key) {
                Settings.System.ACCELEROMETER_ROTATION,
                Settings.System.USER_ROTATION -> {
                    manualOrientation = null
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                    Log.i(TAG, "system rotation setting changed ($key) -> synced FULL_USER")
                }
                Settings.System.SCREEN_BRIGHTNESS,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                "screen_brightness_float" -> {
                    if (SystemClock.elapsedRealtime() - lastSelfBrightnessWriteMs > 300L) {
                        resetBrightnessToSystem()
                        Log.i(TAG, "system brightness changed ($key) -> resynced to phone slider")
                    }
                }
                else -> {
                    resetBrightnessToSystem()
                }
            }
        }
    }
    private var miniCornerRadius = 0f
    private var miniAspect = 16f / 9f
    private var audioOnly = false
    private var isAudioOnlyItem = false
    private var orientationAppliedForTracks = false
    private lateinit var audioCard: LinearLayout
    private lateinit var audioCardTitle: TextView
    private lateinit var audioCardMeta: TextView
    private var miniWidth = 0
    private var miniX = 1f
    private var miniY = 1f
    private val smoothEase = PathInterpolator(0.2f, 0f, 0f, 1f)
    private lateinit var root: FrameLayout
    private lateinit var quality: TextView
    private lateinit var miniControls: FrameLayout
    private lateinit var miniOverlay: FrameLayout
    private lateinit var miniPlayBtn: ImageButton
    private lateinit var miniProgress: ProgressBar
    private val tickMiniProgress = object : Runnable {
        override fun run() {
            if (!mini || miniControls.visibility != View.VISIBLE) return
            val dur = player.duration
            if (dur > 0) {
                miniProgress.progress = ((player.currentPosition * 1000L) / dur).toInt().coerceIn(0, 1000)
            }
            miniProgress.postDelayed(this, 400)
        }
    }
    private val miniBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showLibrary()
    }
    private val folderBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = library.closeFolder()
    }
    private val backToLibrary = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = minimize()
    }
    private enum class FitMode { FIT, CROP, ORIGINAL }
    private var fitMode = FitMode.FIT
    private var pinchScale = 1f
    private var screenLocked = false
    private var playbackSpeed = 1f
    private lateinit var fitBtn: TextView
    private lateinit var statsBtn: TextView
    private lateinit var speedBtn: TextView
    private lateinit var unlockChip: LinearLayout
    private val hideUnlockChip = Runnable { unlockChip.visibility = View.GONE }
    private var hdrAvailable = false
    private var hdrModeEnabled = true
    private var configuredCodecHdr: Boolean? = null
    private val displaySupportsHdr: Boolean by lazy { checkDisplaySupportsHdr() }
    private var streamDetectedHdr: String? = null
    private var streamHdrInfo: HdrBitstreamInfo? = null
    private var videoRendererRef: HdrVideoRenderer? = null
    private var hdrTimingPending = false
    private var hdrSwitchStartMs = 0L
    private var hdrStageReleaseMs = -1L
    private var hdrStageConfigMs = -1L
    private var hdrStageDecoderInitMs = -1L
    private var av1WarnedUri: Uri? = null
    private var dolbyWarnedUri: Uri? = null
    private val hasHwAv1 by lazy { hasHardwareDecoder("video/av01") }
    private val hasHwDv by lazy { hasHardwareDecoder("video/dolby-vision") }
    private lateinit var hdrBtn: TextView

    private inner class HdrVideoRenderer(
        context: Context,
        codecAdapterFactory: MediaCodecAdapter.Factory,
        mediaCodecSelector: MediaCodecSelector,
        allowedJoiningTimeMs: Long,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener
    ) : MediaCodecVideoRenderer(
        context,
        codecAdapterFactory,
        mediaCodecSelector,
        allowedJoiningTimeMs,
        enableDecoderFallback,
        eventHandler,
        eventListener,
        50
    ) {
        @Volatile private var awaitingFirstSwitchFrame = false

        override fun handleMessage(messageType: Int, message: Any?) {
            if (messageType == MSG_RELEASE_VIDEO_CODEC) {
                releaseCodec()
                awaitingFirstSwitchFrame = true
                if (hdrTimingPending) {
                    hdrStageReleaseMs = SystemClock.elapsedRealtime() - hdrSwitchStartMs
                    Log.i(TAG, "hdr stage releaseCodec=${hdrStageReleaseMs}ms")
                }
                return
            }
            super.handleMessage(messageType, message)
        }

        override fun onOutputFormatChanged(
            format: androidx.media3.common.Format,
            outputMediaFormat: MediaFormat?
        ) {
            super.onOutputFormatChanged(format, outputMediaFormat)
            val ct = if (outputMediaFormat?.containsKey(MediaFormat.KEY_COLOR_TRANSFER) == true)
                outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER).toString() else "none"
            val cs = if (outputMediaFormat?.containsKey(MediaFormat.KEY_COLOR_STANDARD) == true)
                outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD).toString() else "none"
            val cr = if (outputMediaFormat?.containsKey(MediaFormat.KEY_COLOR_RANGE) == true)
                outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_RANGE).toString() else "none"
            Log.i(TAG, "codec outputFormat transfer=$ct standard=$cs range=$cr configuredHdr=$configuredCodecHdr")
        }

        override fun renderOutputBufferV21(
            codec: MediaCodecAdapter,
            index: Int,
            presentationTimeUs: Long,
            releaseTimeNs: Long
        ) {
            super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
            if (awaitingFirstSwitchFrame) {
                awaitingFirstSwitchFrame = false
                if (hdrTimingPending) {
                    hdrTimingPending = false
                    val firstFrameMs = SystemClock.elapsedRealtime() - hdrSwitchStartMs
                    Log.i(
                        TAG,
                        "hdr switch COMPLETE mode=${if (hdrModeEnabled) "HDR" else "SDR"} " +
                            "release=${hdrStageReleaseMs}ms configure=${hdrStageConfigMs}ms " +
                            "decoderInit=${hdrStageDecoderInitMs}ms firstFrame=${firstFrameMs}ms"
                    )
                }
            }
        }
    }
    private var booster: LoudnessEnhancer? = null
    private var current: Uri? = null
    private lateinit var stats: Stats
    private lateinit var statsPanel: LinearLayout
    private lateinit var statsScroll: ScrollView
    private lateinit var statsText: TextView
    private lateinit var statsTabMedia: TextView
    private lateinit var statsTabDevice: TextView
    private var statsTab = 0 // 0 = Video/Audio, 1 = Device
    private val updateStats = object : Runnable {
        override fun run() {
            if (statsPanel.visibility != View.VISIBLE) return
            statsText.text = stats.text(titleText.text, statsTab)
            statsPanel.postDelayed(this, 1000)
        }
    }

    private val picker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let(::play)
        }
    private val hideHud = Runnable { hud.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyWindowHdr(false)
        registerSystemSyncObservers()
        audio = getSystemService(AudioManager::class.java)

        // Phone decoders first, FFmpeg for what they can't handle (DTS, TrueHD...).
        // Wrap MediaCodecAdapter.Factory so SDR mode requests real hardware PQ/HLG -> SDR tone-mapping.
        val baseCodecFactory = DefaultMediaCodecAdapterFactory(this)
        val hdrAwareCodecFactory = MediaCodecAdapter.Factory { config ->
            val isVideo = config.format.sampleMimeType?.startsWith("video/") == true
            if (isVideo) {
                val mf = config.mediaFormat
                val cTransfer = config.format.colorInfo?.colorTransfer
                val explicitSdr = cTransfer == C.COLOR_TRANSFER_SDR || cTransfer == C.COLOR_TRANSFER_GAMMA_2_2
                val isHevc = config.format.sampleMimeType.equals("video/hevc", ignoreCase = true)
                // Scan csd-0/1/2 only for HEVC streams without an explicit SDR transfer tag
                val csdBuffers = if (isHevc && !explicitSdr) {
                    buildList {
                        for (k in listOf("csd-0", "csd-1", "csd-2")) {
                            if (mf.containsKey(k)) {
                                val bb = mf.getByteBuffer(k)?.duplicate() ?: continue
                                val bytes = ByteArray(bb.remaining())
                                bb.get(bytes)
                                add(bytes)
                            }
                        }
                    }
                } else emptyList()
                if (csdBuffers.isNotEmpty()) {
                    val info = extractHdrInfoFromHevcInitData(csdBuffers)
                    if (info != null) {
                        val changed = streamDetectedHdr != info.type ||
                            (info.staticInfo != null && streamHdrInfo?.staticInfo == null)
                        streamHdrInfo = info
                        if (changed) {
                            val playUri = current
                            Log.i(TAG, "bitstream HDR SEI inspect: ${info.summary}")
                            runOnUiThread {
                                if (!isDestroyed && current == playUri) {
                                    streamDetectedHdr = info.type
                                    refreshHdrState()
                                }
                            }
                        }
                    }
                }
                // Treat Dolby Vision fallback on HEVC decoder as HDR10 base layer when no native DV codec exists
                val codecSupportsDv = config.codecInfo.mimeType.equals("video/dolby-vision", ignoreCase = true)
                if (config.format.sampleMimeType == "video/dolby-vision" && !codecSupportsDv) {
                    mf.setString(MediaFormat.KEY_MIME, "video/hevc")
                    if (!mf.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                        mf.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    }
                    if (!mf.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        mf.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                    }
                    if (!mf.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        mf.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    }
                    if (streamDetectedHdr == null) {
                        val playUri = current
                        runOnUiThread {
                            if (!isDestroyed && current == playUri && streamDetectedHdr == null) {
                                streamDetectedHdr = "HDR10"
                                refreshHdrState()
                            }
                        }
                    }
                }
                // Inject BT.2020 + ST2084/HLG + CTA-861.3 SEI metadata whenever container lacked Colour tags,
                // and request hardware SDR tone-mapping via KEY_COLOR_TRANSFER_REQUEST on API 31+ when SDR mode is active.
                val hdrInfo = streamHdrInfo
                if (config.format.colorInfo == null && hdrInfo != null) {
                    mf.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    mf.setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER,
                        if (hdrInfo.type == "HLG") MediaFormat.COLOR_TRANSFER_HLG else MediaFormat.COLOR_TRANSFER_ST2084
                    )
                    mf.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    hdrInfo.staticInfo?.let { bytes ->
                        mf.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(bytes))
                    }
                }
                val streamIsHdr = streamDetectedHdr != null ||
                    cTransfer == C.COLOR_TRANSFER_ST2084 ||
                    cTransfer == C.COLOR_TRANSFER_HLG ||
                    (config.format.sampleMimeType == "video/dolby-vision" && !codecSupportsDv)
                val wantHdr = streamIsHdr && displaySupportsHdr && hdrModeEnabled
                configuredCodecHdr = if (streamIsHdr) wantHdr else false
                if (Build.VERSION.SDK_INT >= 31 && streamIsHdr && !wantHdr) {
                    mf.setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                    )
                }
                if (hdrTimingPending) {
                    hdrStageConfigMs = SystemClock.elapsedRealtime() - hdrSwitchStartMs
                    Log.i(TAG, "hdr stage codecConfigure=${hdrStageConfigMs}ms")
                }
                val req = if (Build.VERSION.SDK_INT >= 31 &&
                    mf.containsKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST)
                ) mf.getInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST).toString() else "none"
                Log.i(
                    TAG,
                    "codec configure ${config.codecInfo.name} mime=${config.format.sampleMimeType} " +
                        "streamHdr=$streamIsHdr wantHdr=$wantHdr transferReq=$req colorInfo=${config.format.colorInfo} " +
                        "staticSei=${hdrInfo?.summary ?: "none"}"
                )
            }
            baseCodecFactory.createAdapter(config)
        }
        val renderers = object : DefaultRenderersFactory(this) {
            override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = hdrAwareCodecFactory

            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<Renderer>
            ) {
                val dvAwareSelector = MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                    val direct = mediaCodecSelector.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                    if (direct.isNotEmpty() || !mimeType.equals("video/dolby-vision", ignoreCase = true)) {
                        direct
                    } else {
                        // Fall back to HEVC HDR10 base layer for Dolby Vision P7/P8 when device lacks native DV decoder
                        mediaCodecSelector.getDecoderInfos("video/hevc", requiresSecure, requiresTunneling)
                    }
                }
                val vr = HdrVideoRenderer(
                    context,
                    getCodecAdapterFactory(),
                    dvAwareSelector,
                    allowedVideoJoiningTimeMs,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener
                )
                videoRendererRef = vr
                out.add(vr)
            }
        }
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        // Large RAM buffer (300 MB) + 15s back-buffer with fast start/seek thresholds (0.5s start, 1.0s rebuffer)
        val loadControl = DefaultLoadControl.Builder()
            .setTargetBufferBytes(300 * 1024 * 1024)
            .setBufferDurationsMs(
                15_000, // minBufferMs
                60_000, // maxBufferMs
                500,    // bufferForPlaybackMs (fast start)
                1_000   // bufferForPlaybackAfterRebufferMs (faster seeks on large files)
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(15_000, true)
            .build()

        player = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        val sessionId = audio.generateAudioSessionId()
        player.setAudioSessionId(sessionId)
        stats = Stats(this, player)
        stats.audioSessionId = sessionId
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        )
        player.setHandleAudioBecomingNoisy(true)
        watchPlayer()

        view = PlayerView(this)
        view.setBackgroundColor(Color.BLACK)
        view.player = player
        view.visibility = View.GONE
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, miniCornerRadius)
            }
        }
        view.clipToOutline = true
        view.setShowSubtitleButton(true)
        view.setShowNextButton(false)
        view.setShowPreviousButton(false)
        view.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.apply {
            setPlayedColor(ACCENT)
            setScrubberColor(ACCENT)
        }
        addGestures()
        addControlIcons()

        titleText = label("", 15f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val boost = pill("Boost") {}
        boost.setOnClickListener {
            try {
                val effect = booster ?: LoudnessEnhancer(sessionId).also { booster = it }
                val on = !effect.enabled
                effect.setTargetGain(800) // 8 dB. Lower this if it sounds harsh
                effect.enabled = on
                stats.boostEnabled = on
                stats.boostGainDb = if (on) 8f else 0f
                boost.text = "Boost"
                stylePill(boost, on)
            } catch (e: RuntimeException) {
                Toast.makeText(this, "Boost not supported", Toast.LENGTH_SHORT).show()
            }
        }
        fitBtn = pill("Fit") { cycleFitMode() }
        hdrBtn = pill("SDR") { toggleHdrMode() }.apply {
            alpha = 0.4f
        }
        statsBtn = pill("Stats") { toggleStats() }
        speedBtn = pill("1×") { cycleSpeed() }.apply {
            setOnLongClickListener {
                setSpeed(1f)
                true
            }
        }
        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(10), dp(22))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xD8080A0F.toInt(), 0)
            )
            addView(
                icon(R.drawable.ic_chevron_down, "Exit fullscreen") { minimize() },
                LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(2) }
            )
            addView(titleText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(fitBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(hdrBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(speedBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(statsBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(boost.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(
                icon(R.drawable.ic_lock, "Lock screen controls") { setScreenLock(true) },
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(4) }
            )
            addView(
                icon(R.drawable.ic_rotate, "Rotate screen (long press for auto)") { togglePlayerRotation() }.apply {
                    setOnLongClickListener {
                        manualOrientation = null
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                        showHud("Auto-rotate (synced)")
                        true
                    }
                },
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(2) }
            )
            visibility = View.GONE
        }
        view.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { v ->
                if (current != null && !mini && !screenLocked) {
                    topBar.animate().cancel()
                    topBar.alpha = 1f
                    topBar.visibility = v
                    if (v == View.VISIBLE) topBar.bringToFront()
                }
            }
        )

        hud = label("", 18f).apply {
            setPadding(dp(22), dp(10), dp(22), dp(10))
            background = GradientDrawable().apply {
                setColor(0xD010131C.toInt())
                setStroke(dp(1), 0x33FFFFFF)
                cornerRadius = dp(24).toFloat()
            }
            visibility = View.GONE
        }

        unlockChip = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(9), dp(18), dp(9))
            background = GradientDrawable().apply {
                setColor(0xCC12151E.toInt())
                setStroke(dp(1), 0x66FFB300)
                cornerRadius = dp(24).toFloat()
            }
            addView(
                android.widget.ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_unlock)
                    setColorFilter(ACCENT)
                },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
            )
            addView(label("Locked • Tap to unlock", 13f).apply {
                setTextColor(ACCENT)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
            visibility = View.GONE
            setOnClickListener { setScreenLock(false) }
        }

        pcClient = PcBridgeClient(this)
        library = LibraryView(
            this, ::play, ::openPicker, ::openPcBrowser,
            { askAccess.launch(missingMediaPermissions().ifEmpty { mediaPermissionsAll() }) }
        ) { inFolder -> folderBack.isEnabled = inFolder }
        ViewCompat.setOnApplyWindowInsetsListener(library) { v, insets ->
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left + dp(16), bars.top + dp(12), bars.right + dp(16), bars.bottom)
            insets
        }
        pcBrowser = PcBrowserView(
            this,
            pcClient,
            onPlayRemote = { uri, name, sizeBytes ->
                lastBrowserWasPc = true
                pcBrowser.visibility = View.GONE
                syncBackCallbacks()
                play(uri, remoteName = name, remoteSize = sizeBytes)
            },
            onPickUploadFile = { uploadPicker.launch(arrayOf("*/*")) },
            onSwitchPc = { showPcConnectUi() },
            onDisconnectPc = {
                val url = pcClient.baseUrl
                thread { pcClient.disconnect(url) }
                handlePcSessionEnded("Disconnected from PC")
            },
            onBlockPc = { host ->
                val url = pcClient.baseUrl
                thread { pcClient.blockPc(url, host) }
                handlePcSessionEnded("Blocked $host")
            },
            onAuthRequired = {
                pcAuthenticated = false
                pcClient.clearSessionToken()
                promptPairingCode(pcHostName.ifEmpty { "PC" })
            },
            onBrowsingFolder = {
                lastBrowserWasPc = true
            },
            onClose = {
                lastBrowserWasPc = false
                pcBrowser.visibility = View.GONE
                syncBackCallbacks()
                library.refresh(hasVideoAccess(), hasAudioAccess())
            }
        ).apply { visibility = View.GONE }
        ViewCompat.setOnApplyWindowInsetsListener(pcBrowser) { v, insets ->
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left + dp(16), bars.top + dp(12), bars.right + dp(16), bars.bottom)
            insets
        }
        pcConnect = PcConnectView(
            this,
            pcClient,
            onConnected = { host, needsCode ->
                pcConnect.visibility = View.GONE
                pcConnected = true
                pcAuthenticated = !needsCode
                pcHostName = host
                library.setPcConnected(true, host)
                if (needsCode) {
                    promptPairingCode(host)
                } else {
                    showPcBrowserUi()
                }
            },
            onClose = {
                pcConnect.visibility = View.GONE
                syncBackCallbacks()
                library.refresh(hasVideoAccess(), hasAudioAccess())
            }
        ).apply { visibility = View.GONE }
        ViewCompat.setOnApplyWindowInsetsListener(pcConnect) { v, insets ->
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left + dp(16), bars.top + dp(12), bars.right + dp(16), bars.bottom)
            insets
        }
        // LIFO priority: backToLibrary (fullscreen) > pcBack (PC browser) > folderBack (local folder) > miniBack (root mini)
        onBackPressedDispatcher.addCallback(this, miniBack)
        onBackPressedDispatcher.addCallback(this, folderBack)
        onBackPressedDispatcher.addCallback(this, pcBack)
        onBackPressedDispatcher.addCallback(this, backToLibrary)
        statsTabMedia = label("Video / Audio", 11f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { selectStatsTab(0) }
        }
        statsTabDevice = label("Device", 11f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { selectStatsTab(1) }
        }
        val statsTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(statsTabMedia)
            addView(statsTabDevice, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
            setPadding(0, 0, 0, dp(4))
        }
        styleStatsTabs()
        statsText = label("", 10.5f).apply {
            gravity = Gravity.START
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(dp(1).toFloat(), 1.05f)
            setShadowLayer(2.5f, 1f, 1f, Color.BLACK)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(0x88000000.toInt())
                cornerRadius = dp(6).toFloat()
            }
        }
        statsScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            addView(statsText, FrameLayout.LayoutParams(-2, -2))
        }
        statsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(statsTabsRow, LinearLayout.LayoutParams(-2, -2))
            addView(statsScroll, LinearLayout.LayoutParams(-2, -2))
        }

        audioCardTitle = label("", 17f).apply {
            visibility = View.GONE
        }
        audioCardMeta = label("♫  Audio", 14f).apply {
            alpha = 0.85f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        audioCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            // Sit cleanly below Media3 center Play/Pause controls without repeating filename
            setPadding(dp(24), dp(156), dp(24), dp(24))
            visibility = View.GONE
            addView(audioCardTitle, LinearLayout.LayoutParams(-2, -2))
            addView(audioCardMeta, LinearLayout.LayoutParams(-2, -2))
        }

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(view)
        root.addView(audioCard, FrameLayout.LayoutParams(-1, -1))
        root.addView(statsPanel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(12)
            topMargin = dp(48)
            rightMargin = dp(12)
            bottomMargin = dp(52)
        })
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply {
            topMargin = dp(70)
        })
        root.addView(unlockChip, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).apply {
            bottomMargin = dp(36)
        })
        root.addView(library)
        root.addView(pcBrowser)
        root.addView(pcConnect)
        miniPlayBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_pause)
            contentDescription = "Play or pause"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x77000000.toInt())
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                if (player.isPlaying) player.pause() else player.play()
            }
        }
        val miniCloseBtn = label("✕", 12f).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x77000000.toInt())
            }
            setOnClickListener { showLibrary() }
        }
        miniOverlay = FrameLayout(this).apply {
            addView(miniPlayBtn, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(6)
                bottomMargin = dp(8)
            })
            addView(miniCloseBtn, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply {
                rightMargin = dp(6)
                topMargin = dp(6)
            })
            alpha = 1f
            visibility = View.VISIBLE
        }
        miniProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable = android.graphics.drawable.LayerDrawable(
                arrayOf(
                    GradientDrawable().apply { setColor(Color.TRANSPARENT) },
                    android.graphics.drawable.ClipDrawable(
                        GradientDrawable().apply { setColor(ACCENT) },
                        Gravity.START,
                        android.graphics.drawable.ClipDrawable.HORIZONTAL
                    )
                )
            )
        }
        miniControls = FrameLayout(this).apply {
            // Keep completely borderless & shadow-free so no halo/ghost borders appear around video
            background = null
            outlineProvider = null
            clipToOutline = false
            elevation = 0f
            addView(miniOverlay, FrameLayout.LayoutParams(-1, -1))
            addView(miniProgress, FrameLayout.LayoutParams(-1, dp(2), Gravity.BOTTOM).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
            })
            visibility = View.GONE
        }
        root.addView(miniControls, FrameLayout.LayoutParams(dp(220), dp(124)))
        root.isMotionEventSplittingEnabled = false // second finger may land outside
        root.addOnLayoutChangeListener { _, l, t, rt, b, ol, ot, or_, ob ->
            val sizeChanged = (rt - l != or_ - ol || b - t != ob - ot)
            if (sizeChanged) {
                root.post {
                    val sw = root.width
                    val sh = root.height
                    if (isInPictureInPictureMode || sw < dp(240) || sh < dp(240)) return@post
                    if (statsPanel.visibility == View.VISIBLE) resizeStatsPanel()
                    if (mini && !miniAnimating) placeMini()
                    if (!mini && !isInPictureInPictureMode && current != null) applyFitMode(false)
                    else updateSubtitleLayoutForVideoScale()
                    if (current != null) updatePip()
                }
            }
        }
        miniTouch()
        ContextCompat.registerReceiver(
            this, pipReceiver, IntentFilter(PIP_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        setContentView(root)
        resetBrightnessToSystem()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        goFullscreen()

        intent?.data?.let(::play)
        val missing = missingMediaPermissions()
        if (missing.isNotEmpty()) askAccess.launch(missing)
    }

    override fun onResume() {
        super.onResume()
        if (current != null && !isInPictureInPictureMode) {
            // Guarantee returning to the app never stays stuck in audio-only
            audioOnly = false
            showVideo(true)
            view.visibility = View.VISIBLE
            enforceZOrder()
        }
        if (current == null || mini) library.refresh(hasVideoAccess(), hasAudioAccess())
        if (mini && miniControls.visibility == View.VISIBLE) {
            miniProgress.removeCallbacks(tickMiniProgress)
            tickMiniProgress.run()
        }
        syncBackCallbacks()
        startPcPollIfNeeded()
        updateKeepScreenOn()
        syncHdrDisplayState()
    }

    private fun syncBackCallbacks() {
        val pcOpen = pcBrowser.visibility == View.VISIBLE || pcConnect.visibility == View.VISIBLE
        backToLibrary.isEnabled = current != null && !mini
        pcBack.isEnabled = pcOpen && !(current != null && !mini)
        miniBack.isEnabled = current != null && mini && !pcOpen
    }

    override fun onPause() {
        stopPcPoll()
        miniProgress.removeCallbacks(tickMiniProgress)
        resetBrightnessToSystem()
        super.onPause()
    }

    private fun startPcPollIfNeeded() {
        if (current != null && !mini) return
        if (pcPollRunning) return
        pcPollRunning = true
        root.removeCallbacks(pcPollTask)
        pcPollTask.run()
    }

    private fun stopPcPoll() {
        pcPollRunning = false
        root.removeCallbacks(pcPollTask)
    }

    private fun updateKeepScreenOn() {
        val keep = current != null && player.isPlaying && !audioOnly && !isAudioOnlyItem
        if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun enforceZOrder() {
        if (current == null) {
            library.bringToFront()
            if (pcBrowser.visibility == View.VISIBLE) pcBrowser.bringToFront()
            if (pcConnect.visibility == View.VISIBLE) pcConnect.bringToFront()
        } else if (mini) {
            library.bringToFront()
            if (pcBrowser.visibility == View.VISIBLE) pcBrowser.bringToFront()
            if (pcConnect.visibility == View.VISIBLE) pcConnect.bringToFront()
            view.bringToFront()
            miniControls.bringToFront()
        } else {
            view.bringToFront()
            if (isAudioOnlyItem) audioCard.bringToFront()
            statsPanel.bringToFront()
            topBar.bringToFront()
            hud.bringToFront()
            unlockChip.bringToFront()
        }
    }

    private fun hasVideoAccess(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return true
        return Build.VERSION.SDK_INT >= 34 &&
            checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasAudioAccess(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun mediaPermissionsAll() = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun missingMediaPermissions(): Array<String> = buildList {
        if (!hasVideoAccess()) {
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.READ_MEDIA_VIDEO)
                if (Build.VERSION.SDK_INT >= 34) {
                    add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                }
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (!hasAudioAccess()) {
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.READ_MEDIA_AUDIO)
            } else if (!contains(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }.toTypedArray()

    private fun isLikelyAudioUri(uri: Uri, remoteName: String?): Boolean {
        val rawPath = remoteName ?: uri.getQueryParameter("path") ?: uri.lastPathSegment ?: ""
        val name = rawPath.substringAfterLast('/').substringAfterLast('\\').lowercase()
        val ext = name.substringAfterLast('.', "")
        if (ext in setOf("mp3", "flac", "m4a", "aac", "opus", "ogg", "wav", "wma", "mka", "ac3", "eac3", "ec3", "alac")) {
            return true
        }
        val type = contentResolver.getType(uri)?.lowercase() ?: ""
        return type.startsWith("audio/")
    }

    private fun updateAudioOnlyUi() {
        // Keep center screen clean during audio playback (title stays in topBar, specs in Stats)
        audioCard.visibility = View.GONE
        fitBtn.visibility = if (isAudioOnlyItem) View.GONE else View.VISIBLE
        hdrBtn.visibility = if (isAudioOnlyItem) View.GONE else View.VISIBLE
        if (isAudioOnlyItem && quality.text == "--") {
            quality.text = "AUDIO"
        }
        syncHdrDisplayState()
    }

    private fun showLibrary() {
        current = null
        lastMediaSource = null
        streamDetectedHdr = null
        streamHdrInfo = null
        configuredCodecHdr = null
        hdrTimingPending = false
        hdrAvailable = false
        manualOrientation = null
        mini = false
        miniAnimating = false
        wasMiniBeforePip = false
        audioOnly = false
        isAudioOnlyItem = false
        updateAudioOnlyUi()
        applyWindowHdr(false)
        resetBrightnessToSystem()
        view.animate().cancel()
        miniControls.animate().cancel()
        library.animate().cancel()
        library.alpha = 1f
        fitMode = FitMode.FIT
        pinchScale = 1f
        applyFitMode(false)
        miniProgress.removeCallbacks(tickMiniProgress)
        fillScreen()
        view.useController = true
        view.hideController()
        view.visibility = View.GONE
        updatePip()
        backToLibrary.isEnabled = false
        screenLocked = false
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.GONE
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
        stylePill(statsBtn, false)
        hud.removeCallbacks(hideHud)
        hud.visibility = View.GONE
        syncHdrDisplayState()
        player.stop()
        player.clearMediaItems()
        // Fully stop background service when user explicitly closes playback
        if (PlaybackService.player === player) {
            PlaybackService.shutdown()
            stopService(Intent(this, PlaybackService::class.java))
        }
        showVideo(true)
        topBar.visibility = View.GONE
        library.visibility = View.VISIBLE
        if (lastBrowserWasPc) {
            pcBrowser.visibility = View.VISIBLE
            pcBrowser.setBottomSpace(0)
        } else {
            pcBrowser.visibility = View.GONE
            pcBrowser.setBottomSpace(0)
        }
        enforceZOrder()
        syncBackCallbacks()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        updateKeepScreenOn()
        startPcPollIfNeeded()
        if (!lastBrowserWasPc) library.refresh(hasVideoAccess(), hasAudioAccess())
    }

    private fun watchPlayer() {
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                stats.displayWidth = videoSize.width
                stats.displayHeight = videoSize.height
                stats.pixelAspectRatio = videoSize.pixelWidthHeightRatio
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ar = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
                    miniAspect = ar.coerceIn(0.6f, 2.35f)
                    if (mini && !miniAnimating) placeMini()
                }
                refreshQualityBadge(videoSize.width, videoSize.height)
                updateSubtitleLayoutForVideoScale()
                updatePip()
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                // Skip detection while track list is still empty during initial load
                if (tracks.groups.isNotEmpty()) {
                    val hasVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
                    val hasAudio = tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
                    val detectedAudioOnly = !hasVideo && hasAudio
                    if (!orientationAppliedForTracks || detectedAudioOnly != isAudioOnlyItem) {
                        orientationAppliedForTracks = true
                        isAudioOnlyItem = detectedAudioOnly
                        updateAudioOnlyUi()
                        enforceZOrder()
                        updateKeepScreenOn()
                        updatePip()
                        if (manualOrientation == null && !mini && !isInPictureInPictureMode) {
                            requestedOrientation = if (detectedAudioOnly) {
                                ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                        }
                    }
                }
                val vf = player.videoFormat
                if (vf != null && vf.width > 0 && vf.height > 0) {
                    refreshQualityBadge(vf.width, vf.height)
                    check4kAv1Support(vf)
                }
                checkDolbyTrackSupport(tracks)
                refreshHdrState()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                miniPlayBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                updateKeepScreenOn()
                updatePip()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "error ${error.errorCodeName}", error)
                Toast.makeText(
                    this@MainActivity,
                    "Can't play: ${error.errorCodeName}",
                    Toast.LENGTH_LONG
                ).show()
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    val vf = player.videoFormat
                    if (vf != null && vf.width > 0 && vf.height > 0) {
                        refreshQualityBadge(vf.width, vf.height)
                        check4kAv1Support(vf)
                        applyFitMode(false)
                    }
                    refreshHdrState()
                    Log.i(TAG, "ready seekable=${player.isCurrentMediaItemSeekable} " +
                        "pos=${player.currentPosition} duration=${player.duration}")
                }
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                Log.i(
                    TAG,
                    "video input format ${format.width}x${format.height} mime=${format.sampleMimeType} " +
                        "colorInfo=${format.colorInfo}"
                )
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                val software = decoderName.startsWith("c2.android") ||
                    decoderName.startsWith("OMX.google")
                stats.videoDecoderIsHardware = !software
                stats.videoDecoder = "$decoderName (${if (software) "software" else "hardware"})"
                stats.videoActive = true
                if (hdrTimingPending) {
                    hdrStageDecoderInitMs = SystemClock.elapsedRealtime() - hdrSwitchStartMs
                    Log.i(TAG, "hdr stage decoderInit=${hdrStageDecoderInitMs}ms name=$decoderName")
                }
                Log.i(TAG, "video decoder ${stats.videoDecoder} initData=${player.videoFormat?.initializationData?.map { it.size }}")
                refreshHdrState()
            }

            override fun onVideoEnabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: DecoderCounters
            ) {
                stats.videoActive = true
                Log.i(TAG, "video pipeline ENABLED")
            }

            override fun onVideoDisabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: DecoderCounters
            ) {
                stats.videoActive = false
                stats.videoDecoder = "off (disabled — no GPU/VPU decode)"
                Log.i(TAG, "video pipeline DISABLED (audio-only / background)")
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                stats.audioDecoder = "$decoderName (software)".takeIf { decoderName.startsWith("ffmpeg") }
                    ?: decoderName
                Log.i(TAG, "audio decoder $decoderName")
            }

            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig
            ) {
                stats.describeOutput(
                    audioTrackConfig.encoding,
                    audioTrackConfig.sampleRate,
                    audioTrackConfig.channelConfig
                )
                if (isAudioOnlyItem) {
                    val af = player.audioFormat
                    val codec = af?.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US) ?: "AUDIO"
                    val khz = if (audioTrackConfig.sampleRate > 0) "${audioTrackConfig.sampleRate / 1000.0} kHz" else ""
                    val kbps = if (af != null && af.bitrate > 0) " • ${af.bitrate / 1000} kbps" else ""
                    audioCardMeta.text = "♫  " + listOf(codec, khz).filter { it.isNotEmpty() }.joinToString(" • ") + kbps
                    quality.text = codec.take(5)
                }
            }
        })
    }

    private fun addGestures() {
        var startLevel = 0f
        var mode = 0 // 0 none, 1 brightness, 2 volume, 3 seek, 4 drag-to-mini
        var startPos = 0L
        var target = 0L
        var downY = 0f
        var fast = false
        var multiTouchActive = false
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                    if (mini || screenLocked) return false
                    if (fast) {
                        fast = false
                        player.setPlaybackSpeed(playbackSpeed)
                    }
                    if (fitMode == FitMode.CROP) {
                        fitMode = FitMode.FIT
                        pinchScale = fillRatioEstimate().coerceIn(1.1f, 1.5f)
                        applyFitMode(false)
                    } else if (fitMode == FitMode.ORIGINAL) {
                        fitMode = FitMode.FIT
                        pinchScale = 1f
                        applyFitMode(false)
                    }
                    return true
                }

                override fun onScale(d: ScaleGestureDetector): Boolean {
                    if (mini || screenLocked) return false
                    pinchScale = (pinchScale * d.scaleFactor).coerceIn(0.82f, 3.0f)
                    applyFitMode(false)
                    showHud("Zoom ${(pinchScale * 100).roundToInt()}%", false)
                    return true
                }

                override fun onScaleEnd(d: ScaleGestureDetector) {
                    if (mini || screenLocked) return
                    val fill = fillRatioEstimate()
                    when {
                        pinchScale <= 0.92f -> {
                            fitMode = FitMode.FIT
                            pinchScale = 1f
                            applyFitMode(true)
                        }
                        fill > 1.04f && kotlin.math.abs(pinchScale - fill) <= 0.18f -> {
                            fitMode = FitMode.CROP
                            pinchScale = 1f
                            applyFitMode(true)
                        }
                        pinchScale >= 1.12f -> {
                            fitMode = FitMode.FIT
                            applyFitMode(false)
                            showHud("Zoom ${String.format(Locale.US, "%.2f", pinchScale)}×")
                        }
                        else -> {
                            fitMode = FitMode.FIT
                            pinchScale = 1f
                            applyFitMode(true)
                        }
                    }
                }
            }
        )
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                mode = 0
                if (e.pointerCount <= 1) multiTouchActive = false
                if (fast) {
                    fast = false
                    player.setPlaybackSpeed(playbackSpeed)
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (screenLocked) {
                    if (unlockChip.visibility == View.VISIBLE) {
                        unlockChip.removeCallbacks(hideUnlockChip)
                        unlockChip.visibility = View.GONE
                    } else {
                        showUnlockPrompt()
                    }
                    return true
                }
                if (view.isControllerFullyVisible) {
                    topBar.visibility = View.GONE
                    view.hideController()
                } else {
                    // Sync top bar at the exact same frame as PlayerView controls (zero lag)
                    topBar.animate().cancel()
                    topBar.alpha = 1f
                    topBar.visibility = View.VISIBLE
                    topBar.bringToFront()
                    statsPanel.bringToFront()
                    hud.bringToFront()
                    view.showController()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (screenLocked || !player.isCurrentMediaItemSeekable) return true
                if (e.x < view.width / 2) {
                    player.seekBack()
                    showHud("\u25C0\u25C0  10 s")
                } else {
                    player.seekForward()
                    showHud("10 s  \u25B6\u25B6")
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (screenLocked || multiTouchActive || scaleDetector.isInProgress || !player.isPlaying) return
                fast = true
                player.setPlaybackSpeed(2f)
                view.hideController()
                showHud("2× speed  ▶▶", false)
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (screenLocked) return false
                val start = e1 ?: return false
                // Leave the screen edges to Android's own swipes
                val middle = start.x > view.width / 3 && start.x < view.width * 2 / 3
                if (start.y < view.height * (if (middle) 0.04f else 0.1f) || start.y > view.height * 0.9f) return false
                if (mode == 4) {
                    val progress = ((e2.y - downY) / (view.height * 0.55f)).coerceIn(0f, 1f)
                    updateDragToMini(progress)
                    return true
                }
                if (mode == 0 && middle && abs(dy) > abs(dx)) {
                    if (e2.y <= start.y || miniAnimating || mini) return false
                    downY = start.y
                    mode = 4
                    val bg = if (lastBrowserWasPc) pcBrowser else library
                    library.visibility = View.VISIBLE
                    library.setBottomSpace(dp(160))
                    pcBrowser.setBottomSpace(dp(160))
                    if (lastBrowserWasPc) pcBrowser.visibility = View.VISIBLE
                    bg.alpha = 0f
                    view.bringToFront()
                    statsPanel.removeCallbacks(updateStats)
                    statsPanel.visibility = View.GONE
                    hud.visibility = View.GONE
                    return true
                }
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (mode == 0 && abs(dx) > abs(dy)) {
                    val edge = view.width * 0.05f
                    if (start.x < edge || start.x > view.width - edge) return false
                    if (!player.isCurrentMediaItemSeekable) return false
                    mode = 3
                    startPos = player.currentPosition
                }
                if (mode == 3) {
                    // A swipe across the whole screen moves 2 minutes; the jump happens on release
                    val moved = ((e2.x - start.x) / view.width * 120_000).toLong()
                    target = (startPos + moved).coerceIn(0L, player.duration.coerceAtLeast(0L))
                    val change = (target - startPos) / 1000
                    val sign = if (change < 0) "-" else "+"
                    showHud(
                        "${android.text.format.DateUtils.formatElapsedTime(target / 1000)}  " +
                            "($sign${abs(change)} s)", false
                    )
                    return true
                }
                if (mode == 0) {
                    mode = if (start.x < view.width / 2) 1 else 2
                    downY = start.y
                    startLevel = if (mode == 1) brightness()
                    else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
                }
                val level = (startLevel + (start.y - e2.y) / (view.height * 0.7f)).coerceIn(0f, 1f)
                if (mode == 1) {
                    if (level < 0.03f) {
                        resetBrightnessToSystem()
                        showHud("☀  Brightness: Auto (Phone)")
                    } else {
                        val clamped = level.coerceIn(0.05f, 1f)
                        applyPlayerBrightness(clamped)
                        showHud("☀  Brightness ${(clamped * 100).roundToInt()}%")
                    }
                } else {
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max).roundToInt(), 0)
                    showHud("🔊  Volume ${(level * 100).roundToInt()}%")
                }
                return true
            }
        })
        view.setOnTouchListener { _, event ->
            if (!mini && !screenLocked) scaleDetector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                val firstMulti = !multiTouchActive
                multiTouchActive = true
                if (firstMulti) {
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    detector.onTouchEvent(cancel)
                    cancel.recycle()
                }
                if (fast) {
                    fast = false
                    player.setPlaybackSpeed(playbackSpeed)
                }
                if (mode == 4) cancelDragToMini()
                if (mode != 0) {
                    mode = 0
                    hud.visibility = View.GONE
                }
            }
            if (!multiTouchActive && !scaleDetector.isInProgress) {
                detector.onTouchEvent(event)
            }
            val ended = event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            if (ended && fast) {
                fast = false
                player.setPlaybackSpeed(playbackSpeed)
                hud.visibility = View.GONE
            }
            if (ended && mode == 4) {
                mode = 0
                val dragged = (event.y - downY).coerceAtLeast(0f)
                if (event.actionMasked == MotionEvent.ACTION_UP && dragged > view.height * 0.16f) {
                    settleDragToMini()
                } else {
                    cancelDragToMini()
                }
            }
            if (ended && mode == 3) {
                mode = 0
                if (event.actionMasked == MotionEvent.ACTION_UP) player.seekTo(target)
                hud.visibility = View.GONE
            }
            if (ended) multiTouchActive = false
            true
        }
    }

    // Live finger-following shrink & corner-round while swiping down in fullscreen
    private fun updateDragToMini(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        val (tx, ty, tw, th) = miniTargetRect()
        val sw = root.width.coerceAtLeast(1).toFloat()
        val sh = root.height.coerceAtLeast(1).toFloat()
        val sx = 1f + (tw / sw - 1f) * p
        val sy = 1f + (th / sh - 1f) * p
        view.pivotX = 0f
        view.pivotY = 0f
        view.scaleX = sx
        view.scaleY = sy
        view.translationX = tx * p
        view.translationY = ty * p
        miniCornerRadius = dp(14) * p
        view.invalidateOutline()
        val bg = if (lastBrowserWasPc) pcBrowser else library
        bg.visibility = View.VISIBLE
        bg.alpha = p
        topBar.alpha = (1f - p * 2f).coerceIn(0f, 1f)
        view.hideController()
    }

    private fun cancelDragToMini() {
        val startScaleX = view.scaleX
        val startScaleY = view.scaleY
        val startTx = view.translationX
        val startTy = view.translationY
        val startRadius = miniCornerRadius
        val startLibAlpha = library.alpha
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = smoothEase
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                view.scaleX = startScaleX + (1f - startScaleX) * t
                view.scaleY = startScaleY + (1f - startScaleY) * t
                view.translationX = startTx * (1f - t)
                view.translationY = startTy * (1f - t)
                miniCornerRadius = startRadius * (1f - t)
                view.invalidateOutline()
                val bg = if (lastBrowserWasPc) pcBrowser else library
                bg.alpha = startLibAlpha * (1f - t)
                topBar.alpha = t
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    library.visibility = View.GONE
                    library.alpha = 1f
                    pcBrowser.visibility = View.GONE
                    pcBrowser.alpha = 1f
                    topBar.alpha = 1f
                    miniCornerRadius = 0f
                    view.invalidateOutline()
                }
            })
            start()
        }
    }

    private fun settleDragToMini() {
        mini = true
        miniAnimating = true
        backToLibrary.isEnabled = false
        screenLocked = false
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.GONE
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
        stylePill(statsBtn, false)
        hud.visibility = View.GONE
        audioCard.visibility = View.GONE
        topBar.visibility = View.GONE
        topBar.alpha = 1f
        view.hideController()
        view.useController = false
        val bg = if (lastBrowserWasPc) pcBrowser else library
        library.visibility = View.VISIBLE
        library.setBottomSpace(dp(160))
        pcBrowser.setBottomSpace(dp(160))
        if (lastBrowserWasPc) {
            pcBrowser.visibility = View.VISIBLE
            pcBrowser.bringToFront()
        }
        view.bringToFront()
        val (tx, ty, tw, th) = miniTargetRect()
        val sw = root.width.coerceAtLeast(1).toFloat()
        val sh = root.height.coerceAtLeast(1).toFloat()
        val startScaleX = view.scaleX
        val startScaleY = view.scaleY
        val startTx = view.translationX
        val startTy = view.translationY
        val startRadius = miniCornerRadius
        val startLibAlpha = bg.alpha
        val targetSx = tw / sw
        val targetSy = th / sh
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = smoothEase
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                view.scaleX = startScaleX + (targetSx - startScaleX) * t
                view.scaleY = startScaleY + (targetSy - startScaleY) * t
                view.translationX = startTx + (tx - startTx) * t
                view.translationY = startTy + (ty - startTy) * t
                miniCornerRadius = startRadius + (dp(14) - startRadius) * t
                view.invalidateOutline()
                bg.alpha = startLibAlpha + (1f - startLibAlpha) * t
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    commitMiniState()
                }
            })
            start()
        }
    }

    private fun registerSystemSyncObservers() {
        val cr = contentResolver
        listOf(
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE),
            Settings.System.getUriFor("screen_brightness_float"),
            Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION),
            Settings.System.getUriFor(Settings.System.USER_ROTATION)
        ).forEach { uri ->
            if (uri != null) cr.registerContentObserver(uri, false, settingsObserver)
        }
    }

    private fun brightnessBounds(raw: Int): Pair<Int, Int> {
        val maxId = resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
        val minId = resources.getIdentifier("config_screenBrightnessSettingMinimum", "integer", "android")
        val resMax = if (maxId != 0) resources.getInteger(maxId) else 255
        val resMin = if (minId != 0) resources.getInteger(minId) else 0
        // Some OEM panels report 255 in framework resource while storing 0..4095 (or higher) in Settings.System
        val max = when {
            resMax > 255 -> maxOf(resMax, raw)
            raw > 255 -> maxOf(4095, raw)
            else -> maxOf(resMax, 255)
        }
        val min = if (raw >= resMin) resMin else 0
        if (!brightnessRangeLogged) {
            brightnessRangeLogged = true
            Log.i(TAG, "brightness bounds raw=$raw resMin=$resMin resMax=$resMax used=$min..$max")
        }
        return min to max
    }

    private fun systemBrightnessFraction(): Float {
        val fStr = try {
            Settings.System.getString(contentResolver, "screen_brightness_float")
        } catch (_: Exception) {
            null
        }
        val fVal = fStr?.toFloatOrNull()
        if (fVal != null && fVal.isFinite() && fVal in 0f..1f) return fVal
        val raw = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        if (raw < 0) return 0.5f
        val (min, max) = brightnessBounds(raw)
        val span = (max - min).coerceAtLeast(1)
        return ((raw - min).toFloat() / span).coerceIn(0f, 1f)
    }

    private fun brightness(): Float {
        val own = window.attributes.screenBrightness
        if (own >= 0f) return own.coerceIn(0f, 1f)
        return systemBrightnessFraction()
    }

    private fun applyPlayerBrightness(level: Float) {
        val clamped = level.coerceIn(0.05f, 1f)
        if (Settings.System.canWrite(this)) {
            val rawNow = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val (min, max) = brightnessBounds(rawNow)
            val targetRaw = (min + (clamped * (max - min)).roundToInt()).coerceIn(min, max)
            lastSelfBrightnessWriteMs = SystemClock.elapsedRealtime()
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, targetRaw)
            resetBrightnessToSystem()
        } else {
            window.attributes = window.attributes.apply {
                screenBrightness = clamped
            }
        }
    }

    private fun resetBrightnessToSystem() {
        val attrs = window.attributes
        if (attrs.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = attrs
        }
    }

    private fun showHud(text: String, autoHide: Boolean = true) {
        hud.removeCallbacks(hideHud)
        hud.text = text
        hud.visibility = View.VISIBLE
        if (autoHide) hud.postDelayed(hideHud, 800)
    }

    private data class MiniRect(val x: Float, val y: Float, val w: Int, val h: Int)

    private fun miniTargetRect(): MiniRect {
        val screenW = root.width.takeIf { it >= dp(200) } ?: resources.displayMetrics.widthPixels
        val screenH = root.height.takeIf { it >= dp(200) } ?: resources.displayMetrics.heightPixels
        val ar = miniAspect.coerceIn(0.6f, 2.35f)
        val minW = minOf(dp(150), (screenW - dp(16)).coerceAtLeast(1))
        val maxW = minOf((screenW - dp(24)).coerceAtLeast(minW), (screenH * 0.48f * ar).toInt().coerceAtLeast(minW))
        if (miniWidth == 0) miniWidth = dp(220)
        // Never mutate user's preferred miniWidth during temporary tiny windows / PiP transitions
        val w = miniWidth.coerceIn(minW, maxW)
        val minH = minOf(dp(84), (screenH - dp(16)).coerceAtLeast(1))
        val maxH = (screenH * 0.45f).toInt().coerceAtLeast(minH)
        val h = (w / ar).toInt().coerceIn(minH, maxH)
        val padX = dp(12)
        val padTop = dp(40)
        val padBottom = dp(28)
        val freeW = (screenW - w - padX * 2).coerceAtLeast(0)
        val freeH = (screenH - h - padTop - padBottom).coerceAtLeast(0)
        val x = padX + miniX.coerceIn(0f, 1f) * freeW
        val y = padTop + miniY.coerceIn(0f, 1f) * freeH
        return MiniRect(x, y, w, h)
    }

    private fun placeMini() {
        val r = miniTargetRect()
        view.scaleX = 1f
        view.scaleY = 1f
        view.pivotX = 0f
        view.pivotY = 0f
        view.layoutParams = FrameLayout.LayoutParams(r.w, r.h, Gravity.TOP or Gravity.START)
        view.translationX = r.x
        view.translationY = r.y
        miniCornerRadius = dp(14).toFloat()
        view.invalidateOutline()
        miniControls.layoutParams = FrameLayout.LayoutParams(r.w, r.h, Gravity.TOP or Gravity.START)
        miniControls.translationX = r.x
        miniControls.translationY = r.y
        updatePip()
    }

    private fun commitMiniState() {
        miniAnimating = false
        placeMini()
        library.alpha = 1f
        pcBrowser.alpha = 1f
        library.visibility = View.VISIBLE
        library.setBottomSpace(dp(160))
        pcBrowser.setBottomSpace(dp(160))
        if (lastBrowserWasPc) pcBrowser.visibility = View.VISIBLE
        if (current != null) view.visibility = View.VISIBLE
        updateKeepScreenOn()
        miniControls.visibility = View.VISIBLE
        miniOverlay.visibility = View.VISIBLE
        miniOverlay.alpha = 1f
        enforceZOrder()
        syncBackCallbacks()
        miniProgress.removeCallbacks(tickMiniProgress)
        tickMiniProgress.run()
        manualOrientation = null
        fitMode = FitMode.FIT
        pinchScale = 1f
        applyFitMode(false)
        av1WarnedUri = null
        dolbyWarnedUri = null
        resetBrightnessToSystem()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        syncHdrDisplayState()
        startPcPollIfNeeded()
        if (!lastBrowserWasPc) library.refresh(hasVideoAccess(), hasAudioAccess())
    }

    // 1 finger drags freely anywhere on screen (no forced corner snap), 2 fingers resize, tap expands
    private fun miniTouch() {
        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var startSpan = 0f
        var startWidth = 0
        var moved = false
        var pinched = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        fun span(e: MotionEvent) = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        miniControls.setOnTouchListener { _, e ->
            if (miniAnimating) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    miniControls.animate().cancel()
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startTx = view.translationX
                    startTy = view.translationY
                    moved = false
                    pinched = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                    startSpan = span(e)
                    startWidth = miniWidth
                    pinched = true
                }
                MotionEvent.ACTION_MOVE -> if (pinched) {
                    if (e.pointerCount >= 2 && startSpan > 0) {
                        miniWidth = (startWidth * span(e) / startSpan).toInt()
                        placeMini()
                    }
                } else {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (moved || hypot(dx, dy) > slop) {
                        moved = true
                        val r = miniTargetRect()
                        val screenW = root.width.coerceAtLeast(r.w)
                        val screenH = root.height.coerceAtLeast(r.h)
                        val minX = dp(6).toFloat()
                        val maxX = (screenW - r.w - dp(6)).toFloat().coerceAtLeast(minX)
                        val minY = dp(24).toFloat()
                        val maxY = (screenH - r.h - dp(16)).toFloat().coerceAtLeast(minY)
                        val nx = (startTx + dx).coerceIn(minX, maxX)
                        val ny = (startTy + dy).coerceIn(minY, maxY)
                        view.translationX = nx
                        view.translationY = ny
                        miniControls.translationX = nx
                        miniControls.translationY = ny
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && !pinched) {
                        expand()
                    } else if (moved && !pinched) {
                        // Stay exactly where the user dropped it (middle, side, anywhere on screen)
                        val r = miniTargetRect()
                        val screenW = root.width.coerceAtLeast(r.w)
                        val screenH = root.height.coerceAtLeast(r.h)
                        val padX = dp(12).toFloat()
                        val padTop = dp(40).toFloat()
                        val padBottom = dp(28).toFloat()
                        val freeW = (screenW - r.w - padX * 2f).coerceAtLeast(1f)
                        val freeH = (screenH - r.h - padTop - padBottom).coerceAtLeast(1f)
                        miniX = ((view.translationX - padX) / freeW).coerceIn(0f, 1f)
                        miniY = ((view.translationY - padTop) / freeH).coerceIn(0f, 1f)
                        updatePip()
                    }
                }
            }
            true
        }
    }

    private fun icon(res: Int, description: String, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(res)
        contentDescription = description
        val ripple = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
        setBackgroundResource(ripple.resourceId)
        setOnClickListener { action() }
    }

    private fun addControlIcons() {
        val cc = view.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)
        val bar = cc.parent as ViewGroup
        lateinit var loop: ImageButton
        loop = icon(R.drawable.ic_loop, "Loop") {
            val on = player.repeatMode != Player.REPEAT_MODE_ONE
            player.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            loop.setColorFilter(if (on) ACCENT else Color.WHITE)
            showHud(if (on) "Loop on" else "Loop off")
        }
        quality = label("--", 13f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            contentDescription = "Quality"
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener { showQuality() }
        }
        var at = bar.indexOfChild(cc)
        bar.addView(loop, at++, LinearLayout.LayoutParams(dp(48), dp(48)))
        bar.addView(quality, at, LinearLayout.LayoutParams(-2, dp(48)))
        // Exit fullscreen / mini player icon at bottom-right (YouTube position)
        val exitFsBtn = icon(R.drawable.ic_exit_fullscreen, "Exit fullscreen / Mini player") { minimize() }
        bar.addView(exitFsBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    // Buttons inside the floating window
    private fun pipActions(): List<RemoteAction> {
        fun action(code: Int, res: Int, title: String) = RemoteAction(
            Icon.createWithResource(this, res), title, title,
            PendingIntent.getBroadcast(
                this, code,
                Intent(PIP_ACTION).setPackage(packageName).putExtra("code", code),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        val audio = action(1, R.drawable.ic_headphones, "Audio only")
        val back = action(2, R.drawable.ic_back, "Back 10 seconds")
        val play = if (player.isPlaying) action(3, R.drawable.ic_pause, "Pause")
        else action(3, R.drawable.ic_play, "Play")
        val forward = action(4, R.drawable.ic_forward, "Forward 10 seconds")
        val max = maxNumPictureInPictureActions
        Log.i(TAG, "floating window allows $max buttons")
        return if (max >= 4) listOf(audio, back, play, forward) else listOf(audio, play, forward).take(max)
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra("code", 0)) {
                1 -> {
                    audioOnly = true
                    showVideo(false)
                    player.play()
                    moveTaskToBack(false) // closes the window, sound carries on
                    Toast.makeText(context, "Audio only. Open AnyVideo to see video", Toast.LENGTH_SHORT).show()
                }
                2 -> player.seekBack()
                3 -> if (player.isPlaying) player.pause() else player.play()
                4 -> player.seekForward()
            }
        }
    }

    private fun minimize(animate: Boolean = true) {
        if (current == null || mini) return
        setScreenLock(false)
        mini = true
        fitMode = FitMode.FIT
        pinchScale = 1f
        applyFitMode(false)
        syncHdrDisplayState()
        backToLibrary.isEnabled = false
        screenLocked = false
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.GONE
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
        stylePill(statsBtn, false)
        hud.visibility = View.GONE
        audioCard.visibility = View.GONE
        topBar.visibility = View.GONE
        view.hideController()
        view.useController = false
        if (current != null) view.visibility = View.VISIBLE
        updateKeepScreenOn()
        if (!animate || root.width <= 0 || root.height <= 0) {
            commitMiniState()
            return
        }
        miniAnimating = true
        val bg = if (lastBrowserWasPc) pcBrowser else library
        library.visibility = View.VISIBLE
        library.setBottomSpace(dp(160))
        pcBrowser.setBottomSpace(dp(160))
        if (lastBrowserWasPc) {
            pcBrowser.visibility = View.VISIBLE
            pcBrowser.bringToFront()
        }
        bg.alpha = 0f
        view.bringToFront()
        val r = miniTargetRect()
        val sw = root.width.toFloat()
        val sh = root.height.toFloat()
        val targetSx = r.w / sw
        val targetSy = r.h / sh
        view.pivotX = 0f
        view.pivotY = 0f
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = smoothEase
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                view.scaleX = 1f + (targetSx - 1f) * t
                view.scaleY = 1f + (targetSy - 1f) * t
                view.translationX = r.x * t
                view.translationY = r.y * t
                miniCornerRadius = dp(14) * t
                view.invalidateOutline()
                bg.alpha = t
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    commitMiniState()
                }
            })
            start()
        }
    }

    private fun fillScreen() {
        view.animate().cancel()
        miniControls.animate().cancel()
        library.animate().cancel()
        miniProgress.removeCallbacks(tickMiniProgress)
        miniControls.visibility = View.GONE
        miniOverlay.visibility = View.VISIBLE
        miniOverlay.alpha = 1f
        library.visibility = View.GONE
        library.alpha = 1f
        library.setBottomSpace(0)
        pcBrowser.visibility = View.GONE
        pcBrowser.alpha = 1f
        pcBrowser.setBottomSpace(0)
        pcConnect.visibility = View.GONE
        pcConnect.alpha = 1f
        pcConnect.setBottomSpace(0)
        pcBack.isEnabled = false
        miniCornerRadius = 0f
        view.invalidateOutline()
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
        view.translationY = 0f
        view.layoutParams = FrameLayout.LayoutParams(-1, -1)
        updateAudioOnlyUi()
    }

    private fun expand() {
        if (!mini || miniAnimating) return
        mini = false
        miniAnimating = true
        miniProgress.removeCallbacks(tickMiniProgress)
        miniControls.visibility = View.GONE
        val startX = view.translationX
        val startY = view.translationY
        val startW = view.width.coerceAtLeast(1).toFloat()
        val startH = view.height.coerceAtLeast(1).toFloat()
        val sw = root.width.coerceAtLeast(1).toFloat()
        val sh = root.height.coerceAtLeast(1).toFloat()
        val targetSx = sw / startW
        val targetSy = sh / startH
        view.pivotX = 0f
        view.pivotY = 0f
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 250
            interpolator = smoothEase
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                view.scaleX = 1f + (targetSx - 1f) * t
                view.scaleY = 1f + (targetSy - 1f) * t
                view.translationX = startX * (1f - t)
                view.translationY = startY * (1f - t)
                miniCornerRadius = dp(14) * (1f - t)
                view.invalidateOutline()
                val bg = if (lastBrowserWasPc) pcBrowser else library
                bg.alpha = (1f - t).coerceIn(0f, 1f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    miniAnimating = false
                    fillScreen()
                    stopPcPoll()
                    if (current != null) view.visibility = View.VISIBLE
                    updateKeepScreenOn()
                    view.useController = true
                    enforceZOrder()
                    syncBackCallbacks()
                    requestedOrientation = manualOrientation ?: if (isAudioOnlyItem) {
                        ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                    syncHdrDisplayState()
                    updateSubtitleLayoutForVideoScale()
                    updatePip()
                }
            })
            start()
        }
    }

    private fun prepareForPip() {
        if (current == null) return
        setScreenLock(false)
        if (mini) wasMiniBeforePip = true
        fitMode = FitMode.FIT
        pinchScale = 1f
        applyFitMode(false)
        fillScreen()
        mini = false
        miniAnimating = false
        if (current != null) view.visibility = View.VISIBLE
        updateKeepScreenOn()
        view.useController = false
        view.hideController()
        topBar.visibility = View.GONE
        screenLocked = false
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.GONE
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
        stylePill(statsBtn, false)
        hud.visibility = View.GONE
        audioCard.visibility = View.GONE
        syncHdrDisplayState()
        view.requestLayout()
    }

    // Floating window over other apps when you leave the player
    private fun updatePip() {
        if (Build.VERSION.SDK_INT < 26) return
        val ar = miniAspect.coerceIn(0.42f, 2.39f)
        val num = (ar * 1000).toInt().coerceAtLeast(1)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(num, 1000))
            .setActions(pipActions())
        if (view.visibility == View.VISIBLE && view.width > 0 && view.height > 0) {
            val rect = Rect()
            if (view.getGlobalVisibleRect(rect)) builder.setSourceRectHint(rect)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setAutoEnterEnabled(current != null && player.isPlaying && !isAudioOnlyItem)
            builder.setSeamlessResizeEnabled(true)
        }
        setPictureInPictureParams(builder.build())
    }

    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (Build.VERSION.SDK_INT >= 35 && pipState.isTransitioningToPip) {
            prepareForPip()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // On API 31+, setAutoEnterEnabled + onPictureInPictureUiStateChanged handle PiP transitions cleanly.
        // Avoid tearing down mini-player when user merely opens Recents or switches apps on newer Android.
        if (Build.VERSION.SDK_INT in 26..30 && current != null && player.isPlaying) {
            prepareForPip()
            enterPictureInPictureMode(PictureInPictureParams.Builder().build())
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            prepareForPip()
        } else {
            // Closed with the X on the floating window, not expanded
            if (lifecycle.currentState == Lifecycle.State.CREATED && !audioOnly) player.pause()
            if (wasMiniBeforePip) {
                wasMiniBeforePip = false
                mini = false
                // Wait one frame for the window to finish resizing back from PiP bounds
                root.post {
                    if (!isDestroyed && current != null && !isInPictureInPictureMode) {
                        minimize(animate = false)
                    }
                }
            } else if (current != null) {
                fillScreen()
                view.visibility = View.VISIBLE
                updateKeepScreenOn()
                view.useController = true
                enforceZOrder()
                syncBackCallbacks()
                syncHdrDisplayState()
                updateSubtitleLayoutForVideoScale()
                updatePip()
            }
        }
    }

    private fun showVideo(on: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on)
            .build()
    }

    override fun onStart() {
        super.onStart()
        audioOnly = false
        showVideo(true)
        syncHdrDisplayState()
        if (current != null) view.visibility = View.VISIBLE
        updateKeepScreenOn()
        if (statsPanel.visibility == View.VISIBLE) {
            statsPanel.removeCallbacks(updateStats)
            updateStats.run()
        }
        if (mini && miniControls.visibility == View.VISIBLE) {
            miniProgress.removeCallbacks(tickMiniProgress)
            tickMiniProgress.run()
        }
    }

    private fun checkDisplaySupportsHdr(): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        return try {
            val d = if (Build.VERSION.SDK_INT >= 30) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
            d?.hdrCapabilities?.supportedHdrTypes?.isNotEmpty() == true
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshHdrState() {
        if (current == null) {
            hdrAvailable = false
            stats.bitstreamHdr = null
            syncHdrDisplayState()
            return
        }
        val vf = player.videoFormat
        val cTransfer = vf?.colorInfo?.colorTransfer
        val isHevc = vf?.sampleMimeType.equals("video/hevc", ignoreCase = true)
        val detectedHdr = when {
            cTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
            cTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
            cTransfer == C.COLOR_TRANSFER_SDR || cTransfer == C.COLOR_TRANSFER_GAMMA_2_2 -> null
            isHevc -> vf?.initializationData?.let(::detectHdrFromHevcInitData) ?: streamDetectedHdr
            else -> streamDetectedHdr
        }
        if (detectedHdr != null) {
            streamDetectedHdr = detectedHdr
        } else if (cTransfer == C.COLOR_TRANSFER_SDR || cTransfer == C.COLOR_TRANSFER_GAMMA_2_2) {
            streamDetectedHdr = null
            streamHdrInfo = null
        }
        hdrAvailable = detectedHdr != null
        stats.bitstreamHdr = detectedHdr
        syncHdrDisplayState()
        Log.i(
            TAG,
            "hdr state available=$hdrAvailable displayHdr=$displaySupportsHdr " +
                "detected=$detectedHdr mode=${if (hdrModeEnabled && displaySupportsHdr) "HDR" else "SDR"}"
        )
    }

    /**
     * Rewritten zero-copy Media3 SurfaceView HDR/SDR pipeline:
     * - HDR ON (hdrAvailable && displaySupportsHdr && hdrModeEnabled): Window COLOR_MODE_HDR (headroom 0f) + native 10-bit PQ/HLG output.
     * - SDR ON: Window COLOR_MODE_DEFAULT (headroom 1f) + MediaFormat KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO via decoder-only restart.
     */
    private fun syncHdrDisplayState() {
        val effectiveHdr = hdrAvailable && displaySupportsHdr
        val playbackVisible = current != null && !isAudioOnlyItem && !audioOnly && !mini && !isInPictureInPictureMode
        val hdrActive = playbackVisible && effectiveHdr && hdrModeEnabled

        applyWindowHdr(hdrActive)
        stats.windowHdrMode = hdrActive

        if (current == null || !effectiveHdr) {
            hdrBtn.text = "SDR"
            stylePill(hdrBtn, false)
            hdrBtn.alpha = 0.4f
        } else {
            hdrBtn.text = if (hdrModeEnabled) "HDR" else "SDR"
            stylePill(hdrBtn, hdrModeEnabled)
            hdrBtn.alpha = 1f
        }

        (view.videoSurfaceView as? android.view.SurfaceView)?.let { sv ->
            if (sv.visibility != View.VISIBLE) sv.visibility = View.VISIBLE
            player.setVideoSurfaceView(sv)
        }

        if (playbackVisible && effectiveHdr && configuredCodecHdr != null && configuredCodecHdr != hdrModeEnabled) {
            reconfigureVideoForHdrMode()
        }
    }

    private fun applyWindowHdr(enableHdr: Boolean) {
        val on = enableHdr && current != null && hdrAvailable
        if (Build.VERSION.SDK_INT >= 26) {
            window.colorMode = if (on) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
        }
        if (Build.VERSION.SDK_INT >= 35) {
            try {
                // Window.setDesiredHdrHeadroom(float): 0f = auto full HDR peak (~4.9x), 1f = SDR tone-map
                val m = window.javaClass.getMethod("setDesiredHdrHeadroom", Float::class.javaPrimitiveType)
                m.invoke(window, if (on) 0f else 1f)
            } catch (_: Exception) {
                try {
                    val f = WindowManager.LayoutParams::class.java.getField("desiredHdrHeadroom")
                    window.attributes = window.attributes.apply {
                        f.setFloat(this, if (on) 0f else 1f)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun togglePlayerRotation() {
        val currentlyLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val next = if (currentlyLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        manualOrientation = next
        requestedOrientation = next
        showHud(if (currentlyLandscape) "Portrait" else "Landscape")
    }

    private fun toggleHdrMode() {
        if (!hdrAvailable) {
            Toast.makeText(this, "This video is SDR only", Toast.LENGTH_SHORT).show()
            return
        }
        if (!displaySupportsHdr) {
            Toast.makeText(this, "This screen supports SDR only", Toast.LENGTH_SHORT).show()
            return
        }
        hdrModeEnabled = !hdrModeEnabled
        syncHdrDisplayState()
        showHud(if (hdrModeEnabled) "HDR mode ON" else "SDR mode ON")
    }

    private fun reconfigureVideoForHdrMode() {
        hdrSwitchStartMs = SystemClock.elapsedRealtime()
        hdrStageReleaseMs = -1L
        hdrStageConfigMs = -1L
        hdrStageDecoderInitMs = -1L
        hdrTimingPending = true
        val pos = player.currentPosition.coerceAtLeast(0L)
        val vr = videoRendererRef
        if (vr != null && player.playbackState != Player.STATE_IDLE && lastMediaSource != null) {
            // Update expected target immediately so intermediate state callbacks do not queue a duplicate restart
            configuredCodecHdr = hdrModeEnabled && displaySupportsHdr
            // Decoder-only restart: release only the video MediaCodec and seek within existing RAM/back-buffer
            // without tearing down ExoPlayer, the HTTP/File source, or the 300 MB LoadControl buffer.
            player.createMessage(vr)
                .setType(MSG_RELEASE_VIDEO_CODEC)
                .send()
            player.seekTo(pos)
            Log.i(TAG, "hdr decoder-only restart queued at pos=$pos hdrMode=$hdrModeEnabled")
            return
        }
        val src = lastMediaSource ?: return
        val resume = player.playWhenReady
        val savedTracks = player.trackSelectionParameters
        player.stop()
        player.setMediaSource(src, pos)
        player.trackSelectionParameters = savedTracks
        player.prepare()
        player.playWhenReady = resume
        Log.i(TAG, "hdr full-pipeline restart fallback at pos=$pos hdrMode=$hdrModeEnabled")
    }

    private fun hasHardwareDecoder(mime: String): Boolean {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        return list.any { info ->
            !info.isEncoder && !info.isSoftwareOnly &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
    }

    private fun checkDolbyTrackSupport(tracks: androidx.media3.common.Tracks) {
        val uri = current ?: return
        if (dolbyWarnedUri == uri) return
        val hasAc4Only = tracks.groups.any { g ->
            g.type == C.TRACK_TYPE_AUDIO && g.isSelected &&
                (0 until g.length).any { g.getTrackFormat(it).sampleMimeType.equals("audio/ac4", ignoreCase = true) }
        }
        if (hasAc4Only) {
            dolbyWarnedUri = uri
            Toast.makeText(this, "Dolby AC-4 audio isn't supported on this device", Toast.LENGTH_LONG).show()
            return
        }
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                if (f.sampleMimeType.equals("video/dolby-vision", ignoreCase = true) && !hasHwDv) {
                    dolbyWarnedUri = uri
                    val codecs = f.codecs.orEmpty().lowercase(Locale.US)
                    if (codecs.startsWith("dvhe.05") || codecs.startsWith("dvh1.05")) {
                        Toast.makeText(
                            this,
                            "Dolby Vision Profile 5 requires a native DV hardware decoder",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        if (streamDetectedHdr == null) streamDetectedHdr = "HDR10"
                        Toast.makeText(
                            this,
                            "Dolby Vision -> playing HDR10 base layer",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return
                }
            }
        }
    }

    private fun check4kAv1Support(vf: androidx.media3.common.Format) {
        if (vf.sampleMimeType != "video/av01") return
        val longSide = maxOf(vf.width, vf.height)
        if (longSide > 2048 && !hasHwAv1 && av1WarnedUri != current) {
            av1WarnedUri = current
            Log.w(TAG, "4K AV1 SW decode fallback (${vf.width}x${vf.height}) on device without HW AV1")
            Toast.makeText(this, "4K AV1 uses CPU software decode on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun fillRatioEstimate(): Float {
        val cf = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return 1.18f
        if (cf.width <= 0 || cf.height <= 0 || view.width <= 0 || view.height <= 0) return 1.18f
        val rx = view.width.toFloat() / cf.width.toFloat()
        val ry = view.height.toFloat() / cf.height.toFloat()
        return maxOf(rx, ry).coerceIn(1f, 3f)
    }

    private fun cycleFitMode() {
        fitMode = when (fitMode) {
            FitMode.FIT -> FitMode.CROP
            FitMode.CROP -> FitMode.ORIGINAL
            FitMode.ORIGINAL -> FitMode.FIT
        }
        pinchScale = 1f
        applyFitMode(true)
    }

    private fun applyFitMode(showNotice: Boolean) {
        val cf = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        cf.pivotX = cf.width / 2f
        cf.pivotY = cf.height / 2f
        when (fitMode) {
            FitMode.FIT -> {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                cf.scaleX = pinchScale
                cf.scaleY = pinchScale
                fitBtn.text = if (pinchScale > 1.03f) "${String.format(Locale.US, "%.1f", pinchScale)}×" else "Fit"
                stylePill(fitBtn, pinchScale > 1.03f)
                if (showNotice) showHud("Fit to display")
            }
            FitMode.CROP -> {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                cf.scaleX = 1f
                cf.scaleY = 1f
                fitBtn.text = "Crop"
                stylePill(fitBtn, true)
                if (showNotice) showHud("Crop (Fill display)")
            }
            FitMode.ORIGINAL -> {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                val vf = player.videoFormat
                if (cf.width <= 0) {
                    cf.post { applyFitMode(false) }
                } else {
                    val s = if (vf != null && vf.width > 0) {
                        (vf.width.toFloat() / cf.width.toFloat()).coerceIn(0.25f, 3.6f)
                    } else 1f
                    cf.scaleX = s
                    cf.scaleY = s
                }
                fitBtn.text = "1:1"
                stylePill(fitBtn, true)
                if (showNotice) showHud("Original (1:1 pixels)")
            }
        }
        updateSubtitleLayoutForVideoScale()
    }

    private fun updateSubtitleLayoutForVideoScale() {
        val sub = view.subtitleView ?: return
        if (mini || isInPictureInPictureMode || isAudioOnlyItem) {
            sub.setPadding(0, 0, 0, 0)
            sub.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION)
            return
        }
        val cf = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        val vw = view.width
        val vh = view.height
        if (vw <= 0 || vh <= 0 || cf.width <= 0 || cf.height <= 0) return

        val sx = cf.scaleX.coerceAtLeast(0.1f)
        val sy = cf.scaleY.coerceAtLeast(0.1f)
        val dispW = cf.width * sx
        val dispH = cf.height * sy

        // exo_subtitles is a child of exo_content_frame, so when cf overflows the screen (Crop / Zoom > 1x),
        // pad inward in cf's local coordinates to keep subtitles inside the visible screen area.
        val overX = ((dispW - vw) / (2f * sx)).toInt().coerceIn(0, cf.width / 3)
        val overY = ((dispH - vh) / (2f * sy)).toInt().coerceIn(0, cf.height / 3)
        sub.setPadding(overX, overY, overX, overY)

        // Counter-scale fractional text size because cf's transform scales SubtitleView visually by sy,
        // keeping apparent subtitle size proportional within [0.70x, 1.35x] across 1:1 / Crop / Pinch-Zoom.
        val vs = player.videoSize
        val ar = if (vs.width > 0 && vs.height > 0) {
            ((vs.width * vs.pixelWidthHeightRatio) / vs.height).coerceIn(0.25f, 4f)
        } else {
            (cf.width.toFloat() / cf.height.toFloat()).coerceIn(0.25f, 4f)
        }
        val fitH = minOf(vh.toFloat(), vw / ar).coerceAtLeast(1f)
        val targetVisualScale = (dispH / fitH).coerceIn(0.70f, 1.35f)
        val heightCompensation = (fitH / cf.height.toFloat()).coerceIn(0.5f, 1.6f)
        val fractional = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * (targetVisualScale / sy) * heightCompensation
        sub.setFractionalTextSize(fractional.coerceIn(0.025f, 0.09f))
    }

    private fun refreshQualityBadge(fallbackW: Int, fallbackH: Int) {
        val vf = player.videoFormat
        val w = if (vf != null && vf.width > 0) vf.width else fallbackW
        val h = if (vf != null && vf.height > 0) vf.height else fallbackH
        if (w <= 0 || h <= 0) return
        val longSide = maxOf(w, h)
        val shortSide = minOf(w, h)
        val badge = when {
            longSide >= 3500 || shortSide >= 2000 -> "4K"
            shortSide >= 1300 || (longSide >= 2400 && shortSide >= 1200) -> "QHD"
            shortSide >= 1000 || longSide >= 1800 -> "FHD"
            shortSide >= 680 || longSide >= 1200 -> "HD"
            else -> "SD"
        }
        quality.text = badge
        Log.i(TAG, "quality badge $badge for ${w}x${h} (long=$longSide short=$shortSide)")
    }

    private fun resizeStatsPanel() {
        if (isInPictureInPictureMode) return
        val sw = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val sh = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        if (sw < dp(120) || sh < dp(120)) return
        val maxW = (sw - dp(24)).coerceAtLeast(dp(120))
        val maxH = (sh - dp(96)).coerceAtLeast(dp(100))
        val targetW = if (sw > sh) (sw * 0.52f).toInt() else maxW
        val w = targetW.coerceIn(minOf(dp(260), maxW), maxW)
        statsPanel.layoutParams = (statsPanel.layoutParams as FrameLayout.LayoutParams).apply {
            width = w
            height = maxH.coerceAtMost((sh * 0.78f).toInt().coerceAtLeast(dp(100)))
        }
    }

    private fun styleStatsTabs() {
        fun style(tv: TextView, active: Boolean) {
            tv.background = GradientDrawable().apply {
                setColor(if (active) 0xCCFFB300.toInt() else 0x88000000.toInt())
                cornerRadius = dp(6).toFloat()
            }
            tv.setTextColor(if (active) Color.BLACK else Color.WHITE)
        }
        style(statsTabMedia, statsTab == 0)
        style(statsTabDevice, statsTab == 1)
    }

    private fun selectStatsTab(tab: Int) {
        statsTab = tab
        styleStatsTabs()
        statsScroll.scrollTo(0, 0)
        statsPanel.removeCallbacks(updateStats)
        updateStats.run()
    }

    private fun toggleStats() {
        statsPanel.removeCallbacks(updateStats)
        val show = statsPanel.visibility != View.VISIBLE
        if (show) {
            resizeStatsPanel()
            statsPanel.visibility = View.VISIBLE
            statsPanel.bringToFront()
            stylePill(statsBtn, true)
            updateStats.run()
        } else {
            statsPanel.visibility = View.GONE
            stylePill(statsBtn, false)
        }
    }

    private fun showUnlockPrompt() {
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.VISIBLE
        unlockChip.bringToFront()
        unlockChip.postDelayed(hideUnlockChip, 2500)
    }

    private fun setScreenLock(locked: Boolean) {
        if (screenLocked == locked) return
        screenLocked = locked
        unlockChip.removeCallbacks(hideUnlockChip)
        if (locked) {
            topBar.visibility = View.GONE
            statsPanel.visibility = View.GONE
            stylePill(statsBtn, false)
            view.hideController()
            view.useController = false
            showUnlockPrompt()
        } else {
            unlockChip.visibility = View.GONE
            if (current != null && !mini) {
                view.useController = true
                topBar.visibility = View.VISIBLE
                topBar.bringToFront()
                view.showController()
            }
        }
    }

    private fun cycleSpeed() {
        val next = when {
            playbackSpeed < 0.75f -> 1f
            playbackSpeed < 1.15f -> 1.25f
            playbackSpeed < 1.4f -> 1.5f
            playbackSpeed < 1.8f -> 2f
            else -> 0.5f
        }
        setSpeed(next, showNotice = true)
    }

    private fun setSpeed(speed: Float, showNotice: Boolean = true) {
        playbackSpeed = speed
        player.setPlaybackSpeed(speed)
        val text = when (speed) {
            0.5f -> "0.5×"
            1.25f -> "1.25×"
            1.5f -> "1.5×"
            2f -> "2×"
            else -> "1×"
        }
        speedBtn.text = text
        stylePill(speedBtn, speed != 1f)
        if (showNotice) showHud("Speed $text")
    }

    private fun handlePcSessionEnded(toastMsg: String) {
        pcConnected = false
        pcAuthenticated = false
        pcHostName = ""
        lastBrowserWasPc = false
        library.setPcConnected(false)
        pcBrowser.resetBrowserState()
        pcBrowser.visibility = View.GONE
        syncBackCallbacks()
        if (current == null || mini) {
            library.refresh(hasVideoAccess(), hasAudioAccess())
        }
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
    }

    private fun showPcBrowserUi(resetToRoot: Boolean = false) {
        lastBrowserWasPc = true
        pcConnect.visibility = View.GONE
        pcBrowser.visibility = View.VISIBLE
        pcBrowser.alpha = 1f
        pcBrowser.setBottomSpace(if (mini) dp(160) else 0)
        enforceZOrder()
        syncBackCallbacks()
        // Preserve the user's currently open PC folder instead of forcing back to root/original folder
        if (resetToRoot || !pcBrowser.hasActiveStateFor(pcClient.baseUrl)) {
            pcBrowser.openRoot()
        }
    }

    private fun openPcBrowser() {
        if (pcConnected && pcAuthenticated) {
            showPcBrowserUi(resetToRoot = false)
            return
        }
        Toast.makeText(this, "Connecting to PC…", Toast.LENGTH_SHORT).show()
        thread {
            var targetUrl = pcClient.baseUrl
            var quick = pcClient.pingUrl(targetUrl, 700)
            if (!quick.ok && targetUrl != PcBridgeClient.DEFAULT_URL) {
                val usb = pcClient.pingUrl(PcBridgeClient.DEFAULT_URL, 500)
                if (usb.ok) {
                    targetUrl = PcBridgeClient.DEFAULT_URL
                    pcClient.baseUrl = targetUrl
                    quick = usb
                }
            }
            var discovered = emptyList<DiscoveredPc>()
            if (!quick.ok && !quick.blockedByPc) {
                discovered = pcClient.discoverLanLaptops(1200)
                if (discovered.size == 1) {
                    val only = discovered[0]
                    val lanPing = pcClient.pingUrl(only.url, 800)
                    if (lanPing.ok) {
                        targetUrl = only.url
                        pcClient.baseUrl = targetUrl
                        quick = lanPing
                    }
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                pcConnected = quick.ok
                pcAuthenticated = !quick.pairRequired || quick.authenticated
                pcHostName = quick.host
                library.setPcConnected(quick.ok, quick.host)
                when {
                    quick.blockedByPc -> {
                        Toast.makeText(this, "This phone is blocked by PC", Toast.LENGTH_LONG).show()
                        showPcConnectUi(discovered)
                    }
                    quick.ok && pcAuthenticated -> showPcBrowserUi(resetToRoot = false)
                    quick.ok -> promptPairingCode(quick.host.ifEmpty { "PC" })
                    else -> {
                        Toast.makeText(
                            this,
                            "PC app is not running — open AnyVideo PC Bridge on your PC",
                            Toast.LENGTH_LONG
                        ).show()
                        showPcConnectUi(discovered)
                    }
                }
            }
        }
    }

    private fun promptPairingCode(host: String) {
        val codeInput = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            hint = "6-digit code"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(codeInput)
        }
        val pairDlg = android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Pair with $host")
            .setMessage("Enter the 6-digit pairing code shown by AnyVideo PC Bridge on $host:")
            .setView(box)
            .setPositiveButton("Pair", null)
            .setNegativeButton("Cancel", null)
            .create()
        pairDlg.setOnShowListener {
            pairDlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val entered = codeInput.text.toString().trim()
                if (entered.isEmpty()) {
                    Toast.makeText(this, "Enter the 6-digit code", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                thread {
                    val (ok, msg) = pcClient.pair(entered)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        if (ok) {
                            pcAuthenticated = true
                            pcConnected = true
                            pcHostName = msg
                            library.setPcConnected(true, msg)
                            if (pairDlg.isShowing) pairDlg.dismiss()
                            showPcBrowserUi()
                        } else {
                            Toast.makeText(this, "$msg — try again", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        pairDlg.show()
    }

    private fun showPcConnectUi(preScanned: List<DiscoveredPc> = emptyList()) {
        pcBrowser.visibility = View.GONE
        pcConnect.visibility = View.VISIBLE
        pcConnect.alpha = 1f
        pcConnect.setBottomSpace(if (mini) dp(160) else 0)
        enforceZOrder()
        syncBackCallbacks()
        pcConnect.showAndScan(preScanned)
    }

    // Lists the video tracks that are really inside the file
    private fun showQuality() {
        val choices = player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { group -> (0 until group.length).map { group to it } }
        if (choices.isEmpty()) return
        val names = choices.map { (group, i) ->
            val f = group.getTrackFormat(i)
            "${f.width}×${f.height}" + if (group.isTrackSelected(i)) "  (playing)" else ""
        }.toMutableList()
        if (names.size == 1) names[0] = names[0] + " - the only quality in this file"
        android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Quality")
            .setItems(names.toTypedArray()) { _, which ->
                val (group, i) = choices[which]
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    .build()
            }
            .setOnDismissListener { goFullscreen() }
            .show()
    }

    private fun openPicker() = picker.launch(arrayOf("video/*", "audio/*", "application/octet-stream"))

    private fun play(uri: Uri) = play(uri, remoteName = null, remoteSize = -1L)

    private fun play(uri: Uri, remoteName: String?, remoteSize: Long) {
        current = uri
        val isRemote = uri.scheme == "http" || uri.scheme == "https"
        if (!isRemote) lastBrowserWasPc = false
        manualOrientation = null
        fitMode = FitMode.FIT
        pinchScale = 1f
        applyFitMode(false)
        av1WarnedUri = null
        dolbyWarnedUri = null
        resetBrightnessToSystem()
        audioOnly = false
        showVideo(true)
        mini = false
        fillScreen()
        pcBrowser.visibility = View.GONE
        pcBrowser.alpha = 1f
        pcBrowser.setBottomSpace(0)
        pcConnect.visibility = View.GONE
        pcConnect.alpha = 1f
        pcConnect.setBottomSpace(0)
        pcBack.isEnabled = false
        stopPcPoll()
        if (current != null) view.visibility = View.VISIBLE
        updateKeepScreenOn()
        view.useController = true
        enforceZOrder()
        PlaybackService.attach(this, player)
        backToLibrary.isEnabled = true
        updateKeepScreenOn()
        quality.text = "--"
        streamDetectedHdr = null
        streamHdrInfo = null
        configuredCodecHdr = null
        hdrTimingPending = false
        hdrAvailable = false
        hdrModeEnabled = true
        setScreenLock(false)
        setSpeed(1f, showNotice = false)
        applyWindowHdr(false)
        hdrBtn.text = "SDR"
        stylePill(hdrBtn, false)
        hdrBtn.alpha = 0.4f
        stats.bitstreamHdr = null
        stats.windowHdrMode = false
        val displayTitle = remoteName ?: nameOf(uri)
        titleText.text = displayTitle
        orientationAppliedForTracks = false
        isAudioOnlyItem = isLikelyAudioUri(uri, remoteName)
        audioCardMeta.text = "♫  Audio"
        updateAudioOnlyUi()
        syncHdrDisplayState()
        val srcLabel = when {
            isRemote && uri.host == "127.0.0.1" -> "PC USB Bridge (${pcHostName.ifEmpty { "USB" }})"
            isRemote -> "PC Network (${uri.host ?: "HTTP"})"
            else -> "Local file"
        }
        stats.setFile(uri, knownSize = remoteSize, source = srcLabel)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .build()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        player.stop()
        if (isRemote) {
            thread {
                val analysis = analyzeRemoteMkvSeek(uri.toString())
                runOnUiThread {
                    if (current != uri || isDestroyed) return@runOnUiThread
                    Log.i(TAG, "remote seek analysis patches=${analysis.patches.size} hasCues=${analysis.hasCues}")
                    val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                        .setConnectTimeoutMs(8_000)
                        .setReadTimeoutMs(30_000)
                        .setAllowCrossProtocolRedirects(true)
                    val factory: DataSource.Factory = DataSource.Factory {
                        val isUsbLoopback = uri.host == "127.0.0.1"
                        val chunked = ChunkedHttpDataSource(
                            httpFactory.createDataSource(),
                            initialChunkBytes = if (isUsbLoopback) 256L * 1024L else 512L * 1024L,
                            streamChunkBytes = if (isUsbLoopback) 2L * 1024L * 1024L else 16L * 1024L * 1024L
                        )
                        if (analysis.patches.isNotEmpty()) PatchedDataSource(chunked, analysis.patches) else chunked
                    }
                    val extractors = DefaultExtractorsFactory()
                        .setMatroskaExtractorFlags(0)
                        .setConstantBitrateSeekingEnabled(!analysis.hasCues)
                    val mediaSource = ProgressiveMediaSource.Factory(factory, extractors).createMediaSource(
                        MediaItem.Builder().setUri(uri)
                            .setMediaMetadata(MediaMetadata.Builder().setTitle(displayTitle).build())
                            .build()
                    )
                    lastMediaSource = mediaSource
                    player.setMediaSource(mediaSource)
                    player.prepare()
                    player.play()
                    topBar.animate().cancel()
                    topBar.alpha = 1f
                    topBar.visibility = View.VISIBLE
                    topBar.bringToFront()
                    view.showController()
                }
            }
            return
        }
        thread {
            val analysis = analyzeMkvSeek(applicationContext, uri)
            runOnUiThread {
                if (current != uri || isDestroyed) return@runOnUiThread
                val useDirect = analysis.directFile != null
                val cbrFallback = !analysis.hasCues
                Log.i(
                    TAG,
                    "seek analysis direct=$useDirect patches=${analysis.patches.size} hasCues=${analysis.hasCues} cbrFallback=$cbrFallback"
                )
                val targetUri = if (useDirect) Uri.fromFile(analysis.directFile!!) else uri
                stats.sourceLabel = if (useDirect) "Local file (direct FileDataSource)" else "Local file (SAF content://)"
                val baseFactory: DataSource.Factory = if (useDirect) {
                    FileDataSource.Factory()
                } else {
                    DefaultDataSource.Factory(this)
                }
                val factory: DataSource.Factory = if (analysis.patches.isNotEmpty()) {
                    DataSource.Factory { PatchedDataSource(baseFactory.createDataSource(), analysis.patches) }
                } else {
                    baseFactory
                }
                // Media3 MatroskaExtractor uses Cues by default when flags=0 (never set FLAG_DISABLE_SEEK_FOR_CUES).
                // Only enable CBR seeking fallback on unindexed non-MKV streams.
                val extractors = DefaultExtractorsFactory()
                    .setMatroskaExtractorFlags(0)
                    .setConstantBitrateSeekingEnabled(cbrFallback)
                val mediaSource = ProgressiveMediaSource.Factory(factory, extractors).createMediaSource(
                    MediaItem.Builder().setUri(targetUri)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(titleText.text).build())
                        .build()
                )
                lastMediaSource = mediaSource
                player.setMediaSource(mediaSource)
                player.prepare()
                player.play()
                topBar.animate().cancel()
                topBar.alpha = 1f
                topBar.visibility = View.VISIBLE
                topBar.bringToFront()
                view.showController()
            }
        }
    }

    private fun nameOf(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) {
        null
    } ?: uri.getQueryParameter("path")?.substringAfterLast('\\')?.substringAfterLast('/')
        ?: uri.lastPathSegment ?: "Video"

    private fun goFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(24).toFloat()
    }

    private fun stylePill(tv: TextView, active: Boolean) {
        tv.background = GradientDrawable().apply {
            setColor(if (active) 0x33FFB300 else 0x88141720.toInt())
            setStroke(dp(1), if (active) 0x88FFB300.toInt() else 0x38FFFFFF)
            cornerRadius = dp(24).toFloat()
        }
        tv.setTextColor(if (active) ACCENT else Color.WHITE)
    }

    private fun pill(value: String, action: () -> Unit) = label(value, 14f).apply {
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(9), dp(18), dp(9))
        stylePill(this, false)
        setOnClickListener { action() }
    }

    private fun gap() = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        (current != null && !mini && view.dispatchMediaKeyEvent(event)) || super.dispatchKeyEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goFullscreen()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let(::play)
    }

    override fun onStop() {
        super.onStop()
        statsPanel.removeCallbacks(updateStats)
        miniProgress.removeCallbacks(tickMiniProgress)
        stopPcPoll()
        // Audio keeps playing; skip video decoding while nothing is visible
        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        if (!isChangingConfigurations && (!isInPictureInPictureMode || !screenOn)) {
            showVideo(false)
            applyWindowHdr(false)
        }
    }

    override fun onDestroy() {
        statsPanel.removeCallbacks(updateStats)
        miniProgress.removeCallbacks(tickMiniProgress)
        stopPcPoll()
        try {
            contentResolver.unregisterContentObserver(settingsObserver)
        } catch (_: Exception) {
        }
        unregisterReceiver(pipReceiver)
        booster?.release()
        if (PlaybackService.player === player) {
            PlaybackService.shutdown()
            stopService(Intent(this, PlaybackService::class.java))
        }
        player.release()
        super.onDestroy()
    }
}
