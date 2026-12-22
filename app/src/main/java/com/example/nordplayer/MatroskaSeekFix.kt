package com.example.nordplayer

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.FileInputStream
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
            val ebml = ch.element(0)
            if (ebml.id != 0x1A45DFA3L) {
                // Not an MKV — don't force MKV CBR seeking
                SeekAnalysis(emptyList(), hasCues = true, directFile = direct)
            } else {
                val segment = ch.element(ebml.data + ebml.size)
                require(segment.id == SEGMENT)
                var p = segment.data
                var head = ch.element(p)
                var tries = 0
                while (head.id != SEEK_HEAD && tries++ < 8) {
                    p = head.data + head.size
                    head = ch.element(p)
                }
                if (head.id != SEEK_HEAD) {
                    SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
                } else {
                    val first = ch.entries(head)
                    if (first.any { it.target == CUES }) {
                        SeekAnalysis(emptyList(), hasCues = true, directFile = direct)
                    } else {
                        val link = first.firstOrNull { it.target == SEEK_HEAD && it.idLen == 4 }
                        if (link == null) {
                            SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
                        } else {
                            val second = ch.element(segment.data + link.pos)
                            if (second.id != SEEK_HEAD) {
                                SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
                            } else {
                                val cues = ch.entries(second).firstOrNull { it.target == CUES }
                                if (cues == null) {
                                    SeekAnalysis(emptyList(), hasCues = false, directFile = direct)
                                } else {
                                    require(link.posLen >= 8 || cues.pos < (1L shl (8 * link.posLen)))
                                    val pos = ByteArray(link.posLen) { i ->
                                        (cues.pos ushr (8 * (link.posLen - 1 - i))).toByte()
                                    }
                                    val id = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)
                                    SeekAnalysis(
                                        patches = listOf(Patch(link.idAt, id), Patch(link.posAt, pos)),
                                        hasCues = true,
                                        directFile = direct
                                    )
                                }
                            }
                        }
                    }
                }
            }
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

fun findSeekFix(context: Context, uri: Uri): List<Patch> = analyzeMkvSeek(context, uri).patches

/**
 * Inspects HEVC `hvcC` initialization data (SPS VUI) for HDR10 (BT.2020/PQ) or HLG (BT.2020/HLG),
 * covering MKV remuxes like UHD Blu-rays whose container header omits the Matroska Colour element.
 */
fun detectHdrFromHevcInitData(initData: List<ByteArray>): String? {
    return try {
        // Works for BOTH hvcC (Matroska CodecPrivate) and Annex-B (00 00 00 01 ...) buffers produced by Media3
        for (raw in initData) {
            if (raw.size < 16) continue
            val rbsp = ByteArray(raw.size)
            var outLen = 0
            var zeros = 0
            for (i in raw.indices) {
                val b = raw[i].toInt() and 0xFF
                if (zeros >= 2 && b == 3) {
                    zeros = 0
                    continue
                }
                rbsp[outLen++] = b.toByte()
                zeros = if (b == 0) zeros + 1 else 0
            }
            val sb = StringBuilder(outLen * 8)
            for (i in 0 until outLen) {
                val v = rbsp[i].toInt() and 0xFF
                for (bit in 7 downTo 0) sb.append(if ((v ushr bit) and 1 == 1) '1' else '0')
            }
            val bits = sb.toString()
            // Match colour_description_present_flag=1 followed by BT.2020/PQ/BT.2020nc or BT.2020/HLG/BT.2020nc
            if (bits.contains("1000010010001000000001001")) return "HDR10"
            if (bits.contains("1000010010001001000001001")) return "HLG"
        }
        null
    } catch (_: Exception) {
        null
    }
}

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
