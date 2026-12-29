package com.example.nordplayer

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioManager
import android.net.Uri
import android.opengl.EGL14
import android.opengl.GLES20
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Two-tab OSD stats: Tab 0 = Video/Audio (PotPlayer+LAV+madVR style), Tab 1 = Device/Power. */
@OptIn(UnstableApi::class)
class Stats(private val activity: Activity, private val player: ExoPlayer) {
    var videoDecoder = "not started"
    var videoDecoderIsHardware = false
    var videoActive = false
    var audioDecoder = "not started"
    var audioOutput = "not started"
    var audioSessionId = 0
    var sourceLabel = "Local file"
    var bitstreamHdr: String? = null
    var windowHdrMode = false
    var renderModeLabel = "Mode A (Direct SDR)"
    var shaderPathLabel = "None"
    var shaderPresetLabel = "Medium"
    var shaderLookLabel = "Balanced"
    var shaderBitDepthLabel = "Auto"
    var shaderTargetNits = 200
    var shaderLivePeakNits = 0f
    var fileSize = 0L
        private set
    var displayWidth = 0
    var displayHeight = 0
    var pixelAspectRatio = 1f

    private val glInfo by lazy { readGlInfo() }
    private val clockFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var lastCpu = 0L
    private var lastTime = 0L
    private var lastRendered = 0
    private var lastRenderedTime = 0L
    private var measuredFps = 0f

    fun setFile(uri: Uri, knownSize: Long = -1L, source: String = "Local file") {
        sourceLabel = source
        lastRendered = 0
        lastRenderedTime = 0L
        measuredFps = 0f
        fileSize = if (knownSize >= 0L) {
            knownSize
        } else {
            try {
                activity.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
            } catch (_: Exception) {
                0L
            }
        }
    }

    fun describeOutput(encoding: Int, rate: Int, channelMask: Int) {
        val kind = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> "PCM 16-bit"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24-bit"
            AudioFormat.ENCODING_PCM_32BIT -> "PCM 32-bit"
            AudioFormat.ENCODING_PCM_FLOAT -> "PCM float"
            else -> "encoding $encoding"
        }
        audioOutput = "$kind, $rate Hz, ${Integer.bitCount(channelMask)} ch"
    }

    fun text(title: CharSequence, tab: Int = 0): CharSequence =
        if (tab == 1) deviceText(title) else mediaText(title)

    // Tab 1: Exact PotPlayer + LAV + madVR layout for Video & Audio
    private fun mediaText(title: CharSequence): CharSequence {
        val out = SpannableStringBuilder()
        val white = Color.rgb(240, 240, 245)
        val neonPurple = Color.rgb(206, 126, 255)
        val cyan = Color.rgb(80, 240, 255)
        val green = Color.rgb(110, 245, 115)
        val pink = Color.rgb(255, 120, 215)
        val orange = Color.rgb(255, 175, 55)
        val red = Color.rgb(255, 85, 85)

        fun span(text: String, color: Int) {
            val s = out.length
            out.append(text)
            out.setSpan(ForegroundColorSpan(color), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        fun kv(label: String, value: String, valueColor: Int) {
            span("$label: ", white)
            span(value, valueColor)
        }

        val duration = player.duration.coerceAtLeast(0L)
        val pos = player.currentPosition.coerceAtLeast(0L)
        val buffered = player.bufferedPosition.coerceAtLeast(pos)
        val pct = if (duration > 0) String.format(Locale.US, "%.1f%%", pos * 100.0 / duration) else "0%"

        val c = player.videoDecoderCounters?.also { it.ensureUpdated() }
        if (c != null) {
            val tNow = SystemClock.elapsedRealtime()
            if (lastRenderedTime > 0 && tNow > lastRenderedTime && c.renderedOutputBufferCount >= lastRendered) {
                val dt = (tNow - lastRenderedTime) / 1000f
                if (dt >= 0.4f) {
                    measuredFps = (c.renderedOutputBufferCount - lastRendered) / dt
                    lastRendered = c.renderedOutputBufferCount
                    lastRenderedTime = tNow
                }
            } else {
                lastRendered = c.renderedOutputBufferCount
                lastRenderedTime = tNow
            }
        }

        // PotPlayer top lines
        kv("Filename", title.toString(), neonPurple)
        out.append('\n')
        kv("Local Time", clockFmt.format(Date()), cyan)
        out.append(", ")
        kv("Playback Time", "${time(pos)}/${time(duration)} ($pct)", cyan)
        if (c != null) {
            out.append(", ")
            kv("Frames", "${c.renderedOutputBufferCount}", green)
        }
        out.append('\n')

        val v = player.videoFormat
        val totalFps = if (v != null && v.frameRate > 0) v.frameRate else 0f
        @Suppress("DEPRECATION")
        val display = activity.windowManager.defaultDisplay
        val rangeHz = String.format(Locale.US, "%.2fHz", display.refreshRate)
        val vsyncMs = if (display.refreshRate > 0f) String.format(Locale.US, "%.2fms", 1000f / display.refreshRate) else "?"
        val frameMs = if (totalFps > 0f) String.format(Locale.US, "%.2fms", 1000f / totalFps) else "?"
        kv("Display", "$rangeHz  vsync $vsyncMs, frame $frameMs", cyan)
        out.append("\n\n")

        // LAV Video Decoder block
        kv("Video Codec", if (videoActive) videoDecoder else "OFF (audio-only / background)", if (videoActive) pink else cyan)
        out.append('\n')
        if (v != null) {
            val fps = if (v.frameRate > 0) String.format(Locale.US, "%.3f", v.frameRate) else "?"
            val ar = if (v.height > 0) String.format(Locale.US, "%.2f:1", v.width.toFloat() / v.height) else "?"
            val bitrateKbps = when {
                v.bitrate > 0 -> "${v.bitrate / 1000} kbps"
                fileSize > 0 && duration > 0 -> "${fileSize * 8L / duration} kbps avg"
                else -> "n/a"
            }
            kv("Input", "${codec(v.sampleMimeType)}${v.codecs?.let { " ($it)" } ?: ""}, ${v.width}×${v.height}($ar), FPS: $fps, Bitrate: $bitrateKbps", pink)
            out.append('\n')
            val renW = if (displayWidth > 0) displayWidth else v.width
            val renH = if (displayHeight > 0) displayHeight else v.height
            val outFps = if (measuredFps > 0f) String.format(Locale.US, "%s -> %.1f", fps, measuredFps) else fps
            kv("Output", "${if (videoDecoderIsHardware) "HW" else "SW"}, ${renW}×${renH}, FPS: $outFps", orange)
            out.append('\n')
        } else {
            span("Input: disabled / none\n", orange)
        }

        // Renderer + madVR block
        kv("Renderer", "$renderModeLabel (${if (videoActive) "ACTIVE" else "DISABLED"})", red)
        out.append('\n')
        val peakText = when {
            bitstreamHdr == null && !windowHdrMode -> "SDR bypass"
            shaderLivePeakNits > 0f -> String.format(Locale.US, "%.0f nits (live)", shaderLivePeakNits)
            else -> "static/auto"
        }
        kv("- Shader Path", "$shaderPathLabel  •  $shaderPresetLabel / $shaderLookLabel / $shaderBitDepthLabel", cyan)
        out.append('\n')
        kv("- Tone Map", "Target ${shaderTargetNits} nits  •  Peak: $peakText", cyan)
        out.append('\n')
        kv("- Render Device", glInfo.renderer, pink)
        out.append('\n')
        if (v != null) {
            kv("- Scale", "${v.width}×${v.height} -> ${display.mode.physicalWidth}×${display.mode.physicalHeight}", pink)
            out.append('\n')
        }
        val color = v?.colorInfo
        val matrix = when (color?.colorSpace) {
            C.COLOR_SPACE_BT709 -> "BT.709"
            C.COLOR_SPACE_BT601 -> "BT.601"
            C.COLOR_SPACE_BT2020 -> "BT.2020"
            else -> "untagged (bitstream VUI)"
        }
        val transfer = when (color?.colorTransfer) {
            C.COLOR_TRANSFER_SDR -> "SDR"
            C.COLOR_TRANSFER_ST2084 -> "HDR10 (PQ)"
            C.COLOR_TRANSFER_HLG -> "HDR (HLG)"
            else -> bitstreamHdr?.let { "$it (HEVC SPS)" } ?: "untagged"
        }
        val range = when (color?.colorRange) {
            C.COLOR_RANGE_LIMITED -> "limited range"
            C.COLOR_RANGE_FULL -> "full range"
            else -> "untagged range"
        }
        val depth = if (color != null && color.lumaBitdepth > 0) "${color.lumaBitdepth}-bit" else if (bitstreamHdr != null) "10-bit" else "?"
        val hdrTag = if (bitstreamHdr != null || color?.colorTransfer == C.COLOR_TRANSFER_ST2084 || color?.colorTransfer == C.COLOR_TRANSFER_HLG) {
            " • Mode: ${if (windowHdrMode) "HDR" else "SDR"}"
        } else ""
        kv("- Matrix / Transfer", "$matrix, $transfer$hdrTag", orange)
        out.append('\n')
        kv("- Range / Depth", "$range, $depth", orange)
        color?.hdrStaticInfo?.let { parseHdrStaticInfo(it)?.let { m -> out.append(" ($m)") } }
        out.append('\n')
        if (c != null) {
            val avgMs = if (c.videoFrameProcessingOffsetCount > 0) {
                String.format(Locale.US, "%.2fms", c.totalVideoFrameProcessingOffsetUs / 1000.0 / c.videoFrameProcessingOffsetCount)
            } else "n/a"
            kv("- Drop / Repeat", "${c.droppedBufferCount} dropped, ${c.skippedOutputBufferCount} skipped, streak ${c.maxConsecutiveDroppedBufferCount}", if (c.droppedBufferCount > 0) orange else pink)
            out.append('\n')
            kv("- Decoder Queue", "in=${c.queuedInputBufferCount}, buf=${buffered - pos}ms, avg offset $avgMs", cyan)
            out.append('\n')
        }
        out.append('\n')

        // LAV Audio Decoder block
        val a: Format? = player.audioFormat
        kv("Audio Codec", audioDecoder, red)
        out.append('\n')
        if (a != null) {
            val br = if (a.bitrate > 0) ", ${a.bitrate / 1000} kbps" else ""
            val lang = a.language?.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
            kv("Input", "${codec(a.sampleMimeType)}$lang, ${a.sampleRate} Hz, ${a.channelCount} ch$br", pink)
            out.append('\n')
        }
        kv("Output", audioOutput, pink)
        out.append('\n')
        val audioMgr = activity.getSystemService(AudioManager::class.java)
        val vol = audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        kv("- Buffer / Vol", "${buffered - pos}ms, Vol ${vol * 100 / maxVol}%", cyan)
        out.append('\n')

        val groups = player.currentTracks.groups
        val vCount = groups.filter { it.type == C.TRACK_TYPE_VIDEO }.sumOf { it.length }
        val aCount = groups.filter { it.type == C.TRACK_TYPE_AUDIO }.sumOf { it.length }
        val sCount = groups.filter { it.type == C.TRACK_TYPE_TEXT }.sumOf { it.length }
        val activeSub = groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.isSelected }?.let { g ->
            val idx = (0 until g.length).firstOrNull { g.isTrackSelected(it) } ?: 0
            val f = g.getTrackFormat(idx)
            "${f.sampleMimeType?.substringAfter('/') ?: "sub"} (${f.language ?: "und"})"
        } ?: "Off"
        kv("Sub / Tracks", "$activeSub  (${vCount}V / ${aCount}A / ${sCount}S)", neonPurple)
        return out
    }

    // Tab 2: Phone, SoC, battery, thermal, memory, display caps, GPU/GL, source
    private fun deviceText(title: CharSequence): CharSequence {
        val out = SpannableStringBuilder()
        val white = Color.rgb(240, 240, 245)
        val neonPurple = Color.rgb(206, 126, 255)
        val cyan = Color.rgb(80, 240, 255)
        val green = Color.rgb(110, 245, 115)
        val pink = Color.rgb(255, 120, 215)
        val red = Color.rgb(255, 85, 85)

        fun span(text: String, color: Int) {
            val s = out.length
            out.append(text)
            out.setSpan(ForegroundColorSpan(color), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        fun kv(label: String, value: String, valueColor: Int) {
            span("$label: ", white)
            span(value, valueColor)
            out.append('\n')
        }

        kv("Device", "${Build.MANUFACTURER} ${Build.MODEL}", neonPurple)
        if (Build.VERSION.SDK_INT >= 31) {
            kv("SoC", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}", neonPurple)
        }
        kv("OS", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", neonPurple)
        out.append('\n')

        val cpu = Process.getElapsedCpuTime()
        val now = SystemClock.elapsedRealtime()
        val cores = Runtime.getRuntime().availableProcessors()
        val load = if (lastTime == 0L) 0 else (100 * (cpu - lastCpu) / ((now - lastTime) * cores).coerceAtLeast(1))
        lastCpu = cpu
        lastTime = now
        val rt = Runtime.getRuntime()
        val heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val heapMaxMb = rt.maxMemory() / (1024 * 1024)
        val memInfo = ActivityManager.MemoryInfo()
        activity.getSystemService(ActivityManager::class.java).getMemoryInfo(memInfo)

        kv("App CPU", "$load% of $cores cores", green)
        kv("App RAM", "${Debug.getPss() / 1024} MB PSS, heap $heapMb/$heapMaxMb MB", green)
        kv("Device RAM", "${memInfo.availMem / (1024 * 1024)} MB free / ${memInfo.totalMem / (1024 * 1024)} MB total", green)
        out.append('\n')

        val bat = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val voltage = bat?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val charging = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)?.let {
            it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
        } ?: false
        val bm = activity.getSystemService(BatteryManager::class.java)
        val currentUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val currentMa = if (currentUa != Int.MIN_VALUE && currentUa != 0) "${currentUa / 1000} mA" else "n/a"

        kv("Battery", "${if (level >= 0) "${level * 100 / scale}%" else "?"}${if (charging) " (charging)" else ""}", green)
        val voltText = if (voltage in 1..20) "${voltage} V" else "${voltage} mV"
        kv("Temp / Power", "${temp / 10.0}°C, $voltText, $currentMa", if (temp >= 420) red else green)
        if (Build.VERSION.SDK_INT >= 29) {
            val pm = activity.getSystemService(PowerManager::class.java)
            val th = when (pm.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "NONE"
                PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                else -> "EMERGENCY"
            }
            kv("Thermal", th, if (pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) red else green)
        }
        out.append('\n')

        @Suppress("DEPRECATION")
        val display = activity.windowManager.defaultDisplay
        val modes = display.supportedModes.map { it.refreshRate.toInt() }.distinct().sorted().joinToString("/")
        kv("Screen", "${display.mode.physicalWidth}×${display.mode.physicalHeight} @ ${display.refreshRate.toInt()} Hz ($modes)", cyan)
        val hdrTypes = if (Build.VERSION.SDK_INT >= 26) {
            @Suppress("DEPRECATION")
            val caps = display.hdrCapabilities
            val names = caps.supportedHdrTypes.map {
                when (it) {
                    Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "DV"
                    Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                    Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
                    Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                    else -> "t$it"
                }
            }.joinToString(", ").ifEmpty { "SDR only" }
            val lum = if (caps.desiredMaxLuminance > 0f) {
                String.format(Locale.US, " (%.2f–%.0f nits)", caps.desiredMinLuminance, caps.desiredMaxLuminance)
            } else ""
            "$names$lum"
        } else "unknown"
        kv("HDR Caps", "$hdrTypes, WCG=${if (display.isWideColorGamut) "Yes" else "No"}", cyan)
        kv("GPU", "${glInfo.renderer} (${glInfo.vendor})", pink)
        kv("OpenGL", glInfo.version, pink)
        out.append('\n')

        kv("Source", sourceLabel, cyan)
        if (fileSize > 0) kv("File Size", Formatter.formatShortFileSize(activity, fileSize), cyan)
        kv("Container", player.videoFormat?.containerMimeType ?: "unknown", cyan)
        kv("Audio Session", "#$audioSessionId  •  seekable=${player.isCurrentMediaItemSeekable}", cyan)
        kv("Speed / Loop", "${player.playbackParameters.speed}× • ${if (player.repeatMode == Player.REPEAT_MODE_ONE) "Loop ON" else "Loop OFF"}", cyan)
        if (out.isNotEmpty() && out[out.length - 1] == '\n') out.delete(out.length - 1, out.length)
        return out
    }

    private fun parseHdrStaticInfo(bytes: ByteArray): String? {
        if (bytes.size < 25 || bytes[0].toInt() != 0) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val maxDisp = buf.getShort(17).toInt() and 0xFFFF
        val minDisp = (buf.getShort(19).toInt() and 0xFFFF) * 0.0001
        val maxCll = buf.getShort(21).toInt() and 0xFFFF
        val maxFall = buf.getShort(23).toInt() and 0xFFFF
        val parts = mutableListOf<String>()
        if (maxDisp > 0) parts += String.format(Locale.US, "master %.0f/%.4f", maxDisp.toFloat(), minDisp)
        if (maxCll > 0) parts += "MaxCLL $maxCll"
        if (maxFall > 0) parts += "MaxFALL $maxFall"
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun time(ms: Long) = DateUtils.formatElapsedTime(ms / 1000)

    private fun codec(mime: String?) = when (mime) {
        "video/hevc" -> "HEVC"
        "video/avc" -> "H.264"
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/dolby-vision" -> "Dolby Vision"
        "audio/eac3" -> "DD+"
        "audio/eac3-joc" -> "DD+ Atmos"
        "audio/ac3" -> "AC3"
        "audio/true-hd" -> "TrueHD"
        "audio/vnd.dts" -> "DTS"
        "audio/vnd.dts.hd" -> "DTS-HD"
        "audio/flac" -> "FLAC"
        "audio/opus" -> "Opus"
        "audio/mp4a-latm" -> "AAC"
        null -> "unknown"
        else -> mime.substringAfter('/')
    }

    private data class GlInfo(val renderer: String, val vendor: String, val version: String)

    private fun readGlInfo(): GlInfo = try {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(d, version, 0, version, 1)
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(
            d,
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            ),
            0, configs, 0, 1, count, 0
        )
        val context = EGL14.eglCreateContext(
            d, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        val surface = EGL14.eglCreatePbufferSurface(
            d, configs[0],
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(d, surface, surface, context)
        val info = GlInfo(
            renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown",
            vendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "unknown",
            version = GLES20.glGetString(GLES20.GL_VERSION) ?: "unknown"
        )
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(d, surface)
        EGL14.eglDestroyContext(d, context)
        info
    } catch (_: Exception) {
        GlInfo("unknown", "unknown", "unknown")
    }
}
