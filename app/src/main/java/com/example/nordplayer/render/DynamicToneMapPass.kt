package com.example.nordplayer.render

import android.opengl.GLES31
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dynamic 64-bin PQ histogram tone-mapping analyzer (100% GPU, ZERO glReadPixels):
 * - Indexed GLES 3.1 compute probe (glGetIntegeri_v; silent fallback to static BT.2390 if unsupported)
 * - Pass A: 64x36 GL_RGB10_A2 4-tap box downsample Fragment shader (PQ luma in .r)
 * - Pass B (Dispatch 1, 8x8 local / 8x5x1 groups): highp uint SSBO atomic histogram (NO float atomics, NO shared mem)
 * - glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT)
 * - Pass C (Dispatch 2, 1x1x1): 99.9th percentile peak + FALL + scene-cut snap + EMA 0.08 + zero bins
 * - Optional 16-byte SSBO readback helper for Stats OSD (called max 1/sec ONLY while Stats OSD is open!)
 */
class DynamicToneMapPass {
    companion object {
        private const val TAG = "AnyVideo"
        const val DS_WIDTH = 64
        const val DS_HEIGHT = 36
        const val HIST_BINS = 64
        const val STATS_BYTES = 16
        private const val HIST_BYTES = (HIST_BINS + 2) * 4 // 64 bins + activeCount + sumFixed
    }

    var computeSupported: Boolean = false
        private set
    var livePeakNits: Float = 0f
        private set

    private var dsYuvProg = 0
    private var dsOesProg = 0
    private var uDsTexYuv = -1
    private var uDsStYuv = -1
    private var uDsTransferYuv = -1
    private var uDsMatrixYuv = -1
    private var uDsFullRangeYuv = -1
    private var uDsTexOes = -1
    private var uDsStOes = -1
    private var uDsTransferOes = -1

    private var histProg = 0
    private var uHistTex = -1
    private var resolveProg = 0
    private var uResolveReset = -1

    private var dsFbo = 0
    private var dsTex = 0
    private var casFbo = 0
    private var casTex = 0
    private var casW = 0
    private var casH = 0

    private var histSsbo = 0
    var statsSsbo = 0
        private set

    private val resetPending = AtomicBoolean(true)

    fun init(): Boolean {
        computeSupported = probeComputeSupport()
        if (!computeSupported) {
            Log.i(TAG, "dynamic compute disabled (fallback to static BT.2390)")
            return false
        }

        // Compile 64x36 downsample shaders (both YUV_target and samplerExternalOES variants)
        val exts = GLES31.glGetString(GLES31.GL_EXTENSIONS).orEmpty()
        if (exts.contains("GL_EXT_YUV_target") && exts.contains("GL_OES_EGL_image_external_essl3")) {
            dsYuvProg = HdrShaderProgram.linkProgram(DS_VERT, buildDownsampleFrag(true))
            if (dsYuvProg != 0) {
                uDsTexYuv = GLES31.glGetUniformLocation(dsYuvProg, "uTex")
                uDsStYuv = GLES31.glGetUniformLocation(dsYuvProg, "uStMatrix")
                uDsTransferYuv = GLES31.glGetUniformLocation(dsYuvProg, "uTransfer")
                uDsMatrixYuv = GLES31.glGetUniformLocation(dsYuvProg, "uMatrix")
                uDsFullRangeYuv = GLES31.glGetUniformLocation(dsYuvProg, "uFullRange")
            }
        }
        dsOesProg = HdrShaderProgram.linkProgram(DS_VERT, buildDownsampleFrag(false))
        if (dsOesProg != 0) {
            uDsTexOes = GLES31.glGetUniformLocation(dsOesProg, "uTex")
            uDsStOes = GLES31.glGetUniformLocation(dsOesProg, "uStMatrix")
            uDsTransferOes = GLES31.glGetUniformLocation(dsOesProg, "uTransfer")
        }
        histProg = HdrShaderProgram.linkComputeProgram(HIST_COMPUTE_SRC)
        if (histProg != 0) {
            uHistTex = GLES31.glGetUniformLocation(histProg, "uDownsample")
        }
        resolveProg = HdrShaderProgram.linkComputeProgram(RESOLVE_COMPUTE_SRC)
        if (resolveProg != 0) {
            uResolveReset = GLES31.glGetUniformLocation(resolveProg, "uResetHistory")
        }

        if ((dsYuvProg == 0 && dsOesProg == 0) || histProg == 0 || resolveProg == 0) {
            Log.w(TAG, "dynamic compute shader link failed; falling back to static BT.2390")
            computeSupported = false
            return false
        }

        // Create 64x36 GL_RGB10_A2 downsample FBO
        val texIds = IntArray(1)
        GLES31.glGenTextures(1, texIds, 0)
        dsTex = texIds[0]
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, dsTex)
        GLES31.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GLES31.GL_RGB10_A2, DS_WIDTH, DS_HEIGHT)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)

        val fboIds = IntArray(1)
        GLES31.glGenFramebuffers(1, fboIds, 0)
        dsFbo = fboIds[0]
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, dsFbo)
        GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, dsTex, 0)
        val complete = GLES31.glCheckFramebufferStatus(GLES31.GL_FRAMEBUFFER) == GLES31.GL_FRAMEBUFFER_COMPLETE
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
        if (!complete) {
            Log.w(TAG, "downsample GL_RGB10_A2 FBO incomplete; falling back to static BT.2390")
            computeSupported = false
            return false
        }

        // Create SSBOs (histogram uint[] + 16-byte resolved stats)
        val ssbos = IntArray(2)
        GLES31.glGenBuffers(2, ssbos, 0)
        histSsbo = ssbos[0]
        statsSsbo = ssbos[1]

        val zeroHist = ByteBuffer.allocateDirect(HIST_BYTES).order(ByteOrder.nativeOrder())
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, histSsbo)
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, HIST_BYTES, zeroHist, GLES31.GL_DYNAMIC_COPY)

        val initStats = ByteBuffer.allocateDirect(STATS_BYTES).order(ByteOrder.nativeOrder()).apply {
            putFloat(0.75f) // ~1000 nits PQ
            putFloat(0.35f) // FALL
            putFloat(0.0f)  // activeRatio
            putInt(1)       // resetHistory = 1u
            position(0)
        }
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, statsSsbo)
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, STATS_BYTES, initStats, GLES31.GL_DYNAMIC_READ)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)

        Log.i(TAG, "dynamic 64-bin compute histogram ready (ds=${DS_WIDTH}x${DS_HEIGHT} GL_RGB10_A2, Mali-safe highp uint SSBO)")
        return true
    }

    private fun probeComputeSupport(): Boolean {
        val maj = IntArray(1)
        val min = IntArray(1)
        GLES31.glGetIntegerv(GLES31.GL_MAJOR_VERSION, maj, 0)
        GLES31.glGetIntegerv(GLES31.GL_MINOR_VERSION, min, 0)
        if (maj[0] < 3 || (maj[0] == 3 && min[0] < 1)) {
            Log.i(TAG, "GLES ${maj[0]}.${min[0]} < 3.1; compute disabled")
            return false
        }
        val count = IntArray(3)
        val size = IntArray(3)
        for (axis in 0..2) {
            val tmp = IntArray(1)
            GLES31.glGetIntegeri_v(GLES31.GL_MAX_COMPUTE_WORK_GROUP_COUNT, axis, tmp, 0)
            count[axis] = tmp[0]
            GLES31.glGetIntegeri_v(GLES31.GL_MAX_COMPUTE_WORK_GROUP_SIZE, axis, tmp, 0)
            size[axis] = tmp[0]
        }
        val ok = count[0] >= 8 && count[1] >= 5 && count[2] >= 1 &&
            size[0] >= 8 && size[1] >= 8 && size[2] >= 1
        Log.i(TAG, "compute probe GLES=${maj[0]}.${min[0]} maxCount=${count.toList()} maxSize=${size.toList()} ok=$ok")
        return ok
    }

    fun requestHistoryReset() {
        resetPending.set(true)
    }

    fun runAnalysis(
        shader: HdrShaderProgram,
        oesTexId: Int,
        stMatrix: FloatArray,
        meta: HdrColorMetadata,
        preferOesFallback: Boolean
    ): Boolean {
        if (!computeSupported || dsFbo == 0 || histSsbo == 0 || statsSsbo == 0) return false
        val useYuv = !preferOesFallback && dsYuvProg != 0
        val prog = if (useYuv) dsYuvProg else dsOesProg
        if (prog == 0) return false

        // Pass A: 64x36 4-tap box downsample into GL_RGB10_A2 FBO
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, dsFbo)
        GLES31.glViewport(0, 0, DS_WIDTH, DS_HEIGHT)
        GLES31.glUseProgram(prog)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(HdrShaderProgram.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        if (useYuv) {
            GLES31.glUniform1i(uDsTexYuv, 0)
            GLES31.glUniformMatrix4fv(uDsStYuv, 1, false, stMatrix, 0)
            GLES31.glUniform1i(uDsTransferYuv, meta.transfer.shaderCode)
            GLES31.glUniform1i(uDsMatrixYuv, meta.matrix.shaderCode)
            GLES31.glUniform1i(uDsFullRangeYuv, if (meta.fullRange) 1 else 0)
        } else {
            GLES31.glUniform1i(uDsTexOes, 0)
            GLES31.glUniformMatrix4fv(uDsStOes, 1, false, stMatrix, 0)
            GLES31.glUniform1i(uDsTransferOes, meta.transfer.shaderCode)
        }
        shader.drawFullscreenQuad()
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)

        // Pass B: Dispatch 1 (8x8 local, 8x5x1 groups) -> 64-bin uint histogram (sampler2D + texelFetch works on Mali & Adreno)
        GLES31.glUseProgram(histProg)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, dsTex)
        GLES31.glUniform1i(uHistTex, 0)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, histSsbo)
        GLES31.glDispatchCompute(8, 5, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)

        // Pass C: Dispatch 2 (1x1x1) -> 99.9th percentile peak + FALL + scene-cut snap + EMA 0.08 + zero bins
        val resetFlag = if (resetPending.getAndSet(false)) 1 else 0
        GLES31.glUseProgram(resolveProg)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, histSsbo)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, statsSsbo)
        GLES31.glUniform1ui(uResolveReset, resetFlag)
        GLES31.glDispatchCompute(1, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        return true
    }

    /**
     * Reads back the tiny 16-byte stats SSBO ONLY when explicitly requested by the Stats OSD
     * (max 1 Hz while Stats panel is open; NEVER called during normal playback).
     */
    fun readBackPeakNitsForStatsOnly(): Float {
        if (!computeSupported || statsSsbo == 0) return 0f
        return try {
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, statsSsbo)
            val mapped = GLES31.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                0,
                STATS_BYTES,
                GLES31.GL_MAP_READ_BIT
            ) as? ByteBuffer
            val peakPq = if (mapped != null) {
                mapped.order(ByteOrder.nativeOrder())
                val v = mapped.getFloat(0)
                GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
                v
            } else {
                0f
            }
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
            livePeakNits = if (peakPq > 0f && peakPq <= 1f) pqToNitsCpu(peakPq) else 0f
            livePeakNits
        } catch (_: Exception) {
            0f
        }
    }

    /** Ensures an intermediate GL_RGB10_A2 FBO exists for 2-pass smart AMD CAS. */
    fun ensureCasFbo(width: Int, height: Int): Pair<Int, Int>? {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        if (casFbo != 0 && casTex != 0 && casW == w && casH == h) {
            return casFbo to casTex
        }
        releaseCasFbo()
        val tex = IntArray(1)
        GLES31.glGenTextures(1, tex, 0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, tex[0])
        GLES31.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GLES31.GL_RGB10_A2, w, h)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)

        val fbo = IntArray(1)
        GLES31.glGenFramebuffers(1, fbo, 0)
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbo[0])
        GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, tex[0], 0)
        val ok = GLES31.glCheckFramebufferStatus(GLES31.GL_FRAMEBUFFER) == GLES31.GL_FRAMEBUFFER_COMPLETE
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
        if (!ok) {
            GLES31.glDeleteFramebuffers(1, fbo, 0)
            GLES31.glDeleteTextures(1, tex, 0)
            return null
        }
        casFbo = fbo[0]
        casTex = tex[0]
        casW = w
        casH = h
        return casFbo to casTex
    }

    private fun releaseCasFbo() {
        if (casFbo != 0) GLES31.glDeleteFramebuffers(1, intArrayOf(casFbo), 0)
        if (casTex != 0) GLES31.glDeleteTextures(1, intArrayOf(casTex), 0)
        casFbo = 0
        casTex = 0
        casW = 0
        casH = 0
    }

    fun release() {
        releaseCasFbo()
        if (dsFbo != 0) GLES31.glDeleteFramebuffers(1, intArrayOf(dsFbo), 0)
        if (dsTex != 0) GLES31.glDeleteTextures(1, intArrayOf(dsTex), 0)
        if (histSsbo != 0) GLES31.glDeleteBuffers(1, intArrayOf(histSsbo), 0)
        if (statsSsbo != 0) GLES31.glDeleteBuffers(1, intArrayOf(statsSsbo), 0)
        if (dsYuvProg != 0) GLES31.glDeleteProgram(dsYuvProg)
        if (dsOesProg != 0) GLES31.glDeleteProgram(dsOesProg)
        if (histProg != 0) GLES31.glDeleteProgram(histProg)
        if (resolveProg != 0) GLES31.glDeleteProgram(resolveProg)
        dsFbo = 0; dsTex = 0; histSsbo = 0; statsSsbo = 0
        dsYuvProg = 0; dsOesProg = 0; histProg = 0; resolveProg = 0
        computeSupported = false
    }

    private fun pqToNitsCpu(e: Float): Float {
        val m1 = 2610.0 / 16384.0
        val m2 = (2523.0 / 4096.0) * 128.0
        val c1 = 3424.0 / 4096.0
        val c2 = (2413.0 / 4096.0) * 32.0
        val c3 = (2392.0 / 4096.0) * 32.0
        val p = Math.pow(e.coerceIn(0f, 1f).toDouble(), 1.0 / m2)
        val num = (p - c1).coerceAtLeast(0.0)
        val den = (c2 - c3 * p).coerceAtLeast(1e-6)
        return (Math.pow(num / den, 1.0 / m1) * 10000.0).toFloat()
    }

    private val DS_VERT = """#version 310 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uStMatrix;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = (uStMatrix * vec4(aUv, 0.0, 1.0)).xy;
}
"""

    private fun buildDownsampleFrag(useYuvTarget: Boolean): String {
        val ext = if (useYuvTarget) {
            """#extension GL_OES_EGL_image_external_essl3 : require
#extension GL_EXT_YUV_target : require"""
        } else {
            """#extension GL_OES_EGL_image_external_essl3 : require"""
        }
        val sampler = if (useYuvTarget) "uniform __samplerExternal2DY2YEXT uTex;" else "uniform samplerExternalOES uTex;"
        val sampleFn = if (useYuvTarget) {
            """
highp float samplePqLuma(vec2 uv) {
    vec3 yuv = texture(uTex, clamp(uv, 0.0, 1.0)).rgb;
    highp float y = (uFullRange != 0) ? clamp(float(yuv.r), 0.0, 1.0)
        : clamp((float(yuv.r) - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
    if (uTransfer == 2) {
        // Approximate HLG Y -> PQ domain for uniform histogram
        highp float lin = (y < 0.5) ? (y * y / 3.0) : ((exp((y - 0.55991073) / 0.17883277) + (1.0 - 4.0 * 0.17883277)) / 12.0);
        highp float nits = lin * pow(max(lin, 1e-6), 0.2) * 1000.0;
        highp float yn = clamp(nits / 10000.0, 0.0, 1.0);
        highp float ym1 = pow(max(yn, 0.0), 2610.0 / 16384.0);
        return pow(max((3424.0 / 4096.0 + (2413.0 / 4096.0 * 32.0) * ym1) / (1.0 + (2392.0 / 4096.0 * 32.0) * ym1), 0.0), (2523.0 / 4096.0) * 128.0);
    }
    return y;
}
"""
        } else {
            """
highp float samplePqLuma(vec2 uv) {
    highp vec3 rgb = clamp(vec3(texture(uTex, clamp(uv, 0.0, 1.0)).rgb), vec3(0.0), vec3(1.0));
    highp float maxC = max(rgb.r, max(rgb.g, rgb.b));
    highp float luma = dot(rgb, vec3(0.2627, 0.6780, 0.0593));
    highp float e = mix(luma, maxC, 0.45);
    if (uTransfer == 2) {
        highp float lin = (e < 0.5) ? (e * e / 3.0) : ((exp((e - 0.55991073) / 0.17883277) + (1.0 - 4.0 * 0.17883277)) / 12.0);
        highp float nits = lin * pow(max(lin, 1e-6), 0.2) * 1000.0;
        highp float yn = clamp(nits / 10000.0, 0.0, 1.0);
        highp float ym1 = pow(max(yn, 0.0), 2610.0 / 16384.0);
        return pow(max((3424.0 / 4096.0 + (2413.0 / 4096.0 * 32.0) * ym1) / (1.0 + (2392.0 / 4096.0 * 32.0) * ym1), 0.0), (2523.0 / 4096.0) * 128.0);
    }
    return e;
}
"""
        }

        val matUniforms = if (useYuvTarget) {
            "uniform int uMatrix;\nuniform int uFullRange;"
        } else ""

        return """#version 310 es
$ext
precision mediump float;
$sampler
uniform int uTransfer;
$matUniforms
in vec2 vUv;
out vec4 fragColor;
$sampleFn
void main() {
    vec2 cell = vec2(1.0 / 64.0, 1.0 / 36.0) * 0.25;
    highp float l0 = samplePqLuma(vUv + vec2(-cell.x, -cell.y));
    highp float l1 = samplePqLuma(vUv + vec2( cell.x, -cell.y));
    highp float l2 = samplePqLuma(vUv + vec2(-cell.x,  cell.y));
    highp float l3 = samplePqLuma(vUv + vec2( cell.x,  cell.y));
    highp float avg = (l0 + l1 + l2 + l3) * 0.25;
    highp float mx = max(max(l0, l1), max(l2, l3));
    fragColor = vec4(mx, avg, 0.0, 1.0);
}
"""
    }

    // Dispatch 1: 8x8 local workgroup, 8x5x1 groups -> covers 64x36 exactly
    // NO shared memory, NO float atomics (safe on ARM Mali!)
    private val HIST_COMPUTE_SRC = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;
uniform highp sampler2D uDownsample;
layout(std430, binding = 0) buffer HistData {
    highp uint bins[64];
    highp uint activeCount;
    highp uint sumFixed;
} hist;

void main() {
    ivec2 coord = ivec2(gl_GlobalInvocationID.xy);
    if (coord.x >= 64 || coord.y >= 36) return;
    highp float pqLum = texelFetch(uDownsample, coord, 0).r;
    if (pqLum < 0.005) return; // Ignore black letterbox/pillarbox bars
    highp uint bin = min(uint(clamp(pqLum, 0.0, 1.0) * 63.0 + 0.5), 63u);
    atomicAdd(hist.bins[bin], 1u);
    atomicAdd(hist.activeCount, 1u);
    highp uint fixedVal = uint(clamp(pqLum, 0.0, 1.0) * 65535.0);
    atomicAdd(hist.sumFixed, fixedVal);
}
"""

    // Dispatch 2: 1x1x1 -> 99.9th percentile peak (subtitle-immune) + FALL + scene-cut snap + EMA 0.08 + zero bins
    private val RESOLVE_COMPUTE_SRC = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 1, local_size_y = 1, local_size_z = 1) in;
layout(std430, binding = 0) buffer HistData {
    highp uint bins[64];
    highp uint activeCount;
    highp uint sumFixed;
} hist;
layout(std430, binding = 1) buffer DynamicStats {
    highp float smoothedPeakPq;
    highp float smoothedBrightPq;
    highp float activeRatio;
    highp uint resetHistory;
} outStats;
uniform highp uint uResetHistory;

void main() {
    highp uint total = hist.activeCount;
    highp float ratio = float(total) / (64.0 * 36.0);
    highp float curPeak = outStats.smoothedPeakPq;
    highp float curFall = outStats.smoothedBrightPq;

    if (total > 8u) {
        highp float avgPq = (float(hist.sumFixed) / 65535.0) / float(total);
        // 99.9th percentile avoids tiny bright subtitles spiking the whole frame
        highp uint threshold = max(uint(float(total) * 0.999), 1u);
        highp uint acc = 0u;
        highp uint peakBin = 63u;
        for (uint i = 0u; i < 64u; i++) {
            acc += hist.bins[i];
            if (acc >= threshold) {
                peakBin = i;
                break;
            }
        }
        highp float measuredPeak = (float(peakBin) + 0.5) / 64.0;
        highp uint brightCount = max(uint(float(total) * 0.90), 1u);
        highp uint seen = 0u;
        highp float measuredFall = avgPq;
        for (uint i = 0u; i < 64u; i++) {
            seen += hist.bins[i];
            if (seen >= brightCount) { measuredFall = (float(i) + 0.5) / 64.0; break; }
        }

        bool sceneCut = (uResetHistory != 0u) || (outStats.resetHistory != 0u)
            || (abs(measuredFall - curFall) > 0.12)
            || (abs(measuredPeak - curPeak) > 0.20);
        if (sceneCut) {
            curPeak = measuredPeak;
            curFall = measuredFall;
        } else {
            curPeak = mix(curPeak, measuredPeak, 0.08);
            curFall = mix(curFall, measuredFall, 0.08);
        }
        outStats.smoothedPeakPq = curPeak;
        outStats.smoothedBrightPq = curFall;
        outStats.activeRatio = ratio;
        outStats.resetHistory = 0u;
    } else if (uResetHistory != 0u) {
        outStats.resetHistory = 1u;
        outStats.activeRatio = 0.0;
    }

    // Clear histogram and counters for the next frame
    for (uint i = 0u; i < 64u; i++) {
        hist.bins[i] = 0u;
    }
    hist.activeCount = 0u;
    hist.sumFixed = 0u;
}
"""
}
