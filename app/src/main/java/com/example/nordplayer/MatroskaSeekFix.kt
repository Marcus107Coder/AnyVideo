package com.example.nordplayer

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Some MKVs point to their seek index (Cues) through a second SeekHead, which ExoPlayer
 * doesn't follow. We rewrite that pointer in memory only; the file is never changed.
 */
class Patch(val offset: Long, val bytes: ByteArray)

class SeekAnalysis(val patches: List<Patch>, val hasCues: Boolean, val directFile: File?)

private const val SEGMENT = 0x18538067L
private const val SEEK_HEAD = 0x114D9B74L
private const val SEEK = 0x4DBBL
private const val SEEK_ID = 0x53ABL
private const val SEEK_POS = 0x53ACL
private const val CUES = 0x1C53BB6BL

private class Element(val id: Long, val data: Long, val size: Long)
private class Entry(val target: Long, val idAt: Long, val idLen: Int, val posAt: Long, val posLen: Int, val pos: Long)

private fun FileChannel.bytes(at: Long, n: Int): ByteArray {
    val b = ByteBuffer.allocate(n)
    while (b.hasRemaining()) if (read(b, at + b.position()) < 0) error("short read")
    return b.array()
}

private fun number(b: ByteArray) = b.fold(0L) { acc, x -> (acc shl 8) or (x.toLong() and 0xff) }

private fun FileChannel.element(at: Long): Element {
    var p = at
    fun vint(keepMarker: Boolean): Long {
        val first = bytes(p, 1)[0].toInt() and 0xff
        val len = Integer.numberOfLeadingZeros(first) - 23
        require(len in 1..8)
        var v = number(bytes(p, len))
        if (!keepMarker) v = v and (1L shl (7 * len)) - 1
        p += len
        return v
    }
    val id = vint(true)
    val size = vint(false)
    return Element(id, p, size)
}

private fun FileChannel.entries(head: Element): List<Entry> {
    val out = mutableListOf<Entry>()
    var p = head.data
    while (p < head.data + head.size) {
        val seek = element(p)
        if (seek.id == SEEK) {
            var q = seek.data
            var id: Element? = null
            var pos: Element? = null
            while (q < seek.data + seek.size) {
                val e = element(q)
                if (e.id == SEEK_ID) id = e
                if (e.id == SEEK_POS) pos = e
                q = e.data + e.size
            }
            if (id != null && pos != null) {
                out += Entry(
                    number(bytes(id.data, id.size.toInt())), id.data, id.size.toInt(),
                    pos.data, pos.size.toInt(), number(bytes(pos.data, pos.size.toInt()))
                )
            }
        }
        p = seek.data + seek.size
    }
    return out
}

/**
 * Attempts to resolve a `content://` or `file://` URI to a directly readable [File] path
 * so ExoPlayer can use [androidx.media3.datasource.FileDataSource] and bypass slow SAF overhead
 * (especially on external USB OTG SSDs / flash drives).
 */
fun resolveDirectFile(context: Context, uri: Uri): File? = try {
    when (uri.scheme) {
        "file" -> uri.path?.let(::File)?.takeIf { it.isFile && it.canRead() }
        "content" -> {
            val candidate: File? = when (uri.authority) {
                "com.android.externalstorage.documents" -> {
                    val docId = DocumentsContract.getDocumentId(uri)
                    val parts = docId.split(":", limit = 2)
                    if (parts.size == 2) {
                        val volume = parts[0]
                        val rel = parts[1].trimStart('/')
                        if (volume.equals("primary", ignoreCase = true)) {
                            File(Environment.getExternalStorageDirectory(), rel)
                        } else {
                            File("/storage/$volume/$rel")
                        }
                    } else null
                }
                "media" -> {
                    @Suppress("DEPRECATION")
                    context.contentResolver.query(
                        uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null
                    )?.use { c ->
                        if (c.moveToFirst()) c.getString(0)?.let(::File) else null
                    }
                }
                else -> null
            }
            candidate?.takeIf { it.isFile && it.canRead() }
        }
        else -> null
    }
} catch (_: Exception) {
    null
}

fun analyzeMkvSeek(context: Context, uri: Uri): SeekAnalysis {
    val direct = resolveDirectFile(context, uri)
    return try {
        val analyze: (FileChannel) -> SeekAnalysis = { ch ->
            analyzeMkvBytes(direct) { at, n -> ch.bytes(at, n) }
        }

        if (direct != null) {
            FileInputStream(direct).use { fis -> analyze(fis.channel) }
        } else {
            context.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use(analyze)
            }
        }
    } catch (_: Exception) {
        // Not an MKV or not seekable: treat Cues as unknown so player uses safe default
        SeekAnalysis(emptyList(), hasCues = true, directFile = direct)
    }
}

private val remoteSeekCache = object : LinkedHashMap<String, SeekAnalysis>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SeekAnalysis>?): Boolean = size > 64
}

/**
 * Inspects remote HTTP MKVs via small Range requests (~4 KiB windows) so files whose Cues live
 * behind a secondary SeekHead can still seek immediately without scanning clusters over USB/Wi-Fi.
 * Enforces private-HTTP-only for cleartext URLs and caches results per URL across seeks.
 */
fun analyzeRemoteMkvSeek(url: String, headers: Map<String, String> = emptyMap()): SeekAnalysis {
    val cacheKey = url.substringBefore('#')
    synchronized(remoteSeekCache) {
        remoteSeekCache[cacheKey]?.let { return it }
    }
    if (url.startsWith("http://", ignoreCase = true) && !PcBridgeClient.isPrivateHttpUrl(url)) {
        return SeekAnalysis(emptyList(), hasCues = true, directFile = null)
    }
    val result = try {
        var cachedStart = -1L
        var cachedBuf = ByteArray(0)
        val readRange: (Long, Int) -> ByteArray = { at, n ->
            if (cachedStart >= 0 && at >= cachedStart && at + n <= cachedStart + cachedBuf.size) {
                val off = (at - cachedStart).toInt()
                cachedBuf.copyOfRange(off, off + n)
            } else {
                val winLen = maxOf(n, 4096)
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                conn.setRequestProperty("Range", "bytes=$at-${at + winLen - 1}")
                val data = try {
                    if (conn.responseCode !in 200..299) error("http ${conn.responseCode}")
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    conn.disconnect()
                }
                cachedStart = at
                cachedBuf = data
                require(data.size >= n)
                data.copyOfRange(0, n)
            }
        }
        analyzeMkvBytes(null, readRange)
    } catch (_: Exception) {
        SeekAnalysis(emptyList(), hasCues = true, directFile = null)
    }
    synchronized(remoteSeekCache) {
        remoteSeekCache[cacheKey] = result
    }
    return result
}

private fun analyzeMkvBytes(direct: File?, readBytes: (Long, Int) -> ByteArray): SeekAnalysis {
    fun elementAt(at: Long): Element {
        var p = at
        fun vint(keepMarker: Boolean): Long {
            val first = readBytes(p, 1)[0].toInt() and 0xff
            val len = Integer.numberOfLeadingZeros(first) - 23
            require(len in 1..8)
            var v = number(readBytes(p, len))
            if (!keepMarker) v = v and (1L shl (7 * len)) - 1
            p += len
            return v
        }
        val id = vint(true)
        val size = vint(false)
        return Element(id, p, size)
    }

    fun entriesIn(head: Element): List<Entry> {
        val out = mutableListOf<Entry>()
        var p = head.data
        while (p < head.data + head.size) {
            val seek = elementAt(p)
            if (seek.id == SEEK) {
                var q = seek.data
                var id: Element? = null
                var pos: Element? = null
                while (q < seek.data + seek.size) {
                    val e = elementAt(q)
                    if (e.id == SEEK_ID) id = e
                    if (e.id == SEEK_POS) pos = e
                    q = e.data + e.size
                }
                if (id != null && pos != null) {
                    out += Entry(
                        number(readBytes(id.data, id.size.toInt())), id.data, id.size.toInt(),
                        pos.data, pos.size.toInt(), number(readBytes(pos.data, pos.size.toInt()))
                    )
                }
            }
            p = seek.data + seek.size
        }
        return out
    }

    val ebml = elementAt(0)
    if (ebml.id != 0x1A45DFA3L) {
        return SeekAnalysis(emptyList(), hasCues = true, directFile = direct)
    }
    val segment = elementAt(ebml.data + ebml.size)
    require(segment.id == SEGMENT)
    var p = segment.data
    var head = elementAt(p)
    var tries = 0
    while (head.id != SEEK_HEAD && tries++ < 8) {
        p = head.data + head.size
        head = elementAt(p)
    }
    if (head.id != SEEK_HEAD) return SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
    val first = entriesIn(head)
    if (first.any { it.target == CUES }) return SeekAnalysis(emptyList(), hasCues = true, directFile = direct)
    val link = first.firstOrNull { it.target == SEEK_HEAD && it.idLen == 4 }
        ?: return SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
    val second = elementAt(segment.data + link.pos)
    if (second.id != SEEK_HEAD) return SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
    val cues = entriesIn(second).firstOrNull { it.target == CUES }
        ?: return SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
    require(link.posLen >= 8 || cues.pos < (1L shl (8 * link.posLen)))
    val pos = ByteArray(link.posLen) { i ->
        (cues.pos ushr (8 * (link.posLen - 1 - i))).toByte()
    }
    val id = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)
    return SeekAnalysis(
        patches = listOf(Patch(link.idAt, id), Patch(link.posAt, pos)),
        hasCues = true,
        directFile = direct
    )
}

fun findSeekFix(context: Context, uri: Uri): List<Patch> = analyzeMkvSeek(context, uri).patches

class HdrBitstreamInfo(
    val type: String, // "HDR10" or "HLG"
    val staticInfo: ByteArray?,
    val maxNits: Int,
    val summary: String
)

private fun splitHevcNalUnits(raw: ByteArray): List<ByteArray> {
    val nals = mutableListOf<ByteArray>()
    // 1. Try Annex-B start codes (00 00 01 or 00 00 00 01)
    var i = 0
    val starts = mutableListOf<Int>()
    while (i + 3 < raw.size) {
        if (raw[i].toInt() == 0 && raw[i + 1].toInt() == 0) {
            if (raw[i + 2].toInt() == 1) {
                starts += i + 3
                i += 3
                continue
            } else if (i + 4 < raw.size && raw[i + 2].toInt() == 0 && raw[i + 3].toInt() == 1) {
                starts += i + 4
                i += 4
                continue
            }
        }
        i++
    }
    if (starts.isNotEmpty()) {
        for (idx in starts.indices) {
            val s = starts[idx]
            var e = if (idx + 1 < starts.size) starts[idx + 1] - 3 else raw.size
            while (e > s && raw[e - 1].toInt() == 0) e--
            if (e > s) nals += raw.copyOfRange(s, e)
        }
        return nals
    }
    // 2. Fallback: parse hvcC header (version=1, 22 bytes header + arrays)
    if (raw.size > 23 && raw[0].toInt() == 1) {
        try {
            val numArrays = raw[22].toInt() and 0xFF
            var p = 23
            for (a in 0 until numArrays) {
                if (p + 3 > raw.size) break
                val count = ((raw[p + 1].toInt() and 0xFF) shl 8) or (raw[p + 2].toInt() and 0xFF)
                p += 3
                for (n in 0 until count) {
                    if (p + 2 > raw.size) break
                    val len = ((raw[p].toInt() and 0xFF) shl 8) or (raw[p + 1].toInt() and 0xFF)
                    p += 2
                    if (len > 0 && p + len <= raw.size) nals += raw.copyOfRange(p, p + len)
                    p += len
                }
            }
        } catch (_: Exception) {
        }
    }
    return nals
}

private fun unescapeRbsp(nal: ByteArray, start: Int = 0): ByteArray {
    val rbsp = ByteArray((nal.size - start).coerceAtLeast(0))
    var outLen = 0
    var zeros = 0
    for (i in start until nal.size) {
        val b = nal[i].toInt() and 0xFF
        if (zeros >= 2 && b == 3) {
            zeros = 0
            continue
        }
        rbsp[outLen++] = b.toByte()
        zeros = if (b == 0) zeros + 1 else 0
    }
    return rbsp.copyOf(outLen)
}

private class HevcBitReader(private val data: ByteArray) {
    private var bitPos = 0

    fun remainingBits(): Int = (data.size * 8) - bitPos

    fun readBits(n: Int): Int {
        if (n <= 0 || remainingBits() < n) return -1
        var out = 0
        for (i in 0 until n) {
            val b = (data[bitPos ushr 3].toInt() ushr (7 - (bitPos and 7))) and 1
            out = (out shl 1) or b
            bitPos++
        }
        return out
    }

    fun readFlag(): Boolean = readBits(1) == 1

    fun skipBits(n: Int): Boolean {
        if (n < 0 || remainingBits() < n) return false
        bitPos += n
        return true
    }

    fun readUe(): Int {
        var zeros = 0
        while (remainingBits() > 0 && readBits(1) == 0) {
            zeros++
            if (zeros > 30) return -1
        }
        if (zeros == 0) return 0
        val suffix = readBits(zeros)
        if (suffix < 0) return -1
        return ((1 shl zeros) - 1) + suffix
    }

    fun skipSe(): Boolean = readUe() >= 0
}

private fun skipHevcScalingList(br: HevcBitReader): Boolean {
    for (sizeId in 0..3) {
        val step = if (sizeId == 3) 3 else 1
        var matrixId = 0
        while (matrixId < 6) {
            if (br.remainingBits() < 1) return false
            if (!br.readFlag()) {
                if (br.readUe() < 0) return false
            } else {
                val coefNum = minOf(64, 1 shl (4 + (sizeId shl 1)))
                if (sizeId > 1 && !br.skipSe()) return false
                for (i in 0 until coefNum) {
                    if (!br.skipSe()) return false
                }
            }
            matrixId += step
        }
    }
    return true
}

/**
 * Parses an HEVC SPS RBSP (NAL type 33, bytes after the 2-byte NAL header)
 * to extract exact colour_primaries / transfer_characteristics from VUI parameters.
 */
private fun parseHevcSpsHdrType(rbsp: ByteArray): String? {
    val br = HevcBitReader(rbsp)
    if (!br.skipBits(4)) return null // sps_video_parameter_set_id
    val maxSubLayersMinus1 = br.readBits(3)
    if (maxSubLayersMinus1 < 0 || maxSubLayersMinus1 > 6) return null
    if (!br.skipBits(1)) return null // sps_temporal_id_nesting_flag

    // profile_tier_level(1, maxSubLayersMinus1)
    if (!br.skipBits(96)) return null // general profile + flags + level_idc
    val subProfilePresent = BooleanArray(maxSubLayersMinus1)
    val subLevelPresent = BooleanArray(maxSubLayersMinus1)
    for (i in 0 until maxSubLayersMinus1) {
        if (br.remainingBits() < 2) return null
        subProfilePresent[i] = br.readFlag()
        subLevelPresent[i] = br.readFlag()
    }
    if (maxSubLayersMinus1 > 0) {
        if (!br.skipBits(2 * (8 - maxSubLayersMinus1))) return null
    }
    for (i in 0 until maxSubLayersMinus1) {
        if (subProfilePresent[i] && !br.skipBits(88)) return null
        if (subLevelPresent[i] && !br.skipBits(8)) return null
    }

    if (br.readUe() < 0) return null // sps_seq_parameter_set_id
    val chromaFormatIdc = br.readUe()
    if (chromaFormatIdc < 0) return null
    if (chromaFormatIdc == 3 && !br.skipBits(1)) return null // separate_colour_plane_flag
    if (br.readUe() < 0 || br.readUe() < 0) return null // width, height
    if (br.remainingBits() < 1) return null
    if (br.readFlag()) { // conformance_window_flag
        repeat(4) { if (br.readUe() < 0) return null }
    }
    val bitDepthLumaMinus8 = br.readUe()
    val bitDepthChromaMinus8 = br.readUe()
    if (bitDepthLumaMinus8 < 0 || bitDepthChromaMinus8 < 0) return null
    val log2MaxPocLsbMinus4 = br.readUe()
    if (log2MaxPocLsbMinus4 < 0) return null

    if (br.remainingBits() < 1) return null
    val subOrderingPresent = br.readFlag()
    val startSub = if (subOrderingPresent) 0 else maxSubLayersMinus1
    for (i in startSub..maxSubLayersMinus1) {
        repeat(3) { if (br.readUe() < 0) return null }
    }
    repeat(6) { if (br.readUe() < 0) return null } // coding/transform sizes & depths

    if (br.remainingBits() < 1) return null
    if (br.readFlag()) { // scaling_list_enabled_flag
        if (br.remainingBits() < 1) return null
        if (br.readFlag() && !skipHevcScalingList(br)) return null
    }
    if (!br.skipBits(2)) return null // amp_enabled_flag, sample_adaptive_offset_enabled_flag
    if (br.remainingBits() < 1) return null
    if (br.readFlag()) { // pcm_enabled_flag
        if (!br.skipBits(8)) return null
        if (br.readUe() < 0 || br.readUe() < 0) return null
        if (!br.skipBits(1)) return null
    }

    val numStRps = br.readUe()
    if (numStRps < 0 || numStRps > 64) return null
    val numDeltaPocs = IntArray(numStRps)
    for (i in 0 until numStRps) {
        val interPred = if (i != 0) {
            if (br.remainingBits() < 1) return null
            br.readFlag()
        } else false
        if (interPred) {
            val deltaIdxMinus1 = if (i == numStRps) br.readUe() else 0
            if (deltaIdxMinus1 < 0) return null
            val refIdx = i - (deltaIdxMinus1 + 1)
            if (refIdx < 0 || refIdx >= i) return null
            if (!br.skipBits(1) || br.readUe() < 0) return null
            var cnt = 0
            for (j in 0..numDeltaPocs[refIdx]) {
                if (br.remainingBits() < 1) return null
                val used = br.readFlag()
                var keep = used
                if (!used) {
                    if (br.remainingBits() < 1) return null
                    keep = br.readFlag()
                }
                if (keep) cnt++
            }
            numDeltaPocs[i] = cnt
        } else {
            val numNeg = br.readUe()
            val numPos = br.readUe()
            if (numNeg < 0 || numPos < 0 || numNeg + numPos > 64) return null
            for (j in 0 until numNeg) {
                if (br.readUe() < 0 || !br.skipBits(1)) return null
            }
            for (j in 0 until numPos) {
                if (br.readUe() < 0 || !br.skipBits(1)) return null
            }
            numDeltaPocs[i] = numNeg + numPos
        }
    }

    if (br.remainingBits() < 1) return null
    if (br.readFlag()) { // long_term_ref_pics_present_flag
        val nLt = br.readUe()
        if (nLt < 0 || nLt > 64) return null
        val pocBits = (log2MaxPocLsbMinus4 + 4).coerceIn(4, 16)
        repeat(nLt) { if (!br.skipBits(pocBits + 1)) return null }
    }
    if (!br.skipBits(2)) return null // temporal_mvp, strong_intra_smoothing
    if (br.remainingBits() < 1 || !br.readFlag()) return null // vui_parameters_present_flag

    // vui_parameters()
    if (br.remainingBits() < 1) return null
    if (br.readFlag()) { // aspect_ratio_info_present_flag
        val idc = br.readBits(8)
        if (idc < 0) return null
        if (idc == 255 && !br.skipBits(32)) return null
    }
    if (br.remainingBits() < 1) return null
    if (br.readFlag() && !br.skipBits(1)) return null // overscan_info_present_flag
    if (br.remainingBits() < 1 || !br.readFlag()) return null // video_signal_type_present_flag
    if (!br.skipBits(4)) return null // video_format(3), video_full_range_flag(1)
    if (br.remainingBits() < 1 || !br.readFlag()) return null // colour_description_present_flag
    val primaries = br.readBits(8)
    val transfer = br.readBits(8)
    val matrix = br.readBits(8)
    if (primaries < 0 || transfer < 0 || matrix < 0) return null

    if (bitDepthLumaMinus8 + 8 < 10 || primaries != 9) return null
    return when (transfer) {
        16 -> "HDR10"
        18 -> "HLG"
        else -> null
    }
}

/**
 * Inspects HEVC `hvcC` / Annex-B initialization data (SPS VUI + PREFIX_SEI 137/144)
 * for HDR10/HLG and optional CTA-861.3 static mastering metadata.
 */
fun extractHdrInfoFromHevcInitData(initData: List<ByteArray>): HdrBitstreamInfo? {
    return try {
        var hdrType: String? = null
        val cta861 = ByteArray(25)
        var hasMastering = false
        var hasCll = false
        var maxLumNits = 0
        var maxCll = 0
        var maxFall = 0

        for (raw in initData) {
            if (raw.size < 6) continue
            for (nal in splitHevcNalUnits(raw)) {
                if (nal.size < 4) continue
                val nalType = (nal[0].toInt() ushr 1) and 0x3F
                if (nalType == 33 && hdrType == null) {
                    hdrType = parseHevcSpsHdrType(unescapeRbsp(nal, 2))
                    continue
                }
                if (nalType != 39 && nalType != 40) continue
                val payload = unescapeRbsp(nal, 2)
                var p = 0
                while (p < payload.size - 1) {
                    if (payload[p].toInt() == 0x80) break // rbsp trailing bits
                    var pType = 0
                    while (p < payload.size && (payload[p].toInt() and 0xFF) == 0xFF) { pType += 255; p++ }
                    if (p >= payload.size) break
                    pType += payload[p++].toInt() and 0xFF

                    var pSize = 0
                    while (p < payload.size && (payload[p].toInt() and 0xFF) == 0xFF) { pSize += 255; p++ }
                    if (p >= payload.size) break
                    pSize += payload[p++].toInt() and 0xFF
                    if (p + pSize > payload.size) break

                    if (pType == 137 && pSize >= 24) {
                        // mastering_display_colour_volume (G, B, R, White, maxLum, minLum in 0.0001)
                        fun u16(off: Int) = ((payload[off].toInt() and 0xFF) shl 8) or (payload[off + 1].toInt() and 0xFF)
                        fun putLe16(dst: Int, v: Int) {
                            cta861[dst] = (v and 0xFF).toByte()
                            cta861[dst + 1] = ((v ushr 8) and 0xFF).toByte()
                        }
                        // CTA-861.3 Type 1 expects R, G, B (or device order); H.265 stores G(0), B(1), R(2)
                        putLe16(1, u16(p + 8)); putLe16(3, u16(p + 10))   // Rx, Ry
                        putLe16(5, u16(p + 0)); putLe16(7, u16(p + 2))    // Gx, Gy
                        putLe16(9, u16(p + 4)); putLe16(11, u16(p + 6))   // Bx, By
                        putLe16(13, u16(p + 12)); putLe16(15, u16(p + 14)) // Wx, Wy
                        val maxLum = ((payload[p + 16].toLong() and 0xFF) shl 24) or
                            ((payload[p + 17].toLong() and 0xFF) shl 16) or
                            ((payload[p + 18].toLong() and 0xFF) shl 8) or
                            (payload[p + 19].toLong() and 0xFF)
                        val minLum = ((payload[p + 20].toLong() and 0xFF) shl 24) or
                            ((payload[p + 21].toLong() and 0xFF) shl 16) or
                            ((payload[p + 22].toLong() and 0xFF) shl 8) or
                            (payload[p + 23].toLong() and 0xFF)
                        maxLumNits = (maxLum / 10_000L).toInt().coerceIn(0, 65535)
                        val minTenthsMs = minLum.toInt().coerceIn(0, 65535)
                        putLe16(17, maxLumNits)
                        putLe16(19, minTenthsMs)
                        hasMastering = true
                    } else if (pType == 144 && pSize >= 4) {
                        maxCll = ((payload[p].toInt() and 0xFF) shl 8) or (payload[p + 1].toInt() and 0xFF)
                        maxFall = ((payload[p + 2].toInt() and 0xFF) shl 8) or (payload[p + 3].toInt() and 0xFF)
                        cta861[21] = (maxCll and 0xFF).toByte()
                        cta861[22] = ((maxCll ushr 8) and 0xFF).toByte()
                        cta861[23] = (maxFall and 0xFF).toByte()
                        cta861[24] = ((maxFall ushr 8) and 0xFF).toByte()
                        hasCll = true
                    }
                    p += pSize
                }
            }
        }
        if (hdrType == null) return null
        val peakNits = when {
            maxCll in 400..10000 -> maxCll
            maxLumNits in 400..10000 -> maxLumNits
            else -> 1000
        }
        val summary = buildString {
            append(hdrType)
            if (hasMastering) append(" master=${maxLumNits}nits")
            if (hasCll) append(" MaxCLL=$maxCll/$maxFall")
            if (!hasMastering && !hasCll) append(" no-SEI")
        }
        HdrBitstreamInfo(
            type = hdrType,
            staticInfo = if (hasMastering || hasCll) cta861 else null,
            maxNits = peakNits,
            summary = summary
        )
    } catch (_: Exception) {
        null
    }
}

fun extractMaxNitsFromCta861(bytes: ByteArray?): Int? {
    if (bytes == null || bytes.size < 25) return null
    val maxLum = (bytes[17].toInt() and 0xFF) or ((bytes[18].toInt() and 0xFF) shl 8)
    val maxCll = (bytes[21].toInt() and 0xFF) or ((bytes[22].toInt() and 0xFF) shl 8)
    return when {
        maxCll in 400..10000 -> maxCll
        maxLum in 400..10000 -> maxLum
        else -> null
    }
}

fun detectHdrFromHevcInitData(initData: List<ByteArray>): String? =
    extractHdrInfoFromHevcInitData(initData)?.type

@OptIn(UnstableApi::class)
class PatchedDataSource(private val up: DataSource, private val patches: List<Patch>) : DataSource {
    private var position = 0L

    override fun addTransferListener(listener: TransferListener) = up.addTransferListener(listener)

    override fun open(dataSpec: DataSpec): Long {
        position = dataSpec.position
        return up.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = up.read(buffer, offset, length)
        if (n <= 0) return n
        for (patch in patches) {
            for (i in patch.bytes.indices) {
                val at = patch.offset + i - position
                if (at in 0 until n.toLong()) buffer[offset + at.toInt()] = patch.bytes[i]
            }
        }
        position += n
        return n
    }

    override fun getUri(): Uri? = up.uri
    override fun getResponseHeaders(): Map<String, List<String>> = up.responseHeaders
    override fun close() = up.close()
}

/**
 * Splits unbounded HTTP reads into bounded adaptive Range chunks: starts with a fast
 * 512 KiB – 1 MiB seek window and ramps smoothly up to maxStreamChunkBytes (4 – 8 MiB)
 * during sequential playback for snappy seeking and high 4K Remux throughput.
 * Enforces private-HTTP-only for cleartext URLs and hints HTTP/1.1 persistent keep-alive.
 */
@OptIn(UnstableApi::class)
class ChunkedHttpDataSource(
    private val up: DataSource,
    private val initialChunkBytes: Long = 512L * 1024L,
    private val streamChunkBytes: Long = 1L * 1024L * 1024L,
    private val maxStreamChunkBytes: Long = 8L * 1024L * 1024L
) : DataSource {
    private var openedSpec: DataSpec? = null
    private var cursor = 0L
    private var endPosition = -1L
    private var totalFileSize = -1L
    private var chunkRemaining = 0L
    private var currentWindowBytes = initialChunkBytes
    private var upOpen = false

    override fun addTransferListener(listener: TransferListener) = up.addTransferListener(listener)

    override fun open(dataSpec: DataSpec): Long {
        close()
        val uriStr = dataSpec.uri.toString()
        if (uriStr.startsWith("http://", ignoreCase = true) && !PcBridgeClient.isPrivateHttpUrl(uriStr)) {
            throw java.io.IOException("Unencrypted HTTP is only allowed on local/private networks")
        }
        openedSpec = dataSpec
        cursor = dataSpec.position
        totalFileSize = -1L
        currentWindowBytes = initialChunkBytes.coerceAtLeast(256L * 1024L)
        val firstWin = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> minOf(dataSpec.length, currentWindowBytes)
            else -> currentWindowBytes
        }
        val got = openWindow(dataSpec, cursor, firstWin)
        endPosition = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> cursor + dataSpec.length
            totalFileSize > 0L -> totalFileSize
            else -> -1L
        }
        if (got == C.LENGTH_UNSET.toLong()) {
            return C.LENGTH_UNSET.toLong()
        }
        return if (endPosition >= 0L) (endPosition - cursor).coerceAtLeast(0L) else got
    }

    private fun parseTotalFromContentRange(headers: Map<String, List<String>>): Long {
        val raw = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull() ?: return -1L
        val slash = raw.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= raw.length) return -1L
        return raw.substring(slash + 1).trim().toLongOrNull() ?: -1L
    }

    private fun openWindow(baseSpec: DataSpec, at: Long, win: Long): Long {
        val hdrs = HashMap<String, String>(baseSpec.httpRequestHeaders)
        hdrs["Connection"] = "keep-alive"
        val sub = baseSpec.buildUpon()
            .setPosition(at)
            .setLength(win)
            .setHttpRequestHeaders(hdrs)
            .build()
        val len = up.open(sub)
        upOpen = true
        if (totalFileSize <= 0L) {
            totalFileSize = parseTotalFromContentRange(up.responseHeaders)
        }
        if (len == C.LENGTH_UNSET.toLong()) {
            chunkRemaining = -1L
            return C.LENGTH_UNSET.toLong()
        }
        if (totalFileSize <= 0L && len < win) {
            totalFileSize = at + len
        }
        chunkRemaining = len
        return len
    }

    private fun closeUnderlying() {
        if (upOpen) {
            try {
                up.close()
            } finally {
                upOpen = false
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (endPosition >= 0L && cursor >= endPosition) return C.RESULT_END_OF_INPUT

        while (true) {
            if (chunkRemaining == 0L) {
                closeUnderlying()
                val spec = openedSpec ?: return C.RESULT_END_OF_INPUT
                // Ramp sequentially: 512 KiB -> 1 MiB -> 2 MiB -> 4 MiB -> 8 MiB
                val maxWin = maxOf(streamChunkBytes, maxStreamChunkBytes)
                currentWindowBytes = minOf(maxWin, maxOf(streamChunkBytes, currentWindowBytes * 2L))
                val nextWin = if (endPosition >= 0L) {
                    minOf(currentWindowBytes, endPosition - cursor)
                } else {
                    currentWindowBytes
                }
                if (nextWin <= 0L) return C.RESULT_END_OF_INPUT
                val got = openWindow(spec, cursor, nextWin)
                if (got == 0L) return C.RESULT_END_OF_INPUT
            }

            val toRead = if (chunkRemaining > 0L) minOf(length.toLong(), chunkRemaining).toInt() else length
            val n = up.read(buffer, offset, toRead)
            if (n == C.RESULT_END_OF_INPUT) {
                if (chunkRemaining < 0L || (endPosition >= 0L && cursor >= endPosition)) {
                    return C.RESULT_END_OF_INPUT
                }
                chunkRemaining = 0L
                continue
            }
            if (n > 0) {
                cursor += n
                if (chunkRemaining > 0L) {
                    chunkRemaining = (chunkRemaining - n).coerceAtLeast(0L)
                }
            }
            return n
        }
    }

    override fun getUri(): Uri? = up.uri ?: openedSpec?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = up.responseHeaders

    override fun close() {
        openedSpec = null
        chunkRemaining = 0L
        endPosition = -1L
        closeUnderlying()
    }
}
