package com.example.nordplayer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PcAuthException(message: String) : RuntimeException(message)
class PcBlockedException(message: String) : RuntimeException(message)

data class PcPing(
    val ok: Boolean,
    val host: String = "",
    val version: String = "",
    val mode: String = "",
    val pairRequired: Boolean = false,
    val authenticated: Boolean = false,
    val sessionToken: String = "",
    val disconnectedByPc: Boolean = false,
    val blockedByPc: Boolean = false
)

data class DiscoveredPc(
    val host: String,
    val url: String,
    val label: String = "Same Wi-Fi",
    val quickId: String = ""
)

data class BlockedPc(
    val url: String,
    val host: String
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
 * Self-contained HTTP client for AnyVideo PC Bridge (USB, Same Wi-Fi, Different Wi-Fi).
 * Pairing codes are never auto-filled or copied; active sessions use per-session tokens
 * and can be disconnected or blocked from either PC or Android.
 */
class PcBridgeClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("pc_bridge", Context.MODE_PRIVATE)

    val deviceId: String by lazy {
        prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }

    val deviceName: String
        get() = listOfNotNull(Build.MANUFACTURER, Build.MODEL)
            .joinToString(" ")
            .trim()
            .ifEmpty { "Android Phone" }

    var baseUrl: String
        get() = prefs.getString("base_url", DEFAULT_URL) ?: DEFAULT_URL
        set(value) {
            val cleaned = resolveTargetUrl(value)
            prefs.edit().putString("base_url", cleaned).apply()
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
        return if (s.contains(':')) "http://$s" else "http://$s:8765"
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

    fun getSessionToken(url: String = baseUrl): String =
        prefs.getString("tok_${url.trim().trimEnd('/')}", "") ?: ""

    fun setSessionToken(token: String, url: String = baseUrl) {
        prefs.edit().putString("tok_${url.trim().trimEnd('/')}", token.trim()).apply()
    }

    fun clearSessionToken(url: String = baseUrl) {
        prefs.edit().remove("tok_${url.trim().trimEnd('/')}").apply()
    }

    fun blockedPcs(): List<BlockedPc> {
        val raw = prefs.getString("blocked_pcs", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val u = o.optString("url", "")
                    val h = o.optString("host", "")
                    if (u.isNotBlank()) add(BlockedPc(u, h.ifBlank { u }))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveBlockedPcs(list: List<BlockedPc>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("url", it.url).put("host", it.host))
        }
        prefs.edit().putString("blocked_pcs", arr.toString()).apply()
    }

    fun isPcBlocked(url: String, host: String = ""): Boolean {
        val cleanUrl = url.trim().trimEnd('/')
        val cleanHost = host.trim()
        return blockedPcs().any {
            it.url.equals(cleanUrl, ignoreCase = true) ||
                (cleanHost.isNotEmpty() && it.host.equals(cleanHost, ignoreCase = true))
        }
    }

    fun blockPc(url: String = baseUrl, host: String = "") {
        val cleanUrl = url.trim().trimEnd('/')
        disconnect(cleanUrl)
        val current = blockedPcs().toMutableList()
        if (current.none { it.url.equals(cleanUrl, ignoreCase = true) }) {
            current += BlockedPc(cleanUrl, host.ifBlank { cleanUrl })
            saveBlockedPcs(current)
        }
    }

    fun unblockPc(url: String) {
        val cleanUrl = url.trim().trimEnd('/')
        saveBlockedPcs(blockedPcs().filterNot { it.url.equals(cleanUrl, ignoreCase = true) })
    }

    fun disconnect(url: String = baseUrl) {
        val cleanUrl = url.trim().trimEnd('/')
        try {
            val conn = openOn(cleanUrl, "/api/disconnect", "POST", 1500)
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(2)
            conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {
        }
        clearSessionToken(cleanUrl)
    }

    fun pair(code: String, targetUrl: String = baseUrl): Pair<Boolean, String> {
        val clean = targetUrl.trim().trimEnd('/')
        if (isPcBlocked(clean)) {
            return false to "This PC is blocked on your phone. Unblock it in Connect to PC."
        }
        return try {
            val cleaned = code.trim()
            val payload = JSONObject()
                .put("code", cleaned)
                .put("deviceId", deviceId)
                .put("deviceName", deviceName)
            val json = postJsonOn(clean, "/api/pair", payload)
            val ok = json.optBoolean("ok", false)
            if (ok) {
                val tok = json.optString("sessionToken", "")
                if (tok.isNotEmpty()) setSessionToken(tok, clean)
                true to json.optString("host", "PC")
            } else {
                false to json.optString("error", "Wrong pairing code")
            }
        } catch (e: Exception) {
            false to (e.message ?: "Pairing failed")
        }
    }

    fun connectWithManualCode(code: String, knownLan: List<DiscoveredPc> = emptyList()): Pair<Boolean, String> {
        val cleaned = code.trim()
        if (cleaned.isEmpty()) return false to "Type the 6-digit code shown on your PC"

        val candidates = linkedSetOf<String>()
        if (baseUrl.isNotBlank()) candidates += baseUrl
        candidates += DEFAULT_URL
        knownLan.forEach { candidates += it.url }
        discoverLanLaptops(1800).forEach { candidates += it.url }

        var reachableCount = 0
        for (url in candidates) {
            if (isPcBlocked(url)) continue
            val p = pingUrl(url, 650)
            if (p.blockedByPc) return false to "This phone is blocked by ${p.host.ifEmpty { "PC" }}"
            if (!p.ok) continue
            if (isPcBlocked(url, p.host)) continue
            reachableCount++
            baseUrl = url
            if (!p.pairRequired || p.authenticated) {
                return true to p.host.ifEmpty { "PC" }
            }
            val (ok, hostOrErr) = pair(cleaned, url)
            if (ok) return true to hostOrErr
            if (hostOrErr.contains("Too many wrong codes", ignoreCase = true) ||
                hostOrErr.contains("blocked", ignoreCase = true)
            ) {
                return false to hostOrErr
            }
        }
        return if (reachableCount == 0) {
            false to "PC app is not running — open AnyVideo PC Bridge on your PC."
        } else {
            false to "Wrong pairing code — try again"
        }
    }

    fun discoverLanLaptops(timeoutMs: Int = 1400): List<DiscoveredPc> {
        val found = ConcurrentHashMap<String, DiscoveredPc>()
        val ifaces = activeLanInterfaces()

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
                            if (!isPcBlocked(url, host)) {
                                val quick = ip.substringAfterLast('.')
                                val label = if (ifaces.any { it.isTether && it.ip.substringBeforeLast('.') == ip.substringBeforeLast('.') }) {
                                    "USB Tethering"
                                } else {
                                    "Same Wi-Fi"
                                }
                                found[url] = DiscoveredPc(host, url, label, quick)
                            }
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }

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
                        if (isPcBlocked(url)) return@submit
                        try {
                            val conn = openOn(url, "/api/ping", "GET", 250)
                            if (conn.responseCode == 200) {
                                val body = conn.inputStream.bufferedReader().readText()
                                val j = JSONObject(body)
                                val host = j.optString("host", candidateIp)
                                if (j.optBoolean("ok", false) && !isPcBlocked(url, host)) {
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
            checkAuthOrBlocked(code, readErrorBody(conn))
            if (code !in 200..299) throw RuntimeException(parseError(readErrorBody(conn), code))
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
        val tok = getSessionToken()
        val extra = buildString {
            if (tok.isNotEmpty()) append("&token=${enc(tok)}")
            append("&deviceId=${enc(deviceId)}")
        }
        return Uri.parse("$baseUrl/api/file?path=${enc(path)}$extra")
    }

    fun ping(timeoutMs: Int = 900): PcPing = pingUrl(baseUrl, timeoutMs)

    fun pingUrl(targetUrl: String, timeoutMs: Int = 900): PcPing {
        val clean = targetUrl.trimEnd('/')
        if (isPcBlocked(clean)) return PcPing(ok = false, blockedByPc = true)
        return try {
            val conn = openOn(clean, "/api/ping", "GET", timeoutMs)
            try {
                val status = conn.responseCode
                val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                if (status == 403 && json.optBoolean("blocked", false)) {
                    clearSessionToken(clean)
                    return PcPing(ok = false, blockedByPc = true)
                }
                if ((status == 403 || status == 401) && json.optBoolean("disconnected", false)) {
                    clearSessionToken(clean)
                    return PcPing(ok = false, disconnectedByPc = true)
                }
                if (status !in 200..299) {
                    PcPing(false)
                } else {
                    val tok = json.optString("sessionToken", "")
                    if (tok.isNotEmpty()) setSessionToken(tok, clean)
                    PcPing(
                        ok = json.optBoolean("ok", false),
                        host = json.optString("host", "PC"),
                        version = json.optString("version", ""),
                        mode = json.optString("mode", ""),
                        pairRequired = json.optBoolean("pairRequired", false),
                        authenticated = json.optBoolean("authenticated", false),
                        sessionToken = tok
                    )
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            PcPing(false)
        }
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
        postJsonOn(baseUrl, "/api/mkdir", JSONObject().put("path", parentPath).put("name", name))
    }

    fun rename(path: String, newName: String) {
        postJsonOn(baseUrl, "/api/rename", JSONObject().put("path", path).put("newName", newName))
    }

    fun delete(path: String) {
        val conn = open("/api/delete?path=${enc(path)}", "DELETE", 10_000)
        try {
            val code = conn.responseCode
            val err = if (code !in 200..299) readErrorBody(conn) else ""
            checkAuthOrBlocked(code, err)
            if (code !in 200..299) throw RuntimeException(parseError(err, code))
        } finally {
            conn.disconnect()
        }
    }

    fun downloadToPhone(
        entry: PcEntry,
        cancel: AtomicBoolean,
        onProgress: (done: Long, total: Long) -> Unit
    ): String {
        val conn = open("/api/file?path=${enc(entry.path)}", "GET", 15_000)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = readErrorBody(conn)
                checkAuthOrBlocked(code, err)
                throw RuntimeException(parseError(err, code))
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: entry.size
            val resolver = context.contentResolver
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, entry.name)
                    put(MediaStore.Downloads.MIME_TYPE, entry.mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AnyVideo")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw RuntimeException("Couldn't create destination file")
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

        val conn = open("/api/upload?path=${enc(targetFolder)}&name=${enc(fileName)}", "PUT", 20_000)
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
            checkAuthOrBlocked(code, body)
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

    private fun open(pathAndQuery: String, method: String, timeoutMs: Int): HttpURLConnection =
        openOn(baseUrl, pathAndQuery, method, timeoutMs)

    private fun openOn(targetUrl: String, pathAndQuery: String, method: String, timeoutMs: Int): HttpURLConnection {
        val clean = targetUrl.trimEnd('/')
        val conn = URL("$clean$pathAndQuery").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = if (pathAndQuery.startsWith("/api/ping")) timeoutMs else timeoutMs.coerceAtLeast(30_000)
        conn.setRequestProperty("X-AnyVideo-Device-Id", deviceId)
        conn.setRequestProperty("X-AnyVideo-Device-Name", deviceName)
        val tok = getSessionToken(clean)
        if (tok.isNotEmpty()) {
            conn.setRequestProperty("X-AnyVideo-Session", tok)
        }
        return conn
    }

    private fun checkAuthOrBlocked(code: Int, body: String) {
        val j = try { JSONObject(body) } catch (_: Exception) { null }
        if (code == 403 && j?.optBoolean("blocked", false) == true) {
            clearSessionToken()
            throw PcBlockedException(j.optString("error", "This device is blocked by the PC."))
        }
        if (code == 401) {
            clearSessionToken()
            throw PcAuthException(j?.optString("error", "Pairing code required") ?: "Pairing code required")
        }
    }

    private fun getJson(pathAndQuery: String, timeoutMs: Int): JSONObject {
        val conn = open(pathAndQuery, "GET", timeoutMs)
        try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            checkAuthOrBlocked(code, body)
            if (code !in 200..299) throw RuntimeException(parseError(body, code))
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun postJsonOn(targetUrl: String, pathAndQuery: String, payload: JSONObject): JSONObject {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val conn = openOn(targetUrl, pathAndQuery, "POST", 10_000)
        try {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (pathAndQuery != "/api/pair") {
                checkAuthOrBlocked(code, body)
            }
            if (code !in 200..299) throw RuntimeException(parseError(body, code))
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun readErrorBody(conn: HttpURLConnection): String =
        conn.errorStream?.bufferedReader()?.readText().orEmpty()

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
