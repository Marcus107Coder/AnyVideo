package com.example.nordplayer.render

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES31
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated EGL14 + GLES 3.1 render thread (warm context + 1x1 Pbuffer retained in Mode A).
 * - NO EGL_GL_COLORSPACE_SRGB_KHR (prevents double-gamma washed-out output)
 * - NO 10-bit PQ EGL surface in Mode B (always RGBA8 { EGL14.EGL_NONE })
 * - NO EGL_RECORDABLE_ANDROID (crashes older Samsung OneUI)
 * - Renders ONLY on SurfaceTexture.onFrameAvailable() (coalesced, NEVER glFinish())
 * - Calls EGLExt.eglPresentationTimeANDROID ONLY when |releaseTimeNs - System.nanoTime()| < 500ms
 */
class GlRenderThread(
    private val onShaderPathReady: (path: ShaderPath, computeOk: Boolean) -> Unit,
    private val onFatalGlError: (reason: String) -> Unit
) {
    private val thread = HandlerThread("AnyVideoGlRender").apply { start() }
    private val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var attachedWindowSurface: Surface? = null

    private var oesTexId = 0
    private var inputTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null
        private set

    private val shader = HdrShaderProgram()
    private val dynamicPass = DynamicToneMapPass()
    private val stMatrix = FloatArray(16)

    @Volatile var shaderPath: ShaderPath = ShaderPath.NONE
        private set
    @Volatile var computeAvailable: Boolean = false
        private set
    @Volatile var livePeakNits: Float = 0f
        private set

    private val frameAvailable = AtomicBoolean(false)
    private val hasReceivedFrame = AtomicBoolean(false)
    private val renderActive = AtomicBoolean(false)
    private val isReleased = AtomicBoolean(false)
    private val preferOesFallback = AtomicBoolean(false)
    private val winWidth = AtomicInteger(0)
    private val winHeight = AtomicInteger(0)
    private val videoWidth = AtomicInteger(0)
    private val videoHeight = AtomicInteger(0)
    private val pendingReleaseTimeNs = AtomicLong(0L)
    private var frameCounter = 0

    private val metadataRef = AtomicReference(HdrColorMetadata.DEFAULT_SDR)
    private val settingsRef = AtomicReference(MadvrSettings())
    @Volatile private var currentFpsSpeed = 0f

    private val initDone = CountDownLatch(1)
    @Volatile private var initSucceeded = false

    init {
        handler.post {
            initSucceeded = initEglAndShaders()
            initDone.countDown()
        }
    }

    fun awaitInit(timeoutMs: Long = 1500L): Boolean {
        return try {
            initDone.await(timeoutMs, TimeUnit.MILLISECONDS) && initSucceeded && shader.hasWorkingMainProgram()
        } catch (_: InterruptedException) {
            false
        }
    }

    fun getOrCreateInputSurface(): Surface? {
        if (!awaitInit()) return null
        return inputSurface
    }

    fun updateMetadata(meta: HdrColorMetadata) {
        metadataRef.set(meta)
    }

    fun updateSettings(settings: MadvrSettings) {
        settingsRef.set(settings)
        // Re-render latest frame smoothly if Mode B is active (e.g. live slider drag!)
        if (renderActive.get() && windowSurface !== EGL14.EGL_NO_SURFACE && !isReleased.get()) {
            handler.post { renderFrameIfReady(forceRedraw = true) }
        }
    }

    fun updateVideoSize(w: Int, h: Int) {
        videoWidth.set(w)
        videoHeight.set(h)
    }

    fun updateFrameTimestamp(releaseTimeNs: Long) {
        pendingReleaseTimeNs.set(releaseTimeNs)
    }

    fun updateFrameRateHint(fpsTimesSpeed: Float) {
        currentFpsSpeed = fpsTimesSpeed
        val s = attachedWindowSurface
        if (Build.VERSION.SDK_INT >= 30 && s != null && s.isValid && renderActive.get() && fpsTimesSpeed > 1f) {
            try {
                s.setFrameRate(
                    fpsTimesSpeed,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                )
            } catch (_: Exception) {
            }
        }
    }

    fun resetDynamicHistory() {
        dynamicPass.requestHistoryReset()
    }

    /** Called max 1x/sec ONLY when Stats OSD is open. */
    fun pollStatsPeakNitsAsync(onResult: (Float) -> Unit) {
        if (!renderActive.get() || !computeAvailable || isReleased.get()) return
        handler.post {
            if (!renderActive.get() || windowSurface === EGL14.EGL_NO_SURFACE) return@post
            val nits = dynamicPass.readBackPeakNitsForStatsOnly()
            livePeakNits = nits
            onResult(nits)
        }
    }

    fun attachWindowSurface(surface: Surface, width: Int, height: Int): Boolean {
        if (!awaitInit() || isReleased.get()) return false
        winWidth.set(width)
        winHeight.set(height)
        val latch = CountDownLatch(1)
        var ok = false
        handler.post {
            ok = attachWindowInternal(surface, width, height)
            latch.countDown()
        }
        return try {
            latch.await(1500L, TimeUnit.MILLISECONDS) && ok
        } catch (_: InterruptedException) {
            false
        }
    }

    /** Ensures the EGL viewport stays in sync when SurfaceView resizes after rotation. */
    fun resizeWindowSurface(width: Int, height: Int) {
        winWidth.set(width)
        winHeight.set(height)
        if (renderActive.get() && windowSurface !== EGL14.EGL_NO_SURFACE && !isReleased.get()) {
            handler.post { renderFrameIfReady(forceRedraw = true) }
        }
    }

    /** Synchronously detaches ONLY the window EGLSurface (keeps warm EGLContext + 1x1 Pbuffer). */
    fun detachWindowSurfaceSync(timeoutMs: Long = 1500L) {
        if (isReleased.get()) return
        val latch = CountDownLatch(1)
        handler.post {
            detachWindowInternal()
            latch.countDown()
        }
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "detachWindowSurfaceSync timed out after ${timeoutMs}ms")
            }
        } catch (_: InterruptedException) {
        }
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        handler.post {
            renderActive.set(false)
            detachWindowInternal()
            try {
                shader.release()
                dynamicPass.release()
                inputSurface?.release()
                inputSurface = null
                inputTexture?.setOnFrameAvailableListener(null)
                inputTexture?.release()
                inputTexture = null
                if (oesTexId != 0) {
                    GLES31.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                    oesTexId = 0
                }
                if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (pbufferSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                    if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (e: Exception) {
                Log.w(TAG, "GL release error: ${e.message}")
            } finally {
                pbufferSurface = EGL14.EGL_NO_SURFACE
                eglContext = EGL14.EGL_NO_CONTEXT
                eglDisplay = EGL14.EGL_NO_DISPLAY
                latch.countDown()
            }
        }
        try {
            latch.await(1500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        thread.quitSafely()
    }

    private fun initEglAndShaders(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) {
            onFatalGlError("eglGetDisplay failed")
            return false
        }
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) {
            onFatalGlError("eglInitialize failed")
            return false
        }

        // Strict RGBA8 config; NO EGL_RECORDABLE_ANDROID, NO 10-bit PQ surface in Mode B
        val cfgAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numCfg, 0) || numCfg[0] <= 0 || configs[0] == null) {
            onFatalGlError("eglChooseConfig RGBA8 ES3 failed")
            return false
        }
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext === EGL14.EGL_NO_CONTEXT) {
            onFatalGlError("eglCreateContext ES3 failed")
            return false
        }

        val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs, 0)
        if (pbufferSurface === EGL14.EGL_NO_SURFACE) {
            onFatalGlError("eglCreatePbufferSurface 1x1 failed")
            return false
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            onFatalGlError("eglMakeCurrent pbuffer failed")
            return false
        }

        val tex = IntArray(1)
        GLES31.glGenTextures(1, tex, 0)
        oesTexId = tex[0]
        GLES31.glBindTexture(HdrShaderProgram.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES31.glTexParameteri(HdrShaderProgram.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(HdrShaderProgram.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(HdrShaderProgram.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(HdrShaderProgram.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTexId)
        st.setOnFrameAvailableListener({
            frameAvailable.set(true)
            if (renderActive.get() && !isReleased.get()) {
                handler.post { renderFrameIfReady(forceRedraw = false) }
            }
        }, handler)
        inputTexture = st
        inputSurface = Surface(st)

        shaderPath = shader.compileAll()
        if (shaderPath == ShaderPath.NONE) {
            onFatalGlError("No HDR shader program compiled")
            return false
        }
        // Try primary GL_EXT_YUV_target first on all GPUs; automatically fall back to samplerExternalOES on GL error
        preferOesFallback.set(shaderPath == ShaderPath.EXTERNAL_OES)
        computeAvailable = dynamicPass.init()
        onShaderPathReady(shaderPath, computeAvailable)
        Log.i(TAG, "EGL14 warm context ready (renderer=${GLES31.glGetString(GLES31.GL_RENDERER)}, path=$shaderPath, compute=$computeAvailable, statsSsbo=${dynamicPass.statsSsbo})")
        return true
    }

    private fun attachWindowInternal(surface: Surface, width: Int, height: Int): Boolean {
        if (!surface.isValid || eglDisplay === EGL14.EGL_NO_DISPLAY || eglConfig == null) return false
        detachWindowInternal()
        // NEVER pass EGL_GL_COLORSPACE_SRGB_KHR; use { EGL14.EGL_NONE } only!
        val wsAttribs = intArrayOf(EGL14.EGL_NONE)
        windowSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, wsAttribs, 0)
        if (windowSurface === EGL14.EGL_NO_SURFACE) {
            val err = EGL14.eglGetError()
            Log.w(TAG, "eglCreateWindowSurface failed: 0x${err.toString(16)}")
            return false
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, windowSurface, windowSurface, eglContext)) {
            EGL14.eglDestroySurface(eglDisplay, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
            return false
        }
        EGL14.eglSwapInterval(eglDisplay, 0)
        attachedWindowSurface = surface
        winWidth.set(width)
        winHeight.set(height)
        renderActive.set(true)
        dynamicPass.requestHistoryReset()
        if (Build.VERSION.SDK_INT >= 30 && currentFpsSpeed > 1f) {
            updateFrameRateHint(currentFpsSpeed)
        }
        Log.i(TAG, "EGL window surface attached (${width}x${height})")
        return true
    }

    private fun detachWindowInternal() {
        renderActive.set(false)
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY && pbufferSurface !== EGL14.EGL_NO_SURFACE && eglContext !== EGL14.EGL_NO_CONTEXT) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
        }
        if (windowSurface !== EGL14.EGL_NO_SURFACE && eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
        }
        attachedWindowSurface = null
    }

    private fun renderFrameIfReady(forceRedraw: Boolean) {
        if (!renderActive.get() || windowSurface === EGL14.EGL_NO_SURFACE || isReleased.get()) return
        val st = inputTexture ?: return

        val hadNewFrame = frameAvailable.getAndSet(false)
        if (!hadNewFrame && (!forceRedraw || !hasReceivedFrame.get())) return
        if (hadNewFrame) {
            try {
                // Coalesce queued frames implicitly via latest updateTexImage()
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
                hasReceivedFrame.set(true)
            } catch (e: Exception) {
                Log.w(TAG, "updateTexImage failed: ${e.message}")
                return
            }
        } else if (hasReceivedFrame.get()) {
            try {
                st.getTransformMatrix(stMatrix)
            } catch (_: Exception) {
            }
        }

        // Always query actual physical EGL surface dimensions (prevents stride/rotation glitch on mini-player shrink)
        val ew = IntArray(1)
        val eh = IntArray(1)
        EGL14.eglQuerySurface(eglDisplay, windowSurface, EGL14.EGL_WIDTH, ew, 0)
        EGL14.eglQuerySurface(eglDisplay, windowSurface, EGL14.EGL_HEIGHT, eh, 0)
        val sw = ew[0].takeIf { it > 0 } ?: winWidth.get().coerceAtLeast(1)
        val sh = eh[0].takeIf { it > 0 } ?: winHeight.get().coerceAtLeast(1)
        val vw = videoWidth.get()
        val vh = videoHeight.get()
        val meta = metadataRef.get()
        val settings = settingsRef.get()
        val useDynamic = meta.isHdr && computeAvailable && settings.qualityPreset != QualityPreset.LOW
        val useCas = settings.qualityPreset == QualityPreset.HIGH &&
            shader.hasCasProgram() &&
            vw in 1 until sw && vh > 0

        val frameSeed = (++frameCounter and 0xFF).toFloat()

        GLES31.glDisable(GLES31.GL_DEPTH_TEST)
        GLES31.glDisable(GLES31.GL_CULL_FACE)
        GLES31.glDisable(GLES31.GL_BLEND)
        // Drain any stale GL error before drawing this frame
        while (GLES31.glGetError() != GLES31.GL_NO_ERROR) {}

        // Step 1: Dynamic 64-bin compute analysis (NO glReadPixels!)
        val dynOk = if (useDynamic) {
            dynamicPass.runAnalysis(shader, oesTexId, stMatrix, meta, preferOesFallback.get())
        } else false
        val postDynErr = GLES31.glGetError()
        if (postDynErr != GLES31.GL_NO_ERROR && frameCounter <= 3) {
            Log.w(TAG, "GL error after dynamicPass: 0x${postDynErr.toString(16)}")
        }

        // Step 2: Tone-mapped Main Pass (optional 2-pass smart CAS when videoWidth < surfaceWidth && HIGH)
        var rendered = false
        if (useCas) {
            val casTarget = dynamicPass.ensureCasFbo(sw, sh)
            if (casTarget != null) {
                val (casFbo, casTex) = casTarget
                GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, casFbo)
                GLES31.glViewport(0, 0, sw, sh)
                rendered = shader.drawMainPass(
                    oesTexId, stMatrix, meta, settings,
                    dynOk, dynamicPass.statsSsbo, frameSeed,
                    outputLinearForCas = true,
                    preferOesFallback = preferOesFallback.get()
                )
                GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
                GLES31.glViewport(0, 0, sw, sh)
                GLES31.glClearColor(0f, 0f, 0f, 1f)
                GLES31.glClear(GLES31.GL_COLOR_BUFFER_BIT)
                if (rendered) {
                    shader.drawCasPass(casTex, sw, sh, settings, frameSeed)
                }
            }
        }
        if (!rendered) {
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
            GLES31.glViewport(0, 0, sw, sh)
            GLES31.glClearColor(0f, 0f, 0f, 1f)
            GLES31.glClear(GLES31.GL_COLOR_BUFFER_BIT)
            rendered = shader.drawMainPass(
                oesTexId, stMatrix, meta, settings,
                dynOk, dynamicPass.statsSsbo, frameSeed,
                outputLinearForCas = false,
                preferOesFallback = preferOesFallback.get()
            )
            val mainErr = GLES31.glGetError()
            if (mainErr != GLES31.GL_NO_ERROR && frameCounter <= 5) {
                Log.w(TAG, "GL error after drawMainPass (oes=${preferOesFallback.get()}): 0x${mainErr.toString(16)}")
            }
            // Graceful fallback from GL_EXT_YUV_target -> samplerExternalOES if primary draw fails or errors on GPU
            if ((!rendered || mainErr != GLES31.GL_NO_ERROR) && !preferOesFallback.get()) {
                Log.w(TAG, "GL_EXT_YUV_target draw error (0x${mainErr.toString(16)}); falling back to samplerExternalOES")
                preferOesFallback.set(true)
                shaderPath = ShaderPath.EXTERNAL_OES
                onShaderPathReady(ShaderPath.EXTERNAL_OES, computeAvailable)
                rendered = shader.drawMainPass(
                    oesTexId, stMatrix, meta, settings,
                    dynOk, dynamicPass.statsSsbo, frameSeed,
                    outputLinearForCas = false,
                    preferOesFallback = true
                )
                val fbErr = GLES31.glGetError()
                if (fbErr != GLES31.GL_NO_ERROR) {
                    Log.w(TAG, "GL error after OES fallback draw: 0x${fbErr.toString(16)}")
                }
            }
        }

        if (!rendered) {
            onFatalGlError("All shader draw paths failed")
            return
        }

        // Gate presentation timestamp to avoid stalling 2x/3x remux playback
        val relNs = pendingReleaseTimeNs.getAndSet(0L)
        if (relNs > 0L && Math.abs(relNs - System.nanoTime()) < 500_000_000L) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, windowSurface, relNs)
        }

        // NEVER call glFinish() — swap directly!
        val swapped = EGL14.eglSwapBuffers(eglDisplay, windowSurface)
        if (frameCounter <= 3) {
            Log.i(
                TAG,
                "Mode B frame #$frameCounter swapped=$swapped path=${shaderPath.label} win=${sw}x${sh} vid=${vw}x${vh} " +
                    "meta=${meta.label} dynOk=$dynOk ts=${st.timestamp} " +
                    "st=[${stMatrix[0]},${stMatrix[5]},${stMatrix[12]},${stMatrix[13]}]"
            )
        }
    }

    companion object {
        private const val TAG = "AnyVideo"
    }
}
