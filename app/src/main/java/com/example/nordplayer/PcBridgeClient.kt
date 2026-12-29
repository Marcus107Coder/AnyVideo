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
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class PcAuthException(message: String) : RuntimeException(message)
class PcBlockedException(message: String) : RuntimeException(message)

data class PcPing(
    val ok: Boolean,
    val pcId: String = "",
    val instanceId: String = "",
    val host: String = "",
    val version: String = "",
    val mode: String = "",
    val activeMode: String = "",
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
    val quickId: String = "",
    val pcId: String = "",
    val instanceId: String = "",
    val fallbackUrls: List<String> = emptyList()
)

data class BlockedPc(
    val url: String,
    val host: String
)

data class ConnectedPcSession(
    val url: String,
    val host: String,
    val modeLabel: String,
    val pcId: String = "",
    val connectedAtMs: Long = System.currentTimeMillis(),
    val fallbackUrls: List<String> = emptyList()
)

data class ResolvedConnTarget(
    val urls: List<String>,
    val host: String = "",
    val pcId: String = "",
    val error: String? = null,
    val secret: String = ""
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

    /** True for plain-HTTP addresses that stay on this phone, the LAN, USB or Tailscale. */
    fun isPrivateHttp(url: String): Boolean = isPrivateHttpUrl(url)

    fun authHeaders(url: String = baseUrl): Map<String, String> = buildMap {
        put("X-AnyVideo-Device-Id", deviceId)
        put("X-AnyVideo-Device-Name", deviceName)
        val tok = getSessionToken(url)
        if (tok.isNotEmpty()) put("X-AnyVideo-Session", tok)
        put("Connection", "keep-alive")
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
        if (!s.contains(':') && (s.contains(".trycloudflare.com", ignoreCase = true) || s.contains(".ts.net", ignoreCase = true))) {
            return "https://$s"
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

    private fun isSamePcIdentity(pcIdA: String, hostA: String, urlA: String, pcIdB: String, hostB: String, urlB: String): Boolean {
        if (urlA.isNotBlank() && urlB.isNotBlank() && urlA.trimEnd('/').equals(urlB.trimEnd('/'), ignoreCase = true)) {
            return true
        }
        if (pcIdA.isNotBlank() && pcIdB.isNotBlank()) {
            return pcIdA.equals(pcIdB, ignoreCase = true)
        }
        return hostA.isNotBlank() && hostB.isNotBlank() && hostA.equals(hostB, ignoreCase = true)
    }

    fun findSavedSessionForPc(pcId: String = "", host: String = "", url: String = ""): ConnectedPcSession? =
        synchronized(activeSessions) {
            activeSessions.firstOrNull { isSamePcIdentity(it.pcId, it.host, it.url, pcId, host, url) }
        }

    fun isPcAlreadyConnected(pcId: String = "", host: String = "", url: String = ""): Boolean =
        findSavedSessionForPc(pcId, host, url) != null

    fun savedConnectedPcs(): List<ConnectedPcSession> = synchronized(activeSessions) {
        activeSessions.toList()
    }

    fun rememberConnectedPc(
        url: String,
        host: String,
        modeLabel: String,
        pcId: String = "",
        fallbackUrls: List<String> = emptyList()
    ) {
        val clean = url.trim().trimEnd('/')
        if (clean.isEmpty()) return
        val label = modeLabel.ifBlank {
            when {
                clean.contains("127.0.0.1") -> "USB Cable"
                clean.startsWith("https://") -> "Different Wi-Fi"
                else -> "Same Wi-Fi"
            }
        }
        if (!clean.contains("127.0.0.1") && !clean.startsWith("https://")) {
            prefs.edit().putString("last_lan_url", clean).apply()
        }
        val cleanFallbacks = fallbackUrls
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() && !it.equals(clean, ignoreCase = true) }
            .distinct()
        synchronized(activeSessions) {
            activeSessions.removeAll { isSamePcIdentity(it.pcId, it.host, it.url, pcId, host, clean) }
            activeSessions.add(0, ConnectedPcSession(clean, host.ifBlank { "PC" }, label, pcId, fallbackUrls = cleanFallbacks))
        }
        if (!clean.startsWith("https://")) {
            startPresenceMonitor(clean)
        }
    }

    /**
     * Switches an active session (e.g. USB Cable <-> USB Tethering) to a surviving fallback URL
     * for the same PC if the primary link drops.
     */
    fun failoverSessionUrl(failedUrl: String): PcPing? {
        val cleanFailed = failedUrl.trim().trimEnd('/')
        val session = synchronized(activeSessions) {
            activeSessions.firstOrNull { it.url.equals(cleanFailed, ignoreCase = true) }
        } ?: return null
        val candidates = buildList {
            if (cleanFailed != DEFAULT_URL && session.modeLabel.contains("USB", ignoreCase = true)) {
                add(DEFAULT_URL)
            }
            session.fallbackUrls.forEach { u ->
                if (!u.equals(cleanFailed, ignoreCase = true) && !contains(u)) add(u)
            }
        }
        val oldToken = getSessionToken(cleanFailed)
        for (cand in candidates) {
            if (isPcBlocked(cand, session.host)) continue
            if (oldToken.isNotEmpty()) setSessionToken(oldToken, cand)
            val ping = pingUrl(cand, 700, sendToken = true)
            if (ping.ok && (!ping.pairRequired || ping.authenticated) &&
                (session.pcId.isBlank() || ping.pcId.isBlank() || ping.pcId.equals(session.pcId, ignoreCase = true))
            ) {
                val remaining = (candidates + cleanFailed)
                    .map { it.trimEnd('/') }
                    .filter { !it.equals(cand, ignoreCase = true) }
                    .distinct()
                val newLabel = if (cand == DEFAULT_URL) "USB Cable" else session.modeLabel
                stopPresenceMonitor(cleanFailed)
                baseUrl = cand
                rememberConnectedPc(cand, ping.host.ifEmpty { session.host }, newLabel, ping.pcId.ifEmpty { session.pcId }, remaining)
                return ping
            }
        }
        return null
    }

    fun forgetConnectedPc(url: String = baseUrl) {
        val clean = url.trim().trimEnd('/')
        stopPresenceMonitor(clean)
        synchronized(activeSessions) {
            activeSessions.removeAll { it.url.equals(clean, ignoreCase = true) }
        }
    }

    fun getSessionToken(url: String = baseUrl): String =
        sessionTokens[url.trim().trimEnd('/')] ?: ""

    fun setSessionToken(token: String, url: String = baseUrl) {
        val clean = url.trim().trimEnd('/')
        val t = token.trim()
        if (clean.isNotEmpty() && t.isNotEmpty()) {
            sessionTokens[clean] = t
        }
    }

    fun clearSessionToken(url: String = baseUrl) {
        sessionTokens.remove(url.trim().trimEnd('/'))
    }

    private fun startPresenceMonitor(cleanUrl: String) {
        val tok = getSessionToken(cleanUrl)
        if (tok.isEmpty() || presenceConns.containsKey(cleanUrl)) return
        thread(isDaemon = true) {
            var conn: HttpURLConnection? = null
            try {
                conn = openOn(cleanUrl, "/api/presence", "GET", 2500, readTimeoutMs = 0)
                if (presenceConns.putIfAbsent(cleanUrl, conn) != null) {
                    conn.disconnect()
                    return@thread
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    return@thread
                }
                val buf = ByteArray(64)
                val stream = conn.inputStream
                while (isPcAlreadyConnected(url = cleanUrl)) {
                    val n = stream.read(buf)
                    if (n < 0) break
                }
            } catch (_: Exception) {
            } finally {
                if (conn != null) {
                    presenceConns.remove(cleanUrl, conn)
                    try { conn.disconnect() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun stopPresenceMonitor(cleanUrl: String) {
        presenceConns.remove(cleanUrl)?.let { conn ->
            thread(isDaemon = true) {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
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
        forgetConnectedPc(cleanUrl)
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

    fun disconnect(url: String = baseUrl, timeoutMs: Int = 1500) {
        val cleanUrl = url.trim().trimEnd('/')
        stopPresenceMonitor(cleanUrl)
        try {
            val conn = openOn(cleanUrl, "/api/disconnect", "POST", timeoutMs, readTimeoutMs = timeoutMs)
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(2)
            conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {
        }
        clearSessionToken(cleanUrl)
        forgetConnectedPc(cleanUrl)
    }

    fun disconnectAllBlocking(maxWaitMs: Long = 400L) {
        val urls = linkedSetOf<String>()
        savedConnectedPcs().forEach { urls += it.url.trim().trimEnd('/') }
        sessionTokens.keys.forEach { urls += it }
        if (urls.isEmpty()) return
        val latch = CountDownLatch(urls.size)
        for (u in urls) {
            thread(isDaemon = true) {
                try {
                    disconnect(u, timeoutMs = 450)
                } finally {
                    latch.countDown()
                }
            }
        }
        try {
            latch.await(maxWaitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        presenceConns.keys.toList().forEach { stopPresenceMonitor(it) }
        synchronized(activeSessions) { activeSessions.clear() }
        sessionTokens.clear()
    }

    /** Decodes the pairing token from the PC's QR code. Nothing is looked up online. */
    fun parsePairingToken(raw: String): ResolvedConnTarget {
        val clean = raw.trim()
        val bad = ResolvedConnTarget(emptyList(), error = "Invalid QR code — scan the QR code shown in AnyVideo PC Bridge.")
        if (!clean.startsWith("AV2.") || clean.length > 4096) return bad
        return try {
            val json = JSONObject(String(Base64.getUrlDecoder().decode(clean.substring(4)), Charsets.UTF_8))
            val arr = json.optJSONArray("u") ?: JSONArray()
            val urls = buildList {
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim().trimEnd('/')
                    if (u.startsWith("https://") || isPrivateHttp(u)) add(u)
                }
            }
            val secret = json.optString("s", "")
            if (urls.isEmpty() || secret.length < 40) bad
            else ResolvedConnTarget(urls, json.optString("h", ""), json.optString("p", ""), null, secret)
        } catch (_: Exception) {
            bad
        }
    }

    fun pairWithQrSecret(secret: String, targetUrl: String = baseUrl): Pair<Boolean, String> {
        val clean = targetUrl.trim().trimEnd('/')
        if (isPcBlocked(clean)) {
            return false to "This PC is blocked on your phone. Unblock it in Connect to PC."
        }
        return try {
            val payload = JSONObject()
                .put("secret", secret.trim())
                .put("deviceId", deviceId)
                .put("deviceName", deviceName)
            val json = postJsonOn(clean, "/api/pair", payload)
            val ok = json.optBoolean("ok", false)
            if (ok) {
                val tok = json.optString("sessionToken", "")
                if (tok.isNotEmpty()) setSessionToken(tok, clean)
                true to json.optString("host", "PC")
            } else {
                false to json.optString("error", "QR pairing rejected")
            }
        } catch (e: Exception) {
            false to (e.message ?: "Pairing failed")
        }
    }

    fun discoverLanLaptops(timeoutMs: Int = 1800): List<DiscoveredPc> {
        val found = ConcurrentHashMap<String, DiscoveredPc>()
        val ifaces = activeLanInterfaces()

        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 130
                val probe = "ANYVIDEO_DISCOVER".toByteArray(Charsets.UTF_8)
                val targets = linkedSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
                ifaces.mapNotNullTo(targets) { it.broadcast }
                for (dst in targets) {
                    try {
                        sock.send(DatagramPacket(probe, probe.size, dst, DISCOVERY_PORT))
                    } catch (_: Exception) {
                    }
                }
                var secondSent = false
                val startAt = System.currentTimeMillis()
                var deadline = startAt + minOf(550, timeoutMs)
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    if (!secondSent && found.isEmpty() && System.currentTimeMillis() - startAt >= 130L) {
                        secondSent = true
                        for (dst in targets) {
                            try {
                                sock.send(DatagramPacket(probe, probe.size, dst, DISCOVERY_PORT))
                            } catch (_: Exception) {
                            }
                        }
                    }
                    try {
                        val resp = DatagramPacket(buf, buf.size)
                        sock.receive(resp)
                        val json = JSONObject(String(resp.data, 0, resp.length, Charsets.UTF_8))
                        val host = json.optString("host", resp.address.hostAddress ?: "PC")
                        val pcId = json.optString("pcId", "")
                        val instanceId = json.optString("instanceId", "")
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
                                found[url] = DiscoveredPc(host, url, label, quick, pcId, instanceId)
                                deadline = minOf(deadline, System.currentTimeMillis() + 110L)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        if (found.isNotEmpty()) break
                        continue
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (found.isEmpty()) {
            val hintUrl = prefs.getString("last_lan_url", null)?.trim()?.trimEnd('/')
            if (!hintUrl.isNullOrEmpty() && !isPcBlocked(hintUrl)) {
                val p = pingUrl(hintUrl, 250)
                if (p.ok && !isPcBlocked(hintUrl, p.host)) {
                    val last = hintUrl.substringAfter("://").substringBefore(':').substringAfterLast('.')
                    val label = if (p.mode.contains("USB", ignoreCase = true)) "USB Tethering" else "Same Wi-Fi"
                    found[hintUrl] = DiscoveredPc(p.host.ifEmpty { "PC" }, hintUrl, label, last, p.pcId, p.instanceId)
                }
            }
        }

        if (found.isEmpty() && ifaces.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(48)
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
                            val conn = openOn(url, "/api/ping", "GET", 240)
                            if (conn.responseCode == 200) {
                                val body = conn.inputStream.bufferedReader().readText()
                                val j = JSONObject(body)
                                val host = j.optString("host", candidateIp)
                                val pcId = j.optString("pcId", "")
                                val instId = j.optString("instanceId", "")
                                if (j.optBoolean("ok", false) && !isPcBlocked(url, host)) {
                                    found[url] = DiscoveredPc(host, url, kindLabel, last.toString(), pcId, instId)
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
                pool.awaitTermination(timeoutMs.toLong().coerceAtMost(1500L), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            pool.shutdownNow()
        }
        return deduplicateDiscoveredPcs(found.values.toList())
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

    fun fileStreamUrl(path: String): Uri =
        Uri.parse("$baseUrl/api/file?path=${enc(path)}")

    fun ping(timeoutMs: Int = 900): PcPing = pingUrl(baseUrl, timeoutMs)

    fun pingUrl(targetUrl: String, timeoutMs: Int = 900, sendToken: Boolean = true): PcPing {
        val clean = targetUrl.trimEnd('/')
        if (isPcBlocked(clean)) return PcPing(ok = false, blockedByPc = true)
        for (attempt in 0..1) {
            try {
                val conn = openOn(clean, "/api/ping", "GET", timeoutMs, sendToken = sendToken)
                try {
                    val status = conn.responseCode
                    val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.readText().orEmpty()
                    val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                    if (status == 403 && json.optBoolean("blocked", false)) {
                        clearSessionToken(clean)
                        forgetConnectedPc(clean)
                        return PcPing(ok = false, blockedByPc = true)
                    }
                    if ((status == 403 || status == 401) && json.optBoolean("disconnected", false)) {
                        clearSessionToken(clean)
                        forgetConnectedPc(clean)
                        return PcPing(ok = false, disconnectedByPc = true)
                    }
                    if (status !in 200..299) {
                        android.util.Log.w("AnyVideo", "pingUrl status=$status url=$clean body=${body.take(160)}")
                        return PcPing(false)
                    }
                    val tok = json.optString("sessionToken", "")
                    if (tok.isNotEmpty()) setSessionToken(tok, clean)
                    return PcPing(
                        ok = json.optBoolean("ok", false),
                        pcId = json.optString("pcId", ""),
                        instanceId = json.optString("instanceId", ""),
                        host = json.optString("host", "PC"),
                        version = json.optString("version", ""),
                        mode = json.optString("mode", ""),
                        activeMode = json.optString("activeMode", ""),
                        pairRequired = json.optBoolean("pairRequired", false),
                        authenticated = json.optBoolean("authenticated", false),
                        sessionToken = tok
                    )
                } finally {
                    conn.disconnect()
                }
            } catch (e: java.io.IOException) {
                if (attempt == 0) {
                    try { Thread.sleep(100) } catch (_: InterruptedException) {}
                    continue
                }
                android.util.Log.w("AnyVideo", "pingUrl err url=$clean: ${e.javaClass.simpleName}: ${e.message}")
                return PcPing(false)
            } catch (e: Exception) {
                android.util.Log.w("AnyVideo", "pingUrl err url=$clean: ${e.javaClass.simpleName}: ${e.message}")
                return PcPing(false)
            }
        }
        return PcPing(false)
    }

    fun roots(): PcRoots {
        val json = getJson("/api/roots", 6000)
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
        val json = getJson("/api/list?path=${enc(path)}", 10_000)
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
        val conn = open("/api/file?path=${enc(entry.path)}", "GET", 15_000, readTimeoutMs = 60_000)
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

    private fun open(
        pathAndQuery: String,
        method: String,
        timeoutMs: Int,
        readTimeoutMs: Int = if (pathAndQuery.startsWith("/api/ping")) timeoutMs else timeoutMs.coerceAtLeast(30_000)
    ): HttpURLConnection = openOn(baseUrl, pathAndQuery, method, timeoutMs, readTimeoutMs)

    private fun openOn(
        targetUrl: String,
        pathAndQuery: String,
        method: String,
        timeoutMs: Int,
        readTimeoutMs: Int = if (pathAndQuery.startsWith("/api/ping")) timeoutMs else timeoutMs.coerceAtLeast(30_000),
        sendToken: Boolean = true
    ): HttpURLConnection {
        val clean = targetUrl.trimEnd('/')
        if (clean.startsWith("http://", ignoreCase = true) && !isPrivateHttp(clean)) {
            throw java.io.IOException("Unencrypted HTTP is only allowed on your local network")
        }
        val conn = URL("$clean$pathAndQuery").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = readTimeoutMs
        if (!pathAndQuery.startsWith("/api/file") && !pathAndQuery.startsWith("/api/speedtest")) {
            conn.setRequestProperty("Connection", "close")
        }
        conn.setRequestProperty("X-AnyVideo-Device-Id", deviceId)
        conn.setRequestProperty("X-AnyVideo-Device-Name", deviceName)
        if (sendToken) {
            val tok = getSessionToken(clean)
            if (tok.isNotEmpty()) {
                conn.setRequestProperty("X-AnyVideo-Session", tok)
            }
        }
        return conn
    }

    private fun checkAuthOrBlocked(code: Int, body: String) {
        val j = try { JSONObject(body) } catch (_: Exception) { null }
        if (code == 403 && j?.optBoolean("blocked", false) == true) {
            clearSessionToken()
            forgetConnectedPc()
            throw PcBlockedException(j.optString("error", "This device is blocked by the PC."))
        }
        if (code == 401) {
            clearSessionToken()
            forgetConnectedPc()
            throw PcAuthException(j?.optString("error", "Pairing code required") ?: "Pairing code required")
        }
    }

    private fun getJson(pathAndQuery: String, timeoutMs: Int): JSONObject {
        var lastIo: Exception? = null
        for (attempt in 0..1) {
            val conn = open(pathAndQuery, "GET", timeoutMs)
            try {
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                checkAuthOrBlocked(code, body)
                if (code !in 200..299) throw RuntimeException(parseError(body, code))
                return JSONObject(body)
            } catch (e: PcAuthException) {
                throw e
            } catch (e: PcBlockedException) {
                throw e
            } catch (e: java.io.IOException) {
                lastIo = e
                if (attempt == 0) {
                    try {
                        Thread.sleep(150)
                    } catch (_: InterruptedException) {
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
        throw lastIo ?: RuntimeException("Connection failed")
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
        private val activeSessions = Collections.synchronizedList(mutableListOf<ConnectedPcSession>())
        private val sessionTokens = ConcurrentHashMap<String, String>()
        private val presenceConns = ConcurrentHashMap<String, HttpURLConnection>()

        /** True for plain-HTTP addresses that stay on this phone, the LAN, USB, or Tailscale. */
        fun isPrivateHttpUrl(url: String): Boolean {
            if (!url.startsWith("http://", ignoreCase = true)) return false
            val host = try { java.net.URI(url).host?.lowercase() } catch (_: Exception) { null } ?: return false
            if (host == "localhost" || host.endsWith(".local")) return true
            val p = host.split('.').map { it.toIntOrNull() ?: -1 }
            if (p.size != 4 || p.any { it !in 0..255 }) return false
            return p[0] == 10 || p[0] == 127 ||
                (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 192 && p[1] == 168) ||
                (p[0] == 169 && p[1] == 254) ||
                (p[0] == 100 && p[1] in 64..127)
        }

        /** Transport priority: USB (0) > LAN (1) > Tailscale (2) > HTTPS Tunnel (3). */
        fun transportPriority(url: String): Int {
            val clean = url.trim().lowercase()
            return when {
                clean.startsWith("http://127.0.0.1") || clean.startsWith("http://localhost") -> 0
                clean.startsWith("http://100.") -> 2
                clean.startsWith("https://") -> 3
                else -> 1
            }
        }

        /**
         * Merges duplicate discovered entries pointing to the same PC instance.
         * Specifically collapses multiple USB transports (`USB Cable` via 127.0.0.1 + `USB Tethering` RNDIS IP)
         * into a single USB entry (preferring direct `USB Cable`, retaining alternates in `fallbackUrls`).
         */
        fun deduplicateDiscoveredPcs(items: List<DiscoveredPc>): List<DiscoveredPc> {
            if (items.size <= 1) return items

            fun isUsb(pc: DiscoveredPc): Boolean =
                pc.label.contains("USB", ignoreCase = true) ||
                    pc.url.trim().startsWith("http://127.0.0.1", ignoreCase = true)

            fun priority(pc: DiscoveredPc): Int = when {
                pc.url.trim().startsWith("http://127.0.0.1", ignoreCase = true) -> 0
                pc.label.contains("USB Cable", ignoreCase = true) -> 1
                pc.label.contains("USB", ignoreCase = true) -> 2
                else -> 3
            }

            fun sameIdentity(a: DiscoveredPc, b: DiscoveredPc): Boolean {
                if (a.url.trimEnd('/').equals(b.url.trimEnd('/'), ignoreCase = true)) return true
                if (a.instanceId.isNotBlank() && b.instanceId.isNotBlank()) {
                    return a.instanceId.equals(b.instanceId, ignoreCase = true)
                }
                if (a.pcId.isNotBlank() && b.pcId.isNotBlank()) {
                    return a.pcId.equals(b.pcId, ignoreCase = true)
                }
                return a.host.isNotBlank() && b.host.isNotBlank() && a.host.equals(b.host, ignoreCase = true)
            }

            val buckets = mutableListOf<MutableList<DiscoveredPc>>()
            for (item in items) {
                val itemUsb = isUsb(item)
                val targetBucket = buckets.firstOrNull { grp ->
                    val rep = grp.first()
                    isUsb(rep) == itemUsb && sameIdentity(rep, item)
                }
                if (targetBucket != null) {
                    targetBucket += item
                } else {
                    buckets += mutableListOf(item)
                }
            }

            return buckets.map { grp ->
                val sorted = grp.sortedBy(::priority)
                val best = sorted.first()
                val alts = buildList {
                    sorted.forEach { member ->
                        val u = member.url.trim().trimEnd('/')
                        if (u.isNotEmpty() && !u.equals(best.url.trimEnd('/'), ignoreCase = true) && !contains(u)) {
                            add(u)
                        }
                        member.fallbackUrls.forEach { fu ->
                            val cu = fu.trim().trimEnd('/')
                            if (cu.isNotEmpty() && !cu.equals(best.url.trimEnd('/'), ignoreCase = true) && !contains(cu)) {
                                add(cu)
                            }
                        }
                    }
                }
                best.copy(
                    host = best.host.ifBlank { sorted.firstNotNullOfOrNull { it.host.takeIf(String::isNotBlank) } ?: "PC" },
                    pcId = best.pcId.ifBlank { sorted.firstNotNullOfOrNull { it.pcId.takeIf(String::isNotBlank) } ?: "" },
                    instanceId = best.instanceId.ifBlank { sorted.firstNotNullOfOrNull { it.instanceId.takeIf(String::isNotBlank) } ?: "" },
                    fallbackUrls = alts
                )
            }
        }
    }
}
