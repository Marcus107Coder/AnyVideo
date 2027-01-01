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
 * One pipeline for every video and both outputs: linear BT.2020 light where 1.0 is SDR white ->
 * (HDR only) scene exposure and highlight shoulder -> look -> PQ or sRGB.
 */
class HdrShaderProgram {
    private class Locs(prog: Int) {
        private val p = prog
        private fun loc(n: String) = GLES31.glGetUniformLocation(p, n)
        val stMatrix = loc("uStMatrix")
        val tex = loc("uTex")
        val transfer = loc("uTransfer")
        val matrix = loc("uMatrix")
        val fullRange = loc("uFullRange")
        val hdrOut = loc("uHdrOut")
        val peakIn = loc("uPeakIn")
        val peakOut = loc("uPeakOut")
        val contrast = loc("uContrast")
        val saturation = loc("uSaturation")
        val bright = loc("uBright")
        val lift = loc("uLift")
        val dynamic = loc("uUseDynamic")
        val dither = loc("uDither")
        val seed = loc("uFrameSeed")
    }

    private var yuvProgram = 0
    private var oesProgram = 0
    private var casProgram = 0
    private var yuvLocs: Locs? = null
    private var oesLocs: Locs? = null
    private var casTexLoc = -1
    private var casTexelLoc = -1
    private var casSharpLoc = -1
    private var casDitherLoc = -1
    private var casSeedLoc = -1
    private var quadVbo = 0
    private var dummySsbo = 0

    var activePath: ShaderPath = ShaderPath.NONE
        private set

    fun compileAll(): ShaderPath {
        val ids = IntArray(2)
        GLES31.glGenBuffers(2, ids, 0)
        quadVbo = ids[0]
        dummySsbo = ids[1]
        val quad: FloatBuffer = ByteBuffer.allocateDirect(QUAD_VERTS.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(QUAD_VERTS); position(0) }
        GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, quadVbo)
        GLES31.glBufferData(GLES31.GL_ARRAY_BUFFER, QUAD_VERTS.size * 4, quad, GLES31.GL_STATIC_DRAW)
        GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, 0)
        // Keeps the shader's storage block bound when compute is unavailable (Mali draws black otherwise)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, dummySsbo)
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 16, ByteBuffer.allocateDirect(16), GLES31.GL_STATIC_DRAW)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)

        val exts = GLES31.glGetString(GLES31.GL_EXTENSIONS).orEmpty()
        if (exts.contains("GL_EXT_YUV_target") && exts.contains("GL_OES_EGL_image_external_essl3")) {
            yuvProgram = linkProgram(VERTEX_SRC, mainFragment(yuv = true))
            if (yuvProgram != 0) yuvLocs = Locs(yuvProgram)
        }
        oesProgram = linkProgram(VERTEX_SRC, mainFragment(yuv = false))
        if (oesProgram != 0) oesLocs = Locs(oesProgram)

        casProgram = linkProgram(PASSTHROUGH_VERT, CAS_FRAG_SRC)
        if (casProgram != 0) {
            casTexLoc = GLES31.glGetUniformLocation(casProgram, "uTex")
            casTexelLoc = GLES31.glGetUniformLocation(casProgram, "uTexelSize")
            casSharpLoc = GLES31.glGetUniformLocation(casProgram, "uSharpness")
            casDitherLoc = GLES31.glGetUniformLocation(casProgram, "uDither")
            casSeedLoc = GLES31.glGetUniformLocation(casProgram, "uFrameSeed")
        }
        activePath = when {
            yuvProgram != 0 -> ShaderPath.YUV_TARGET
            oesProgram != 0 -> ShaderPath.EXTERNAL_OES
            else -> ShaderPath.NONE
        }
        Log.i(TAG, "shaders: path=$activePath sharpen=${casProgram != 0}")
        return activePath
    }

    fun hasCasProgram() = casProgram != 0
    fun hasOesProgram() = oesProgram != 0

    fun drawMainPass(
        oesTexId: Int,
        stMatrix: FloatArray,
        meta: HdrColorMetadata,
        settings: VideoSettings,
        hdrOutput: Boolean,
        hdrPeakNits: Float,
        useDynamic: Boolean,
        dynamicSsbo: Int,
        frameSeed: Float,
        ditherStep: Float,
        preferOes: Boolean
    ): Boolean {
        val useYuv = !preferOes && yuvProgram != 0
        val prog = if (useYuv) yuvProgram else oesProgram
        val l = (if (useYuv) yuvLocs else oesLocs) ?: return false
        GLES31.glUseProgram(prog)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES31.glUniform1i(l.tex, 0)
        GLES31.glUniformMatrix4fv(l.stMatrix, 1, false, stMatrix, 0)
        GLES31.glUniform1i(l.transfer, meta.transfer.shaderCode)
        GLES31.glUniform1i(l.matrix, meta.matrix.shaderCode)
        GLES31.glUniform1i(l.fullRange, if (meta.fullRange) 1 else 0)
        GLES31.glUniform1i(l.hdrOut, if (hdrOutput) 1 else 0)
        GLES31.glUniform1f(l.peakIn, meta.sourcePeakNits.coerceIn(203f, 10000f))
        GLES31.glUniform1f(l.peakOut, if (hdrOutput) hdrPeakNits else 203f)
        GLES31.glUniform1f(l.contrast, settings.look.contrast)
        GLES31.glUniform1f(l.saturation, settings.look.saturation)
        GLES31.glUniform1f(l.bright, settings.brightness.gamma)
        GLES31.glUniform1f(l.lift, settings.shadows.lift)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, if (dynamicSsbo != 0) dynamicSsbo else dummySsbo)
        GLES31.glUniform1i(l.dynamic, if (useDynamic && dynamicSsbo != 0) 1 else 0)
        GLES31.glUniform1f(l.dither, ditherStep)
        GLES31.glUniform1f(l.seed, frameSeed)
        drawFullscreenQuad()
        activePath = if (useYuv) ShaderPath.YUV_TARGET else ShaderPath.EXTERNAL_OES
        return true
    }

    fun drawCasPass(inputTex: Int, w: Int, h: Int, sharpness: Float, ditherStep: Float, frameSeed: Float) {
        GLES31.glUseProgram(casProgram)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, inputTex)
        GLES31.glUniform1i(casTexLoc, 0)
        GLES31.glUniform2f(casTexelLoc, 1f / w, 1f / h)
        GLES31.glUniform1f(casSharpLoc, sharpness)
        GLES31.glUniform1f(casDitherLoc, ditherStep)
        GLES31.glUniform1f(casSeedLoc, frameSeed)
        drawFullscreenQuad()
    }

    fun drawFullscreenQuad() {
        GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, quadVbo)
        GLES31.glEnableVertexAttribArray(0)
        GLES31.glVertexAttribPointer(0, 2, GLES31.GL_FLOAT, false, 16, 0)
        GLES31.glEnableVertexAttribArray(1)
        GLES31.glVertexAttribPointer(1, 2, GLES31.GL_FLOAT, false, 16, 8)
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
        GLES31.glDisableVertexAttribArray(0)
        GLES31.glDisableVertexAttribArray(1)
        GLES31.glBindBuffer(GLES31.GL_ARRAY_BUFFER, 0)
    }

    fun release() {
        GLES31.glDeleteBuffers(2, intArrayOf(quadVbo, dummySsbo), 0)
        listOf(yuvProgram, oesProgram, casProgram).filter { it != 0 }.forEach { GLES31.glDeleteProgram(it) }
        quadVbo = 0; dummySsbo = 0; yuvProgram = 0; oesProgram = 0; casProgram = 0
        activePath = ShaderPath.NONE
    }

    companion object {
        private const val TAG = "AnyVideo"
        const val GL_TEXTURE_EXTERNAL_OES = 0x8D65

        private val QUAD_VERTS = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES31.glCreateShader(type)
            GLES31.glShaderSource(shader, src)
            GLES31.glCompileShader(shader)
            val status = IntArray(1)
            GLES31.glGetShaderiv(shader, GLES31.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.w(TAG, "shader compile failed: ${GLES31.glGetShaderInfoLog(shader)}")
                GLES31.glDeleteShader(shader)
                return 0
            }
            return shader
        }

        private fun link(shaders: IntArray): Int {
            if (shaders.any { it == 0 }) {
                shaders.filter { it != 0 }.forEach { GLES31.glDeleteShader(it) }
                return 0
            }
            val prog = GLES31.glCreateProgram()
            shaders.forEach { GLES31.glAttachShader(prog, it) }
            GLES31.glLinkProgram(prog)
            shaders.forEach { GLES31.glDeleteShader(it) }
            val status = IntArray(1)
            GLES31.glGetProgramiv(prog, GLES31.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                Log.w(TAG, "program link failed: ${GLES31.glGetProgramInfoLog(prog)}")
                GLES31.glDeleteProgram(prog)
                return 0
            }
            return prog
        }

        fun linkProgram(vert: String, frag: String): Int = link(
            intArrayOf(compileShader(GLES31.GL_VERTEX_SHADER, vert), compileShader(GLES31.GL_FRAGMENT_SHADER, frag))
        )

        fun linkComputeProgram(src: String): Int = link(intArrayOf(compileShader(GLES31.GL_COMPUTE_SHADER, src)))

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

        private const val DITHER_FN = """
float triDither(vec2 px, float seed) {
    float r1 = fract(sin(dot(px + vec2(seed * 17.3, seed * 31.7), vec2(12.9898, 78.233))) * 43758.5453);
    float r2 = fract(sin(dot(px + vec2(seed * 47.1, seed * 11.9), vec2(39.3468, 11.135))) * 24634.6345);
    return r1 - r2;
}
"""

        private fun mainFragment(yuv: Boolean): String {
            val ext = if (yuv) {
                "#extension GL_OES_EGL_image_external_essl3 : require\n#extension GL_EXT_YUV_target : require"
            } else {
                "#extension GL_OES_EGL_image_external_essl3 : require"
            }
            val sampler = if (yuv) "uniform __samplerExternal2DY2YEXT uTex;" else "uniform samplerExternalOES uTex;"
            val sample = if (yuv) """
vec3 fetchRgb(vec2 uv) {
    vec3 s = texture(uTex, uv).rgb;
    float y; float u; float v;
    if (uFullRange != 0) {
        y = s.r; u = s.g - 0.5; v = s.b - 0.5;
    } else {
        y = (s.r - 16.0 / 255.0) * (255.0 / 219.0);
        u = (s.g - 128.0 / 255.0) * (255.0 / 224.0);
        v = (s.b - 128.0 / 255.0) * (255.0 / 224.0);
    }
    vec3 rgb;
    if (uMatrix == 2)      rgb = vec3(y + 1.4746 * v, y - 0.16455 * u - 0.57135 * v, y + 1.8814 * u);
    else if (uMatrix == 1) rgb = vec3(y + 1.402 * v,  y - 0.344136 * u - 0.714136 * v, y + 1.772 * u);
    else                   rgb = vec3(y + 1.5748 * v, y - 0.187324 * u - 0.468124 * v, y + 1.8556 * u);
    return clamp(rgb, 0.0, 1.0);
}
""" else """
vec3 fetchRgb(vec2 uv) {
    return clamp(texture(uTex, uv).rgb, 0.0, 1.0);
}
"""

            return """#version 310 es
$ext
precision highp float;
precision highp int;
$sampler
uniform int uTransfer;   // 0 SDR, 1 PQ, 2 HLG
uniform int uMatrix;     // 0 BT.709, 1 BT.601, 2 BT.2020
uniform int uFullRange;
uniform int uHdrOut;
uniform float uPeakIn;   // source peak from metadata, nits
uniform float uPeakOut;  // brightest nits the output may use right now
uniform float uContrast;
uniform float uSaturation;
uniform float uBright;   // mid tone gamma, below 1 is brighter
uniform float uLift;
uniform int uUseDynamic;
uniform float uDither;
uniform float uFrameSeed;
layout(std430, binding = 1) readonly buffer DynamicStats {
    float peakPq;
    float brightPq;      // 90th percentile of the frame
    float activeRatio;
    uint resetHistory;
} dynStats;
in vec2 vUv;
out vec4 fragColor;

const float WHITE = 203.0;   // nits that equal SDR white
const vec3 LUMA = vec3(0.2627, 0.6780, 0.0593);

vec3 pqDecode(vec3 e) {
    vec3 p = pow(max(e, 0.0), vec3(1.0 / 78.84375));
    return pow(max(p - 0.8359375, 0.0) / max(18.8515625 - 18.6875 * p, vec3(1e-6)), vec3(1.0 / 0.1593017578125)) * 10000.0;
}
vec3 pqEncode(vec3 nits) {
    vec3 p = pow(clamp(nits / 10000.0, 0.0, 1.0), vec3(0.1593017578125));
    return pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), vec3(78.84375));
}
vec3 hlgToNits(vec3 e) {
    const float a = 0.17883277, b = 0.28466892, c = 0.55991073;
    vec3 lin = mix(e * e / 3.0, (exp((e - c) / a) + b) / 12.0, step(vec3(0.5), e));
    float ys = max(dot(lin, LUMA), 1e-6);
    return lin * pow(ys, 0.2) * 1000.0;
}
// Everything below k is untouched; above it, k..P is folded into k..H on a log scale
float shoulder(float x, float P, float H, float k) {
    if (x <= k) return x;
    float span = log(P / k);
    float m = max(k * span / (H - k), 1.0);
    float u = clamp(log(x / k) / span, 0.0, 1.0);
    return min(x, k + (H - k) * u * m / (1.0 + (m - 1.0) * u));
}
$DITHER_FN
$sample
void main() {
    vec3 rgb = fetchRgb(vUv);
    float H = uHdrOut != 0 ? max(uPeakOut / WHITE, 1.0) : 1.0;

    // 1. Linear light in BT.2020, 1.0 = SDR white
    vec3 lin;
    if (uTransfer == 1) lin = pqDecode(rgb) / WHITE;
    else if (uTransfer == 2) lin = hlgToNits(rgb) / WHITE;
    else lin = mat3(0.627404, 0.069097, 0.016391,
                    0.329283, 0.919540, 0.088013,
                    0.043313, 0.011362, 0.895595) * pow(rgb, vec3(2.2));

    // 2. HDR: expose each scene so it is not dim, then fold the highlights into the room the screen has
    if (uTransfer != 0) {
        bool measured = uUseDynamic != 0 && dynStats.activeRatio > 0.05;
        float bright = measured ? pqDecode(vec3(dynStats.brightPq)).x / WHITE : 0.45;
        float peak = measured ? max(pqDecode(vec3(dynStats.peakPq)).x * 1.25, WHITE) : uPeakIn;
        float gain = clamp(0.6 / max(bright, 1e-3), 1.0, H > 1.05 ? 1.5 : 1.3);
        lin *= gain;
        float P = peak / WHITE * gain;
        float k = H > 1.05 ? 0.75 : 0.5;
        float m = max(lin.r, max(lin.g, lin.b));
        if (P > H && m > k) {
            float y = shoulder(m, P, H, k);
            lin *= y / m;
            lin = mix(lin, vec3(dot(lin, LUMA)), 0.25 * smoothstep(0.85 * H, H, y));
        }
    }

    // 3. Look: one curve on brightness (black and white stay put), then colour
    float Y = dot(lin, LUMA);
    if (Y > 1e-6 && Y < 1.0) {
        float v = pow(Y, 1.0 / 2.2);
        v += uContrast * v * (1.0 - v) * (2.0 * v - 0.6);
        v = pow(clamp(v, 0.0, 1.0), uBright);
        float inv = 1.0 - v;
        v += uLift * v * inv * inv * inv;
        lin *= pow(v, 2.2) / Y;
    }
    float hi = max(lin.r, max(lin.g, lin.b));
    float chroma = (hi - min(lin.r, min(lin.g, lin.b))) / max(hi, 1e-6);
    float sat = 1.0 + (uSaturation - 1.0) * (1.0 - 0.6 * chroma);
    lin = max(mix(vec3(dot(lin, LUMA)), lin, sat), 0.0);

    // 4. Encode for the surface
    vec3 outColor;
    if (uHdrOut != 0) {
        float top = max(lin.r, max(lin.g, lin.b));
        if (top > H) lin *= H / top;
        outColor = pqEncode(lin * WHITE);
    } else {
        vec3 c = mat3(1.660491, -0.124550, -0.018151,
                     -0.587641, 1.132900, -0.100579,
                     -0.072850, -0.008349, 1.118730) * lin;
        float g = max(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.0);
        float low = min(c.r, min(c.g, c.b));
        if (low < 0.0) c = mix(vec3(g), c, clamp(g / max(g - low, 1e-5), 0.0, 1.0));
        float top = max(c.r, max(c.g, c.b));
        if (top > 1.0) c /= top;
        outColor = pow(max(c, 0.0), vec3(1.0 / 2.2));
    }
    if (any(isnan(outColor))) outColor = vec3(0.0);
    if (uDither > 0.0) outColor += triDither(gl_FragCoord.xy, uFrameSeed) * uDither;
    fragColor = vec4(clamp(outColor, 0.0, 1.0), 1.0);
}
"""
        }

        // AMD Contrast Adaptive Sharpening, 5 taps, on the already encoded picture
        private const val CAS_FRAG_SRC = """#version 310 es
precision highp float;
uniform sampler2D uTex;
uniform vec2 uTexelSize;
uniform float uSharpness;
uniform float uDither;
uniform float uFrameSeed;
in vec2 vUv;
out vec4 fragColor;
$DITHER_FN
void main() {
    vec3 c = texture(uTex, vUv).rgb;
    vec3 n = texture(uTex, vUv + vec2(0.0, -uTexelSize.y)).rgb;
    vec3 s = texture(uTex, vUv + vec2(0.0, uTexelSize.y)).rgb;
    vec3 w = texture(uTex, vUv + vec2(-uTexelSize.x, 0.0)).rgb;
    vec3 e = texture(uTex, vUv + vec2(uTexelSize.x, 0.0)).rgb;
    vec3 mn = min(c, min(min(n, s), min(w, e)));
    vec3 mx = max(c, max(max(n, s), max(w, e)));
    vec3 amp = sqrt(clamp(min(mn, 1.0 - mx) / max(mx, vec3(1e-5)), 0.0, 1.0));
    vec3 wgt = amp * (-uSharpness / mix(8.0, 5.0, uSharpness));
    vec3 o = (c + (n + s + w + e) * wgt) / (1.0 + 4.0 * wgt);
    o = c + (o - c) * (1.0 + uSharpness);
    if (uDither > 0.0) o += triDither(gl_FragCoord.xy, uFrameSeed) * uDither;
    fragColor = vec4(clamp(o, 0.0, 1.0), 1.0);
}
"""
    }
}
