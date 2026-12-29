package com.example.nordplayer.render

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.exoplayer.ExoPlayer

enum class ActiveRenderMode(val label: String) {
    MODE_A_NATIVE_HDR("Mode A (Native 10-bit HDR)"),
    MODE_A_NATIVE_SDR("Mode A (Direct SDR)"),
    MODE_B_CUSTOM_SHADER("Mode B (Custom Shader SDR)"),
    FALLBACK_DIRECT("Fallback (Direct SurfaceView)")
}

/**
 * Manages fresh SurfaceView swaps per mode so MediaCodec and EGL NEVER share a BufferQueue,
 * maintains a warm EGLContext via GlRenderThread, and strictly clamps HDR headroom to 1.0f +
 * COLOR_MODE_DEFAULT whenever leaving fullscreen Mode A HDR (Mode B, Mini-Player, Home,
 * onPause, onStop, onDestroy).
 */
class VideoSurfaceController(
    private val activity: Activity,
    private val container: FrameLayout,
    private val player: ExoPlayer,
    private val onStatusChanged: (mode: ActiveRenderMode, path: ShaderPath, computeOk: Boolean) -> Unit
) {
    private val glThread = GlRenderThread(
        onShaderPathReady = { path, computeOk ->
            onStatusChanged(activeMode, path, computeOk)
        },
        onFatalGlError = { reason ->
            Log.w(TAG, "GL shader fatal fallback -> Mode A direct: $reason")
            activity.runOnUiThread {
                if (!activity.isDestroyed && activeMode == ActiveRenderMode.MODE_B_CUSTOM_SHADER) {
                    applyMode(ActiveRenderMode.FALLBACK_DIRECT, allowHdrHeadroom = false)
                }
            }
        }
    )

    var activeMode: ActiveRenderMode = ActiveRenderMode.MODE_A_NATIVE_SDR
        private set
    private var currentSurfaceView: SurfaceView? = null
    private var currentCallback: SurfaceHolder.Callback? = null
    private var lastHeadroom: Float = -1f
    private var lastColorMode: Int = -1
    private var activeMetadata: HdrColorMetadata = HdrColorMetadata.DEFAULT_SDR
    private var activeSettings: MadvrSettings = MadvrSettings.load(activity)

    fun getCurrentSurfaceView(): SurfaceView? = currentSurfaceView
    fun getShaderPath(): ShaderPath = glThread.shaderPath
    fun isComputeAvailable(): Boolean = glThread.computeAvailable
    fun getLivePeakNits(): Float = glThread.livePeakNits

    fun updateMetadata(meta: HdrColorMetadata) {
        activeMetadata = meta
        glThread.updateMetadata(meta)
    }

    fun updateSettings(settings: MadvrSettings) {
        activeSettings = settings
        glThread.updateSettings(settings)
    }

    fun updateVideoSize(w: Int, h: Int) {
        glThread.updateVideoSize(w, h)
    }

    fun updateFrameTimestamp(releaseTimeNs: Long) {
        glThread.updateFrameTimestamp(releaseTimeNs)
    }

    fun updateFrameRateHint(fpsTimesSpeed: Float) {
        if (activeMode == ActiveRenderMode.MODE_B_CUSTOM_SHADER) {
            glThread.updateFrameRateHint(fpsTimesSpeed)
        }
    }

    fun resetDynamicHistory() {
        glThread.resetDynamicHistory()
    }

    fun pollStatsPeakNitsAsync(onResult: (Float) -> Unit) {
        glThread.pollStatsPeakNitsAsync(onResult)
    }

    /** Public API 35+ SurfaceView.setDesiredHdrHeadroom + Window colorMode clamp. */
    fun enforceHeadroom(allowNativeHdr: Boolean) {
        val targetHeadroom = if (allowNativeHdr) 0f else 1.0f
        val targetColorMode = if (allowNativeHdr) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT

        if (Build.VERSION.SDK_INT >= 26 && lastColorMode != targetColorMode) {
            lastColorMode = targetColorMode
            try {
                if (activity.window.colorMode != targetColorMode) {
                    activity.window.colorMode = targetColorMode
                }
            } catch (_: Exception) {
            }
        }
        if (Build.VERSION.SDK_INT >= 35) {
            val sv = currentSurfaceView
            if (sv != null) {
                try {
                    sv.setDesiredHdrHeadroom(targetHeadroom)
                } catch (_: Exception) {
                }
            }
            if (lastHeadroom != targetHeadroom) {
                lastHeadroom = targetHeadroom
                try {
                    activity.window.desiredHdrHeadroom = targetHeadroom
                } catch (_: Exception) {
                }
            }
        }
    }

    fun applyMode(target: ActiveRenderMode, allowHdrHeadroom: Boolean, forceRecreate: Boolean = false) {
        val useShader = (target == ActiveRenderMode.MODE_B_CUSTOM_SHADER)
        if (!forceRecreate && target == activeMode && currentSurfaceView != null) {
            enforceHeadroom(allowHdrHeadroom && !useShader && activeMetadata.isHdr)
            if (useShader) {
                glThread.updateMetadata(activeMetadata)
                glThread.updateSettings(activeSettings)
            }
            return
        }

        // 1. Detach ExoPlayer from old surface cleanly
        player.clearVideoSurface()

        // 2. Synchronously destroy ONLY the window EGLSurface (keeps warm EGLContext + 1x1 Pbuffer)
        glThread.detachWindowSurfaceSync(1500L)

        // 3. Remove old SurfaceView completely so Producer BufferQueue is NEVER reused across modes
        removeOldSurfaceView()

        activeMode = target
        enforceHeadroom(allowHdrHeadroom && !useShader && activeMetadata.isHdr)

        // 4. Create a fresh SurfaceView and attach either MediaCodec directly or EGL shader thread
        val freshSv = SurfaceView(activity)
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (currentSurfaceView !== freshSv) return
                attachSurfaceForMode(freshSv, holder, target, allowHdrHeadroom)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (currentSurfaceView !== freshSv) return
                if (target == ActiveRenderMode.MODE_B_CUSTOM_SHADER) {
                    glThread.resizeWindowSurface(width, height)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (currentSurfaceView !== freshSv) return
                player.clearVideoSurface()
                if (target == ActiveRenderMode.MODE_B_CUSTOM_SHADER) {
                    glThread.detachWindowSurfaceSync(1500L)
                }
            }
        }
        currentSurfaceView = freshSv
        currentCallback = cb
        freshSv.holder.addCallback(cb)
        container.addView(freshSv, 0, lp)
        if (Build.VERSION.SDK_INT >= 35) {
            try {
                freshSv.setDesiredHdrHeadroom(if (allowHdrHeadroom && !useShader && activeMetadata.isHdr) 0f else 1.0f)
            } catch (_: Exception) {
            }
        }
        onStatusChanged(target, glThread.shaderPath, glThread.computeAvailable)
        Log.i(TAG, "SurfaceView swapped -> $target (allowHdr=$allowHdrHeadroom, shaderPath=${glThread.shaderPath})")
    }

    private fun attachSurfaceForMode(
        sv: SurfaceView,
        holder: SurfaceHolder,
        mode: ActiveRenderMode,
        allowHdrHeadroom: Boolean
    ) {
        val surface = holder.surface
        if (!surface.isValid) return
        if (mode == ActiveRenderMode.MODE_B_CUSTOM_SHADER) {
            val w = sv.width.takeIf { it > 0 } ?: 1
            val h = sv.height.takeIf { it > 0 } ?: 1
            val input = glThread.getOrCreateInputSurface()
            if (input == null || !glThread.attachWindowSurface(surface, w, h)) {
                Log.w(TAG, "Mode B EGL attach failed; falling back to direct SurfaceView")
                enforceHeadroom(false)
                player.setVideoSurface(surface)
                activeMode = ActiveRenderMode.FALLBACK_DIRECT
                onStatusChanged(activeMode, glThread.shaderPath, glThread.computeAvailable)
                return
            }
            enforceHeadroom(false)
            glThread.updateMetadata(activeMetadata)
            glThread.updateSettings(activeSettings)
            glThread.resetDynamicHistory()
            player.setVideoSurface(input)
        } else {
            enforceHeadroom(allowHdrHeadroom && activeMetadata.isHdr)
            player.setVideoSurface(surface)
        }
    }

    private fun removeOldSurfaceView() {
        val old = currentSurfaceView
        val oldCb = currentCallback
        currentSurfaceView = null
        currentCallback = null
        if (old != null) {
            if (oldCb != null) {
                try { old.holder.removeCallback(oldCb) } catch (_: Exception) {}
            }
            (old.parent as? ViewGroup)?.removeView(old)
        }
    }

    fun release() {
        enforceHeadroom(false)
        player.clearVideoSurface()
        glThread.detachWindowSurfaceSync(1500L)
        removeOldSurfaceView()
        glThread.release()
    }

    companion object {
        private const val TAG = "AnyVideo"
    }
}
