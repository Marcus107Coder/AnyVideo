package com.example.nordplayer.render

import android.opengl.GLES31
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

enum class ShaderPath(val label: String) {
    NONE("None"),
    YUV_TARGET("GL_EXT_YUV_target"),
    EXTERNAL_OES("samplerExternalOES")
}

/**
 * Custom #version 310 es HDR->SDR shader engine (no external libraries, no LUTs, no yuv_2_rgb).
 * - Primary fragment shader: GL_OES_EGL_image_external_essl3 + GL_EXT_YUV_target (__samplerExternal2DY2YEXT)
 *   with manual Limited-range expansion and exact BT.2020/BT.709/BT.601 YUV->RGB matrix.
 * - Fallback fragment shader: samplerExternalOES (skips only YUV range/matrix; still executes full
 *   ST 2084 PQ / HLG OOTF, exact PQ-domain BT.2390 Hermite spline, gamut compression, NaN guard & dither).
 */
class HdrShaderProgram {
    var activePath: ShaderPath = ShaderPath.NONE
        private set
    private var yuvProgram = 0
    private var oesProgram = 0
    private var casProgram = 0
    private var blitProgram = 0

    // Uniform caches per program
    private class Locs(val prog: Int) {
        val uStMatrix = GLES31.glGetUniformLocation(prog, "uStMatrix")
        val uTex = GLES31.glGetUniformLocation(prog, "uTex")
        val uTransfer = GLES31.glGetUniformLocation(prog, "uTransfer")
        val uMatrix = GLES31.glGetUniformLocation(prog, "uMatrix")
        val uFullRange = GLES31.glGetUniformLocation(prog, "uFullRange")
        val uSourcePeakNits = GLES31.glGetUniformLocation(prog, "uSourcePeakNits")
        val uTargetPeakNits = GLES31.glGetUniformLocation(prog, "uTargetPeakNits")
        val uFallBias = GLES31.glGetUniformLocation(prog, "uFallBias")
        val uSatBoost = GLES31.glGetUniformLocation(prog, "uSatBoost")
        val uContrast = GLES31.glGetUniformLocation(prog, "uContrast")
        val uUseDynamic = GLES31.glGetUniformLocation(prog, "uUseDynamic")
        val uDitherEnabled = GLES31.glGetUniformLocation(prog, "uDitherEnabled")
        val uDitherAmp = GLES31.glGetUniformLocation(prog, "uDitherAmp")
        val uFrameSeed = GLES31.glGetUniformLocation(prog, "uFrameSeed")
        val uOutputLinear = GLES31.glGetUniformLocation(prog, "uOutputLinear")
    }

    private var yuvLocs: Locs? = null
    private var oesLocs: Locs? = null
    private var uCasTex = -1
    private var uCasTexelSize = -1
    private var uCasSharpness = -1
    private var uCasDitherAmp = -1
    private var uCasFrameSeed = -1
    private var uBlitTex = -1
    private var quadVbo = 0

    private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD_VERTS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_VERTS); position(0) }

    fun compileAll(): ShaderPath {
        if (quadVbo == 0) {
            val vbo = IntArray(1)
            GLES31.glGenBuffers(1, vbo, 0)
            quadVbo = vbo[0]
            quadBuffer.position(0)
            GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, quadVbo)
            GLES31.glBufferData(GLES31.GL_ARRAY_BUFFER, QUAD_VERTS.size * 4, quadBuffer, GLES31.GL_STATIC_DRAW)
            GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, 0)
        }
        val exts = GLES31.glGetString(GLES31.GL_EXTENSIONS).orEmpty()
        val hasYuvExt = exts.contains("GL_EXT_YUV_target")
        val hasEss3Ext = exts.contains("GL_OES_EGL_image_external_essl3")

        if (hasYuvExt && hasEss3Ext) {
            yuvProgram = linkProgram(VERTEX_SRC, buildMainFragment(useYuvTarget = true))
            if (yuvProgram != 0) {
                yuvLocs = Locs(yuvProgram)
            }
        }
        if (hasEss3Ext || exts.contains("GL_OES_EGL_image_external")) {
            oesProgram = linkProgram(VERTEX_SRC, buildMainFragment(useYuvTarget = false))
            if (oesProgram != 0) {
                oesLocs = Locs(oesProgram)
            }
        }
        casProgram = linkProgram(PASSTHROUGH_VERT, CAS_FRAG_SRC)
        if (casProgram != 0) {
            uCasTex = GLES31.glGetUniformLocation(casProgram, "uTex")
            uCasTexelSize = GLES31.glGetUniformLocation(casProgram, "uTexelSize")
            uCasSharpness = GLES31.glGetUniformLocation(casProgram, "uSharpness")
            uCasDitherAmp = GLES31.glGetUniformLocation(casProgram, "uDitherAmp")
            uCasFrameSeed = GLES31.glGetUniformLocation(casProgram, "uFrameSeed")
        }
        blitProgram = linkProgram(PASSTHROUGH_VERT, BLIT_FRAG_SRC)
        if (blitProgram != 0) {
            uBlitTex = GLES31.glGetUniformLocation(blitProgram, "uTex")
        }

        activePath = when {
            yuvProgram != 0 -> ShaderPath.YUV_TARGET
            oesProgram != 0 -> ShaderPath.EXTERNAL_OES
            else -> ShaderPath.NONE
        }
        Log.i(TAG, "shaders compiled: primary=$activePath hasYuvExt=$hasYuvExt hasEss3=$hasEss3Ext cas=${casProgram != 0}")
        return activePath
    }

    fun hasWorkingMainProgram(): Boolean = activePath != ShaderPath.NONE
    fun hasCasProgram(): Boolean = casProgram != 0

    fun activeProgramId(preferOes: Boolean = false): Int {
        if (!preferOes && yuvProgram != 0) return yuvProgram
        if (oesProgram != 0) return oesProgram
        return yuvProgram
    }

    fun drawMainPass(
        oesTexId: Int,
        stMatrix: FloatArray,
        meta: HdrColorMetadata,
        settings: MadvrSettings,
        useDynamicSsbo: Boolean,
        dynamicSsboId: Int,
        frameSeed: Float,
        outputLinearForCas: Boolean,
        preferOesFallback: Boolean = false
    ): Boolean {
        val useYuv = !preferOesFallback && yuvProgram != 0
        val prog = if (useYuv) yuvProgram else oesProgram
        val locs = if (useYuv) yuvLocs else oesLocs
        if (prog == 0 || locs == null) return false

        GLES31.glUseProgram(prog)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
        GLES31.glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES31.glUniform1i(locs.uTex, 0)
        GLES31.glUniformMatrix4fv(locs.uStMatrix, 1, false, stMatrix, 0)
        GLES31.glUniform1i(locs.uTransfer, meta.transfer.shaderCode)
        GLES31.glUniform1i(locs.uMatrix, meta.matrix.shaderCode)
        GLES31.glUniform1i(locs.uFullRange, if (meta.fullRange) 1 else 0)
        GLES31.glUniform1f(locs.uSourcePeakNits, meta.sourcePeakNits.coerceAtLeast(100f))
        GLES31.glUniform1f(locs.uTargetPeakNits, settings.targetPeakNits.toFloat().coerceIn(100f, 400f))
        GLES31.glUniform1f(locs.uFallBias, settings.toneMapLook.fallBias)
        GLES31.glUniform1f(locs.uSatBoost, settings.toneMapLook.satBoost)
        GLES31.glUniform1f(locs.uContrast, settings.toneMapLook.contrast)
        // Always bind a valid 16-byte SSBO to binding 1 when available (prevents unbound-SSBO black output on Mali)
        if (dynamicSsboId != 0) {
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, dynamicSsboId)
        }
        val dynActive = useDynamicSsbo && dynamicSsboId != 0
        GLES31.glUniform1i(locs.uUseDynamic, if (dynActive) 1 else 0)
        val ditherOn = !outputLinearForCas && settings.qualityPreset != QualityPreset.LOW
        val ditherAmp = if (settings.bitDepthMode == BitDepthMode.EIGHT_BIT) 1.0f / 255.0f else 0.55f / 255.0f
        GLES31.glUniform1i(locs.uDitherEnabled, if (ditherOn) 1 else 0)
        GLES31.glUniform1f(locs.uDitherAmp, ditherAmp)
        GLES31.glUniform1f(locs.uFrameSeed, frameSeed)
        GLES31.glUniform1i(locs.uOutputLinear, if (outputLinearForCas) 1 else 0)

        drawFullscreenQuad()
        activePath = if (useYuv) ShaderPath.YUV_TARGET else ShaderPath.EXTERNAL_OES
        return true
    }

    fun drawCasPass(
        inputTexId: Int,
        inputW: Int,
        inputH: Int,
        settings: MadvrSettings,
        frameSeed: Float
    ) {
        if (casProgram == 0) {
            drawBlitPass(inputTexId)
            return
        }
        GLES31.glUseProgram(casProgram)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, inputTexId)
        GLES31.glUniform1i(uCasTex, 0)
        GLES31.glUniform2f(
            uCasTexelSize,
            1.0f / inputW.coerceAtLeast(1).toFloat(),
            1.0f / inputH.coerceAtLeast(1).toFloat()
        )
        val sharp = when (settings.toneMapLook) {
            ToneMapLook.NATURAL -> 0.25f
            ToneMapLook.BALANCED -> 0.42f
            ToneMapLook.PUNCHY -> 0.55f
        }
        GLES31.glUniform1f(uCasSharpness, sharp)
        val ditherAmp = if (settings.bitDepthMode == BitDepthMode.EIGHT_BIT) 1.0f / 255.0f else 0.55f / 255.0f
        GLES31.glUniform1f(uCasDitherAmp, ditherAmp)
        GLES31.glUniform1f(uCasFrameSeed, frameSeed)
        drawFullscreenQuad()
    }

    fun drawBlitPass(inputTexId: Int) {
        if (blitProgram == 0) return
        GLES31.glUseProgram(blitProgram)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, inputTexId)
        GLES31.glUniform1i(uBlitTex, 0)
        drawFullscreenQuad()
    }

    fun drawFullscreenQuad() {
        if (quadVbo != 0) {
            GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, quadVbo)
            GLES31.glEnableVertexAttribArray(0)
            GLES31.glVertexAttribPointer(0, 2, GLES31.GL_FLOAT, false, 16, 0)
            GLES31.glEnableVertexAttribArray(1)
            GLES31.glVertexAttribPointer(1, 2, GLES31.GL_FLOAT, false, 16, 8)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
            GLES31.glDisableVertexAttribArray(0)
            GLES31.glDisableVertexAttribArray(1)
            GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, 0)
        } else {
            quadBuffer.position(0)
            GLES31.glEnableVertexAttribArray(0)
            GLES31.glVertexAttribPointer(0, 2, GLES31.GL_FLOAT, false, 16, quadBuffer)
            quadBuffer.position(2)
            GLES31.glEnableVertexAttribArray(1)
            GLES31.glVertexAttribPointer(1, 2, GLES31.GL_FLOAT, false, 16, quadBuffer)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
            GLES31.glDisableVertexAttribArray(0)
            GLES31.glDisableVertexAttribArray(1)
        }
    }

    fun release() {
        if (quadVbo != 0) GLES31.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
        quadVbo = 0
        if (yuvProgram != 0) GLES31.glDeleteProgram(yuvProgram)
        if (oesProgram != 0) GLES31.glDeleteProgram(oesProgram)
        if (casProgram != 0) GLES31.glDeleteProgram(casProgram)
        if (blitProgram != 0) GLES31.glDeleteProgram(blitProgram)
        yuvProgram = 0
        oesProgram = 0
        casProgram = 0
        blitProgram = 0
        activePath = ShaderPath.NONE
    }

    companion object {
        private const val TAG = "AnyVideo"
        const val GL_TEXTURE_EXTERNAL_OES = 0x8D65

        private val QUAD_VERTS = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )

        fun compileShader(type: Int, src: String): Int {
            val shader = GLES31.glCreateShader(type)
            if (shader == 0) return 0
            GLES31.glShaderSource(shader, src)
            GLES31.glCompileShader(shader)
            val status = IntArray(1)
            GLES31.glGetShaderiv(shader, GLES31.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.w(TAG, "shader compile failed (type=$type): ${GLES31.glGetShaderInfoLog(shader)}")
                GLES31.glDeleteShader(shader)
                return 0
            }
            return shader
        }

        fun linkProgram(vertSrc: String, fragSrc: String): Int {
            val vs = compileShader(GLES31.GL_VERTEX_SHADER, vertSrc)
            if (vs == 0) return 0
            val fs = compileShader(GLES31.GL_FRAGMENT_SHADER, fragSrc)
            if (fs == 0) {
                GLES31.glDeleteShader(vs)
                return 0
            }
            val prog = GLES31.glCreateProgram()
            GLES31.glAttachShader(prog, vs)
            GLES31.glAttachShader(prog, fs)
            GLES31.glBindAttribLocation(prog, 0, "aPos")
            GLES31.glBindAttribLocation(prog, 1, "aUv")
            GLES31.glLinkProgram(prog)
            GLES31.glDeleteShader(vs)
            GLES31.glDeleteShader(fs)
            val status = IntArray(1)
            GLES31.glGetProgramiv(prog, GLES31.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                Log.w(TAG, "program link failed: ${GLES31.glGetProgramInfoLog(prog)}")
                GLES31.glDeleteProgram(prog)
                return 0
            }
            return prog
        }

        fun linkComputeProgram(compSrc: String): Int {
            val cs = compileShader(GLES31.GL_COMPUTE_SHADER, compSrc)
            if (cs == 0) return 0
            val prog = GLES31.glCreateProgram()
            GLES31.glAttachShader(prog, cs)
            GLES31.glLinkProgram(prog)
            GLES31.glDeleteShader(cs)
            val status = IntArray(1)
            GLES31.glGetProgramiv(prog, GLES31.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                Log.w(TAG, "compute program link failed: ${GLES31.glGetProgramInfoLog(prog)}")
                GLES31.glDeleteProgram(prog)
                return 0
            }
            return prog
        }

        private const val VERTEX_SRC = """#version 310 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uStMatrix;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = (uStMatrix * vec4(aUv, 0.0, 1.0)).xy;
}
"""

        private const val PASSTHROUGH_VERT = """#version 310 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aUv;
}
"""

        private const val BLIT_FRAG_SRC = """#version 310 es
precision mediump float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = texture(uTex, vUv);
}
"""

        private fun buildMainFragment(useYuvTarget: Boolean): String {
            val extHeader = if (useYuvTarget) {
                """#extension GL_OES_EGL_image_external_essl3 : require
#extension GL_EXT_YUV_target : require"""
            } else {
                """#extension GL_OES_EGL_image_external_essl3 : require"""
            }
            val samplerDecl = if (useYuvTarget) {
                "uniform __samplerExternal2DY2YEXT uTex;"
            } else {
                "uniform samplerExternalOES uTex;"
            }
            val sampleLogic = if (useYuvTarget) {
                """
    vec3 yuv = texture(uTex, vUv).rgb;
    highp float y;
    highp float u;
    highp float v;
    if (uFullRange != 0) {
        y = clamp(float(yuv.r), 0.0, 1.0);
        u = float(yuv.g) - 0.5;
        v = float(yuv.b) - 0.5;
    } else {
        y = clamp((float(yuv.r) - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
        u = (float(yuv.g) - (128.0 / 255.0)) * (255.0 / 224.0);
        v = (float(yuv.b) - (128.0 / 255.0)) * (255.0 / 224.0);
    }
    highp vec3 rgb;
    if (uMatrix == 2) {
        // Exact BT.2020 NCL YCbCr -> R'G'B'
        rgb.r = y + 1.4746 * v;
        rgb.g = y - 0.1645531268 * u - 0.5713531268 * v;
        rgb.b = y + 1.8814 * u;
    } else if (uMatrix == 1) {
        // Exact BT.601 YCbCr -> R'G'B'
        rgb.r = y + 1.402 * v;
        rgb.g = y - 0.344136 * u - 0.714136 * v;
        rgb.b = y + 1.772 * u;
    } else {
        // Exact BT.709 YCbCr -> R'G'B'
        rgb.r = y + 1.5748 * v;
        rgb.g = y - 0.187324 * u - 0.468124 * v;
        rgb.b = y + 1.8556 * u;
    }
    rgb = clamp(rgb, vec3(0.0), vec3(1.0));
"""
            } else {
                """
    // samplerExternalOES fallback: driver already expands YUV/range; still run full PQ/HLG/BT.2390/gamut math
    highp vec3 rgb = clamp(vec3(texture(uTex, vUv).rgb), vec3(0.0), vec3(1.0));
"""
            }

            return """#version 310 es
$extHeader
precision mediump float;

$samplerDecl
uniform int uTransfer; // 0=SDR, 1=PQ, 2=HLG
uniform int uMatrix;   // 0=BT.709, 1=BT.601, 2=BT.2020
uniform int uFullRange;
uniform highp float uSourcePeakNits;
uniform highp float uTargetPeakNits;
uniform highp float uFallBias;
uniform highp float uSatBoost;
uniform highp float uContrast;
uniform int uUseDynamic;
uniform int uDitherEnabled;
uniform highp float uDitherAmp;
uniform highp float uFrameSeed;
uniform int uOutputLinear;

// Dynamic peak/FALL SSBO written by Compute Pass C (16 bytes)
layout(std430, binding = 1) readonly buffer DynamicStats {
    highp float smoothedPeakPq;
    highp float smoothedFallPq;
    highp float activeRatio;
    highp uint resetHistory;
} dynStats;

in vec2 vUv;
out vec4 fragColor;

// ST 2084 PQ constants
const highp float PQ_M1 = 2610.0 / 16384.0;
const highp float PQ_M2 = (2523.0 / 4096.0) * 128.0;
const highp float PQ_C1 = 3424.0 / 4096.0;
const highp float PQ_C2 = (2413.0 / 4096.0) * 32.0;
const highp float PQ_C3 = (2392.0 / 4096.0) * 32.0;

highp vec3 pqToNitsVec(highp vec3 e) {
    highp vec3 p = pow(max(e, vec3(0.0)), vec3(1.0 / PQ_M2));
    highp vec3 num = max(p - PQ_C1, vec3(0.0));
    highp vec3 den = max(PQ_C2 - PQ_C3 * p, vec3(1e-6));
    return pow(max(num / den, vec3(0.0)), vec3(1.0 / PQ_M1)) * 10000.0;
}

highp float pqToNits(highp float e) {
    highp float p = pow(max(e, 0.0), 1.0 / PQ_M2);
    highp float num = max(p - PQ_C1, 0.0);
    highp float den = max(PQ_C2 - PQ_C3 * p, 1e-6);
    return pow(max(num / den, 0.0), 1.0 / PQ_M1) * 10000.0;
}

highp float nitsToPq(highp float nits) {
    highp float y = clamp(nits / 10000.0, 0.0, 1.0);
    highp float ym1 = pow(max(y, 0.0), PQ_M1);
    highp float num = PQ_C1 + PQ_C2 * ym1;
    highp float den = max(1.0 + PQ_C3 * ym1, 1e-6);
    return pow(max(num / den, 0.0), PQ_M2);
}

// HLG inverse OETF -> scene linear [0,1]
highp vec3 hlgInvOetf(highp vec3 e) {
    const highp float a = 0.17883277;
    const highp float b = 1.0 - 4.0 * a;
    const highp float c = 0.55991073;
    highp vec3 s = max(e, vec3(0.0));
    highp vec3 lo = (s * s) / 3.0;
    highp vec3 hi = (exp((s - c) / a) + b) / 12.0;
    return mix(lo, hi, step(vec3(0.5), s));
}

// Animated triangular PDF dithering in [-amp, +amp]
highp float triDither(vec2 px, highp float seed) {
    highp float r1 = fract(sin(dot(px + vec2(seed * 17.3, seed * 31.7), vec2(12.9898, 78.233))) * 43758.5453);
    highp float r2 = fract(sin(dot(px + vec2(seed * 47.1, seed * 11.9), vec2(39.3468, 11.135))) * 24634.6345);
    return (r1 - r2);
}

void main() {
$sampleLogic

    // Clean SDR bypass (no tone-mapping, no BT.2020 gamut compression)
    if (uTransfer == 0) {
        if (uDitherEnabled != 0 && uOutputLinear == 0) {
            highp float d = triDither(gl_FragCoord.xy, uFrameSeed) * uDitherAmp;
            rgb = clamp(rgb + vec3(d), vec3(0.0), vec3(1.0));
        }
        fragColor = vec4(rgb, 1.0);
        return;
    }

    const highp vec3 LUMA_2020 = vec3(0.2627, 0.6780, 0.0593);
    highp vec3 nitsRgb;
    if (uTransfer == 2) {
        // HLG: inverse OETF + BT.2100 OOTF (gamma 1.2, 1000 nits reference)
        highp vec3 sceneLin = hlgInvOetf(rgb);
        highp float ys = max(dot(sceneLin, LUMA_2020), 1e-6);
        nitsRgb = sceneLin * pow(ys, 0.2) * 1000.0;
    } else {
        // HDR10 PQ ST 2084 EOTF -> [0, 10000] nits
        nitsRgb = pqToNitsVec(rgb);
    }

    highp float yNits = max(dot(nitsRgb, LUMA_2020), 0.0);
    highp float maxC = max(nitsRgb.r, max(nitsRgb.g, nitsRgb.b));
    highp float refNits = max(mix(yNits, maxC, 0.45), 1e-6);

    highp float Lw = nitsToPq(uSourcePeakNits);
    highp float fallBias = uFallBias;
    if (uUseDynamic != 0) {
        highp float dynPeakPq = clamp(dynStats.smoothedPeakPq, 0.30, 1.0);
        highp float dynFallPq = clamp(dynStats.smoothedFallPq, 0.0, 1.0);
        if (dynStats.activeRatio > 0.05) {
            Lw = max(dynPeakPq, nitsToPq(203.0));
            fallBias += clamp((dynFallPq - 0.35) * 0.25, -0.05, 0.12);
        }
    }
    highp float Lmax = nitsToPq(uTargetPeakNits);

    highp vec3 mappedLinear;
    if (Lw <= Lmax) {
        mappedLinear = nitsRgb / max(uTargetPeakNits, 1e-4);
    } else {
        highp float E = nitsToPq(refNits);
        highp float E1 = clamp(E / max(Lw, 1e-5), 0.0, 1.0);
        highp float maxLum = clamp(Lmax / max(Lw, 1e-5), 0.01, 1.0);
        highp float ks = clamp(1.5 * maxLum - 0.5 - fallBias, 0.0, maxLum);
        highp float E2 = E1;
        if (E1 > ks) {
            highp float t = (E1 - ks) / max(1.0 - ks, 1e-5);
            highp float t2 = t * t;
            highp float t3 = t2 * t;
            E2 = (2.0 * t3 - 3.0 * t2 + 1.0) * ks
               + (t3 - 2.0 * t2 + t) * (1.0 - ks)
               + (-2.0 * t3 + 3.0 * t2) * maxLum;
        }
        highp float targetNits = pqToNits(E2 * Lw);
        // Scale RGB uniformly by luminance-preserving scalar gain (never per-channel R/G/B tone mapping)
        highp float gain = targetNits / max(refNits, 1e-6);
        mappedLinear = (nitsRgb * gain) / max(uTargetPeakNits, 1e-4);

        // Gentle highlight desaturation near peak white
        highp float hiFrac = smoothstep(0.65, 1.0, E1);
        highp float greyLin = max(dot(mappedLinear, LUMA_2020), 0.0);
        mappedLinear = mix(mappedLinear, vec3(greyLin), hiFrac * 0.28);
    }

    // Soft saturation/contrast look adjustment in linear space
    highp float linLum = max(dot(mappedLinear, LUMA_2020), 0.0);
    mappedLinear = mix(vec3(linLum), mappedLinear, uSatBoost);
    mappedLinear = max(mappedLinear, vec3(0.0));

    // Exact BT.2020 -> BT.709 linear gamut conversion
    const highp mat3 BT2020_TO_709 = mat3(
         1.660491, -0.124550, -0.018151,
        -0.587641,  1.132900, -0.100579,
        -0.072850, -0.008349,  1.118730
    );
    highp vec3 out709 = BT2020_TO_709 * mappedLinear;

    // Soft gamut compression toward luminance-matched grey to prevent harsh out-of-gamut clipping
    highp float g709 = max(dot(out709, vec3(0.2126, 0.7152, 0.0722)), 0.0);
    highp float minCh = min(out709.r, min(out709.g, out709.b));
    if (minCh < 0.0) {
        highp float denom = max(g709 - minCh, 1e-5);
        highp float keep = clamp(g709 / denom, 0.0, 1.0);
        out709 = mix(vec3(g709), out709, keep);
    }

    // Subtle look contrast curve around mid-grey
    out709 = pow(max(out709, vec3(0.0)), vec3(uContrast));

    // MANDATORY NaN / Inf guard and [0,1] clamp BEFORE gamma encode
    if (any(isnan(out709)) || any(isinf(out709))) {
        out709 = vec3(0.0);
    }
    out709 = clamp(out709, vec3(0.0), vec3(1.0));

    if (uOutputLinear != 0) {
        fragColor = vec4(out709, 1.0);
        return;
    }

    highp vec3 sdr = pow(out709, vec3(1.0 / 2.2));
    if (uDitherEnabled != 0) {
        highp float d = triDither(gl_FragCoord.xy, uFrameSeed) * uDitherAmp;
        sdr = clamp(sdr + vec3(d), vec3(0.0), vec3(1.0));
    }
    fragColor = vec4(sdr, 1.0);
}
"""
        }

        // 5-tap AMD Contrast Adaptive Sharpening (CAS) pass (runs only when videoWidth < surfaceWidth && preset == HIGH)
        private const val CAS_FRAG_SRC = """#version 310 es
precision mediump float;
uniform sampler2D uTex;
uniform vec2 uTexelSize;
uniform highp float uSharpness;
uniform highp float uDitherAmp;
uniform highp float uFrameSeed;
in vec2 vUv;
out vec4 fragColor;

highp float triDither(vec2 px, highp float seed) {
    highp float r1 = fract(sin(dot(px + vec2(seed * 17.3, seed * 31.7), vec2(12.9898, 78.233))) * 43758.5453);
    highp float r2 = fract(sin(dot(px + vec2(seed * 47.1, seed * 11.9), vec2(39.3468, 11.135))) * 24634.6345);
    return (r1 - r2);
}

void main() {
    highp vec3 c = texture(uTex, vUv).rgb;
    highp vec3 n = texture(uTex, vUv + vec2(0.0, -uTexelSize.y)).rgb;
    highp vec3 s = texture(uTex, vUv + vec2(0.0,  uTexelSize.y)).rgb;
    highp vec3 w = texture(uTex, vUv + vec2(-uTexelSize.x, 0.0)).rgb;
    highp vec3 e = texture(uTex, vUv + vec2( uTexelSize.x, 0.0)).rgb;

    highp vec3 mn = min(c, min(min(n, s), min(w, e)));
    highp vec3 mx = max(c, max(max(n, s), max(w, e)));
    highp vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, vec3(1e-5)), vec3(0.0), vec3(1.0));
    amp = sqrt(amp);
    highp float peak = -1.0 / mix(8.0, 5.0, uSharpness);
    highp vec3 wgt = amp * peak;
    highp vec3 sharpLin = (c + (n + s + w + e) * wgt) / max(1.0 + 4.0 * wgt, vec3(1e-5));

    if (any(isnan(sharpLin)) || any(isinf(sharpLin))) {
        sharpLin = c;
    }
    sharpLin = clamp(sharpLin, vec3(0.0), vec3(1.0));
    highp vec3 sdr = pow(sharpLin, vec3(1.0 / 2.2));
    highp float d = triDither(gl_FragCoord.xy, uFrameSeed) * uDitherAmp;
    fragColor = vec4(clamp(sdr + vec3(d), vec3(0.0), vec3(1.0)), 1.0);
}
"""
    }
}
