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
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.example.nordplayer.render.ActiveRenderMode
import com.example.nordplayer.render.MadvrSettings
import com.example.nordplayer.render.OutputMode
import com.example.nordplayer.render.ShaderPath
import com.example.nordplayer.render.VideoSettingsSheet
import com.example.nordplayer.render.VideoSurfaceController
import java.nio.ByteBuffer
import java.util.ArrayList
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "AnyVideo"
private const val PIP_ACTION = "com.example.nordplayer.PIP"
private val ACCENT = Color.rgb(206, 126, 255)
private val PILL_BG = 0xAA000000.toInt()
private val PILL_RIM = 0x28FFFFFF

@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var audio: AudioManager
    private lateinit var topBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var specText: TextView
    private lateinit var hud: TextView
    private lateinit var library: LibraryView
    private lateinit var pcClient: PcBridgeClient
    private lateinit var pcBrowser: PcBrowserView
    private lateinit var pcConnect: PcConnectView
    private var pcConnected = false
    private var pcAuthenticated = true
    private var pcHostName = ""
    private var pcPollRunning = false
    private var pcPollConsecutiveFailures = 0
    @Volatile private var playRequestGen = 0L
    private lateinit var braveRotate: BraveRotateButton
    private var orientationListener: OrientationEventListener? = null
    private var lastSensorZone = 0
    private var pendingSensorZone = 0
    private var pendingSensorSinceMs = 0L
    private var suppressSensorUntilMs = 0L

    private fun currentPcStreamBaseUrl(): String? {
        val u = current ?: return null
        val scheme = u.scheme ?: return null
        if (scheme != "http" && scheme != "https") return null
        val auth = u.authority ?: return null
        return "$scheme://$auth"
    }

    private fun isCurrentMediaFromPc(urlFilter: String = ""): Boolean {
        val streamBase = currentPcStreamBaseUrl() ?: return false
        val cleanFilter = urlFilter.trim().trimEnd('/')
        if (cleanFilter.isEmpty()) return true
        return streamBase.equals(cleanFilter, ignoreCase = true) ||
            cleanFilter.equals(pcClient.baseUrl.trimEnd('/'), ignoreCase = true)
    }

    private fun hasActivePcState(): Boolean =
        pcConnected || currentPcStreamBaseUrl() != null || pcClient.savedConnectedPcs().isNotEmpty()

    private val pcPollTask = object : Runnable {
        override fun run() {
            if (!pcPollRunning) return
            if (!hasActivePcState()) {
                pcPollRunning = false
                pcPollConsecutiveFailures = 0
                return
            }
            val streamUrl = currentPcStreamBaseUrl()
            val targetUrl = streamUrl ?: pcClient.baseUrl
            val timeoutMs = if (targetUrl.startsWith("https://")) 3500 else 1000
            val savedExtras = pcClient.savedConnectedPcs()
                .map { it.url.trim().trimEnd('/') }
                .filter { !it.equals(targetUrl.trimEnd('/'), ignoreCase = true) }
            thread {
                var res = pcClient.pingUrl(targetUrl, timeoutMs)
                if (!res.ok && !res.blockedByPc && !res.disconnectedByPc && streamUrl == null) {
                    pcClient.failoverSessionUrl(targetUrl)?.let { recovered ->
                        res = recovered
                    }
                }
                for (extraUrl in savedExtras) {
                    val eTimeout = if (extraUrl.startsWith("https://")) 3500 else 900
                    val eRes = pcClient.pingUrl(extraUrl, eTimeout)
                    if (eRes.blockedByPc || eRes.disconnectedByPc || (eRes.ok && eRes.pairRequired && !eRes.authenticated)) {
                        pcClient.clearSessionToken(extraUrl)
                        pcClient.forgetConnectedPc(extraUrl)
                    }
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    val explicitlyEnded = res.blockedByPc ||
                        res.disconnectedByPc ||
                        (res.ok && res.pairRequired && !res.authenticated &&
                            (pcConnected || streamUrl != null || pcClient.isPcAlreadyConnected(url = targetUrl)))
                    if (explicitlyEnded) {
                        pcPollConsecutiveFailures = 0
                        pcClient.clearSessionToken(targetUrl)
                        pcClient.forgetConnectedPc(targetUrl)
                        val reason = when {
                            res.blockedByPc -> "This phone is blocked by PC"
                            else -> "Disconnected by PC"
                        }
                        stopPlaybackOnPcDisconnect(
                            targetUrl,
                            reason,
                            stayInConnectUi = (pcConnect.visibility == View.VISIBLE)
                        )
                    } else if (!res.ok && isCurrentMediaFromPc(targetUrl)) {
                        pcPollConsecutiveFailures++
                        if (pcPollConsecutiveFailures >= 2) {
                            pcPollConsecutiveFailures = 0
                            pcClient.clearSessionToken(targetUrl)
                            pcClient.forgetConnectedPc(targetUrl)
                            stopPlaybackOnPcDisconnect(
                                targetUrl,
                                "PC Bridge disconnected",
                                stayInConnectUi = (pcConnect.visibility == View.VISIBLE)
                            )
                        }
                    } else if (res.ok) {
                        pcPollConsecutiveFailures = 0
                        pcConnected = true
                        pcAuthenticated = !res.pairRequired || res.authenticated
                        pcHostName = res.host
                        library.setPcConnected(pcAuthenticated, res.host)
                    }
                }
            }
            root.postDelayed(this, if (streamUrl != null) 2000L else 3000L)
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
    private val askCameraPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (::pcConnect.isInitialized) {
                pcConnect.onCameraPermissionResult(granted)
            }
        }
    private val pcBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (pcConnect.visibility == View.VISIBLE) {
                pcConnect.stopCameraScanner()
                pcConnect.visibility = View.GONE
                requestedOrientation = defaultUiOrientation()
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
    private var uiManualOrientation: Int? = null
    private var trueBlackOled = true
    private var lastMediaSource: MediaSource? = null
    private var lastSelfBrightnessWriteMs = 0L
    private var brightnessRangeLogged = false
    private fun isSystemAutoRotateOn(): Boolean =
        Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1

    private fun defaultUiOrientation(): Int = uiManualOrientation ?: if (isSystemAutoRotateOn()) {
        ActivityInfo.SCREEN_ORIENTATION_FULL_USER
    } else {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun showGlobalVideoSettingsDialog() {
        VideoSettingsSheet.show(this) { updated ->
            madvrSettings = updated
            if (::videoController.isInitialized) {
                videoController.updateSettings(updated)
            }
            if (::stats.isInitialized) {
                stats.shaderPresetLabel = updated.qualityPreset.label
                stats.shaderLookLabel = updated.toneMapLook.label
                stats.shaderBitDepthLabel = updated.bitDepthMode.label
                stats.shaderTargetNits = updated.targetPeakNits
            }
            when (updated.outputMode) {
                OutputMode.NATIVE_HDR -> hdrModeEnabled = true
                OutputMode.CUSTOM_SDR -> hdrModeEnabled = false
                OutputMode.AUTO -> hdrModeEnabled = true
            }
            syncHdrDisplayState()
        }
    }

    private fun sheetBgColor(): Int = if (trueBlackOled) Color.BLACK else 0xF514121C.toInt()

    private fun applyTrueBlackTheme(on: Boolean) {
        trueBlackOled = on
        uiPrefs.edit().putBoolean("true_black_oled", on).apply()
        if (::root.isInitialized) root.setBackgroundColor(if (on) Color.BLACK else 0xFF0E0C14.toInt())
        if (::library.isInitialized) library.applyTheme(on)
        if (::pcBrowser.isInitialized) pcBrowser.applyTheme(on)
        if (::pcConnect.isInitialized) pcConnect.applyTheme(on)
        if (::statsTabMedia.isInitialized) styleStatsTabs()
    }

    private val settingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val key = uri?.lastPathSegment ?: ""
            when (key) {
                Settings.System.ACCELEROMETER_ROTATION -> {
                    manualOrientation = null
                    uiManualOrientation = null
                    if (::braveRotate.isInitialized) braveRotate.hide()
                    requestedOrientation = if (::pcConnect.isInitialized && pcConnect.visibility == View.VISIBLE) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else if (isSystemAutoRotateOn()) {
                        ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                    } else if (current == null || mini || isAudioOnlyItem) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else {
                        autoOrientationForCurrentMedia()
                    }
                    Log.i(TAG, "system auto-rotate changed -> resynced orientation")
                }
                Settings.System.USER_ROTATION -> {
                    if (current == null || mini || isAudioOnlyItem) {
                        manualOrientation = null
                        requestedOrientation = defaultUiOrientation()
                        Log.i(TAG, "system user_rotation changed outside video -> resynced UI orientation")
                    }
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
    private var orientationAppliedForVideo = false
    private var videoIsPortrait = false
    private var currentPlaylist: List<PlaylistEntry> = emptyList()
    private var currentPlaylistIndex = -1
    private var userQueue: MutableList<PlaylistEntry> = mutableListOf()
    private var userQueueIndex = -1
    private lateinit var videoContainer: FrameLayout
    private lateinit var videoController: VideoSurfaceController
    private var madvrSettings: MadvrSettings = MadvrSettings()
    private var audioRampAnimator: ValueAnimator? = null
    private var lastSeekTargetMs: Long = -1L
    private var shouldRampOnFirstFrame = false
    private lateinit var centerPrevBtn: ImageButton
    private lateinit var centerPlayBtn: ImageButton
    private lateinit var centerNextBtn: ImageButton
    private lateinit var timeBarRow: LinearLayout
    private lateinit var timeStartText: TextView
    private lateinit var timeEndText: TextView
    private var leftRemaining = false
    private var rightRemaining = false
    private var scrubbingPosMs: Long? = null
    private val tickTimeRow = object : Runnable {
        override fun run() {
            if (timeBarRow.visibility != View.VISIBLE || current == null || mini) return
            refreshTimestamps()
            timeBarRow.postDelayed(this, 450)
        }
    }
    private lateinit var topPillsRow: LinearLayout
    private lateinit var topMoreBtn: ImageButton
    private lateinit var lyricsBtn: TextView
    private lateinit var lyricBar: TextView
    private lateinit var audioCard: LinearLayout
    private lateinit var audioCardTitle: TextView
    private lateinit var audioCardMeta: TextView
    private var currentLyrics: List<LyricLine> = emptyList()
    private var autoLyricsEnabled = true
    private var showLiveLyricBar = true
    private var baseMediaSource: MediaSource? = null
    private var subtitleDataFactory: DataSource.Factory? = null
    private val attachedSubtitles = mutableListOf<MediaItem.SubtitleConfiguration>()
    private val tickLyrics = object : Runnable {
        override fun run() {
            if (current == null || !isAudioOnlyItem || mini || !showLiveLyricBar || currentLyrics.isEmpty()) {
                if (::lyricBar.isInitialized) lyricBar.visibility = View.GONE
                return
            }
            refreshActiveLyricLine()
            lyricBar.postDelayed(this, 300)
        }
    }
    private var miniWidth = 0
    private var miniX = 1f
    private var miniY = 1f
    private val smoothEase = PathInterpolator(0.2f, 0f, 0f, 1f)
    private lateinit var root: FrameLayout
    private lateinit var quality: TextView
    private lateinit var lockBtn: ImageButton
    private lateinit var leftSeekHud: TextView
    private lateinit var rightSeekHud: TextView
    private val hideSeekHuds = Runnable {
        leftSeekHud.visibility = View.GONE
        rightSeekHud.visibility = View.GONE
        lastSeekSide = 0
        accumulatedSeekSec = 0
    }
    private val uiPrefs by lazy { getSharedPreferences("player_ui", Context.MODE_PRIVATE) }
    private var seekStepSec = 10
    private var subScale = 1.0f
    private var subStyleIdx = 0
    private var lastSeekSide = 0
    private var lastSeekTapMs = 0L
    private var accumulatedSeekSec = 0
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
    private enum class FitMode { FIT, CROP, STRETCH, ORIGINAL }
    private var fitMode = FitMode.FIT
    private var pinchScale = 1f
    private var aspectOverride: Float? = null
    private var screenLocked = false
    private var playbackSpeed = 1f
    private lateinit var fitBtn: TextView
    private lateinit var fitIconBtn: ImageButton
    private lateinit var speedBtn: TextView
    private lateinit var unlockChip: LinearLayout
    private val hideUnlockChip = Runnable { unlockChip.visibility = View.GONE }
    private var hdrAvailable = false
    private var hdrModeEnabled = true
    private var configuredCodecHdr: Boolean? = null
    @Volatile private var hdrMediaGen = 0L
    @Volatile private var decoderOutputStillHdr = false
    private var lastAppliedWindowHdr: Boolean? = null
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
    private val hasDolbyVisionDecoder by lazy { hasAnyDecoder(MimeTypes.VIDEO_DOLBY_VISION) }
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

        override fun onOutputFormatChanged(
            format: androidx.media3.common.Format,
            outputMediaFormat: MediaFormat?
        ) {
            super.onOutputFormatChanged(format, outputMediaFormat)
            val ctInt = if (outputMediaFormat?.containsKey(MediaFormat.KEY_COLOR_TRANSFER) == true)
                outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val csInt = if (outputMediaFormat?.containsKey(MediaFormat.KEY_COLOR_STANDARD) == true)
                outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
            val crInt = if (outputMediaFormat?.containsKey(MediaFormat.KEY_COLOR_RANGE) == true)
                outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
            Log.i(
                TAG,
                "codec outputFormat transfer=$ctInt standard=$csInt range=$crInt configuredHdr=$configuredCodecHdr"
            )
            val gen = hdrMediaGen
            val codecOutputIsHdr = ctInt == MediaFormat.COLOR_TRANSFER_ST2084 ||
                ctInt == MediaFormat.COLOR_TRANSFER_HLG
            val needFallback = (configuredCodecHdr == false) && hdrAvailable && codecOutputIsHdr
            if (needFallback != decoderOutputStillHdr) {
                decoderOutputStillHdr = needFallback
                runOnUiThread {
                    if (!isDestroyed && hdrMediaGen == gen) {
                        syncHdrDisplayState()
                    }
                }
            }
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
    private var audioSessionId = 0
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
            // Read back the tiny 16-byte SSBO ONLY once per second AND ONLY while Stats OSD is open
            if (::videoController.isInitialized && videoController.activeMode == ActiveRenderMode.MODE_B_CUSTOM_SHADER) {
                videoController.pollStatsPeakNitsAsync { nits ->
                    stats.shaderLivePeakNits = nits
                }
            } else {
                stats.shaderLivePeakNits = 0f
            }
            statsText.text = stats.text(titleText.text, statsTab)
            statsPanel.postDelayed(this, 1000)
        }
    }

    private val picker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let(::play)
        }
    private val subtitlePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) attachExternalSubtitle(uri)
        }
    private val hideHud = Runnable { hud.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        madvrSettings = MadvrSettings.load(this)
        hdrModeEnabled = madvrSettings.outputMode != OutputMode.CUSTOM_SDR
        seekStepSec = uiPrefs.getInt("seek_step_sec", 10).let { if (it in 5..60 && it % 5 == 0) it else 10 }
        subScale = uiPrefs.getFloat("sub_scale", 1.0f).coerceIn(0.75f, 1.6f)
        subStyleIdx = uiPrefs.getInt("sub_style", 0).coerceIn(0, 2)
        autoLyricsEnabled = uiPrefs.getBoolean("auto_lyrics", true)
        showLiveLyricBar = uiPrefs.getBoolean("show_lyric_bar", true)
        trueBlackOled = true
        uiPrefs.edit().putBoolean("true_black_oled", true).apply()
        applyWindowHdr(false)
        registerSystemSyncObservers()
        audio = getSystemService(AudioManager::class.java)

        // Phone decoders first, FFmpeg for what they can't handle (DTS, TrueHD...).
        // Wrap MediaCodecAdapter.Factory so SDR mode requests real hardware PQ/HLG -> SDR tone-mapping.
        val baseCodecFactory = DefaultMediaCodecAdapterFactory(this)
        val hdrAwareCodecFactory = MediaCodecAdapter.Factory { config ->
            val isVideo = config.format.sampleMimeType?.startsWith("video/") == true
            if (isVideo) {
                val gen = hdrMediaGen
                val mf = config.mediaFormat
                val cTransfer = config.format.colorInfo?.colorTransfer ?: Format.NO_VALUE
                val explicitSdr = cTransfer == C.COLOR_TRANSFER_SDR || cTransfer == C.COLOR_TRANSFER_GAMMA_2_2
                val isHevc = config.format.sampleMimeType.equals("video/hevc", ignoreCase = true)
                val codecSupportsDv = config.codecInfo.mimeType.equals("video/dolby-vision", ignoreCase = true)
                val isDolbyVision = config.format.sampleMimeType.equals("video/dolby-vision", ignoreCase = true)
                val isDvFallback = isDolbyVision && !codecSupportsDv

                // Scan csd-0/1/2 for HEVC streams without an explicit SDR transfer tag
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
                val scannedInfo = if (csdBuffers.isNotEmpty()) extractHdrInfoFromHevcInitData(csdBuffers) else null
                if (scannedInfo != null && hdrMediaGen == gen) {
                    val changed = streamDetectedHdr != scannedInfo.type ||
                        (scannedInfo.staticInfo != null && streamHdrInfo?.staticInfo == null)
                    streamHdrInfo = scannedInfo
                    if (changed) {
                        Log.i(TAG, "bitstream HDR SEI inspect: ${scannedInfo.summary}")
                        runOnUiThread {
                            if (!isDestroyed && hdrMediaGen == gen) {
                                streamDetectedHdr = scannedInfo.type
                                refreshHdrState()
                            }
                        }
                    }
                }

                // Treat Dolby Vision fallback on HEVC decoder as HDR10 base layer when no native DV codec exists
                if (isDvFallback) {
                    mf.setString(MediaFormat.KEY_MIME, "video/hevc")
                    if (streamDetectedHdr == null && hdrMediaGen == gen) {
                        runOnUiThread {
                            if (!isDestroyed && hdrMediaGen == gen && streamDetectedHdr == null) {
                                streamDetectedHdr = "HDR10"
                                refreshHdrState()
                            }
                        }
                    }
                }

                val hdrInfo = scannedInfo ?: streamHdrInfo
                val detectedNow = streamDetectedHdr ?: hdrInfo?.type ?: if (isDolbyVision && !explicitSdr) "HDR10" else null
                val streamIsHdr = !explicitSdr && (
                    cTransfer == C.COLOR_TRANSFER_ST2084 ||
                        cTransfer == C.COLOR_TRANSFER_HLG ||
                        detectedNow != null ||
                        isDolbyVision
                    )

                // Always supply complete BT.2020 + PQ/HLG + range + CTA-861.3 static SEI metadata in BOTH HDR and SDR modes.
                // Both c2.mtk.* and c2.qti.* need accurate input metadata so SDR tone-mapping does not output flat/washed-out video.
                if (streamIsHdr) {
                    if (!mf.containsKey(MediaFormat.KEY_COLOR_STANDARD) ||
                        mf.getInteger(MediaFormat.KEY_COLOR_STANDARD) <= 0
                    ) {
                        mf.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    }
                    if (!mf.containsKey(MediaFormat.KEY_COLOR_TRANSFER) ||
                        mf.getInteger(MediaFormat.KEY_COLOR_TRANSFER) <= 0
                    ) {
                        mf.setInteger(
                            MediaFormat.KEY_COLOR_TRANSFER,
                            if (detectedNow == "HLG" || cTransfer == C.COLOR_TRANSFER_HLG) {
                                MediaFormat.COLOR_TRANSFER_HLG
                            } else {
                                MediaFormat.COLOR_TRANSFER_ST2084
                            }
                        )
                    }
                    if (!mf.containsKey(MediaFormat.KEY_COLOR_RANGE) ||
                        mf.getInteger(MediaFormat.KEY_COLOR_RANGE) <= 0
                    ) {
                        mf.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    }
                    if (!mf.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                        hdrInfo?.staticInfo?.let { bytes ->
                            mf.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(bytes))
                        }
                    }
                }

                val wantHdr = streamIsHdr && displaySupportsHdr && hdrModeEnabled
                if (hdrMediaGen == gen) {
                    configuredCodecHdr = if (streamIsHdr) wantHdr else false
                    decoderOutputStillHdr = false
                }
                if (Build.VERSION.SDK_INT >= 31 && streamIsHdr) {
                    // ALWAYS keep KEY_COLOR_TRANSFER_REQUEST = 0 so vendor MediaCodec never applies broken SDR tone-mapping
                    mf.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, 0)
                }
                val req = if (Build.VERSION.SDK_INT >= 31 &&
                    mf.containsKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST)
                ) mf.getInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST).toString() else "none"
                Log.i(
                    TAG,
                    "codec configure ${config.codecInfo.name} mime=${config.format.sampleMimeType} " +
                        "streamHdr=$streamIsHdr req=$req colorInfo=${config.format.colorInfo} " +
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
                val vr = HdrVideoRenderer(
                    context,
                    getCodecAdapterFactory(),
                    mediaCodecSelector,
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

        // Extra-deep RAM buffer (400 MB) + 30s back-buffer to absorb Wi-Fi/USB jitter on high-bitrate 4K streams
        val loadControl = DefaultLoadControl.Builder()
            .setTargetBufferBytes(400 * 1024 * 1024)
            .setBufferDurationsMs(
                25_000, // minBufferMs
                90_000, // maxBufferMs
                1_500,  // bufferForPlaybackMs (smooth start cushion)
                2_500   // bufferForPlaybackAfterRebufferMs (prevents stutter after seeks)
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(30_000, true)
            .build()

        player = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        val sessionId = audio.generateAudioSessionId()
        audioSessionId = sessionId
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

        view = layoutInflater.inflate(R.layout.player_view_none, null) as PlayerView
        view.setBackgroundColor(Color.TRANSPARENT)
        view.player = player
        view.visibility = View.GONE
        // Explicitly hide exo_shutter so PlayerView never flashes a black rectangle over fresh SurfaceView
        view.findViewById<View>(androidx.media3.ui.R.id.exo_shutter)?.apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
        }
        // Dedicated video surface container inside exo_content_frame (PlayerView has surface_type="none")
        videoContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        view.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_content_frame)?.addView(
            videoContainer,
            0,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        videoController = VideoSurfaceController(this, videoContainer, player) { mode, path, computeOk ->
            runOnUiThread {
                if (isDestroyed || !::stats.isInitialized) return@runOnUiThread
                stats.renderModeLabel = mode.label
                stats.shaderPathLabel = if (mode == ActiveRenderMode.MODE_B_CUSTOM_SHADER) {
                    "${path.label}${if (computeOk) " + 64-bin" else " (static)"}"
                } else {
                    path.label
                }
                stats.shaderPresetLabel = madvrSettings.qualityPreset.label
                stats.shaderLookLabel = madvrSettings.toneMapLook.label
                stats.shaderBitDepthLabel = madvrSettings.bitDepthMode.label
                stats.shaderTargetNits = madvrSettings.targetPeakNits
            }
        }
        player.setVideoFrameMetadataListener { _, releaseTimeNs, _, _ ->
            videoController.updateFrameTimestamp(releaseTimeNs)
        }
        stats.shaderPresetLabel = madvrSettings.qualityPreset.label
        stats.shaderLookLabel = madvrSettings.toneMapLook.label
        stats.shaderBitDepthLabel = madvrSettings.bitDepthMode.label
        stats.shaderTargetNits = madvrSettings.targetPeakNits
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, miniCornerRadius)
            }
        }
        view.clipToOutline = true
        view.setControllerAnimationEnabled(true)
        view.setControllerShowTimeoutMs(3000)
        view.setShowSubtitleButton(false)
        view.setShowNextButton(false)
        view.setShowPreviousButton(false)
        // Explicitly keep Media3's default timestamps & caption button hidden to prevent duplicates
        view.findViewById<View>(androidx.media3.ui.R.id.exo_position)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_duration)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_extra_controls)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_extra_controls_scroll_view)?.visibility = View.GONE
        // Reparent exo_subtitles out of exo_content_frame into exo_overlay so crop/zoom never clips subtitles
        view.subtitleView?.let { sub ->
            val overlay = view.overlayFrameLayout
            if (overlay != null && sub.parent !== overlay) {
                (sub.parent as? ViewGroup)?.removeView(sub)
                overlay.addView(sub, FrameLayout.LayoutParams(-1, -1))
            }
            sub.setBottomPaddingFraction(0.08f)
        }
        applySubtitleStyle()
        view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
            ?.addOnLayoutChangeListener { cf, l, t, r, b, ol, ot, or_, ob ->
                if (!mini && !isInPictureInPictureMode && current != null &&
                    (r - l != or_ - ol || b - t != ob - ot)
                ) {
                    applyPostLayoutFitTransform(cf)
                }
            }
        // Subtle bottom vignette only so the video viewport stays cleanly unobstructed
        view.findViewById<View>(androidx.media3.ui.R.id.exo_controls_background)?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0, 0, 0x88000000.toInt())
        )
        view.findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)?.apply {
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(8), 0, dp(8), dp(4))
            (layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.height = dp(44)
                layoutParams = lp
            }
        }
        view.findViewById<View>(androidx.media3.ui.R.id.exo_time)?.apply {
            background = null
            setPadding(0, 0, 0, 0)
        }
        view.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.apply {
            setPlayedColor(ACCENT)
            setScrubberColor(ACCENT)
            setBufferedColor(0x55FFFFFF)
            setUnplayedColor(0x33FFFFFF)
            (layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = dp(40)
                lp.leftMargin = dp(6)
                lp.rightMargin = dp(6)
                layoutParams = lp
            }
            addListener(object : androidx.media3.ui.TimeBar.OnScrubListener {
                override fun onScrubStart(timeBar: androidx.media3.ui.TimeBar, position: Long) {
                    player.isScrubbingModeEnabled = true
                    player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    scrubbingPosMs = position
                    refreshTimestamps()
                }
                override fun onScrubMove(timeBar: androidx.media3.ui.TimeBar, position: Long) {
                    scrubbingPosMs = position
                    refreshTimestamps()
                }
                override fun onScrubStop(timeBar: androidx.media3.ui.TimeBar, position: Long, canceled: Boolean) {
                    player.isScrubbingModeEnabled = false
                    scrubbingPosMs = null
                    if (!canceled && kotlin.math.abs(player.currentPosition - position) > 1500L) {
                        player.setSeekParameters(SeekParameters.DEFAULT)
                        player.seekTo(position)
                        rampAudioVolumeIn()
                    } else {
                        player.setSeekParameters(SeekParameters.DEFAULT)
                    }
                    refreshTimestamps()
                }
            })
        }
        addGestures()
        addControlIcons()

        titleText = label("", 15f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 1f, 0xAA000000.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        specText = label("", 11.5f).apply {
            setTextColor(0xCCFFFFFF.toInt())
            setShadowLayer(3f, 0f, 1f, 0xAA000000.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleText)
            addView(specText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
        }
        fitBtn = pill("Fit") { showDisplayDialog() }.apply {
            setOnLongClickListener {
                cycleFitMode()
                true
            }
        }
        hdrBtn = pill("SDR") { toggleHdrMode() }.apply {
            alpha = 0.45f
            setOnLongClickListener {
                showGlobalVideoSettingsDialog()
                true
            }
        }
        lyricsBtn = pill("Lyrics") { showLyricsDialog() }.apply {
            visibility = View.GONE
        }
        speedBtn = pill("1×") { cycleSpeed() }.apply {
            setOnLongClickListener {
                setSpeed(1f, showNotice = true)
                true
            }
        }
        topPillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(fitBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(hdrBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(lyricsBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(speedBtn.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
            addView(pill("Stats") { toggleStats() }.apply { setPadding(dp(10), dp(5), dp(10), dp(5)); textSize = 12f }, gap())
        }
        topMoreBtn = circleIcon(R.drawable.ic_more_vert, "Player controls") { showTopBarOverflowDialog() }
        val topMainRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                circleIcon(R.drawable.ic_chevron_down, "Exit fullscreen") { minimize() },
                LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(8) }
            )
            addView(titleStack, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
            addView(topPillsRow)
            addView(topMoreBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4) })
        }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(24))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xAA000000.toInt(), 0)
            )
            addView(topMainRow, LinearLayout.LayoutParams(-1, -2))
            visibility = View.GONE
        }
        ViewCompat.setOnApplyWindowInsetsListener(topBar) { v, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val isPort = (root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) <
                (root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels)
            val topPad = if (isPort) maxOf(dp(10), cutout.top + dp(4)) else dp(10)
            v.setPadding(dp(10), topPad, dp(10), dp(20))
            insets
        }
        layoutTopBarForOrientation(
            resources.displayMetrics.widthPixels < resources.displayMetrics.heightPixels
        )
        view.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { v ->
                if (current != null && !mini && !screenLocked) {
                    if (v == View.VISIBLE) {
                        val isPort = (root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) <
                            (root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels)
                        layoutTopBarForOrientation(isPort)
                        syncCenterButtons()
                    }
                    setOverlayControlsVisible(v == View.VISIBLE)
                }
            }
        )

        fun timeLabel() = label("00:00", 12.5f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
            fontFeatureSettings = "tnum"
            maxLines = 1
            background = pillBg(0xAA000000.toInt(), 12)
            setPadding(dp(9), dp(3), dp(9), dp(3))
        }
        timeStartText = timeLabel().apply {
            setOnClickListener {
                leftRemaining = !leftRemaining
                refreshTimestamps()
            }
        }
        timeEndText = timeLabel().apply {
            setOnClickListener {
                rightRemaining = !rightRemaining
                refreshTimestamps()
            }
        }
        timeBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            addView(timeStartText, LinearLayout.LayoutParams(-2, -2))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(timeEndText, LinearLayout.LayoutParams(-2, -2))
            alpha = 0f
            visibility = View.GONE
        }

        hud = label("", 17f).apply {
            setPadding(dp(22), dp(10), dp(22), dp(10))
            background = rounded(0xB3000000.toInt())
            visibility = View.GONE
        }
        leftSeekHud = label("", 15f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = pillBg(0xCC000000.toInt(), 22)
            visibility = View.GONE
        }
        rightSeekHud = label("", 15f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = pillBg(0xCC000000.toInt(), 22)
            visibility = View.GONE
        }

        unlockChip = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(9), dp(18), dp(9))
            background = GradientDrawable().apply {
                setColor(0xDD000000.toInt())
                setStroke(dp(1), 0x88CE7EFF.toInt())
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
            this,
            ::playQueue,
            ::openPicker,
            ::openPcBrowser,
            { askAccess.launch(missingMediaPermissions().ifEmpty { mediaPermissionsAll() }) },
            ::showGlobalVideoSettingsDialog,
            onInFolder = { inFolder -> folderBack.isEnabled = inFolder },
            onQueueNext = { entry -> enqueueEntry(entry, next = true) },
            onQueueAdd = { entry -> enqueueEntry(entry, next = false) },
            getQueue = { userQueue.toList() to userQueueIndex },
            onQueueShuffle = { shuffleCurrentQueue() },
            onQueueRemove = { idx -> removeQueueIndex(idx) },
            onQueueMove = { from, to -> moveQueueItem(from, to) },
            onQueueClear = { clearQueueKeepCurrent() },
            onPlayFromQueue = { queue, idx -> playFromUserQueue(queue, idx) }
        )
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
            onPlayRemote = { queue, index ->
                lastBrowserWasPc = true
                pcBrowser.visibility = View.GONE
                syncBackCallbacks()
                playQueue(queue, index)
            },
            onPickUploadFile = { uploadPicker.launch(arrayOf("*/*")) },
            onSwitchPc = { showPcConnectUi() },
            onDisconnectPc = {
                val url = pcClient.baseUrl
                thread { pcClient.disconnect(url) }
                stopPlaybackOnPcDisconnect(url, "Disconnected from PC", stayInConnectUi = false)
            },
            onBlockPc = { host ->
                val url = pcClient.baseUrl
                thread { pcClient.blockPc(url, host) }
                stopPlaybackOnPcDisconnect(url, "Blocked $host", stayInConnectUi = false)
            },
            onAuthRequired = {
                pcAuthenticated = false
                pcClient.clearSessionToken()
                showPcConnectUi()
            },
            onBrowsingFolder = {
                lastBrowserWasPc = true
            },
            onClose = {
                lastBrowserWasPc = false
                pcBrowser.visibility = View.GONE
                syncBackCallbacks()
                library.refresh(hasVideoAccess(), hasAudioAccess())
            },
            onQueueNext = { entry -> enqueueEntry(entry, next = true) },
            onQueueAdd = { entry -> enqueueEntry(entry, next = false) }
        ).apply { visibility = View.GONE }
        ViewCompat.setOnApplyWindowInsetsListener(pcBrowser) { v, insets ->
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left + dp(16), bars.top + dp(12), bars.right + dp(16), maxOf(bars.bottom, ime.bottom))
            insets
        }
        pcConnect = PcConnectView(
            this,
            pcClient,
            onConnected = { host, _ ->
                pcConnect.stopCameraScanner()
                pcConnect.visibility = View.GONE
                pcConnected = true
                pcAuthenticated = true
                pcHostName = host
                library.setPcConnected(true, host)
                showPcBrowserUi(resetToRoot = false, refreshAfterReconnect = true, host = host)
            },
            onClose = {
                pcConnect.stopCameraScanner()
                pcConnect.visibility = View.GONE
                requestedOrientation = defaultUiOrientation()
                syncBackCallbacks()
                library.refresh(hasVideoAccess(), hasAudioAccess())
            },
            onDisconnectedPc = { url, reason ->
                stopPlaybackOnPcDisconnect(url, reason, stayInConnectUi = true)
            },
            onRequestCameraPermission = {
                askCameraPerm.launch(Manifest.permission.CAMERA)
            }
        ).apply { visibility = View.GONE }
        ViewCompat.setOnApplyWindowInsetsListener(pcConnect) { v, insets ->
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left + dp(16), bars.top + dp(12), bars.right + dp(16), maxOf(bars.bottom, ime.bottom))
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

        lyricBar = label("", 14f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(ACCENT)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(16), dp(7), dp(16), dp(7))
            background = pillBg(0xC8000000.toInt(), 16)
            visibility = View.GONE
            setOnClickListener { showLyricsDialog() }
        }

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(view)
        root.addView(audioCard, FrameLayout.LayoutParams(-1, -1))
        root.addView(lyricBar, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).apply {
            leftMargin = dp(18)
            rightMargin = dp(18)
            bottomMargin = dp(104)
        })
        root.addView(statsPanel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(12)
            topMargin = dp(52)
            rightMargin = dp(12)
            bottomMargin = dp(108)
        })
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        // Anchor timestamps strictly inside PlayerView's bottom controller container right above exo_progress
        val progressBar = view.findViewById<View>(androidx.media3.ui.R.id.exo_progress)
        val controllerBottomContainer = progressBar?.parent as? ViewGroup
        if (controllerBottomContainer != null) {
            timeBarRow.alpha = 1f
            timeBarRow.visibility = View.VISIBLE
            controllerBottomContainer.addView(
                timeBarRow,
                FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    bottomMargin = dp(60)
                }
            )
            // Lock timeBarRow frame-for-frame to exo_progress during Media3 slide/fade animations
            progressBar.viewTreeObserver.addOnPreDrawListener {
                if (timeBarRow.translationY != progressBar.translationY) {
                    timeBarRow.translationY = progressBar.translationY
                }
                if (timeBarRow.alpha != progressBar.alpha) {
                    timeBarRow.alpha = progressBar.alpha
                }
                val wantVis = if (current != null && !mini && !screenLocked) progressBar.visibility else View.GONE
                if (timeBarRow.visibility != wantVis) {
                    timeBarRow.visibility = wantVis
                }
                true
            }
            ViewCompat.setOnApplyWindowInsetsListener(timeBarRow) { v, _ ->
                // Align symmetrically with exo_progress left/right margins (6dp) so left timestamp sits flush-left
                v.setPadding(dp(6), 0, dp(6), 0)
                ViewCompat.onApplyWindowInsets(v, WindowInsetsCompat.CONSUMED)
            }
            timeBarRow.setPadding(dp(6), 0, dp(6), 0)
        } else {
            root.addView(timeBarRow, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                bottomMargin = dp(59)
            })
        }
        braveRotate = BraveRotateButton(this) { targetOrientation ->
            if (current != null && !mini && !isAudioOnlyItem) {
                manualOrientation = targetOrientation
                val targetIsPort = targetOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT ||
                    targetOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                layoutTopBarForOrientation(targetIsPort)
            } else {
                uiManualOrientation = targetOrientation
            }
            suppressSensorUntilMs = SystemClock.elapsedRealtime() + 1200L
            requestedOrientation = targetOrientation
        }
        root.addView(braveRotate.view, braveRotate.layoutParams(this, dp(72), dp(14)))
        OledToast.attach(root)
        root.addView(leftSeekHud, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(84)
        })
        root.addView(rightSeekHud, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = dp(84)
        })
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
                setColor(0x88000000.toInt())
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                if (player.isPlaying) player.pause() else player.play()
            }
        }
        val miniCloseBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            contentDescription = "Close mini player"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x88000000.toInt())
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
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
                    layoutTopBarForOrientation(sw < sh)
                    if (statsPanel.visibility == View.VISIBLE) resizeStatsPanel()
                    if (mini && !miniAnimating) placeMini()
                    if (!mini && !isInPictureInPictureMode && current != null) applyFitMode(false)
                    if (current != null) updatePip()
                }
            }
        }
        miniTouch()
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                // Never rotate or suggest rotation while QR scanner is active
                if (::pcConnect.isInitialized && pcConnect.visibility == View.VISIBLE) {
                    braveRotate.hide()
                    return
                }
                val zone = when {
                    orientation in 0..26 || orientation >= 334 -> 1 // portrait
                    orientation in 64..116 -> 3 // reverse-landscape (phone rotated right)
                    orientation in 244..296 -> 2 // landscape (phone rotated left)
                    else -> 0
                }
                if (zone == 0) {
                    pendingSensorZone = 0
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now < suppressSensorUntilMs) {
                    pendingSensorZone = 0
                    lastSensorZone = 0
                    return
                }
                if (zone != pendingSensorZone) {
                    pendingSensorZone = zone
                    pendingSensorSinceMs = now
                    return
                }
                if (now - pendingSensorSinceMs < 420L) return
                val prevZone = lastSensorZone
                lastSensorZone = zone
                if (prevZone == zone) return

                val targetOrientation = when (zone) {
                    3 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    2 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                val curRot = if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: android.view.Surface.ROTATION_0
                else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation
                val currentZone = when (curRot) {
                    android.view.Surface.ROTATION_90 -> 2
                    android.view.Surface.ROTATION_270 -> 3
                    else -> 1
                }

                if (isSystemAutoRotateOn()) {
                    braveRotate.hide()
                    if (current == null || mini || isInPictureInPictureMode || isAudioOnlyItem) {
                        uiManualOrientation = null
                        if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_FULL_USER) {
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                        }
                    } else if (!screenLocked) {
                        manualOrientation = null
                        if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_FULL_USER) {
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                        }
                        layoutTopBarForOrientation(zone == 1)
                    }
                    return
                }

                // System Auto-Rotate is LOCKED: show Brave-style floating rotate button when tilted into a new orientation
                if (isInPictureInPictureMode || screenLocked) {
                    braveRotate.hide()
                    return
                }
                if (zone != currentZone) {
                    val isVideoFs = current != null && !mini && !isAudioOnlyItem
                    val bottomOffset = if (isVideoFs) dp(92) else dp(28)
                    braveRotate.updateBottomMargin(bottomOffset, dp(14))
                    braveRotate.suggest(targetOrientation)
                } else {
                    braveRotate.hide()
                }
            }
        }
        ContextCompat.registerReceiver(
            this, pipReceiver, IntentFilter(PIP_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        setContentView(root)
        resetBrightnessToSystem()
        requestedOrientation = defaultUiOrientation()
        goFullscreen()

        intent?.data?.let(::play)
        val missing = missingMediaPermissions()
        if (missing.isNotEmpty()) askAccess.launch(missing)
        Updates.check(this, quiet = true)
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        if (current != null && !isInPictureInPictureMode) {
            // Guarantee returning to the app never stays stuck in audio-only
            audioOnly = false
            showVideo(!isAudioOnlyItem)
            view.visibility = View.VISIBLE
            enforceZOrder()
        }
        if (current == null || mini) {
            manualOrientation = null
            requestedOrientation = defaultUiOrientation()
            library.refresh(hasVideoAccess(), hasAudioAccess())
        }
        if (mini && miniControls.visibility == View.VISIBLE) {
            miniProgress.removeCallbacks(tickMiniProgress)
            tickMiniProgress.run()
        }
        syncBackCallbacks()
        startPcPollIfNeeded()
        updateKeepScreenOn()
        syncHdrDisplayState()
        if (pcConnect.visibility == View.VISIBLE) {
            pcConnect.resumeCameraIfVisible()
        }
    }

    private fun syncBackCallbacks() {
        val pcOpen = pcBrowser.visibility == View.VISIBLE || pcConnect.visibility == View.VISIBLE
        backToLibrary.isEnabled = current != null && !mini
        pcBack.isEnabled = pcOpen && !(current != null && !mini)
        miniBack.isEnabled = current != null && mini && !pcOpen
    }

    override fun onPause() {
        orientationListener?.disable()
        if (::braveRotate.isInitialized) braveRotate.hide()
        if (::videoController.isInitialized) videoController.enforceHeadroom(false)
        if (::pcConnect.isInitialized) pcConnect.stopCameraScanner()
        if (!(isCurrentMediaFromPc() && player.isPlaying)) {
            stopPcPoll()
        }
        miniProgress.removeCallbacks(tickMiniProgress)
        resetBrightnessToSystem()
        super.onPause()
    }

    private fun startPcPollIfNeeded() {
        if (!hasActivePcState() && current != null && !mini) return
        if (!hasActivePcState()) return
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
            timeBarRow.bringToFront()
            leftSeekHud.bringToFront()
            rightSeekHud.bringToFront()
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
        if (::fitIconBtn.isInitialized) fitIconBtn.visibility = if (isAudioOnlyItem) View.GONE else View.VISIBLE
        hdrBtn.visibility = if (isAudioOnlyItem) View.GONE else View.VISIBLE
        if (::lyricsBtn.isInitialized) lyricsBtn.visibility = if (isAudioOnlyItem) View.VISIBLE else View.GONE
        if (!isAudioOnlyItem && ::lyricBar.isInitialized) {
            lyricBar.removeCallbacks(tickLyrics)
            lyricBar.visibility = View.GONE
        } else if (isAudioOnlyItem) {
            startLyricsTickerIfReady()
        }
        if (isAudioOnlyItem) {
            if (::lockBtn.isInitialized) lockBtn.visibility = View.GONE
            if (quality.text == "--") quality.text = "AUDIO"
        } else {
            if (::lockBtn.isInitialized) lockBtn.visibility = View.VISIBLE
        }
        syncHdrDisplayState()
    }

    private fun autoOrientationForCurrentMedia(): Int = when {
        isAudioOnlyItem -> defaultUiOrientation()
        videoIsPortrait -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun showLibrary() {
        if (::braveRotate.isInitialized) braveRotate.hide()
        hdrMediaGen++
        decoderOutputStillHdr = false
        current = null
        lastMediaSource = null
        baseMediaSource = null
        subtitleDataFactory = null
        attachedSubtitles.clear()
        currentLyrics = emptyList()
        if (::lyricBar.isInitialized) {
            lyricBar.removeCallbacks(tickLyrics)
            lyricBar.visibility = View.GONE
        }
        streamDetectedHdr = null
        streamHdrInfo = null
        configuredCodecHdr = null
        hdrTimingPending = false
        hdrAvailable = false
        if (::videoController.isInitialized) videoController.enforceHeadroom(false)
        manualOrientation = null
        uiManualOrientation = null
        orientationAppliedForTracks = false
        orientationAppliedForVideo = false
        videoIsPortrait = false
        isAudioOnlyItem = false
        mini = false
        miniAnimating = false
        wasMiniBeforePip = false
        audioOnly = false
        setScreenLock(false)
        setSpeed(1f, showNotice = false)
        applyWindowHdr(false)
        resetBrightnessToSystem()
        view.animate().cancel()
        miniControls.animate().cancel()
        library.animate().cancel()
        library.alpha = 1f
        fitMode = FitMode.FIT
        pinchScale = 1f
        aspectOverride = null
        applyFitMode(false)
        miniProgress.removeCallbacks(tickMiniProgress)
        fillScreen()
        view.useController = true
        view.hideController()
        view.visibility = View.GONE
        updatePip()
        backToLibrary.isEnabled = false
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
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
        setOverlayControlsVisible(false, animate = false)
        leftSeekHud.visibility = View.GONE
        rightSeekHud.visibility = View.GONE
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.GONE
        audioCard.visibility = View.GONE
        if (::lyricBar.isInitialized) {
            lyricBar.removeCallbacks(tickLyrics)
            lyricBar.visibility = View.GONE
        }
        library.visibility = View.VISIBLE
        if (lastBrowserWasPc && (!pcConnected || pcBrowser.isDisconnected())) {
            lastBrowserWasPc = false
        }
        if (lastBrowserWasPc) {
            pcBrowser.visibility = View.VISIBLE
            pcBrowser.setBottomSpace(0)
        } else {
            pcBrowser.visibility = View.GONE
            pcBrowser.setBottomSpace(0)
        }
        pcConnect.visibility = View.GONE
        enforceZOrder()
        syncBackCallbacks()
        requestedOrientation = defaultUiOrientation()
        updateKeepScreenOn()
        startPcPollIfNeeded()
        if (!lastBrowserWasPc) library.refresh(hasVideoAccess(), hasAudioAccess())
    }

    private fun watchPlayer() {
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (::videoController.isInitialized) {
                    videoController.resetDynamicHistory()
                }
                if (shouldRampOnFirstFrame) {
                    shouldRampOnFirstFrame = false
                    rampAudioVolumeIn()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (::videoController.isInitialized &&
                    (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)
                ) {
                    videoController.resetDynamicHistory()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (::videoController.isInitialized) {
                    videoController.resetDynamicHistory()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (::videoController.isInitialized) {
                    videoController.updateVideoSize(videoSize.width, videoSize.height)
                }
                stats.displayWidth = videoSize.width
                stats.displayHeight = videoSize.height
                stats.pixelAspectRatio = videoSize.pixelWidthHeightRatio
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val rot = player.videoFormat?.rotationDegrees ?: 0
                    val portrait = if (videoSize.width == videoSize.height) false
                    else videoSize.height > videoSize.width || (rot % 180 != 0 && videoSize.width > videoSize.height)
                    val ar = if (rot % 180 != 0 && videoSize.width > videoSize.height) {
                        videoSize.height.toFloat() / (videoSize.width * videoSize.pixelWidthHeightRatio)
                    } else {
                        (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
                    }
                    miniAspect = ar.coerceIn(0.56f, 2.35f)
                    if (mini && !miniAnimating) placeMini()
                    if (!isAudioOnlyItem && manualOrientation == null && !mini && !isInPictureInPictureMode &&
                        (!orientationAppliedForVideo || portrait != videoIsPortrait)
                    ) {
                        orientationAppliedForVideo = true
                        videoIsPortrait = portrait
                        layoutTopBarForOrientation(portrait)
                        suppressSensorUntilMs = SystemClock.elapsedRealtime() + 900L
                        requestedOrientation = if (portrait) {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                        Log.i(TAG, "auto orientation ${if (portrait) "PORTRAIT" else "LANDSCAPE"} for ${videoSize.width}x${videoSize.height} rot=$rot")
                    } else {
                        videoIsPortrait = portrait
                    }
                    if (!mini && !isInPictureInPictureMode) applyFitMode(false)
                }
                refreshQualityBadge(videoSize.width, videoSize.height)
                updatePip()
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                // Skip stale/empty track callbacks before media preparation completes
                if (current == null || player.playbackState == Player.STATE_IDLE) return
                if (tracks.groups.isNotEmpty()) {
                    val hasVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
                    val hasAudio = tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
                    val detectedAudioOnly = !hasVideo && hasAudio
                    if (detectedAudioOnly && (!orientationAppliedForTracks || !isAudioOnlyItem)) {
                        orientationAppliedForTracks = true
                        isAudioOnlyItem = true
                        updateAudioOnlyUi()
                        enforceZOrder()
                        updateKeepScreenOn()
                        updatePip()
                        if (manualOrientation == null && !mini && !isInPictureInPictureMode && isSystemAutoRotateOn()) {
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                        }
                    } else if (!detectedAudioOnly && isAudioOnlyItem && hasVideo) {
                        isAudioOnlyItem = false
                        updateAudioOnlyUi()
                        enforceZOrder()
                        updateKeepScreenOn()
                        updatePip()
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
                syncCenterButtons()
                updateKeepScreenOn()
                updatePip()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "error ${error.errorCodeName}", error)
                val uri = current
                val isRemote = uri?.scheme == "http" || uri?.scheme == "https"
                val isNetworkError = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                if (isRemote && isNetworkError) {
                    pcConnected = false
                    pcAuthenticated = false
                    library.setPcConnected(false, "")
                    OledToast.show(
                        this@MainActivity,
                        "PC Bridge disconnected",
                        OledToast.LENGTH_LONG
                    )
                    return
                }
                OledToast.show(
                    this@MainActivity,
                    "Can't play: ${error.errorCodeName}",
                    OledToast.LENGTH_LONG
                )
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    if (::videoController.isInitialized) videoController.resetDynamicHistory()
                    val vf = player.videoFormat
                    if (vf != null && vf.width > 0 && vf.height > 0) {
                        refreshQualityBadge(vf.width, vf.height)
                        check4kAv1Support(vf)
                        applyFitMode(false)
                    }
                    refreshHdrState()
                    syncCenterButtons()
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
                    setOverlayControlsVisible(false)
                    view.hideController()
                } else {
                    setOverlayControlsVisible(true)
                    statsPanel.bringToFront()
                    hud.bringToFront()
                    view.showController()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (screenLocked || !player.isCurrentMediaItemSeekable) return true
                val w = view.width.coerceAtLeast(1)
                val isLeft = e.x < w * 0.5f
                val side = if (isLeft) -1 else 1
                val now = SystemClock.elapsedRealtime()
                if (side == lastSeekSide && now - lastSeekTapMs <= 950L) {
                    accumulatedSeekSec += seekStepSec
                } else {
                    lastSeekSide = side
                    accumulatedSeekSec = seekStepSec
                }
                lastSeekTapMs = now
                val deltaMs = side * seekStepSec * 1000L
                coalescedSeekBy(deltaMs)
                if (isLeft) {
                    rightSeekHud.visibility = View.GONE
                    leftSeekHud.text = "«  -${accumulatedSeekSec}s"
                    leftSeekHud.visibility = View.VISIBLE
                    leftSeekHud.bringToFront()
                } else {
                    leftSeekHud.visibility = View.GONE
                    rightSeekHud.text = "+${accumulatedSeekSec}s  »"
                    rightSeekHud.visibility = View.VISIBLE
                    rightSeekHud.bringToFront()
                }
                root.removeCallbacks(hideSeekHuds)
                root.postDelayed(hideSeekHuds, 850)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (screenLocked || multiTouchActive || scaleDetector.isInProgress || !player.isPlaying) return
                fast = true
                player.setPlaybackSpeed(2f)
                view.hideController()
                setOverlayControlsVisible(false)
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
            if (screenLocked) {
                detector.onTouchEvent(event)
                return@setOnTouchListener true
            }
            if (!mini) scaleDetector.onTouchEvent(event)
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
        view.clipToOutline = true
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
        topBar.visibility = View.GONE
        view.hideController()
    }

    private fun cancelDragToMini() {
        val bg = if (lastBrowserWasPc) pcBrowser else library
        val startScaleX = view.scaleX
        val startScaleY = view.scaleY
        val startTx = view.translationX
        val startTy = view.translationY
        val startRadius = miniCornerRadius
        val startBgAlpha = bg.alpha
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
                bg.alpha = startBgAlpha * (1f - t)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    library.visibility = View.GONE
                    library.alpha = 1f
                    pcBrowser.visibility = View.GONE
                    pcBrowser.alpha = 1f
                    miniCornerRadius = 0f
                    view.clipToOutline = false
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
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
        hud.visibility = View.GONE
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
        miniCornerRadius = dp(12).toFloat()
        view.clipToOutline = true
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
        view.subtitleView?.visibility = View.GONE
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
        aspectOverride = null
        applyFitMode(false)
        av1WarnedUri = null
        dolbyWarnedUri = null
        resetBrightnessToSystem()
        requestedOrientation = defaultUiOrientation()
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
        setPadding(dp(7), dp(7), dp(7), dp(7))
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setOnClickListener { action() }
    }

    private fun circleIcon(res: Int, description: String, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(res)
        contentDescription = description
        background = pillBg(0x66000000, 20)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setOnClickListener { action() }
    }

    private fun addControlIcons() {
        val center = view.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_center_controls)
        if (center != null) {
            val hiddenHolder = FrameLayout(this).apply { visibility = View.GONE }
            while (center.childCount > 0) {
                val child = center.getChildAt(0)
                center.removeViewAt(0)
                hiddenHolder.addView(child)
            }
            view.addView(hiddenHolder, FrameLayout.LayoutParams(0, 0))

            centerPlayBtn = ImageButton(this).apply {
                setImageResource(R.drawable.ic_pause)
                contentDescription = "Play or pause"
                setColorFilter(Color.WHITE)
                val ripple = TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                setBackgroundResource(ripple.resourceId)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
                setOnClickListener {
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                        player.play()
                    }
                    syncCenterButtons()
                }
            }
            center.addView(centerPlayBtn)
        }

        // Replace bottom-left exo_time with Prev / Next buttons cleanly
        val timeBox = view.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_time)
        if (timeBox != null) {
            for (i in 0 until timeBox.childCount) timeBox.getChildAt(i).visibility = View.GONE
            centerPrevBtn = icon(R.drawable.ic_skip_previous, "Previous video") { playAdjacent(-1) }.apply {
                setColorFilter(Color.WHITE)
            }
            centerNextBtn = icon(R.drawable.ic_skip_next, "Next video") { playAdjacent(+1) }.apply {
                setColorFilter(Color.WHITE)
            }
            val navPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg(PILL_BG, 22)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                addView(centerPrevBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
                addView(centerNextBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(2) })
            }
            timeBox.addView(navPill, LinearLayout.LayoutParams(-2, -2))
        }
        syncCenterButtons()

        val ccDefault = view.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)
        ccDefault.visibility = View.GONE
        val bar = ccDefault.parent as ViewGroup
        // Hide Media3's default buttons & overflow so we render a single clean YouTube-style floating pill
        for (i in 0 until bar.childCount) bar.getChildAt(i).visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_extra_controls)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_extra_controls_scroll_view)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_position)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_duration)?.visibility = View.GONE

        lateinit var loopBtn: ImageButton
        loopBtn = icon(R.drawable.ic_loop, "Loop") {
            val on = player.repeatMode != Player.REPEAT_MODE_ONE
            player.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            loopBtn.setColorFilter(if (on) ACCENT else Color.WHITE)
            showHud(if (on) "Loop on" else "Loop off")
        }
        val ccBtn = icon(R.drawable.ic_cc_yt, "Subtitles") { showSubtitlesDialog() }

        quality = TextView(this).apply {
            text = "--"
            textSize = 7.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(0), dp(3), dp(1))
            background = GradientDrawable().apply {
                setColor(Color.rgb(229, 57, 53))
                cornerRadius = dp(3).toFloat()
            }
        }
        val settingsIcon = ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings_yt)
            contentDescription = "Settings"
            val ripple = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
            setBackgroundResource(ripple.resourceId)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setOnClickListener { showSettingsDialog() }
        }
        val settingsWrap = FrameLayout(this).apply {
            addView(settingsIcon, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
            addView(quality, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(2)
                rightMargin = dp(1)
            })
        }

        fitIconBtn = icon(R.drawable.ic_fit_yt, "Display / Zoom") { showDisplayDialog() }.apply {
            setOnLongClickListener {
                cycleFitMode()
                true
            }
        }
        lockBtn = icon(R.drawable.ic_lock, "Lock screen controls") { setScreenLock(true) }
        val exitFsBtn = icon(R.drawable.ic_exit_fullscreen, "Exit fullscreen / Mini player") { minimize() }

        val capsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(PILL_BG, 22)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            addView(loopBtn, LinearLayout.LayoutParams(dp(38), dp(38)))
            addView(ccBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(2) })
            addView(settingsWrap, LinearLayout.LayoutParams(dp(42), dp(38)).apply { marginStart = dp(2) })
            addView(fitIconBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(2) })
            addView(lockBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(2) })
            addView(exitFsBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(2) })
        }
        bar.addView(capsule, LinearLayout.LayoutParams(-2, -2))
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
                    OledToast.show(context, "Audio only. Open AnyVideo to see video", OledToast.LENGTH_SHORT)
                }
                2 -> player.seekBack()
                3 -> if (player.isPlaying) player.pause() else player.play()
                4 -> player.seekForward()
            }
        }
    }

    private fun minimize(animate: Boolean = true) {
        if (current == null || mini) return
        if (::braveRotate.isInitialized) braveRotate.hide()
        setScreenLock(false)
        mini = true
        manualOrientation = null
        uiManualOrientation = null
        requestedOrientation = defaultUiOrientation()
        fitMode = FitMode.FIT
        pinchScale = 1f
        aspectOverride = null
        applyFitMode(false)
        syncHdrDisplayState()
        backToLibrary.isEnabled = false
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
        hud.visibility = View.GONE
        setOverlayControlsVisible(false, animate = false)
        leftSeekHud.visibility = View.GONE
        rightSeekHud.visibility = View.GONE
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.GONE
        audioCard.visibility = View.GONE
        if (::lyricBar.isInitialized) {
            lyricBar.removeCallbacks(tickLyrics)
            lyricBar.visibility = View.GONE
        }
        view.hideController()
        view.useController = false
        if (current != null) view.visibility = View.VISIBLE
        updateKeepScreenOn()
        if (!animate || root.width <= 0 || root.height <= 0) {
            commitMiniState()
            return
        }
        miniAnimating = true
        pcBack.isEnabled = lastBrowserWasPc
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
        view.clipToOutline = false
        view.invalidateOutline()
        view.subtitleView?.visibility = View.VISIBLE
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
        view.translationY = 0f
        view.layoutParams = FrameLayout.LayoutParams(-1, -1)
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
                    if (currentPcStreamBaseUrl() != null) startPcPollIfNeeded() else stopPcPoll()
                    if (current != null) view.visibility = View.VISIBLE
                    updateAudioOnlyUi()
                    updateKeepScreenOn()
                    view.useController = true
                    enforceZOrder()
                    syncBackCallbacks()
                    requestedOrientation = manualOrientation ?: autoOrientationForCurrentMedia()
                    syncHdrDisplayState()
                    updatePip()
                }
            })
            start()
        }
    }

    private fun prepareForPip() {
        if (current == null) return
        if (::braveRotate.isInitialized) braveRotate.hide()
        if (mini) wasMiniBeforePip = true
        setScreenLock(false)
        fitMode = FitMode.FIT
        pinchScale = 1f
        aspectOverride = null
        applyFitMode(false)
        fillScreen()
        mini = false
        miniAnimating = false
        if (current != null) view.visibility = View.VISIBLE
        updateKeepScreenOn()
        view.useController = false
        view.hideController()
        setOverlayControlsVisible(false, animate = false)
        leftSeekHud.visibility = View.GONE
        rightSeekHud.visibility = View.GONE
        statsPanel.removeCallbacks(updateStats)
        statsPanel.visibility = View.GONE
        hud.visibility = View.GONE
        unlockChip.removeCallbacks(hideUnlockChip)
        unlockChip.visibility = View.GONE
        audioCard.visibility = View.GONE
        if (::lyricBar.isInitialized) {
            lyricBar.removeCallbacks(tickLyrics)
            lyricBar.visibility = View.GONE
        }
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
                updateAudioOnlyUi()
                updateKeepScreenOn()
                view.useController = true
                enforceZOrder()
                syncBackCallbacks()
                syncHdrDisplayState()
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
        if (current == null || isAudioOnlyItem) {
            hdrAvailable = false
            stats.bitstreamHdr = null
            syncHdrDisplayState()
            return
        }
        val vf = player.videoFormat
        val cTransfer = vf?.colorInfo?.colorTransfer ?: Format.NO_VALUE
        val isHevc = vf?.sampleMimeType.equals("video/hevc", ignoreCase = true)
        val isDolbyVision = vf?.sampleMimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)
        val explicitSdr = cTransfer == C.COLOR_TRANSFER_SDR || cTransfer == C.COLOR_TRANSFER_GAMMA_2_2
        val detectedHdr = when {
            cTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
            cTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
            explicitSdr -> null
            isHevc -> vf?.initializationData?.let(::detectHdrFromHevcInitData) ?: streamDetectedHdr ?: streamHdrInfo?.type
            isDolbyVision -> streamDetectedHdr ?: "Dolby Vision"
            else -> streamDetectedHdr
        }
        if (detectedHdr != null) {
            streamDetectedHdr = detectedHdr
        } else if (explicitSdr) {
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
     * Unified Mode A / Mode B HDR pipeline:
     * - Mode A (Native HDR): fresh SurfaceView + MediaCodec direct + API 35+ SurfaceView.setDesiredHdrHeadroom(0f) + COLOR_MODE_HDR.
     * - Mode B (Custom Shader SDR): fresh SurfaceView + warm EGL14/GLES31 shader thread (GL_EXT_YUV_target / OES + BT.2390) + headroom 1.0f + COLOR_MODE_DEFAULT.
     * - Mini-Player, Home/Library, onPause, onStop, onDestroy: ALWAYS force headroom 1.0f + COLOR_MODE_DEFAULT (vivid SDR Home UI).
     */
    private fun syncHdrDisplayState() {
        val effectiveHdr = hdrAvailable && displaySupportsHdr && !isAudioOnlyItem
        val playbackVisible = current != null && !isAudioOnlyItem && !audioOnly && !isInPictureInPictureMode
        val isFullscreen = playbackVisible && !mini

        val targetMode = when {
            !playbackVisible -> ActiveRenderMode.MODE_A_NATIVE_SDR
            // Mini-player over Home screen MUST use Mode B SDR tone-mapping with headroom locked to 1.0f
            mini && (hdrAvailable || madvrSettings.outputMode == OutputMode.CUSTOM_SDR) -> ActiveRenderMode.MODE_B_CUSTOM_SHADER
            mini -> ActiveRenderMode.MODE_A_NATIVE_SDR
            madvrSettings.outputMode == OutputMode.CUSTOM_SDR -> ActiveRenderMode.MODE_B_CUSTOM_SHADER
            madvrSettings.outputMode == OutputMode.NATIVE_HDR -> {
                if (effectiveHdr) ActiveRenderMode.MODE_A_NATIVE_HDR else ActiveRenderMode.MODE_A_NATIVE_SDR
            }
            // OutputMode.AUTO (Smart Bypass)
            effectiveHdr && hdrModeEnabled -> ActiveRenderMode.MODE_A_NATIVE_HDR
            hdrAvailable -> ActiveRenderMode.MODE_B_CUSTOM_SHADER
            else -> ActiveRenderMode.MODE_A_NATIVE_SDR
        }

        val allowHdrHeadroom = isFullscreen && targetMode == ActiveRenderMode.MODE_A_NATIVE_HDR && effectiveHdr
        if (::videoController.isInitialized) {
            val meta = com.example.nordplayer.render.HdrColorMetadata.from(
                format = player.videoFormat,
                bitstreamHint = streamHdrInfo,
                detectedTag = streamDetectedHdr
            )
            videoController.updateMetadata(meta)
            videoController.updateSettings(madvrSettings)
            videoController.applyMode(targetMode, allowHdrHeadroom = allowHdrHeadroom)
            val vf = player.videoFormat
            if (vf != null && vf.frameRate > 1f) {
                videoController.updateFrameRateHint(vf.frameRate * playbackSpeed)
            }
        }
        applyWindowHdr(allowHdrHeadroom)
        stats.windowHdrMode = allowHdrHeadroom

        if (current == null || (!hdrAvailable && madvrSettings.outputMode != OutputMode.CUSTOM_SDR)) {
            hdrBtn.text = "SDR"
            hdrBtn.setTextColor(Color.WHITE)
            hdrBtn.alpha = 0.45f
        } else {
            val isModeB = targetMode == ActiveRenderMode.MODE_B_CUSTOM_SHADER
            hdrBtn.text = when {
                allowHdrHeadroom -> "HDR"
                isModeB -> "SDR★"
                else -> "SDR"
            }
            hdrBtn.setTextColor(if (allowHdrHeadroom || isModeB) ACCENT else Color.WHITE)
            hdrBtn.alpha = 1f
        }
        refreshSpecBar()
    }

    private fun refreshSpecBar() {
        val vf = player.videoFormat
        if (vf == null) {
            specText.text = ""
            return
        }
        val longSide = maxOf(vf.width, vf.height)
        val shortSide = minOf(vf.width, vf.height)
        val res = when {
            longSide >= 3500 || shortSide >= 2000 -> "4K"
            shortSide >= 1300 || (longSide >= 2400 && shortSide >= 1200) -> "QHD"
            shortSide >= 1000 || longSide >= 1800 -> "1080p"
            shortSide >= 680 || longSide >= 1200 -> "720p"
            else -> "${vf.width}×${vf.height}"
        }
        val codecName = when (vf.sampleMimeType) {
            MimeTypes.VIDEO_H265 -> "HEVC"
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_AV1 -> "AV1"
            MimeTypes.VIDEO_VP9 -> "VP9"
            MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
            else -> vf.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US) ?: "?"
        }
        val hdrTag = streamDetectedHdr ?: "SDR"
        val dur = player.duration
        val bps = when {
            vf.bitrate > 0 -> vf.bitrate.toLong()
            stats.fileSize > 0 && dur > 0 -> (stats.fileSize * 8000L) / dur
            else -> 0L
        }
        val mbps = if (bps > 0) String.format(Locale.US, "%.1f Mbps", bps / 1_000_000.0) else null
        specText.text = listOfNotNull(res, codecName, hdrTag, mbps).joinToString(" • ")
    }

    private fun applyWindowHdr(enableHdr: Boolean) {
        val on = enableHdr && current != null && !isAudioOnlyItem && !mini && hdrAvailable && displaySupportsHdr
        if (lastAppliedWindowHdr == on) return
        lastAppliedWindowHdr = on
        if (::videoController.isInitialized) {
            videoController.enforceHeadroom(on)
        } else {
            if (Build.VERSION.SDK_INT >= 26) {
                val targetMode = if (on) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
                if (window.colorMode != targetMode) window.colorMode = targetMode
            }
            if (Build.VERSION.SDK_INT >= 35) {
                try {
                    window.desiredHdrHeadroom = if (on) 0f else 1.0f
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun toggleUiRotation() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val next = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        uiManualOrientation = next
        requestedOrientation = next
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
        pendingSensorZone = 0
        lastSensorZone = 0
        suppressSensorUntilMs = SystemClock.elapsedRealtime() + 1200L
        requestedOrientation = next
        layoutTopBarForOrientation(!currentlyLandscape)
        showHud(if (currentlyLandscape) "Portrait" else "Landscape")
    }

    private fun toggleHdrMode() {
        if (!hdrAvailable || isAudioOnlyItem) {
            OledToast.show(this, "This video is SDR only", OledToast.LENGTH_SHORT)
            return
        }
        if (!displaySupportsHdr) {
            OledToast.show(this, "This screen supports SDR only", OledToast.LENGTH_SHORT)
            return
        }
        // Instant Mode A <-> Mode B swap (zero MediaCodec restart, preserves 400 MB buffer!)
        val nextHdr = !(hdrModeEnabled && madvrSettings.outputMode != OutputMode.CUSTOM_SDR)
        hdrModeEnabled = nextHdr
        val nextOut = if (nextHdr) OutputMode.NATIVE_HDR else OutputMode.CUSTOM_SDR
        madvrSettings = madvrSettings.copy(outputMode = nextOut)
        MadvrSettings.save(this, madvrSettings)
        syncHdrDisplayState()
        showHud(if (nextHdr) "Mode A: Native HDR" else "Mode B: Custom Shader SDR")
    }

    private fun rampAudioVolumeIn(durationMs: Long = 35L) {
        if (!::player.isInitialized) return
        audioRampAnimator?.cancel()
        player.volume = 0f
        audioRampAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            addUpdateListener { anim ->
                if (!isDestroyed && ::player.isInitialized) {
                    player.volume = anim.animatedValue as Float
                }
            }
            start()
        }
    }

    private fun reconfigureVideoForHdrMode() {
        // Instant swap via VideoSurfaceController — no decoder restart!
        syncHdrDisplayState()
    }

    private fun hasHardwareDecoder(mime: String): Boolean {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        return list.any { info ->
            !info.isEncoder && !info.isSoftwareOnly &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
    }

    private fun hasAnyDecoder(mime: String): Boolean {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        return list.any { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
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
            OledToast.show(this, "Dolby AC-4 audio isn't supported on this device", OledToast.LENGTH_LONG)
            return
        }
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                if (f.sampleMimeType.equals("video/dolby-vision", ignoreCase = true) && !hasDolbyVisionDecoder) {
                    dolbyWarnedUri = uri
                    val codecs = f.codecs.orEmpty().lowercase(Locale.US)
                    if (codecs.startsWith("dvhe.05") || codecs.startsWith("dvh1.05")) {
                        OledToast.show(
                            this,
                            "Dolby Vision Profile 5 requires a native DV hardware decoder",
                            OledToast.LENGTH_LONG
                        )
                    } else {
                        if (streamDetectedHdr == null) streamDetectedHdr = "HDR10"
                        OledToast.show(
                            this,
                            "Dolby Vision -> playing HDR10 base layer",
                            OledToast.LENGTH_SHORT
                        )
                    }
                    return
                }
            }
        }
    }

    private fun shouldFallbackDolbyVisionToHevc(format: Format): Boolean {
        if (hasDolbyVisionDecoder) return false
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return false
        val c = format.codecs?.lowercase(Locale.US).orEmpty()
        // Profiles 4, 7, and 8 carry an HEVC/HDR10 backward-compatible base layer.
        return c.startsWith("dvhe.04") || c.startsWith("dvhe.07") || c.startsWith("dvhe.08") ||
            c.startsWith("dvh1.04") || c.startsWith("dvh1.07") || c.startsWith("dvh1.08") ||
            (c.isEmpty() && format.initializationData.isNotEmpty())
    }

    private fun createExtractorsFactory(cbrFallback: Boolean): ExtractorsFactory {
        val base = DefaultExtractorsFactory()
            .setMatroskaExtractorFlags(0)
            .setConstantBitrateSeekingEnabled(cbrFallback)
        fun wrapExtractor(delegate: Extractor): Extractor = object : Extractor {
            override fun sniff(input: ExtractorInput) = delegate.sniff(input)
            override fun getSniffFailureDetails() = delegate.sniffFailureDetails
            override fun getUnderlyingImplementation() = delegate.underlyingImplementation
            override fun read(input: ExtractorInput, seekPosition: PositionHolder) = delegate.read(input, seekPosition)
            override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)
            override fun release() = delegate.release()
            override fun init(output: ExtractorOutput) {
                delegate.init(object : ExtractorOutput {
                    override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
                    override fun endTracks() = output.endTracks()
                    override fun track(id: Int, type: Int): TrackOutput {
                        val upstream = output.track(id, type)
                        if (type != C.TRACK_TYPE_VIDEO) return upstream
                        return object : TrackOutput {
                            override fun durationUs(durationUs: Long) = upstream.durationUs(durationUs)
                            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) =
                                upstream.sampleData(input, length, allowEndOfInput, sampleDataPart)
                            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
                                upstream.sampleData(data, length, sampleDataPart)
                            override fun sampleMetadata(
                                timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?
                            ) = upstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                            override fun format(format: Format) {
                                val outFormat = if (shouldFallbackDolbyVisionToHevc(format)) {
                                    Log.i(TAG, "Dolby Vision (${format.codecs}) fallback -> video/hevc base layer")
                                    format.buildUpon()
                                        .setSampleMimeType(MimeTypes.VIDEO_H265)
                                        .setCodecs(null)
                                        .build()
                                } else {
                                    format
                                }
                                upstream.format(outFormat)
                            }
                        }
                    }
                })
            }
        }
        return object : ExtractorsFactory {
            override fun createExtractors(): Array<Extractor> =
                base.createExtractors().map(::wrapExtractor).toTypedArray()

            override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                base.createExtractors(uri, responseHeaders).map(::wrapExtractor).toTypedArray()
        }
    }

    private fun check4kAv1Support(vf: androidx.media3.common.Format) {
        if (vf.sampleMimeType != "video/av01") return
        val longSide = maxOf(vf.width, vf.height)
        if (longSide > 2048 && !hasHwAv1 && av1WarnedUri != current) {
            av1WarnedUri = current
            Log.w(TAG, "4K AV1 SW decode fallback (${vf.width}x${vf.height}) on device without HW AV1")
            OledToast.show(this, "4K AV1 uses CPU software decode on this device", OledToast.LENGTH_LONG)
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
            FitMode.CROP -> FitMode.STRETCH
            FitMode.STRETCH -> FitMode.ORIGINAL
            FitMode.ORIGINAL -> FitMode.FIT
        }
        pinchScale = 1f
        applyFitMode(true)
    }

    private fun applyPostLayoutFitTransform(cf: View) {
        if (cf.width <= 0 || cf.height <= 0) return
        cf.pivotX = cf.width * 0.5f
        cf.pivotY = cf.height * 0.5f
        cf.translationX = 0f
        cf.translationY = 0f
        val s = when (fitMode) {
            FitMode.FIT -> pinchScale
            FitMode.CROP, FitMode.STRETCH -> 1f
            FitMode.ORIGINAL -> {
                val srcW = stats.displayWidth.takeIf { it > 0 } ?: (player.videoFormat?.width ?: 0)
                val srcH = stats.displayHeight.takeIf { it > 0 } ?: (player.videoFormat?.height ?: 0)
                if (srcW > 0 && srcH > 0) {
                    val sx = (srcW * stats.pixelAspectRatio) / cf.width.toFloat()
                    val sy = srcH.toFloat() / cf.height.toFloat()
                    minOf(sx, sy).coerceIn(0.25f, 3.6f)
                } else 1f
            }
        }
        cf.scaleX = s
        cf.scaleY = s
    }

    private fun applyFitMode(showNotice: Boolean) {
        val cf = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        val arFrame = cf as? AspectRatioFrameLayout
        val naturalAr = if (stats.displayWidth > 0 && stats.displayHeight > 0) {
            (stats.displayWidth * stats.pixelAspectRatio) / stats.displayHeight.toFloat()
        } else 0f
        if (aspectOverride != null) {
            arFrame?.setAspectRatio(aspectOverride!!)
        } else if (naturalAr > 0f) {
            arFrame?.setAspectRatio(naturalAr)
        }
        when (fitMode) {
            FitMode.FIT -> {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                val zoomed = pinchScale > 1.03f
                fitBtn.text = if (zoomed) "${String.format(Locale.US, "%.1f", pinchScale)}×" else "Fit"
                fitBtn.setTextColor(if (zoomed || aspectOverride != null) ACCENT else Color.WHITE)
                if (::fitIconBtn.isInitialized) {
                    fitIconBtn.setColorFilter(if (zoomed || aspectOverride != null) ACCENT else Color.WHITE)
                }
                if (showNotice) showHud("Fit to display")
            }
            FitMode.CROP -> {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                fitBtn.text = "Crop"
                fitBtn.setTextColor(ACCENT)
                if (::fitIconBtn.isInitialized) fitIconBtn.setColorFilter(ACCENT)
                if (showNotice) showHud("Crop (Fill display)")
            }
            FitMode.STRETCH -> {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                fitBtn.text = "Stretch"
                fitBtn.setTextColor(ACCENT)
                if (::fitIconBtn.isInitialized) fitIconBtn.setColorFilter(ACCENT)
                if (showNotice) showHud("Stretch (Full screen)")
            }
            FitMode.ORIGINAL -> {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                fitBtn.text = "1:1"
                fitBtn.setTextColor(ACCENT)
                if (::fitIconBtn.isInitialized) fitIconBtn.setColorFilter(ACCENT)
                if (showNotice) showHud("Original (1:1 pixels)")
            }
        }
        cf.requestLayout()
        applyPostLayoutFitTransform(cf)
        cf.post { applyPostLayoutFitTransform(cf) }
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
        refreshSpecBar()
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
                setColor(if (active) 0xDD9E2BFF.toInt() else 0xAA000000.toInt())
                if (!active) setStroke(dp(1), 0x26FFFFFF)
                cornerRadius = dp(10).toFloat()
            }
            tv.setTextColor(Color.WHITE)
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
            updateStats.run()
        } else {
            statsPanel.visibility = View.GONE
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
        if (locked && ::braveRotate.isInitialized) braveRotate.hide()
        unlockChip.removeCallbacks(hideUnlockChip)
        if (locked) {
            setOverlayControlsVisible(false)
            statsPanel.visibility = View.GONE
            view.hideController()
            view.useController = false
            showUnlockPrompt()
        } else {
            unlockChip.visibility = View.GONE
            if (current != null && !mini) {
                view.useController = true
                setOverlayControlsVisible(true)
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
        if (::videoController.isInitialized) {
            val fps = player.videoFormat?.frameRate ?: 0f
            if (fps > 1f) videoController.updateFrameRateHint(fps * speed)
        }
        val text = when (speed) {
            0.5f -> "0.5×"
            0.75f -> "0.75×"
            1.25f -> "1.25×"
            1.5f -> "1.5×"
            2f -> "2×"
            else -> "1×"
        }
        speedBtn.text = text
        speedBtn.setTextColor(if (speed != 1f) ACCENT else Color.WHITE)
        if (showNotice) showHud("Speed $text")
    }

    private fun showSeekStepDialog() {
        val steps = IntArray(12) { (it + 1) * 5 }
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Double-tap seek")
            .setSingleChoiceItems(steps.map { "$it seconds" }.toTypedArray(), steps.indexOf(seekStepSec)) { d, i ->
                seekStepSec = steps[i]
                uiPrefs.edit().putInt("seek_step_sec", seekStepSec).apply()
                showHud("Double-tap seek: ${seekStepSec}s")
                d.dismiss()
            }
            .show()
    }

    // Rapid taps: seek immediately on first tap (0 ms), coalesce rapid taps to 80 ms with CLOSEST_SYNC,
    // and restore SeekParameters.DEFAULT once scrubbing settles.
    private var queuedSeekMs: Long? = null
    private var lastIssuedSeekMs = 0L
    private var queuedSeekItem: androidx.media3.common.MediaItem? = null
    private val restoreDefaultSeekParams = Runnable {
        if (scrubbingPosMs == null) {
            val want = lastSeekTargetMs
            lastSeekTargetMs = -1L
            player.setSeekParameters(SeekParameters.DEFAULT)
            if (want >= 0L && kotlin.math.abs(player.currentPosition - want) > 1500L) {
                player.seekTo(want)
                rampAudioVolumeIn()
            }
        }
    }
    private val issueQueuedSeek = Runnable {
        val target = queuedSeekMs ?: return@Runnable
        queuedSeekMs = null
        if (player.currentMediaItem !== queuedSeekItem) return@Runnable
        lastIssuedSeekMs = SystemClock.elapsedRealtime()
        lastSeekTargetMs = target
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        player.seekTo(target)
        refreshTimestamps()
        view.removeCallbacks(restoreDefaultSeekParams)
        view.postDelayed(restoreDefaultSeekParams, 350L)
    }

    private fun coalescedSeekBy(deltaMs: Long) {
        val base = if (player.currentMediaItem === queuedSeekItem) queuedSeekMs ?: player.currentPosition
        else player.currentPosition
        val dur = player.duration
        val dest = if (dur > 0) (base + deltaMs).coerceIn(0L, dur) else (base + deltaMs).coerceAtLeast(0L)
        queuedSeekItem = player.currentMediaItem
        queuedSeekMs = dest
        view.removeCallbacks(issueQueuedSeek)
        val wait = 80L - (SystemClock.elapsedRealtime() - lastIssuedSeekMs)
        if (wait <= 0) issueQueuedSeek.run() else view.postDelayed(issueQueuedSeek, wait)
    }

    private fun applySubtitleStyle() {
        val sub = view.subtitleView ?: return
        sub.setApplyEmbeddedStyles(subStyleIdx == 0)
        sub.setApplyEmbeddedFontSizes(false)
        sub.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subScale)
        val style = when (subStyleIdx) {
            1 -> CaptionStyleCompat(
                Color.WHITE,
                0xB8000000.toInt(),
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_NONE,
                Color.BLACK,
                null
            )
            2 -> CaptionStyleCompat(
                Color.rgb(255, 224, 96),
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                0xCC000000.toInt(),
                null
            )
            else -> CaptionStyleCompat(
                Color.WHITE,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                0xE0000000.toInt(),
                null
            )
        }
        sub.setStyle(style)
    }

    private fun stopPlaybackOnPcDisconnect(disconnectedUrl: String, toastMsg: String, stayInConnectUi: Boolean) {
        val wasPlayingTarget = isCurrentMediaFromPc(disconnectedUrl)
        if (wasPlayingTarget) {
            lastBrowserWasPc = false
            if (stayInConnectUi) {
                current = null
                lastMediaSource = null
                mini = false
                miniAnimating = false
                wasMiniBeforePip = false
                audioOnly = false
                manualOrientation = null
                applyWindowHdr(false)
                resetBrightnessToSystem()
                miniProgress.removeCallbacks(tickMiniProgress)
                view.useController = false
                view.hideController()
                view.visibility = View.GONE
                miniControls.visibility = View.GONE
                audioCard.visibility = View.GONE
                statsPanel.removeCallbacks(updateStats)
                statsPanel.visibility = View.GONE
                hud.removeCallbacks(hideHud)
                hud.visibility = View.GONE
                setOverlayControlsVisible(false, animate = false)
                leftSeekHud.visibility = View.GONE
                rightSeekHud.visibility = View.GONE
                unlockChip.removeCallbacks(hideUnlockChip)
                unlockChip.visibility = View.GONE
                player.stop()
                player.clearMediaItems()
                if (PlaybackService.player === player) {
                    PlaybackService.shutdown()
                    stopService(Intent(this, PlaybackService::class.java))
                }
                backToLibrary.isEnabled = false
                requestedOrientation = defaultUiOrientation()
                updateKeepScreenOn()
                updatePip()
            } else {
                showLibrary()
            }
        }
        if (stayInConnectUi) {
            val anyLeft = pcClient.savedConnectedPcs().isNotEmpty()
            pcConnected = anyLeft
            pcAuthenticated = anyLeft
            if (!anyLeft) {
                pcHostName = ""
                library.setPcConnected(false)
            }
            pcBrowser.resetBrowserState()
            pcBrowser.visibility = View.GONE
            pcConnect.visibility = View.VISIBLE
            pcConnect.setBottomSpace(0)
            pcConnect.syncSessionUi()
            enforceZOrder()
            syncBackCallbacks()
            if (wasPlayingTarget) {
                OledToast.show(this, "$toastMsg — playback stopped", OledToast.LENGTH_SHORT)
            }
        } else {
            handlePcSessionEnded(if (wasPlayingTarget) "$toastMsg — playback stopped" else toastMsg)
        }
    }

    private fun handlePcSessionEnded(toastMsg: String) {
        pcConnected = false
        pcAuthenticated = false
        pcHostName = ""
        lastBrowserWasPc = false
        library.setPcConnected(false)
        pcBrowser.resetBrowserState()
        pcBrowser.visibility = View.GONE
        requestedOrientation = defaultUiOrientation()
        syncBackCallbacks()
        if (current == null || mini) {
            library.refresh(hasVideoAccess(), hasAudioAccess())
        }
        OledToast.show(this, toastMsg, OledToast.LENGTH_SHORT)
    }

    private fun showPcBrowserUi(resetToRoot: Boolean = false, refreshAfterReconnect: Boolean = false, host: String = pcHostName) {
        lastBrowserWasPc = true
        pcConnect.stopCameraScanner()
        pcConnect.visibility = View.GONE
        pcBrowser.visibility = View.VISIBLE
        pcBrowser.alpha = 1f
        pcBrowser.setBottomSpace(if (mini) dp(160) else 0)
        if (current == null || mini) requestedOrientation = defaultUiOrientation()
        else requestedOrientation = if (isSystemAutoRotateOn()) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else autoOrientationForCurrentMedia()
        enforceZOrder()
        syncBackCallbacks()
        // Preserve the user's currently open PC folder instead of forcing back to root/original folder
        if (resetToRoot || !pcBrowser.hasActiveStateFor(pcClient.baseUrl, host)) {
            pcBrowser.openRoot()
        } else if (refreshAfterReconnect) {
            pcBrowser.reloadOnReconnect()
        }
    }

    private fun openPcBrowser() {
        // Always open the Connect page first so the user picks USB / Same Wi-Fi / Different Wi-Fi
        // and enters the pairing code on-page without auto-connecting or popup dialogs.
        showPcConnectUi()
    }

    private fun showPcConnectUi(preScanned: List<DiscoveredPc> = emptyList()) {
        if (::braveRotate.isInitialized) braveRotate.hide()
        pcBrowser.visibility = View.GONE
        pcConnect.visibility = View.VISIBLE
        pcConnect.alpha = 1f
        pcConnect.setBottomSpace(if (mini) dp(160) else 0)
        // Lock QR scanner strictly to portrait so Camera2 preview never freezes sideways
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        enforceZOrder()
        syncBackCallbacks()
        pcConnect.showAndScan(preScanned)
    }

    private fun showFlatMenu(title: String, items: List<Pair<String, Boolean>>, onSelect: (Int) -> Unit) {
        lateinit var dlg: android.app.AlertDialog
        val rootBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(sheetBgColor())
                setStroke(dp(1), 0x44CE7EFF)
                cornerRadius = dp(20).toFloat()
            }
            clipToOutline = true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(12), dp(10))
            addView(
                label(title, 16f).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            addView(
                icon(R.drawable.ic_close, "Close") { dlg.dismiss() },
                LinearLayout.LayoutParams(dp(34), dp(34))
            )
        }
        rootBox.addView(header, LinearLayout.LayoutParams(-1, -2))
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), dp(12))
        }
        items.forEachIndexed { idx, (text, active) ->
            val row = label(if (active) "✓  $text" else text, 14.5f).apply {
                setTextColor(if (active) ACCENT else Color.WHITE)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = if (active) {
                    GradientDrawable().apply {
                        setColor(0x2C9E2BFF)
                        setStroke(dp(1), 0x55CE7EFF)
                        cornerRadius = dp(12).toFloat()
                    }
                } else {
                    val ripple = TypedValue()
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                    getDrawable(ripple.resourceId)
                }
                setOnClickListener {
                    dlg.dismiss()
                    onSelect(idx)
                }
            }
            listBox.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        val scroll = ScrollView(this).apply { addView(listBox, FrameLayout.LayoutParams(-1, -2)) }
        rootBox.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        dlg = android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(rootBox)
            .setOnDismissListener { goFullscreen() }
            .create()
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun trackLabel(f: Format, fallbackPrefix: String, index: Int): String {
        val lang = f.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase(Locale.US)
        val lbl = f.label?.takeIf { it.isNotBlank() }
        val rawMime = if (f.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) f.codecs else f.sampleMimeType
        val codec = when (rawMime) {
            MimeTypes.APPLICATION_SUBRIP -> "SRT"
            MimeTypes.TEXT_SSA -> "ASS"
            MimeTypes.TEXT_VTT -> "VTT"
            MimeTypes.APPLICATION_PGS -> "PGS"
            MimeTypes.AUDIO_TRUEHD -> "TRUEHD"
            MimeTypes.AUDIO_E_AC3_JOC -> "DD+ ATMOS"
            MimeTypes.AUDIO_E_AC3 -> "DD+"
            MimeTypes.AUDIO_AC3 -> "AC3"
            MimeTypes.AUDIO_DTS -> "DTS"
            MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
            else -> rawMime?.substringAfter('/')?.uppercase(Locale.US)
        }
        val ch = if (f.channelCount > 0) "${f.channelCount}CH" else null
        val name = listOfNotNull(lang, lbl).distinct().joinToString(" ").ifEmpty { "$fallbackPrefix #$index" }
        return listOfNotNull(name, codec, ch).joinToString(" • ")
    }

    private fun createSheetDialog(title: String, buildBody: (LinearLayout, android.app.AlertDialog) -> Unit) {
        lateinit var dlg: android.app.AlertDialog
        val rootBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(sheetBgColor())
                setStroke(dp(1), 0x44CE7EFF)
                cornerRadius = dp(18).toFloat()
            }
            clipToOutline = true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(10), dp(8))
            addView(
                label(title, 15.5f).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            addView(icon(R.drawable.ic_close, "Close") { dlg.dismiss() }, LinearLayout.LayoutParams(dp(34), dp(34)))
        }
        rootBox.addView(header, LinearLayout.LayoutParams(-1, -2))
        val bodyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(14))
        }
        val scroll = ScrollView(this).apply { addView(bodyBox, FrameLayout.LayoutParams(-1, -2)) }
        rootBox.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        dlg = android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(rootBox)
            .setOnDismissListener { goFullscreen() }
            .create()
        buildBody(bodyBox, dlg)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun sheetSectionLabel(text: String) = label(text, 11f).apply {
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(0x78FFFFFF.toInt())
        letterSpacing = 0.08f
        setPadding(dp(12), dp(10), dp(12), dp(4))
    }

    private fun sheetChoiceRow(
        title: String,
        tag: String = "",
        active: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(11), dp(14), dp(11))
        background = if (active) {
            GradientDrawable().apply {
                setColor(0x2E9E2BFF)
                setStroke(dp(1), 0x55CE7EFF)
                cornerRadius = dp(12).toFloat()
            }
        } else {
            val ripple = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            getDrawable(ripple.resourceId)
        }
        addView(
            label(title, 14.5f).apply {
                setTextColor(if (active) ACCENT else Color.WHITE)
                typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        if (tag.isNotEmpty()) {
            addView(label(tag, 11f).apply {
                setTextColor(if (active) ACCENT else 0x80FFFFFF.toInt())
                setPadding(dp(8), 0, if (active) dp(6) else 0, 0)
            })
        }
        if (active) {
            addView(label("✓", 14.5f).apply {
                setTextColor(ACCENT)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
        }
        setOnClickListener { onClick() }
    }

    private fun segmentedBar(
        options: List<Pair<String, Boolean>>,
        onPick: (Int) -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = GradientDrawable().apply {
            setColor(0x16FFFFFF)
            setStroke(dp(1), 0x1EFFFFFF)
            cornerRadius = dp(12).toFloat()
        }
        setPadding(dp(3), dp(3), dp(3), dp(3))
        options.forEachIndexed { idx, (labelText, selected) ->
            val seg = label(labelText, 11.5f).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                isSingleLine = true
                typeface = if (selected) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                setTextColor(if (selected) Color.WHITE else 0xB8FFFFFF.toInt())
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = if (selected) {
                    GradientDrawable().apply {
                        setColor(0xFF9E2BFF.toInt())
                        setStroke(dp(1), 0xFFCE7EFF.toInt())
                        cornerRadius = dp(9).toFloat()
                    }
                } else null
                setOnClickListener { onPick(idx) }
            }
            addView(seg, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    private fun showDisplayDialog() {
        createSheetDialog("Display & Zoom") { body, dlg ->
            body.addView(sheetSectionLabel("DISPLAY"))
            val displayModes = listOf(
                ("Fit" to FitMode.FIT),
                ("Crop" to FitMode.CROP),
                ("Stretch" to FitMode.STRETCH),
                ("1:1" to FitMode.ORIGINAL)
            )
            body.addView(segmentedBar(displayModes.map { (name, mode) -> name to (fitMode == mode) }) { idx ->
                fitMode = displayModes[idx].second
                pinchScale = 1f
                applyFitMode(true)
                dlg.dismiss()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

            body.addView(sheetSectionLabel("ASPECT RATIO"))
            val ratios = listOf(
                "Auto" to null,
                "4:3" to (4f / 3f),
                "16:9" to (16f / 9f),
                "16:10" to (16f / 10f),
                "21:9" to (21f / 9f),
                "5:4" to (5f / 4f)
            )
            val currentAr = aspectOverride
            body.addView(segmentedBar(ratios.map { (name, ar) ->
                val sel = (ar == null && currentAr == null) ||
                    (ar != null && currentAr != null && abs(ar - currentAr) < 0.02f)
                name to sel
            }) { idx ->
                aspectOverride = ratios[idx].second
                applyFitMode(false)
                showHud("Aspect: ${ratios[idx].first}")
                dlg.dismiss()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
    }

    private fun trackCode(f: Format): String {
        val lang = f.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase(Locale.US)
        return lang ?: ""
    }

    private fun showSubtitlesDialog() {
        val choices = player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { g -> (0 until g.length).map { g to it } }
        val textDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val anySelected = !textDisabled && choices.any { (g, i) -> g.isTrackSelected(i) }
        createSheetDialog("Subtitles") { body, dlg ->
            body.addView(sheetChoiceRow("Off", active = !anySelected) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .build()
                dlg.dismiss()
            })
            choices.forEachIndexed { idx, (group, i) ->
                val fmt = group.getTrackFormat(i)
                val active = !textDisabled && group.isTrackSelected(i)
                body.addView(sheetChoiceRow(trackLabel(fmt, "Subtitle", idx + 1), trackCode(fmt), active) {
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                    dlg.dismiss()
                })
            }
            body.addView(sheetChoiceRow("Load subtitle file (.srt / .ass / .vtt)", "${attachedSubtitles.size} added") {
                dlg.dismiss()
                subtitlePicker.launch(arrayOf("application/x-subrip", "text/vtt", "text/plain", "application/octet-stream", "*/*"))
            })
            body.addView(View(this).apply { setBackgroundColor(0x1EFFFFFF) }, LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(2)
            })
            body.addView(sheetSectionLabel("APPEARANCE"))
            val sizeLabel = when {
                subScale < 0.92f -> "Small"
                subScale > 1.35f -> "XL"
                subScale > 1.12f -> "Large"
                else -> "Default"
            }
            val styleName = listOf("Clean", "Dark Box", "Yellow").getOrElse(subStyleIdx) { "Clean" }
            body.addView(sheetChoiceRow("Customize style", "$sizeLabel • $styleName") {
                dlg.dismiss()
                showSubtitleStyleDialog()
            })
        }
    }

    private fun showSubtitleStyleDialog() {
        createSheetDialog("Subtitle Style") { body, dlg ->
            body.addView(sheetSectionLabel("SIZE"))
            val sizes = listOf("Small" to 0.85f, "Default" to 1.0f, "Large" to 1.25f, "XL" to 1.45f)
            body.addView(segmentedBar(sizes.map { (name, s) -> name to (abs(subScale - s) < 0.05f) }) { idx ->
                subScale = sizes[idx].second
                uiPrefs.edit().putFloat("sub_scale", subScale).apply()
                applySubtitleStyle()
                dlg.dismiss()
                showSubtitleStyleDialog()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

            body.addView(sheetSectionLabel("STYLE"))
            val styles = listOf("Clean", "Dark Box", "Yellow")
            body.addView(segmentedBar(styles.mapIndexed { idx, name -> name to (subStyleIdx == idx) }) { idx ->
                subStyleIdx = idx
                uiPrefs.edit().putInt("sub_style", subStyleIdx).apply()
                applySubtitleStyle()
                dlg.dismiss()
                showSubtitleStyleDialog()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
    }

    private fun showAudioTracksDialog() {
        val choices = player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { g -> (0 until g.length).map { g to it } }
        createSheetDialog("Audio Track") { body, dlg ->
            if (choices.isEmpty()) {
                body.addView(label("No audio tracks", 13.5f).apply {
                    alpha = 0.65f
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                })
            } else {
                choices.forEachIndexed { idx, (group, i) ->
                    val fmt = group.getTrackFormat(i)
                    val active = group.isTrackSelected(i)
                    body.addView(sheetChoiceRow(trackLabel(fmt, "Audio", idx + 1), trackCode(fmt), active) {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                        dlg.dismiss()
                    })
                }
            }
        }
    }

    private fun showSpeedDialog() {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val cur = playbackSpeed
        val items = speeds.map { s -> "${s}×" to (abs(cur - s) < 0.01f) }
        showFlatMenu("Playback Speed", items) { which ->
            setSpeed(speeds[which], showNotice = true)
        }
    }

    private fun setOverlayControlsVisible(visible: Boolean, animate: Boolean = true) {
        topBar.animate().cancel()
        val timeBarAttachedToController = timeBarRow.parent !== root
        if (!timeBarAttachedToController) timeBarRow.animate().cancel()
        if (visible) {
            val needFadeIn = topBar.visibility != View.VISIBLE || topBar.alpha < 0.95f
            if (needFadeIn && animate) {
                topBar.alpha = 0f
                if (!timeBarAttachedToController) timeBarRow.alpha = 0f
            } else {
                topBar.alpha = 1f
                if (!timeBarAttachedToController) timeBarRow.alpha = 1f
            }
            topBar.visibility = View.VISIBLE
            timeBarRow.visibility = View.VISIBLE
            topBar.bringToFront()
            if (!timeBarAttachedToController) timeBarRow.bringToFront()
            timeBarRow.removeCallbacks(tickTimeRow)
            tickTimeRow.run()
            if (needFadeIn && animate) {
                topBar.animate().alpha(1f).setDuration(240L).setInterpolator(smoothEase).start()
                if (!timeBarAttachedToController) {
                    timeBarRow.animate().alpha(1f).setDuration(240L).setInterpolator(smoothEase).start()
                }
            }
        } else {
            timeBarRow.removeCallbacks(tickTimeRow)
            if (!animate) {
                topBar.alpha = 0f
                topBar.visibility = View.GONE
                if (!timeBarAttachedToController) {
                    timeBarRow.alpha = 0f
                    timeBarRow.visibility = View.GONE
                }
            } else if (topBar.visibility == View.VISIBLE || (!timeBarAttachedToController && timeBarRow.visibility == View.VISIBLE)) {
                topBar.animate().alpha(0f).setDuration(220L).setInterpolator(smoothEase)
                    .withEndAction {
                        if (topBar.alpha < 0.05f) topBar.visibility = View.GONE
                    }
                    .start()
                if (!timeBarAttachedToController) {
                    timeBarRow.animate().alpha(0f).setDuration(220L).setInterpolator(smoothEase)
                        .withEndAction {
                            if (timeBarRow.alpha < 0.05f) timeBarRow.visibility = View.GONE
                        }
                        .start()
                }
            }
        }
    }

    private fun refreshTimestamps() {
        if (!::timeStartText.isInitialized) return
        val dur = player.duration
        val pos = (scrubbingPosMs ?: player.currentPosition).coerceAtLeast(0L)
        val hasDur = dur > 0L
        val rem = if (hasDur) (dur - pos).coerceAtLeast(0L) else 0L
        timeStartText.text = if (leftRemaining && hasDur) {
            "-${android.text.format.DateUtils.formatElapsedTime(rem / 1000L)}"
        } else {
            android.text.format.DateUtils.formatElapsedTime(pos / 1000L)
        }
        timeEndText.text = when {
            !hasDur -> "--:--"
            rightRemaining -> "-${android.text.format.DateUtils.formatElapsedTime(rem / 1000L)}"
            else -> android.text.format.DateUtils.formatElapsedTime(dur / 1000L)
        }
    }

    private fun layoutTopBarForOrientation(isPortrait: Boolean) {
        if (!::topPillsRow.isInitialized || !::topMoreBtn.isInitialized) return
        topPillsRow.visibility = if (isPortrait) View.GONE else View.VISIBLE
        topMoreBtn.visibility = if (isPortrait) View.VISIBLE else View.GONE
        ViewCompat.requestApplyInsets(topBar)
    }

    private fun syncCenterButtons() {
        if (!::centerPlayBtn.isInitialized) return
        centerPlayBtn.setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val hasPrev = currentPlaylistIndex > 0
        val hasNext = currentPlaylistIndex in 0 until (currentPlaylist.size - 1)
        centerPrevBtn.isEnabled = hasPrev
        centerPrevBtn.alpha = if (hasPrev) 1f else 0.32f
        centerNextBtn.isEnabled = hasNext
        centerNextBtn.alpha = if (hasNext) 1f else 0.32f
    }

    private fun playAdjacent(delta: Int) {
        val target = currentPlaylistIndex + delta
        if (target !in currentPlaylist.indices) {
            showHud(if (delta < 0) "First item in folder" else "Last item in folder")
            return
        }
        currentPlaylistIndex = target
        val item = currentPlaylist[target]
        play(item.uri, remoteName = item.name, remoteSize = item.size, keepQueue = true)
    }

    private fun playQueue(queue: List<PlaylistEntry>, index: Int) {
        if (queue.isEmpty() || index !in queue.indices) return
        currentPlaylist = queue
        currentPlaylistIndex = index
        val item = queue[index]
        play(item.uri, remoteName = item.name, remoteSize = item.size, keepQueue = true)
    }

    private fun showTopBarOverflowDialog() {
        createSheetDialog("Controls") { body, dlg ->
            body.addView(sheetChoiceRow("Display / Zoom", fitBtn.text.toString()) {
                dlg.dismiss()
                showDisplayDialog()
            })
            body.addView(sheetChoiceRow("Video / madVR Settings", madvrSettings.outputMode.label) {
                dlg.dismiss()
                showGlobalVideoSettingsDialog()
            })
            if (hdrAvailable) {
                body.addView(sheetChoiceRow("HDR / SDR Tone Map", hdrBtn.text.toString(), active = hdrModeEnabled) {
                    toggleHdrMode()
                    dlg.dismiss()
                })
            }
            body.addView(sheetChoiceRow("Playback Speed", speedBtn.text.toString(), active = playbackSpeed != 1f) {
                dlg.dismiss()
                showSpeedDialog()
            })
            body.addView(sheetChoiceRow(
                "Stats Overlay",
                if (statsPanel.visibility == View.VISIBLE) "ON" else "OFF",
                active = statsPanel.visibility == View.VISIBLE
            ) {
                toggleStats()
                dlg.dismiss()
            })
            if (currentPlaylist.size > 1) {
                body.addView(sheetChoiceRow(
                    "Folder Queue",
                    "${currentPlaylistIndex + 1} / ${currentPlaylist.size}"
                ) {
                    dlg.dismiss()
                    showPlaylistDialog()
                })
            }
            if (isAudioOnlyItem) {
                body.addView(sheetChoiceRow(
                    "Synced Lyrics",
                    if (currentLyrics.isNotEmpty()) "${currentLyrics.size} lines" else "Search / View"
                ) {
                    dlg.dismiss()
                    showLyricsDialog()
                })
            }
            body.addView(sheetChoiceRow(
                "App Updates",
                if (Updates.isAutoCheckEnabled(this)) "Auto: ON" else "Manual"
            ) {
                dlg.dismiss()
                Updates.showSettings(this)
            })
        }
    }

    private fun showPlaylistDialog() {
        if (currentPlaylist.isEmpty()) return
        createSheetDialog("Folder Queue (${currentPlaylist.size})") { body, dlg ->
            currentPlaylist.forEachIndexed { idx, item ->
                val active = idx == currentPlaylistIndex
                body.addView(sheetChoiceRow("${idx + 1}. ${item.name}", "", active) {
                    dlg.dismiss()
                    playQueue(currentPlaylist, idx)
                })
            }
        }
    }

    private fun showSettingsDialog() {
        val qText = quality.text.toString().takeIf { it != "--" }
            ?: player.videoFormat?.let { "${it.width}×${it.height}" }
            ?: "--"
        createSheetDialog("Settings") { body, dlg ->
            body.addView(sheetChoiceRow("Audio Track") {
                dlg.dismiss()
                showAudioTracksDialog()
            })
            body.addView(sheetChoiceRow("Subtitles") {
                dlg.dismiss()
                showSubtitlesDialog()
            })
            body.addView(sheetChoiceRow("Display / Zoom", fitBtn.text.toString()) {
                dlg.dismiss()
                showDisplayDialog()
            })
            body.addView(sheetChoiceRow("Video / madVR Settings", madvrSettings.outputMode.label) {
                dlg.dismiss()
                showGlobalVideoSettingsDialog()
            })
            body.addView(sheetChoiceRow("Playback Speed", speedBtn.text.toString(), active = playbackSpeed != 1f) {
                dlg.dismiss()
                showSpeedDialog()
            })
            body.addView(sheetChoiceRow("Double-tap seek", "${seekStepSec}s") {
                dlg.dismiss()
                showSeekStepDialog()
            })
            body.addView(sheetChoiceRow("Video Quality", qText) {
                dlg.dismiss()
                showQuality()
            })
            if (currentPlaylist.size > 1) {
                body.addView(sheetChoiceRow(
                    "Folder Queue",
                    "${currentPlaylistIndex + 1} / ${currentPlaylist.size}"
                ) {
                    dlg.dismiss()
                    showPlaylistDialog()
                })
            }
            if (isAudioOnlyItem) {
                body.addView(sheetChoiceRow(
                    "Synced Lyrics",
                    if (currentLyrics.isNotEmpty()) "${currentLyrics.size} lines" else "Search / View"
                ) {
                    dlg.dismiss()
                    showLyricsDialog()
                })
            }
            body.addView(sheetChoiceRow(
                "App Updates",
                if (Updates.isAutoCheckEnabled(this)) "Auto: ON" else "Manual"
            ) {
                dlg.dismiss()
                Updates.showSettings(this)
            })
        }
    }

    // Lists the video tracks that are really inside the file
    private fun showQuality() {
        val choices = player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { group -> (0 until group.length).map { group to it } }
        if (choices.isEmpty()) return
        val items = choices.map { (group, i) ->
            val f = group.getTrackFormat(i)
            val suffix = if (choices.size == 1) " • ONLY TRACK" else ""
            "${f.width}×${f.height}$suffix" to group.isTrackSelected(i)
        }
        showFlatMenu("Quality", items) { which ->
            val (group, i) = choices[which]
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                .build()
        }
    }

    private fun openPicker() = picker.launch(arrayOf("video/*", "audio/*", "application/octet-stream"))

    private fun play(uri: Uri) = play(uri, remoteName = null, remoteSize = -1L, keepQueue = false)

    private fun play(uri: Uri, remoteName: String?, remoteSize: Long, keepQueue: Boolean = false) {
        val reqGen = ++playRequestGen
        current = uri
        val displayTitle = remoteName ?: nameOf(uri)
        if (!keepQueue) {
            currentPlaylist = listOf(PlaylistEntry(uri, displayTitle, remoteSize))
            currentPlaylistIndex = 0
        }
        syncCenterButtons()
        val isRemote = uri.scheme == "http" || uri.scheme == "https"
        if (!isRemote) lastBrowserWasPc = false
        manualOrientation = null
        uiManualOrientation = null
        orientationAppliedForTracks = false
        orientationAppliedForVideo = false
        videoIsPortrait = false
        if (::braveRotate.isInitialized) braveRotate.hide()
        fitMode = FitMode.FIT
        pinchScale = 1f
        aspectOverride = null
        applyFitMode(false)
        av1WarnedUri = null
        dolbyWarnedUri = null
        resetBrightnessToSystem()
        audioOnly = false
        isAudioOnlyItem = isLikelyAudioUri(uri, remoteName)
        mini = false
        fillScreen()
        pcBrowser.visibility = View.GONE
        pcBrowser.alpha = 1f
        pcBrowser.setBottomSpace(0)
        pcConnect.stopCameraScanner()
        pcConnect.visibility = View.GONE
        pcConnect.alpha = 1f
        pcConnect.setBottomSpace(0)
        pcBack.isEnabled = false
        pcPollConsecutiveFailures = 0
        suppressSensorUntilMs = SystemClock.elapsedRealtime() + 900L
        if (isRemote || hasActivePcState()) startPcPollIfNeeded() else stopPcPoll()
        view.visibility = View.VISIBLE
        view.useController = true
        updateKeepScreenOn()
        PlaybackService.attach(this, player)
        backToLibrary.isEnabled = true
        hdrMediaGen++
        decoderOutputStillHdr = false
        baseMediaSource = null
        subtitleDataFactory = null
        attachedSubtitles.clear()
        currentLyrics = emptyList()
        audioCard.visibility = View.GONE
        if (::lyricBar.isInitialized) {
            lyricBar.removeCallbacks(tickLyrics)
            lyricBar.visibility = View.GONE
        }
        // Guarantee fresh video surface attachment via VideoSurfaceController when transitioning from audio-only
        if (::videoController.isInitialized) {
            videoController.resetDynamicHistory()
            if (!isAudioOnlyItem) {
                videoController.applyMode(
                    target = when {
                        mini && (hdrAvailable || madvrSettings.outputMode == OutputMode.CUSTOM_SDR) -> ActiveRenderMode.MODE_B_CUSTOM_SHADER
                        madvrSettings.outputMode == OutputMode.CUSTOM_SDR -> ActiveRenderMode.MODE_B_CUSTOM_SHADER
                        else -> ActiveRenderMode.MODE_A_NATIVE_SDR
                    },
                    allowHdrHeadroom = false,
                    forceRecreate = true
                )
            }
        }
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
        hdrBtn.setTextColor(Color.WHITE)
        hdrBtn.alpha = 0.45f
        stats.bitstreamHdr = null
        stats.windowHdrMode = false
        titleText.text = displayTitle
        audioCardMeta.text = "♫  Audio"
        player.stop()
        player.clearMediaItems()
        player.setSeekParameters(SeekParameters.DEFAULT)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, isAudioOnlyItem)
            .build()
        updateAudioOnlyUi()
        enforceZOrder()
        applySubtitleStyle()
        syncHdrDisplayState()
        library.refreshQueueUi()
        val srcLabel = when {
            isRemote && uri.host == "127.0.0.1" -> "PC USB Bridge (${pcHostName.ifEmpty { "USB" }})"
            isRemote -> "PC Network (${uri.host ?: "HTTP"})"
            else -> "Local file"
        }
        stats.setFile(uri, knownSize = remoteSize, source = srcLabel)
        requestedOrientation = if (isSystemAutoRotateOn()) {
            ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        } else {
            defaultUiOrientation()
        }
        if (isRemote) {
            val streamBase = currentPcStreamBaseUrl() ?: pcClient.baseUrl
            val authHdrs = pcClient.authHeaders(streamBase)
            thread {
                val analysis = analyzeRemoteMkvSeek(uri.toString(), authHdrs)
                runOnUiThread {
                    if (playRequestGen != reqGen || current != uri || isDestroyed) return@runOnUiThread
                    Log.i(TAG, "remote seek analysis patches=${analysis.patches.size} hasCues=${analysis.hasCues}")
                    val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                        .setConnectTimeoutMs(8_000)
                        .setReadTimeoutMs(45_000)
                        .setAllowCrossProtocolRedirects(true)
                        .setDefaultRequestProperties(authHdrs)
                    val factory: DataSource.Factory = DataSource.Factory {
                        val isUsbLoopback = uri.host == "127.0.0.1"
                        val chunked = ChunkedHttpDataSource(
                            httpFactory.createDataSource(),
                            initialChunkBytes = 512L * 1024L,
                            streamChunkBytes = 1L * 1024L * 1024L,
                            maxStreamChunkBytes = if (isUsbLoopback) 4L * 1024L * 1024L else 8L * 1024L * 1024L
                        )
                        if (analysis.patches.isNotEmpty()) PatchedDataSource(chunked, analysis.patches) else chunked
                    }
                    val extractors = createExtractorsFactory(!analysis.hasCues)
                    val base = ProgressiveMediaSource.Factory(factory, extractors).createMediaSource(
                        MediaItem.Builder().setUri(uri)
                            .setMediaMetadata(MediaMetadata.Builder().setTitle(displayTitle).build())
                            .build()
                    )
                    attachedSubtitles.clear()
                    if (!isAudioOnlyItem) {
                        pcBrowser.currentFolderSubtitlesFor(displayTitle).forEach { (subName, subUri) ->
                            val mime = MediaExtras.subtitleMimeFor(subName) ?: return@forEach
                            attachedSubtitles += MediaItem.SubtitleConfiguration.Builder(subUri)
                                .setMimeType(mime)
                                .setLabel(subName)
                                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                                .build()
                        }
                    }
                    baseMediaSource = base
                    subtitleDataFactory = httpFactory
                    startPreparedMediaSource(composeWithSubtitles(base, httpFactory))
                    if (isAudioOnlyItem) {
                        val lrcUrl = pcBrowser.currentFolderLrcFor(displayTitle)?.toString()
                        loadLyricsAsync(displayTitle, null, lrcUrl, authHdrs)
                    }
                }
            }
            return
        }
        thread {
            val analysis = analyzeMkvSeek(applicationContext, uri)
            runOnUiThread {
                if (playRequestGen != reqGen || current != uri || isDestroyed) return@runOnUiThread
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
                val extractors = createExtractorsFactory(cbrFallback)
                val base = ProgressiveMediaSource.Factory(factory, extractors).createMediaSource(
                    MediaItem.Builder().setUri(targetUri)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(titleText.text).build())
                        .build()
                )
                attachedSubtitles.clear()
                if (!isAudioOnlyItem && analysis.directFile != null) {
                    MediaExtras.findLocalSidecarSubtitles(analysis.directFile).forEach { subFile ->
                        val mime = MediaExtras.subtitleMimeFor(subFile.name) ?: return@forEach
                        attachedSubtitles += MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(subFile))
                            .setMimeType(mime)
                            .setLabel(subFile.name)
                            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                            .build()
                    }
                }
                baseMediaSource = base
                subtitleDataFactory = DefaultDataSource.Factory(this)
                startPreparedMediaSource(composeWithSubtitles(base, subtitleDataFactory!!))
                if (isAudioOnlyItem) loadLyricsAsync(displayTitle, analysis.directFile)
            }
        }
    }

    private fun composeWithSubtitles(base: MediaSource, dataFactory: DataSource.Factory): MediaSource {
        if (attachedSubtitles.isEmpty()) return base
        val ssFactory = SingleSampleMediaSource.Factory(dataFactory)
        val extraSources = attachedSubtitles.map { cfg -> ssFactory.createMediaSource(cfg, C.TIME_UNSET) }
        return MergingMediaSource(*listOf(base).plus(extraSources).toTypedArray())
    }

    private fun attachExternalSubtitle(subUri: Uri) {
        val base = baseMediaSource ?: return
        val factory = subtitleDataFactory ?: DefaultDataSource.Factory(this)
        val name = nameOf(subUri)
        val mime = MediaExtras.subtitleMimeFor(name) ?: MimeTypes.APPLICATION_SUBRIP
        attachedSubtitles += MediaItem.SubtitleConfiguration.Builder(subUri)
            .setMimeType(mime)
            .setLabel(name)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val pos = player.currentPosition.coerceAtLeast(0L)
        val resume = player.playWhenReady
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        val merged = composeWithSubtitles(base, factory)
        lastMediaSource = merged
        player.setMediaSource(merged, pos)
        player.prepare()
        player.playWhenReady = resume
        showHud("Subtitle loaded: $name")
    }

    private fun loadLyricsAsync(
        displayName: String,
        directFile: java.io.File?,
        remoteLrcUrl: String? = null,
        remoteHeaders: Map<String, String> = emptyMap()
    ) {
        currentLyrics = emptyList()
        if (::lyricBar.isInitialized) lyricBar.visibility = View.GONE
        if (!autoLyricsEnabled) return
        val gen = hdrMediaGen
        thread {
            val found = MediaExtras.fetchSyncedLyrics(
                applicationContext,
                displayName,
                "",
                directFile,
                remoteLrcUrl,
                remoteHeaders
            )
            runOnUiThread {
                if (isDestroyed || hdrMediaGen != gen) return@runOnUiThread
                currentLyrics = found
                startLyricsTickerIfReady()
            }
        }
    }

    private fun startLyricsTickerIfReady() {
        if (!::lyricBar.isInitialized) return
        lyricBar.removeCallbacks(tickLyrics)
        if (isAudioOnlyItem && showLiveLyricBar && currentLyrics.isNotEmpty() && !mini && current != null) {
            tickLyrics.run()
        } else {
            lyricBar.visibility = View.GONE
        }
    }

    private fun refreshActiveLyricLine() {
        if (!::lyricBar.isInitialized || currentLyrics.isEmpty()) return
        val pos = player.currentPosition
        val timed = currentLyrics.first().timeMs >= 0L
        val idx = if (timed) {
            currentLyrics.indexOfLast { it.timeMs <= pos }.coerceAtLeast(0)
        } else 0
        val line = currentLyrics.getOrNull(idx)?.text.orEmpty()
        if (line.isBlank()) {
            lyricBar.visibility = View.GONE
        } else {
            lyricBar.text = "♪  $line"
            if (lyricBar.visibility != View.VISIBLE) lyricBar.visibility = View.VISIBLE
        }
    }

    private fun showLyricsDialog() {
        createSheetDialog("Synced Lyrics") { body, dlg ->
            body.addView(sheetChoiceRow(
                "Auto-fetch synced lyrics",
                if (autoLyricsEnabled) "ON" else "OFF",
                active = autoLyricsEnabled
            ) {
                autoLyricsEnabled = !autoLyricsEnabled
                uiPrefs.edit().putBoolean("auto_lyrics", autoLyricsEnabled).apply()
                dlg.dismiss()
                if (autoLyricsEnabled && isAudioOnlyItem && currentLyrics.isEmpty()) {
                    loadLyricsAsync(titleText.text.toString(), null)
                }
                showLyricsDialog()
            })
            body.addView(sheetChoiceRow(
                "Live lyric bar",
                if (showLiveLyricBar) "ON" else "OFF",
                active = showLiveLyricBar
            ) {
                showLiveLyricBar = !showLiveLyricBar
                uiPrefs.edit().putBoolean("show_lyric_bar", showLiveLyricBar).apply()
                startLyricsTickerIfReady()
                dlg.dismiss()
                showLyricsDialog()
            })
            body.addView(sheetChoiceRow("Fetch / Refresh lyrics now") {
                dlg.dismiss()
                val title = titleText.text.toString()
                val gen = hdrMediaGen
                showHud("Searching lyrics…")
                thread {
                    val found = MediaExtras.fetchSyncedLyrics(applicationContext, title, "", null)
                    runOnUiThread {
                        if (isDestroyed || hdrMediaGen != gen) return@runOnUiThread
                        currentLyrics = found
                        startLyricsTickerIfReady()
                        if (found.isEmpty()) OledToast.show(this, "No lyrics found", OledToast.LENGTH_SHORT)
                        else showLyricsDialog()
                    }
                }
            })
            if (currentLyrics.isEmpty()) {
                body.addView(sheetSectionLabel("NO LYRICS LOADED — ADD A .LRC SIDECAR OR TAP FETCH ABOVE"))
            } else {
                val pos = player.currentPosition
                val timed = currentLyrics.first().timeMs >= 0L
                val activeIdx = if (timed) currentLyrics.indexOfLast { it.timeMs <= pos } else -1
                currentLyrics.forEachIndexed { idx, line ->
                    val ts = if (line.timeMs >= 0L) android.text.format.DateUtils.formatElapsedTime(line.timeMs / 1000L) else ""
                    body.addView(sheetChoiceRow(line.text, ts, active = idx == activeIdx) {
                        if (line.timeMs >= 0L) {
                            player.seekTo(line.timeMs)
                            refreshActiveLyricLine()
                        }
                        dlg.dismiss()
                    })
                }
            }
        }
    }

    private fun playFromUserQueue(queue: List<PlaylistEntry>, index: Int) {
        if (queue.isEmpty() || index !in queue.indices) return
        userQueueIndex = index
        currentPlaylist = queue
        currentPlaylistIndex = index
        val item = queue[index]
        play(item.uri, remoteName = item.name, remoteSize = item.size, keepQueue = true)
        library.refreshQueueUi()
    }

    private fun enqueueEntry(entry: PlaylistEntry, next: Boolean) {
        val insertAt = if (next && userQueueIndex in userQueue.indices) {
            userQueueIndex + 1
        } else {
            userQueue.size
        }
        userQueue.add(insertAt, entry)
        library.refreshQueueUi()
        OledToast.show(this, if (next) "Playing next: ${entry.name}" else "Added to queue: ${entry.name}", OledToast.LENGTH_SHORT)
    }

    private fun shuffleCurrentQueue() {
        if (userQueue.size <= 1) return
        val cur = userQueue.getOrNull(userQueueIndex)
        val rest = userQueue.filterIndexed { i, _ -> i != userQueueIndex }.shuffled()
        userQueue = if (cur != null) {
            userQueueIndex = 0
            (listOf(cur) + rest).toMutableList()
        } else {
            userQueue.shuffled().toMutableList()
        }
        library.refreshQueueUi()
    }

    private fun removeQueueIndex(index: Int) {
        if (index !in userQueue.indices) return
        userQueue.removeAt(index)
        if (userQueue.isEmpty()) {
            userQueueIndex = -1
        } else if (index < userQueueIndex) {
            userQueueIndex = (userQueueIndex - 1).coerceAtLeast(0)
        } else if (index == userQueueIndex) {
            userQueueIndex = -1
        }
        library.refreshQueueUi()
    }

    private fun moveQueueItem(from: Int, to: Int) {
        if (from !in userQueue.indices || to !in userQueue.indices || from == to) return
        val item = userQueue.removeAt(from)
        userQueue.add(to, item)
        userQueueIndex = when {
            userQueueIndex == from -> to
            from < userQueueIndex && to >= userQueueIndex -> userQueueIndex - 1
            from > userQueueIndex && to <= userQueueIndex -> userQueueIndex + 1
            else -> userQueueIndex
        }
        library.refreshQueueUi()
    }

    private fun clearQueueKeepCurrent() {
        userQueue.clear()
        userQueueIndex = -1
        library.refreshQueueUi()
    }

    private fun startPreparedMediaSource(mediaSource: MediaSource) {
        shouldRampOnFirstFrame = true
        lastMediaSource = mediaSource
        if (::videoController.isInitialized) videoController.resetDynamicHistory()
        player.setMediaSource(mediaSource)
        player.prepare()
        player.play()
        if (!mini && !screenLocked) {
            setOverlayControlsVisible(true)
            view.showController()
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

    private fun pillBg(fill: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        setStroke(dp(1), PILL_RIM)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun pill(value: String, action: () -> Unit) = label(value, 13f).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(7), dp(14), dp(7))
        background = pillBg(PILL_BG, 20)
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
        if (::pcConnect.isInitialized) pcConnect.stopCameraScanner()
        statsPanel.removeCallbacks(updateStats)
        miniProgress.removeCallbacks(tickMiniProgress)
        if (!(isCurrentMediaFromPc() && player.isPlaying)) {
            stopPcPoll()
        }
        // Audio keeps playing; skip video decoding while nothing is visible
        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        if (!isChangingConfigurations && (!isInPictureInPictureMode || !screenOn)) {
            showVideo(false)
            applyWindowHdr(false)
        }
    }

    override fun onDestroy() {
        audioRampAnimator?.cancel()
        statsPanel.removeCallbacks(updateStats)
        miniProgress.removeCallbacks(tickMiniProgress)
        view.removeCallbacks(issueQueuedSeek)
        view.removeCallbacks(restoreDefaultSeekParams)
        if (::braveRotate.isInitialized) braveRotate.dispose()
        if (::root.isInitialized) OledToast.detach(root)
        if (::videoController.isInitialized) videoController.release()
        orientationListener?.disable()
        stopPcPoll()
        if (isFinishing && !isChangingConfigurations) {
            pcClient.disconnectAllBlocking(350L)
        }
        try {
            contentResolver.unregisterContentObserver(settingsObserver)
        } catch (_: Exception) {
        }
        unregisterReceiver(pipReceiver)
        if (PlaybackService.player === player) {
            PlaybackService.shutdown()
            stopService(Intent(this, PlaybackService::class.java))
        }
        player.release()
        super.onDestroy()
    }
}
