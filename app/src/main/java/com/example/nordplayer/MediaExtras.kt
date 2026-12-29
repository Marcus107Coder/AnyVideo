package com.example.nordplayer

import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MimeTypes
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

data class ExtraAudioTrack(
    val id: Long,
    val uri: Uri,
    val name: String,
    val bytes: Long,
    val millis: Long,
    val dateAdded: Long,
    val folder: String,
    val codec: String,
    val artist: String = "",
    val album: String = ""
)

data class LyricLine(val timeMs: Long, val text: String)

object MediaExtras {
    private val SUB_EXTS = setOf("srt", "vtt", "ass", "ssa")

    fun audioCodecLabel(name: String, mime: String? = null): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when {
            ext == "flac" || mime?.contains("flac", true) == true -> "FLAC"
            ext == "opus" || mime?.contains("opus", true) == true -> "OPUS"
            ext == "m4a" || ext == "aac" || mime?.contains("mp4a", true) == true -> "AAC"
            ext == "alac" -> "ALAC"
            ext == "wav" -> "WAV"
            ext == "ogg" -> "OGG"
            ext == "mp3" || mime?.contains("mpeg", true) == true -> "MP3"
            ext == "mka" -> "MKA"
            ext == "ac3" -> "AC3"
            ext in setOf("eac3", "ec3") -> "DD+"
            else -> ext.uppercase(Locale.US).ifEmpty { "AUDIO" }
        }
    }

    fun subtitleMimeFor(name: String): String? = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
        "srt" -> MimeTypes.APPLICATION_SUBRIP
        "vtt" -> MimeTypes.TEXT_VTT
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        else -> null
    }

    fun isSubtitleFile(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.US) in SUB_EXTS

    /**
     * Supplements MediaStore audio results with `.opus` and `.flac` tracks that Android scanners
     * occasionally skip or exclude from `IS_MUSIC != 0`.
     */
    fun scanSupplementOpusFlac(
        context: Context,
        knownKeys: MutableSet<String>
    ): List<ExtraAudioTrack> {
        val extras = mutableListOf<ExtraAudioTrack>()

        fun keyOf(name: String, size: Long): String = "${name.lowercase(Locale.US)}#$size"

        fun addFile(file: File, syntheticIdSeed: Long) {
            if (!file.isFile || !file.canRead()) return
            val ext = file.extension.lowercase(Locale.US)
            if (ext != "opus" && ext != "flac") return
            val len = file.length()
            if (len <= 0L) return
            val key = keyOf(file.name, len)
            if (!knownKeys.add(key)) return

            var durationMs = 0L
            var artist = ""
            var album = ""
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim().orEmpty()
                album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim().orEmpty()
            } catch (_: Exception) {
            } finally {
                try {
                    mmr.release()
                } catch (_: Exception) {
                }
            }
            extras += ExtraAudioTrack(
                id = syntheticIdSeed,
                uri = Uri.fromFile(file),
                name = file.name,
                bytes = len,
                millis = durationMs,
                dateAdded = file.lastModified() / 1000L,
                folder = file.parentFile?.name?.takeIf { it.isNotBlank() } ?: "Music",
                codec = ext.uppercase(Locale.US),
                artist = artist,
                album = album
            )
        }

        // 1) Query MediaStore.Files for `.opus` / `.flac` indexed outside standard Music flags
        try {
            val filesUri = MediaStore.Files.getContentUri("external")
            val cols = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_ADDED,
                MediaStore.Files.FileColumns.DATA
            )
            val sel = "(LOWER(${MediaStore.Files.FileColumns.DISPLAY_NAME}) LIKE '%.opus' OR " +
                "LOWER(${MediaStore.Files.FileColumns.DISPLAY_NAME}) LIKE '%.flac')"
            context.contentResolver.query(filesUri, cols, sel, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: continue
                    val size = c.getLong(2)
                    val added = c.getLong(3)
                    val path = c.getString(4)
                    val file = path?.let(::File)?.takeIf { it.isFile && it.canRead() }
                    if (file != null) {
                        addFile(file, -2_000_000L - kotlin.math.abs(id))
                    } else if (size > 0L && knownKeys.add(keyOf(name, size))) {
                        val ext = name.substringAfterLast('.', "").uppercase(Locale.US)
                        val folder = path?.let { File(it).parentFile?.name } ?: "Music"
                        val contentUri = if (Build.VERSION.SDK_INT >= 29) {
                            ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        } else {
                            ContentUris.withAppendedId(filesUri, id)
                        }
                        extras += ExtraAudioTrack(
                            id = -2_000_000L - kotlin.math.abs(id),
                            uri = contentUri,
                            name = name,
                            bytes = size,
                            millis = 0L,
                            dateAdded = added,
                            folder = folder,
                            codec = ext
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2) Walk common Music / Download directories up to depth 4 for un-indexed Opus/FLAC
        val roots = listOfNotNull(
            @Suppress("DEPRECATION") Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            @Suppress("DEPRECATION") Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            @Suppress("DEPRECATION") Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS),
            @Suppress("DEPRECATION") File(Environment.getExternalStorageDirectory(), "Audiobooks")
        ).filter { it.isDirectory && it.canRead() }

        var seq = -4_000_000L
        fun walk(dir: File, depth: Int) {
            if (depth > 4) return
            val children = dir.listFiles() ?: return
            for (ch in children) {
                if (ch.isDirectory && !ch.name.startsWith(".")) {
                    walk(ch, depth + 1)
                } else if (ch.isFile) {
                    val ext = ch.extension.lowercase(Locale.US)
                    if (ext == "opus" || ext == "flac") {
                        addFile(ch, seq--)
                    }
                }
            }
        }
        for (r in roots) {
            try {
                walk(r, 0)
            } catch (_: Exception) {
            }
        }
        return extras
    }

    /** Finds matching `.srt` / `.vtt` / `.ass` / `.ssa` sidecar files next to [videoFile]. */
    fun findLocalSidecarSubtitles(videoFile: File?): List<File> {
        val parent = videoFile?.parentFile ?: return emptyList()
        if (!parent.isDirectory || !parent.canRead()) return emptyList()
        val stem = videoFile.nameWithoutExtension.lowercase(Locale.US)
        if (stem.isBlank()) return emptyList()
        val matches = (parent.listFiles() ?: return emptyList()).filter { f ->
            if (!f.isFile || !f.canRead() || !isSubtitleFile(f.name)) return@filter false
            val subStem = f.nameWithoutExtension.lowercase(Locale.US)
            subStem == stem || subStem.startsWith("$stem.") || subStem.startsWith("${stem}_") || subStem.startsWith("${stem}-")
        }
        return matches.sortedBy { if (it.nameWithoutExtension.equals(stem, true)) 0 else 1 }
    }

    fun parseLrc(raw: String): List<LyricLine> {
        val out = mutableListOf<LyricLine>()
        val tagRegex = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
        for (rawLine in raw.lineSequence()) {
            val matches = tagRegex.findAll(rawLine).toList()
            if (matches.isEmpty()) continue
            val lyricText = rawLine.replace(tagRegex, "").trim()
            if (lyricText.isEmpty()) continue
            for (m in matches) {
                val mins = m.groupValues[1].toLongOrNull() ?: continue
                val secs = m.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = m.groupValues[3]
                val fracMs = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val tMs = mins * 60_000L + secs * 1_000L + fracMs
                out += LyricLine(tMs, lyricText)
            }
        }
        if (out.isNotEmpty()) {
            return out.sortedBy { it.timeMs }
        }
        // Plain unsynced lyrics fallback: split non-empty lines with synthetic index markers (-1L)
        return raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("[") }
            .map { LyricLine(-1L, it) }
            .toList()
    }

    private fun cleanTrackTitle(raw: String): Pair<String, String> {
        val noExt = raw.substringBeforeLast('.').trim()
        val noBrackets = noExt
            .replace(Regex("""\([^)]*\)|\[[^\]]*]"""), " ")
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
        val dashParts = noBrackets.split(" - ", limit = 2)
        return if (dashParts.size == 2 && dashParts[0].length in 2..40 && dashParts[1].length >= 2) {
            dashParts[1].trim() to dashParts[0].trim()
        } else {
            noBrackets.ifEmpty { noExt } to ""
        }
    }

    private fun cacheFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "lyrics").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = digest.take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$hex.lrc")
    }

    /**
     * Fetches synced (`.lrc`) or plain lyrics from:
     * 1) Local `.lrc` sidecar next to audio file
     * 2) On-disk cache
     * 3) Free unauthenticated LRCLIB REST API
     */
    fun fetchSyncedLyrics(
        context: Context,
        displayName: String,
        artistHint: String = "",
        directFile: File? = null,
        remoteLrcUrl: String? = null,
        remoteHeaders: Map<String, String> = emptyMap()
    ): List<LyricLine> {
        // 1) Sidecar .lrc next to direct file or on PC Bridge folder
        if (directFile?.parentFile?.isDirectory == true) {
            val sidecar = File(directFile.parentFile, directFile.nameWithoutExtension + ".lrc")
            if (sidecar.isFile && sidecar.canRead()) {
                try {
                    val parsed = parseLrc(sidecar.readText(Charsets.UTF_8))
                    if (parsed.isNotEmpty()) return parsed
                } catch (_: Exception) {
                }
            }
        }
        if (!remoteLrcUrl.isNullOrBlank()) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(remoteLrcUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    remoteHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                if (conn.responseCode in 200..299) {
                    val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val parsed = parseLrc(raw)
                    if (parsed.isNotEmpty()) return parsed
                }
            } catch (_: Exception) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }

        val (parsedTitle, parsedArtist) = cleanTrackTitle(displayName)
        val artist = artistHint.ifBlank { parsedArtist }
        val title = parsedTitle
        if (title.isBlank()) return emptyList()

        // 2) Local cache
        val cf = cacheFile(context, "$title|$artist")
        if (cf.isFile) {
            try {
                val cachedText = cf.readText(Charsets.UTF_8)
                val parsed = parseLrc(cachedText)
                if (parsed.isNotEmpty()) return parsed
            } catch (_: Exception) {
            }
        }

        // 3) LRCLIB API lookup (no API key needed)
        val rawText = queryLrcLib(title, artist) ?: return emptyList()
        try {
            cf.writeText(rawText, Charsets.UTF_8)
            pruneLyricsCache(cf.parentFile)
        } catch (_: Exception) {
        }
        return parseLrc(rawText)
    }

    private fun pruneLyricsCache(dir: File?) {
        if (dir == null || !dir.isDirectory) return
        val maxBytes = 20L * 1024L * 1024L
        val maxFiles = 500
        try {
            val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
            var totalBytes = files.sumOf { it.length() }
            var remaining = files.size
            for (f in files) {
                if (remaining <= maxFiles && totalBytes <= maxBytes) break
                val len = f.length()
                if (f.delete()) {
                    totalBytes -= len
                    remaining--
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun queryLrcLib(title: String, artist: String): String? {
        fun httpGet(urlStr: String): String? {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("User-Agent", "AnyVideo/1.3 (https://github.com/Marcus107Coder/AnyVideo)")
                }
                if (conn.responseCode !in 200..299) null
                else conn.inputStream.bufferedReader().use { it.readText() }
            } catch (_: Exception) {
                null
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }

        val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
        if (artist.isNotBlank()) {
            val body = httpGet("https://lrclib.net/api/get?track_name=${enc(title)}&artist_name=${enc(artist)}")
            if (body != null) {
                try {
                    val j = JSONObject(body)
                    val synced = j.optString("syncedLyrics", "").trim()
                    if (synced.isNotEmpty()) return synced
                    val plain = j.optString("plainLyrics", "").trim()
                    if (plain.isNotEmpty()) return plain
                } catch (_: Exception) {
                }
            }
        }
        val query = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" ")
        val searchBody = httpGet("https://lrclib.net/api/search?q=${enc(query)}") ?: return null
        return try {
            val arr = JSONArray(searchBody)
            var plainFallback: String? = null
            for (i in 0 until arr.length()) {
                val j = arr.optJSONObject(i) ?: continue
                val synced = j.optString("syncedLyrics", "").trim()
                if (synced.isNotEmpty()) return synced
                if (plainFallback == null) {
                    val plain = j.optString("plainLyrics", "").trim()
                    if (plain.isNotEmpty()) plainFallback = plain
                }
            }
            plainFallback
        } catch (_: Exception) {
            null
        }
    }
}
