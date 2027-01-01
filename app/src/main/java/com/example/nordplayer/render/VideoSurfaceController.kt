package com.example.nordplayer.render

import android.app.Activity
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.exoplayer.ExoPlayer

/**
 * Owns the video SurfaceView. Each backend change gets a fresh SurfaceView.
 * Switching between the two GPU backends never touches the decoder: it keeps drawing into the
 * same texture and only the output surface is replaced, so HDR/SDR swaps work while paused too.
 */
class VideoSurfaceController(
    private val activity: Activity,
    private val container: FrameLayout,
    private val player: ExoPlayer,
    private val onStatusChanged: () -> Unit,
    private val onFallback: () -> Unit
) {
    var activeBackend: RenderBackend = RenderBackend.DIRECT
        private set
    private var glFailed = false
    private var glHdrFailed = false

    private val glThread = GlRenderThread(
        onReady = { activity.runOnUiThread { if (!activity.isDestroyed) onStatusChanged() } },
        onFatalError = { reason ->
            activity.runOnUiThread {
                Log.w(TAG, "GPU path failed: $reason")
                glFailed = true
                if (!activity.isDestroyed) onFallback()
            }
        }
    )

    private var surfaceView: SurfaceView? = null
    private var callback: SurfaceHolder.Callback? = null
    private var mini = false
    private var playerUsesGl = false

    val glWorks: Boolean get() = !glFailed && glThread.awaitInit()
    val glHdrWorks: Boolean get() = !glHdrFailed && glWorks && glThread.hdrSurfaceSupported
    val shaderPath: ShaderPath get() = glThread.shaderPath
    val computeAvailable: Boolean get() = glThread.computeAvailable

    private var headroom = 0f

    /** 0 = leave it to the system. */
    fun setHdrHeadroom(value: Float) {
        headroom = value
        if (android.os.Build.VERSION.SDK_INT >= 35) surfaceView?.setDesiredHdrHeadroom(value)
    }

    fun updateMetadata(meta: HdrColorMetadata) = glThread.updateMetadata(meta)
    fun updateSettings(settings: VideoSettings, hdrPeakNits: Float) = glThread.updateSettings(settings, hdrPeakNits)
    fun updateVideoSize(w: Int, h: Int) = glThread.updateVideoSize(w, h)
    fun updateFrameTimestamp(releaseTimeNs: Long) = glThread.updateFrameTimestamp(releaseTimeNs)
    fun updateFrameRateHint(fps: Float) = glThread.updateFrameRateHint(fps)
    fun resetDynamicHistory() = glThread.resetDynamicHistory()
    fun forceRedraw() = glThread.forceRedraw()
    fun pollStatsPeakNitsAsync(onResult: (Float) -> Unit) = glThread.pollStatsPeakNitsAsync(onResult)

    fun apply(backend: RenderBackend, isMiniOverlay: Boolean, force: Boolean = false) {
        if (!force && backend == activeBackend && isMiniOverlay == mini && surfaceView != null) {
            glThread.forceRedraw()
            return
        }
        val gl = backend != RenderBackend.DIRECT
        if (!gl || !playerUsesGl) {
            player.clearVideoSurface()
            playerUsesGl = false
        }
        glThread.detachWindowSurfaceSync()
        removeSurfaceView()
        activeBackend = backend
        mini = isMiniOverlay

        val sv = SurfaceView(activity).apply { setZOrderMediaOverlay(isMiniOverlay) }
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (surfaceView === sv) attach(sv, holder, backend)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (surfaceView === sv && gl) glThread.resizeWindowSurface(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (surfaceView !== sv) return
                player.clearVideoSurface()
                playerUsesGl = false
                glThread.detachWindowSurfaceSync()
            }
        }
        surfaceView = sv
        callback = cb
        setHdrHeadroom(headroom)
        sv.holder.addCallback(cb)
        container.addView(
            sv, 0,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        Log.i(TAG, "video output -> ${backend.name} mini=$isMiniOverlay")
        onStatusChanged()
    }

    private fun attach(sv: SurfaceView, holder: SurfaceHolder, backend: RenderBackend) {
        val surface = holder.surface
        if (!surface.isValid) return
        if (backend == RenderBackend.DIRECT) {
            playerUsesGl = false
            player.setVideoSurface(surface)
            return
        }
        val hdr = backend == RenderBackend.GL_HDR
        val input = glThread.getOrCreateInputSurface()
        if (input == null || !glThread.attachWindowSurface(surface, sv.width.coerceAtLeast(1), sv.height.coerceAtLeast(1), hdr)) {
            Log.w(TAG, "could not create ${backend.name} surface, falling back")
            if (hdr) glHdrFailed = true else glFailed = true
            sv.post { onFallback() }
            return
        }
        if (!playerUsesGl) {
            glThread.resetDynamicHistory()
            player.setVideoSurface(input)
            playerUsesGl = true
            // A paused decoder has not drawn into the new texture yet
            if (!player.playWhenReady) player.seekTo(player.currentPosition)
        } else {
            glThread.forceRedraw()
        }
    }

    private fun removeSurfaceView() {
        val old = surfaceView ?: return
        callback?.let { old.holder.removeCallback(it) }
        surfaceView = null
        callback = null
        (old.parent as? ViewGroup)?.removeView(old)
    }

    fun release() {
        player.clearVideoSurface()
        playerUsesGl = false
        glThread.detachWindowSurfaceSync()
        removeSurfaceView()
        glThread.release()
    }

    private companion object {
        const val TAG = "AnyVideo"
    }
}
