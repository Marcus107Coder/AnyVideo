package com.example.nordplayer

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Hardware-accelerated OpenGL ES 3.0 SDR tone-mapper for HDR10 (PQ) and HLG streams.
 *
 * MediaCodec continues decoding 10-bit HDR in hardware into an OES SurfaceTexture, while this
 * fragment shader converts ST.2084 / HLG -> linear BT.2020 -> BT.709 -> BT.2390 filmic curve -> sRGB
 * onto a standard SDR TextureView surface. Switching between zero-copy HDR SurfaceView and this view
 * avoids MediaCodec tear-down, eliminating black flashes and OS HDR dimming.
 */
class HdrToneMapView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {

    private var thread: GlRenderThread? = null
    private var outputTex: SurfaceTexture? = null
    private var outW = 0
    private var outH = 0
    @Volatile private var isHlg = false
    @Volatile private var decoderSurface: Surface? = null
    private val pendingCallbacks = CopyOnWriteArrayList<(Surface) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        isOpaque = true
        surfaceTextureListener = this
    }

    fun setIsHlg(hlg: Boolean) {
        if (isHlg != hlg) {
            isHlg = hlg
            thread?.requestRender()
        }
    }

    fun withDecoderSurface(onReady: (Surface) -> Unit) {
        val ready = decoderSurface?.takeIf { it.isValid }
        if (ready != null) {
            onReady(ready)
            return
        }
        pendingCallbacks.add(onReady)
        if (isAvailable && thread == null && outputTex != null) {
            startThread(outputTex!!, outW, outH)
        }
    }

    fun currentDecoderSurface(): Surface? = decoderSurface?.takeIf { it.isValid }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        outputTex = surface
        outW = width
        outH = height
        startThread(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        outW = width
        outH = height
        thread?.resize(width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        stopThread()
        outputTex = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun startThread(surface: SurfaceTexture, w: Int, h: Int) {
        stopThread()
        val t = GlRenderThread(surface, w, h)
        thread = t
        t.start()
    }

    private fun stopThread() {
        val t = thread ?: return
        thread = null
        t.shutdown()
        try {
            t.join(500)
        } catch (_: InterruptedException) {
        }
        decoderSurface = null
    }

    private inner class GlRenderThread(
        private val outSurfaceTex: SurfaceTexture,
        @Volatile private var width: Int,
        @Volatile private var height: Int
    ) : Thread("AnyVideo-GLToneMap") {

        private val lock = Object()
        @Volatile private var running = true
        @Volatile private var framePending = false
        @Volatile private var sizeDirty = true

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var program = 0
        private var oesTexId = 0
        private var inputSurfaceTex: SurfaceTexture? = null
        private var inputSurface: Surface? = null
        private val texMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
        private var uTexMatrixLoc = -1
        private var uIsHlgLoc = -1

        fun resize(w: Int, h: Int) {
            synchronized(lock) {
                width = w
                height = h
                sizeDirty = true
                lock.notifyAll()
            }
        }

        fun requestRender() {
            synchronized(lock) {
                framePending = true
                lock.notifyAll()
            }
        }

        fun shutdown() {
            running = false
            synchronized(lock) { lock.notifyAll() }
        }

        override fun run() {
            if (!initGl()) {
                cleanupGl()
                return
            }
            val readySurface = inputSurface
            if (readySurface != null) {
                decoderSurface = readySurface
                mainHandler.post {
                    if (running && decoderSurface === readySurface) {
                        val cbs = pendingCallbacks.toList()
                        pendingCallbacks.clear()
                        cbs.forEach { it(readySurface) }
                    }
                }
            }

            while (running) {
                var doDraw = false
                synchronized(lock) {
                    while (running && !framePending && !sizeDirty) {
                        try {
                            lock.wait(250)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    if (!running) return@synchronized
                    doDraw = framePending || sizeDirty
                    framePending = false
                    sizeDirty = false
                }
                if (!running) break
                if (doDraw) drawFrame()
            }
            cleanupGl()
        }

        private fun initGl(): Boolean {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false

            val cfgAttrs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttrs, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
                return false
            }
            val cfg = configs[0] ?: return false
            eglContext = EGL14.eglCreateContext(
                eglDisplay, cfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
            )
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false

            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, cfg, outSurfaceTex, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

            program = buildProgram(VS, FS)
            if (program == 0) return false
            uTexMatrixLoc = GLES30.glGetUniformLocation(program, "uTexMatrix")
            uIsHlgLoc = GLES30.glGetUniformLocation(program, "uIsHlg")

            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            oesTexId = ids[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            inputSurfaceTex = SurfaceTexture(oesTexId).apply {
                setOnFrameAvailableListener { requestRender() }
            }
            inputSurface = Surface(inputSurfaceTex)
            return true
        }

        private fun drawFrame() {
            val st = inputSurfaceTex ?: return
            try {
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
            } catch (e: Exception) {
                Log.w("AnyVideoGL", "updateTexImage failed: ${e.message}")
                return
            }

            GLES30.glViewport(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

            GLES30.glUseProgram(program)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
            GLES30.glUniform1i(uIsHlgLoc, if (isHlg) 1 else 0)

            QUAD_BUF.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, QUAD_BUF)
            QUAD_BUF.position(2)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, QUAD_BUF)

            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        private fun cleanupGl() {
            decoderSurface = null
            try { inputSurface?.release() } catch (_: Exception) {}
            try { inputSurfaceTex?.release() } catch (_: Exception) {}
            if (oesTexId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                oesTexId = 0
            }
            if (program != 0) {
                GLES30.glDeleteProgram(program)
                program = 0
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglSurface = EGL14.EGL_NO_SURFACE
            eglContext = EGL14.EGL_NO_CONTEXT
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    companion object {
        private val QUAD = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        private val QUAD_BUF: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(QUAD).apply { position(0) }

        private const val VS = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTex;
uniform mat4 uTexMatrix;
out vec2 vTex;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
}
"""

        // ST.2084 PQ / HLG EOTF -> BT.2020 to BT.709 gamut -> luminance-preserving BT.2390 EETF -> sRGB
        private const val FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex;
uniform int uIsHlg;
in vec2 vTex;
out vec4 fragColor;

vec3 pqToNits(vec3 pq) {
    vec3 c = clamp(pq, 0.0, 1.0);
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    vec3 p = pow(c, vec3(1.0 / m2));
    vec3 num = max(p - c1, 0.0);
    vec3 den = max(c2 - c3 * p, 1e-6);
    return pow(num / den, vec3(1.0 / m1)) * 10000.0;
}

vec3 hlgToNits(vec3 e) {
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    vec3 lin;
    for (int i = 0; i < 3; i++) {
        float v = clamp(e[i], 0.0, 1.0);
        lin[i] = (v <= 0.5) ? (v * v) / 3.0 : (exp((v - c) / a) + b) / 12.0;
    }
    float y = dot(lin, vec3(0.2627, 0.6780, 0.0593));
    return lin * pow(max(y, 1e-5), 0.2) * 1000.0;
}

// BT.2390 Hermite spline tone-mapping in PQ domain (0..1000+ nits -> 0..100 nit SDR PQ)
float bt2390(float pqY) {
    const float maxSrc = 0.7518; // 1000 nits in PQ
    const float maxDst = 0.5081; // 100 nits SDR peak in PQ
    float e1 = clamp(pqY / maxSrc, 0.0, 1.0);
    float maxL = maxDst / maxSrc;
    float ks = 1.5 * maxL - 0.5;
    float e2;
    if (e1 <= ks) {
        e2 = e1;
    } else {
        float t = clamp((e1 - ks) / max(1.0 - ks, 1e-5), 0.0, 1.0);
        float t2 = t * t;
        float t3 = t2 * t;
        e2 = (2.0 * t3 - 3.0 * t2 + 1.0) * ks
           + (t3 - 2.0 * t2 + t) * (1.0 - ks)
           + (-2.0 * t3 + 3.0 * t2) * maxL;
    }
    return clamp(e2 * maxSrc, 0.0, maxDst);
}

vec3 linearToSrgb(vec3 c) {
    vec3 x = clamp(c, 0.0, 1.0);
    vec3 lo = 12.92 * x;
    vec3 hi = 1.055 * pow(x, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), x));
}

void main() {
    vec3 enc = texture(uTex, vTex).rgb;
    vec3 nits2020 = (uIsHlg == 1) ? hlgToNits(enc) : pqToNits(enc);

    // Luminance-preserving BT.2390 EETF in PQ domain -> normalized 0..1 SDR linear (100 nits = 1.0)
    float luma = dot(nits2020, vec3(0.2627, 0.6780, 0.0593));
    if (luma > 1e-5) {
        float p = pow(clamp(luma / 10000.0, 0.0, 1.0), 0.1593017578125);
        float pqY = pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), 78.84375);
        float mappedPq = bt2390(pqY);
        float mappedNits = pqToNits(vec3(mappedPq)).r;
        nits2020 *= ((mappedNits / 100.0) / luma);
    } else {
        nits2020 = vec3(0.0);
    }

    // Columns of BT.2020 -> BT.709 matrix (ITU-R BT.2087)
    const mat3 bt2020To709 = mat3(
         1.6604910, -0.1245505, -0.0181508,
        -0.5876411,  1.1328999, -0.1005789,
        -0.0728499, -0.0083494,  1.1187297
    );
    vec3 rgb709 = max(bt2020To709 * nits2020, 0.0);

    // Slight highlight roll-off + rich color preservation before sRGB encode
    float y709 = dot(rgb709, vec3(0.2126, 0.7152, 0.0722));
    rgb709 = mix(vec3(y709), rgb709, 1.08);
    vec3 outRgb = linearToSrgb(rgb709);
    fragColor = vec4(outRgb, 1.0);
}
"""

        private fun compile(type: Int, src: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, src)
            GLES30.glCompileShader(id)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                Log.e("AnyVideoGL", "Shader compile error: ${GLES30.glGetShaderInfoLog(id)}")
                GLES30.glDeleteShader(id)
                return 0
            }
            return id
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val v = compile(GLES30.GL_VERTEX_SHADER, vs)
            val f = compile(GLES30.GL_FRAGMENT_SHADER, fs)
            if (v == 0 || f == 0) return 0
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, v)
            GLES30.glAttachShader(p, f)
            GLES30.glLinkProgram(p)
            GLES30.glDeleteShader(v)
            GLES30.glDeleteShader(f)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) {
                Log.e("AnyVideoGL", "Program link error: ${GLES30.glGetProgramInfoLog(p)}")
                GLES30.glDeleteProgram(p)
                return 0
            }
            return p
        }
    }
}
