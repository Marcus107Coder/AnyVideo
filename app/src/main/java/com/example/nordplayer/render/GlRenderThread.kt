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
import java.util.concurrent.atomic.AtomicLong

/**
 * EGL14 + GLES 3.1 thread. The decoder draws into one SurfaceTexture that lives as long as this
 * thread; the window surface on top of it is either sRGB (SDR) or BT.2020 PQ (HDR).
 * The colour space of the attached window surface is the single source of truth for the shader.
 */
class GlRenderThread(
    private val onReady: () -> Unit,
    private val onFatalError: (String) -> Unit
) {
    private val thread = HandlerThread("AnyVideoGlRender").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var config: EGLConfig? = null
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var attachedSurface: Surface? = null
    private var windowIsHdr = false
    private var colorBits = 8

    private var oesTex = 0
    private var inputTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    private val shader = HdrShaderProgram()
    private val dynamicPass = DynamicToneMapPass()
    private val stMatrix = FloatArray(16)

    @Volatile var shaderPath = ShaderPath.NONE
        private set
    @Volatile var computeAvailable = false
        private set
    @Volatile var hdrSurfaceSupported = false
        private set

    @Volatile private var metadata = HdrColorMetadata.DEFAULT_SDR
    @Volatile private var settings = VideoSettings()
    @Volatile private var hdrPeakNits = 1000f
    @Volatile private var videoWidth = 0
    @Volatile private var videoHeight = 0
    @Volatile private var fpsHint = 0f
    private val releaseTimeNs = AtomicLong(0L)
    private val released = AtomicBoolean(false)
    private var hasFrame = false
    private var preferOes = false
    private var frameCounter = 0

    private val initDone = CountDownLatch(1)
    @Volatile private var initOk = false

    init {
        handler.post {
            initOk = try {
                initGl()
            } catch (e: Exception) {
                fail("GL init: ${e.message}")
            }
            initDone.countDown()
            if (initOk) onReady()
        }
    }

    fun awaitInit(): Boolean = try {
        initDone.await(1500L, TimeUnit.MILLISECONDS) && initOk
    } catch (_: InterruptedException) {
        false
    }

    fun getOrCreateInputSurface(): Surface? = if (awaitInit()) inputSurface else null

    fun updateMetadata(meta: HdrColorMetadata) {
        metadata = meta
        forceRedraw()
    }

    fun updateSettings(newSettings: VideoSettings, peakNits: Float) {
        settings = newSettings
        hdrPeakNits = peakNits
        post { applyHdrMetadata() }
        forceRedraw()
    }

    fun updateVideoSize(w: Int, h: Int) {
        videoWidth = w
        videoHeight = h
    }

    fun updateFrameTimestamp(timeNs: Long) = releaseTimeNs.set(timeNs)

    fun updateFrameRateHint(fps: Float) {
        fpsHint = fps
        post { applyFrameRateHint() }
    }

    fun resetDynamicHistory() = dynamicPass.requestHistoryReset()

    fun forceRedraw() = post { draw(newFrame = false) }

    fun pollStatsPeakNitsAsync(onResult: (Float) -> Unit) {
        if (!computeAvailable) return
        post { if (window !== EGL14.EGL_NO_SURFACE) onResult(dynamicPass.readBackPeakNitsForStatsOnly()) }
    }

    fun attachWindowSurface(surface: Surface, width: Int, height: Int, hdr: Boolean): Boolean {
        if (!awaitInit() || released.get()) return false
        var ok = false
        runBlockingOnGl { ok = attachWindow(surface, width, height, hdr) }
        return ok
    }

    fun resizeWindowSurface(width: Int, height: Int) {
        Log.d(TAG, "surface size ${width}x$height")
        forceRedraw()
    }

    fun detachWindowSurfaceSync() = runBlockingOnGl { detachWindow() }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                detachWindow()
                shader.release()
                dynamicPass.release()
                inputTexture?.setOnFrameAvailableListener(null)
                inputSurface?.release()
                inputTexture?.release()
                if (oesTex != 0) GLES31.glDeleteTextures(1, intArrayOf(oesTex), 0)
                if (display !== EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(display, pbuffer)
                    EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            } catch (e: Exception) {
                Log.w(TAG, "GL release: ${e.message}")
            }
            latch.countDown()
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }

    private fun post(block: () -> Unit) {
        if (!released.get()) handler.post { if (!released.get()) block() }
    }

    private fun runBlockingOnGl(block: () -> Unit) {
        if (released.get()) return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(1500L, TimeUnit.MILLISECONDS)) Log.w(TAG, "GL thread timed out")
    }

    private fun fail(reason: String): Boolean {
        onFatalError(reason)
        return false
    }

    private fun chooseConfig(rgb: Int, alpha: Int): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, rgb,
            EGL14.EGL_GREEN_SIZE, rgb,
            EGL14.EGL_BLUE_SIZE, rgb,
            EGL14.EGL_ALPHA_SIZE, alpha,
            EGL14.EGL_NONE
        )
        val out = arrayOfNulls<EGLConfig>(32)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, out, 0, out.size, count, 0)) return null
        // eglChooseConfig treats sizes as minimums, so check for an exact match
        val value = IntArray(1)
        return out.take(count[0]).filterNotNull().firstOrNull {
            EGL14.eglGetConfigAttrib(display, it, EGL14.EGL_RED_SIZE, value, 0)
            value[0] == rgb
        }
    }

    private fun initGl(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (display === EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) {
            return fail("eglInitialize failed")
        }
        val tenBit = chooseConfig(10, 2)
        config = tenBit ?: chooseConfig(8, 8) ?: return fail("no EGL config")
        colorBits = if (tenBit != null) 10 else 8
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        if (context === EGL14.EGL_NO_CONTEXT) return fail("eglCreateContext failed")
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        if (pbuffer === EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            return fail("pbuffer setup failed")
        }
        val extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()
        hdrSurfaceSupported = colorBits == 10 && extensions.contains("EGL_EXT_gl_colorspace_bt2020_pq")

        val tex = IntArray(1)
        GLES31.glGenTextures(1, tex, 0)
        oesTex = tex[0]
        val target = HdrShaderProgram.GL_TEXTURE_EXTERNAL_OES
        GLES31.glBindTexture(target, oesTex)
        GLES31.glTexParameteri(target, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(target, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(target, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(target, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTex)
        st.setOnFrameAvailableListener({ if (!released.get()) draw(newFrame = true) }, handler)
        inputTexture = st
        inputSurface = Surface(st)

        shaderPath = shader.compileAll()
        if (shaderPath == ShaderPath.NONE) return fail("shader did not compile")
        preferOes = shaderPath == ShaderPath.EXTERNAL_OES
        computeAvailable = dynamicPass.init()
        Log.i(
            TAG,
            "GL ready: ${GLES31.glGetString(GLES31.GL_RENDERER)} path=$shaderPath bits=$colorBits " +
                "hdrSurface=$hdrSurfaceSupported compute=$computeAvailable"
        )
        return true
    }

    private fun attachWindow(surface: Surface, width: Int, height: Int, hdr: Boolean): Boolean {
        if (!surface.isValid) return false
        if (hdr && !hdrSurfaceSupported) return false
        detachWindow()
        val attribs = if (hdr) {
            intArrayOf(EGL_GL_COLORSPACE, EGL_GL_COLORSPACE_BT2020_PQ, EGL14.EGL_NONE)
        } else {
            intArrayOf(EGL14.EGL_NONE)
        }
        window = EGL14.eglCreateWindowSurface(display, config, surface, attribs, 0)
        if (window === EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "eglCreateWindowSurface(hdr=$hdr) failed 0x${EGL14.eglGetError().toString(16)}")
            return false
        }
        if (!EGL14.eglMakeCurrent(display, window, window, context)) {
            detachWindow()
            return false
        }
        EGL14.eglSwapInterval(display, 0)
        attachedSurface = surface
        windowIsHdr = hdr
        applyHdrMetadata()
        applyFrameRateHint()
        Log.i(TAG, "window attached ${width}x$height ${if (hdr) "BT2020-PQ" else "sRGB"} ${colorBits}-bit")
        draw(newFrame = false)
        return true
    }

    /** Tells the system how bright this surface really gets, so it does not tone map it a second time. */
    private fun applyHdrMetadata() {
        if (!windowIsHdr || window === EGL14.EGL_NO_SURFACE) return
        val scale = 50000 // EGL_METADATA_SCALING_EXT
        fun set(attr: Int, value: Float) {
            if (!EGL14.eglSurfaceAttrib(display, window, attr, (value * scale).toInt())) EGL14.eglGetError()
        }
        // BT.2020 primaries and D65 white, then mastering and content light levels
        floatArrayOf(0.708f, 0.292f, 0.170f, 0.797f, 0.131f, 0.046f, 0.3127f, 0.3290f)
            .forEachIndexed { i, v -> set(0x3341 + i, v) }
        set(0x3349, hdrPeakNits)
        set(0x334A, 0.001f)
        set(0x3360, hdrPeakNits)
        set(0x3361, 203f)
    }

    private fun detachWindow() {
        if (window !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            EGL14.eglDestroySurface(display, window)
            window = EGL14.EGL_NO_SURFACE
        }
        attachedSurface = null
    }

    private fun applyFrameRateHint() {
        val s = attachedSurface ?: return
        if (Build.VERSION.SDK_INT >= 30 && s.isValid && fpsHint > 1f) {
            try {
                s.setFrameRate(fpsHint, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            } catch (_: Exception) {
            }
        }
    }

    private fun draw(newFrame: Boolean) {
        val st = inputTexture ?: return
        if (newFrame) {
            // Always consume, even with no window, so the decoder is never blocked
            try {
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
                hasFrame = true
            } catch (e: Exception) {
                Log.w(TAG, "updateTexImage: ${e.message}")
                return
            }
        }
        if (!hasFrame || window === EGL14.EGL_NO_SURFACE) return

        val size = IntArray(1)
        EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0)
        val w = size[0].coerceAtLeast(1)
        EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 0)
        val h = size[0].coerceAtLeast(1)

        val meta = metadata
        val s = settings
        val dynamic = meta.isHdr && computeAvailable
        if (dynamic && newFrame && videoWidth >= 0 && videoHeight >= 0) {
            dynamicPass.runAnalysis(shader, oesTex, stMatrix, meta, preferOes)
        }

        val seed = (++frameCounter and 0xFF).toFloat()
        val ditherStep = 1f / ((1 shl colorBits) - 1)
        val cas = if (s.sharpness.amount > 0f && shader.hasCasProgram()) dynamicPass.ensureCasFbo(w, h) else null

        GLES31.glDisable(GLES31.GL_BLEND)
        while (GLES31.glGetError() != GLES31.GL_NO_ERROR) Unit

        fun main(fbo: Int, dither: Float): Boolean {
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbo)
            GLES31.glViewport(0, 0, w, h)
            return shader.drawMainPass(
                oesTex, stMatrix, meta, s, windowIsHdr, hdrPeakNits,
                dynamic, dynamicPass.statsSsbo, seed, dither, preferOes
            ) && GLES31.glGetError() == GLES31.GL_NO_ERROR
        }

        var ok = main(cas?.first ?: 0, if (cas != null) 0f else ditherStep)
        if (!ok && !preferOes && shader.hasOesProgram()) {
            Log.w(TAG, "GL_EXT_YUV_target draw failed, using samplerExternalOES")
            preferOes = true
            shaderPath = ShaderPath.EXTERNAL_OES
            ok = main(cas?.first ?: 0, if (cas != null) 0f else ditherStep)
        }
        if (!ok) {
            fail("shader draw failed")
            return
        }
        if (cas != null) {
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
            GLES31.glViewport(0, 0, w, h)
            shader.drawCasPass(cas.second, w, h, s.sharpness.amount, ditherStep, seed)
        }

        val time = releaseTimeNs.getAndSet(0L)
        if (time > 0L && Math.abs(time - System.nanoTime()) < 500_000_000L) {
            EGLExt.eglPresentationTimeANDROID(display, window, time)
        }
        EGL14.eglSwapBuffers(display, window)
    }

    private companion object {
        const val TAG = "AnyVideo"
        const val EGL_GL_COLORSPACE = 0x309D
        const val EGL_GL_COLORSPACE_BT2020_PQ = 0x3340
    }
}
