package com.example.nordplayer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PcAuthException(message: String) : RuntimeException(message)

data class PcPing(
    val ok: Boolean,
    val host: String = "",
    val version: String = "",
    val pairRequired: Boolean = false,
    val authenticated: Boolean = true,
    val remoteUrl: String = ""
)

data class DiscoveredPc(
    val host: String,
    val url: String,
    val label: String = "Wi-Fi",
    val quickId: String = ""
)

data class PcRootItem(
    val name: String,
    val path: String,
    val kind: String,
    val free: Long = 0L,
    val total: Long = 0L
)

data class PcRoots(val host: String, val shortcuts: List<PcRootItem>, val drives: List<PcRootItem>)

data class PcEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long,
    val isVideo: Boolean,
    val isAudio: Boolean = false,
    val mime: String
)

data class PcListing(val path: String, val parent: String, val entries: List<PcEntry>)

/**
 * Self-contained HTTP client for the Nord Player PC USB/LAN Bridge (`pc_bridge.py`).
 * Kept decoupled from playback UI so it can be reused in a standalone PC file manager app.
 */
class PcBridgeClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("pc_bridge", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString("base_url", DEFAULT_URL) ?: DEFAULT_URL
        set(value) {
            val cleaned = resolveTargetUrl(value)
            prefs.edit().putString("base_url", cleaned).apply()
            rememberUrl(cleaned)
        }

    fun resolveTargetUrl(rawInput: String): String {
        val s = rawInput.trim().trimEnd('/').removePrefix("#")
        if (s.isEmpty() || s.equals("usb", ignoreCase = true)) return DEFAULT_URL
        if (s.startsWith("http://") || s.startsWith("https://")) return s
        val lastOctet = s.toIntOrNull()
        if (lastOctet != null && lastOctet in 1..254) {
            val prefix = primaryLocalSubnetPrefix()
            if (prefix != null) return "http://$prefix$lastOctet:8765"
        }
        val ipOnly = s.substringBefore(':')
        val ipParts = ipOnly.split('.')
        val looksLikeIp = ipParts.size == 4 && ipParts.all { it.toIntOrNull() in 0..255 }
        return when {
            looksLikeIp && s.contains(':') -> "http://$s"
            looksLikeIp -> "http://$s:8765"
            s.contains(':') -> "http://$s"
            else -> "https://$s"
        }
    }

    private data class NetInfo(val ip: String, val broadcast: InetAddress?, val isTether: Boolean)

    private fun activeLanInterfaces(): List<NetInfo> {
        val list = mutableListOf<NetInfo>()
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                val isTether = n.contains("rndis") || n.contains("usb") || n.contains("ncm")
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val o0 = ip.substringBefore('.').toIntOrNull() ?: 0
                        val o1 = ip.substringAfter('.').substringBefore('.').toIntOrNull() ?: 0
                        if (o0 == 100 && o1 in 64..127) continue
                        list += NetInfo(ip, ia.broadcast, isTether)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    private fun primaryLocalSubnetPrefix(): String? {
        val ip = activeLanInterfaces().firstOrNull()?.ip ?: return null
        return ip.substringBeforeLast('.') + "."
    }

    fun savedUrls(): List<String> {
        val raw = prefs.getString("recent_urls", DEFAULT_URL) ?: DEFAULT_URL
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun rememberUrl(url: String) {
        val next = (listOf(url) + savedUrls()).distinct().take(5)
        prefs.edit().putString("recent_urls", next.joinToString("\n")).apply()
    }

    fun resetToUsbDefault() {
        baseUrl = DEFAULT_URL
    }

    fun getPairCode(url: String = baseUrl): String =
        prefs.getString("code_${url.trim().trimEnd('/')}", "") ?: ""

    fun setPairCode(code: String, url: String = baseUrl) {
        prefs.edit().putString("code_${url.trim().trimEnd('/')}", code.trim()).apply()
    }

    fun clearPairCode(url: String = baseUrl) {
        prefs.edit().remove("code_${url.trim().trimEnd('/')}").apply()
    }

    fun pair(code: String): Pair<Boolean, String> {
        return try {
            val cleaned = code.trim()
            val json = postJson("/api/pair", JSONObject().put("code", cleaned))
            val ok = json.optBoolean("ok", false)
            if (ok) {
                setPairCode(cleaned)
                true to json.optString("host", "PC")
            } else {
                false to json.optString("error", "Wrong pairing code")
            }
        } catch (e: Exception) {
            false to (e.message ?: "Pairing failed")
        }
    }

    /**
     * Connects using ONLY the 6-digit pairing code (no PC # or IP needed):
     * scans USB + Wi-Fi PCs and pairs against whichever PC accepts the code.
     */
    fun connectWithCodeOnly(code: String, knownLan: List<DiscoveredPc> = emptyList()): Pair<Boolean, String> {
        val cleaned = code.trim()
        if (cleaned.isEmpty()) return false to "Enter the 6-digit code"

        val candidates = linkedSetOf<String>()
        if (baseUrl.isNotBlank()) candidates += baseUrl
        candidates += DEFAULT_URL
        knownLan.forEach { candidates += it.url }
        discoverLanLaptops(1800).forEach { candidates += it.url }

        var reachableCount = 0
        for (url in candidates) {
            val p = pingUrl(url, 600)
            if (!p.ok) continue
            reachableCount++
            baseUrl = url
            if (!p.pairRequired || p.authenticated) {
                setPairCode(cleaned, url)
                return true to p.host.ifEmpty { "PC" }
            }
            val (ok, hostOrErr) = pair(cleaned)
            if (ok) return true to hostOrErr
        }
        return if (reachableCount == 0) {
            false to "No PC found on your Wi-Fi or USB. Make sure AnyVideo PC Bridge is running on your PC."
        } else {
            false to "Wrong pairing code — try again"
        }
    }

    fun discoverLanLaptops(timeoutMs: Int = 1400): List<DiscoveredPc> {
        val found = ConcurrentHashMap<String, DiscoveredPc>()
        val ifaces = activeLanInterfaces()

        // 1. Fast UDP broadcast across both 255.255.255.255 and each subnet broadcast
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 320
                val probe = "ANYVIDEO_DISCOVER".toByteArray(Charsets.UTF_8)
                val targets = linkedSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
                ifaces.mapNotNullTo(targets) { it.broadcast }
                for (dst in targets) {
                    try {
                        sock.send(DatagramPacket(probe, probe.size, dst, DISCOVERY_PORT))
                    } catch (_: Exception) {
                    }
                }
                val deadline = System.currentTimeMillis() + minOf(550, timeoutMs)
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val resp = DatagramPacket(buf, buf.size)
                        sock.receive(resp)
                        val json = JSONObject(String(resp.data, 0, resp.length, Charsets.UTF_8))
                        val host = json.optString("host", resp.address.hostAddress ?: "PC")
                        val port = json.optInt("port", 8765)
                        val senderIp = resp.address.hostAddress
                        val ips = buildList {
                            if (!senderIp.isNullOrBlank()) add(senderIp)
                            val arr = json.optJSONArray("ips")
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val ip = arr.optString(i)
                                    if (ip.isNotBlank() && !contains(ip)) add(ip)
                                }
                            }
                        }
                        ips.firstOrNull()?.let { ip ->
                            val url = "http://$ip:$port"
                            val quick = ip.substringAfterLast('.')
                            val label = if (ifaces.any { it.isTether && it.ip.substringBeforeLast('.') == ip.substringBeforeLast('.') }) {
                                "USB Tethering"
                            } else {
                                "Same Wi-Fi"
                            }
                            found[url] = DiscoveredPc(host, url, label, quick)
                        }
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2. Fallback /24 subnet HTTP probe if UDP broadcast was blocked by router
        if (found.isEmpty() && ifaces.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(24)
            for (iface in ifaces.take(2)) {
                val prefix = iface.ip.substringBeforeLast('.') + "."
                val myHost = iface.ip.substringAfterLast('.').toIntOrNull() ?: -1
                val kindLabel = if (iface.isTether) "USB Tethering" else "Same Wi-Fi"
                for (last in 1..254) {
                    if (last == myHost) continue
                    pool.submit {
                        val candidateIp = "$prefix$last"
                        val url = "http://$candidateIp:8765"
                        try {
                            val conn = URL("$url/api/ping").openConnection() as HttpURLConnection
                            conn.connectTimeout = 220
                            conn.readTimeout = 280
                            if (conn.responseCode == 200) {
                                val body = conn.inputStream.bufferedReader().readText()
                                val j = JSONObject(body)
                                if (j.optBoolean("ok", false)) {
                                    val host = j.optString("host", candidateIp)
                                    found[url] = DiscoveredPc(host, url, kindLabel, last.toString())
                                }
                            }
                            conn.disconnect()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            pool.shutdown()
            try {
                pool.awaitTermination(timeoutMs.toLong().coerceAtLeast(1500L), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            pool.shutdownNow()
        }
        return found.values.toList()
    }

    fun measureSpeedMbps(mb: Int = 24): Double {
        val conn = open("/api/speedtest?mb=$mb", "GET", 15_000)
        try {
            val code = conn.responseCode
            if (code == 401) throw PcAuthException("Pairing code required")
            if (code !in 200..299) throw RuntimeException(readError(conn))
            val buf = ByteArray(512 * 1024)
            var bytes = 0L
            val t0 = System.nanoTime()
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    bytes += n
                }
            }
            val sec = ((System.nanoTime() - t0) / 1_000_000_000.0).coerceAtLeast(0.001)
            return (bytes * 8.0) / (sec * 1_000_000.0)
        } finally {
            conn.disconnect()
        }
    }

    fun fileStreamUrl(path: String): Uri {
        val code = getPairCode()
        val extra = if (code.isNotEmpty()) "&code=${enc(code)}" else ""
        return Uri.parse("$baseUrl/api/file?path=${enc(path)}$extra")
    }

    fun ping(timeoutMs: Int = 900): PcPing = pingUrl(baseUrl, timeoutMs)

    fun pingUrl(targetUrl: String, timeoutMs: Int = 900): PcPing = try {
        val clean = targetUrl.trimEnd('/')
        val conn = URL("$clean/api/ping").openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        val code = getPairCode(clean)
        if (code.isNotEmpty()) conn.setRequestProperty("X-AnyVideo-Code", code)
        try {
            val status = conn.responseCode
            val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (status !in 200..299) PcPing(false) else {
                val json = JSONObject(body)
                PcPing(
                    ok = json.optBoolean("ok", false),
                    host = json.optString("host", "PC"),
                    version = json.optString("version", ""),
                    pairRequired = json.optBoolean("pairRequired", false),
                    authenticated = json.optBoolean("authenticated", true),
                    remoteUrl = json.optString("remoteUrl", "")
                )
            }
        } finally {
            conn.disconnect()
        }
    } catch (_: Exception) {
        PcPing(false)
    }

    fun roots(): PcRoots {
        val json = getJson("/api/roots", 3000)
        val shortcuts = buildList {
            val arr = json.optJSONArray("shortcuts") ?: return@buildList
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(PcRootItem(o.getString("name"), o.getString("path"), o.optString("kind", "shortcut")))
            }
        }
        val drives = buildList {
            val arr = json.optJSONArray("drives") ?: return@buildList
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    PcRootItem(
                        o.getString("name"), o.getString("path"), o.optString("kind", "drive"),
                        o.optLong("free", 0L), o.optLong("total", 0L)
                    )
                )
            }
        }
        return PcRoots(json.optString("host", "PC"), shortcuts, drives)
    }

    fun list(path: String): PcListing {
        val json = getJson("/api/list?path=${enc(path)}", 6000)
        val arr = json.optJSONArray("entries")
        val entries = mutableListOf<PcEntry>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                entries += PcEntry(
                    name = o.getString("name"),
                    path = o.getString("path"),
                    isDir = o.optBoolean("isDir", false),
                    size = o.optLong("size", 0L),
                    mtime = o.optLong("mtime", 0L),
                    isVideo = o.optBoolean("isVideo", false),
                    isAudio = o.optBoolean("isAudio", false),
                    mime = o.optString("mime", "application/octet-stream")
                )
            }
        }
        return PcListing(json.optString("path", path), json.optString("parent", ""), entries)
    }

    fun mkdir(parentPath: String, name: String) {
        postJson("/api/mkdir", JSONObject().put("path", parentPath).put("name", name))
    }

    fun rename(path: String, newName: String) {
        postJson("/api/rename", JSONObject().put("path", path).put("newName", newName))
    }

    fun delete(path: String) {
        val conn = open("/api/delete?path=${enc(path)}", "DELETE", 10_000)
        try {
            val code = conn.responseCode
            if (code == 401) throw PcAuthException("Pairing code required")
            if (code !in 200..299) throw RuntimeException(readError(conn))
        } finally {
            conn.disconnect()
        }
    }

    fun downloadToPhone(
        entry: PcEntry,
        cancel: AtomicBoolean,
        onProgress: (done: Long, total: Long) -> Unit
    ): String {
        val conn = open("/api/file?path=${enc(entry.path)}", "GET", 15_000, readTimeoutMs = 60_000)
        try {
            val code = conn.responseCode
            if (code == 401) throw PcAuthException("Pairing code required")
            if (code !in 200..299) throw RuntimeException(readError(conn))
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: entry.size
            val resolver = context.contentResolver
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, entry.name)
                    put(MediaStore.Downloads.MIME_TYPE, entry.mime.ifBlank { "application/octet-stream" })
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AnyVideo")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = try {
                    resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                } catch (_: Exception) {
                    values.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                } ?: throw RuntimeException("Couldn't create destination file")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        conn.inputStream.use { input ->
                            copyStream(input, out, total, cancel, onProgress)
                        }
                    } ?: throw RuntimeException("Couldn't open output stream")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
                return "Downloads/AnyVideo/${entry.name}"
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "AnyVideo"
                )
                dir.mkdirs()
                val outFile = File(dir, entry.name)
                try {
                    FileOutputStream(outFile).use { out ->
                        conn.inputStream.use { input ->
                            copyStream(input, out, total, cancel, onProgress)
                        }
                    }
                } catch (e: Exception) {
                    outFile.delete()
                    throw e
                }
                return outFile.absolutePath
            }
        } finally {
            conn.disconnect()
        }
    }

    fun uploadFromPhone(
        uri: Uri,
        targetFolder: String,
        cancel: AtomicBoolean,
        onProgress: (done: Long, total: Long) -> Unit
    ): String {
        val resolver = context.contentResolver
        var fileName = "upload.bin"
        var fileSize = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    fileName = c.getString(0) ?: fileName
                    if (!c.isNull(1)) fileSize = c.getLong(1)
                }
            }
        if (fileSize <= 0) {
            fileSize = try {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (_: Exception) {
                -1L
            }
        }
        if (fileSize < 0) throw RuntimeException("Could not determine file size for upload")

        val conn = open("/api/upload?path=${enc(targetFolder)}&name=${enc(fileName)}", "PUT", 20_000, readTimeoutMs = 60_000)
        try {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(fileSize)
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.outputStream.use { out ->
                resolver.openInputStream(uri)?.use { input ->
                    copyStream(input, out, fileSize, cancel, onProgress)
                } ?: throw RuntimeException("Couldn't read selected file")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code == 401) throw PcAuthException(parseError(body, code))
            if (code !in 200..299) throw RuntimeException(parseError(body, code))
            return JSONObject(body).optString("name", fileName)
        } finally {
            conn.disconnect()
        }
    }

    private fun copyStream(
        input: java.io.InputStream,
        out: java.io.OutputStream,
        total: Long,
        cancel: AtomicBoolean,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        val buf = ByteArray(1024 * 1024)
        var done = 0L
        var lastEmit = 0L
        while (true) {
            if (cancel.get()) throw InterruptedException("Cancelled")
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
            done += n
            val now = System.currentTimeMillis()
            if (now - lastEmit >= 120) {
                onProgress(done, total)
                lastEmit = now
            }
        }
        onProgress(done, total)
    }

    private fun open(
        pathAndQuery: String,
        method: String,
        timeoutMs: Int,
        readTimeoutMs: Int = timeoutMs.coerceAtLeast(30_000).let {
            if (pathAndQuery.startsWith("/api/ping")) timeoutMs else it
        }
    ): HttpURLConnection {
        val conn = URL("$baseUrl$pathAndQuery").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = readTimeoutMs
        val code = getPairCode()
        if (code.isNotEmpty()) {
            conn.setRequestProperty("X-AnyVideo-Code", code)
        }
        return conn
    }

    private fun getJson(pathAndQuery: String, timeoutMs: Int): JSONObject {
        val conn = open(pathAndQuery, "GET", timeoutMs)
        try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code == 401) throw PcAuthException(parseError(body, code))
            if (code !in 200..299) throw RuntimeException(parseError(body, code))
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun postJson(pathAndQuery: String, payload: JSONObject): JSONObject {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val conn = open(pathAndQuery, "POST", 10_000)
        try {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code == 401) throw PcAuthException(parseError(body, code))
            if (code !in 200..299) throw RuntimeException(parseError(body, code))
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun readError(conn: HttpURLConnection): String {
        val body = conn.errorStream?.bufferedReader()?.readText().orEmpty()
        return parseError(body, conn.responseCode)
    }

    private fun parseError(body: String, code: Int): String = try {
        JSONObject(body).optString("error").takeIf { it.isNotBlank() } ?: "HTTP $code"
    } catch (_: Exception) {
        body.takeIf { it.isNotBlank() } ?: "HTTP $code"
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val DEFAULT_URL = "http://127.0.0.1:8765"
        const val DISCOVERY_PORT = 8766
    }
}
