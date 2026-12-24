package com.example.nordplayer

import android.app.AlertDialog
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread

data class PlaylistEntry(val uri: Uri, val name: String, val size: Long = -1L)

private class MediaItem(
    val id: Long, val uri: Uri, val name: String, val bytes: Long,
    val millis: Long, val dateAdded: Long, val folder: String, val isAudio: Boolean = false
)

private enum class LibSortMode(val label: String) {
    NEWEST("Newest first"),
    NAME_ASC("Name (A–Z)"),
    NAME_DESC("Name (Z–A)"),
    LARGEST("Largest first"),
    LONGEST("Longest first")
}

private class Item(val title: String, val detail: String, val thumb: MediaItem, val open: () -> Unit)

/** Folders that contain videos or music; tap a folder to see what's inside. */
@SuppressLint("ViewConstructor")
class LibraryView(
    context: Context,
    private val onPlay: (queue: List<PlaylistEntry>, index: Int) -> Unit,
    onBrowse: () -> Unit,
    private val onOpenPc: () -> Unit,
    private val onAllow: () -> Unit,
    private val onToggleOrientation: () -> Unit = {},
    private val onInFolder: (Boolean) -> Unit
) : LinearLayout(context) {
    private var videos = listOf<MediaItem>()
    private var audios = listOf<MediaItem>()
    private var items = listOf<Item>()
    private var tab = 0 // 0 = Videos, 1 = Music & Audio
    private var videoGrantedState = false
    private var audioGrantedState = false
    private val prefs = context.getSharedPreferences("player_ui", Context.MODE_PRIVATE)
    private var trueBlack = prefs.getBoolean("true_black_oled", true)
    private var sortMode = LibSortMode.entries.getOrElse(prefs.getInt("lib_sort", 0)) { LibSortMode.NEWEST }
    private var openFolder: String? = null
    private var folderScroll = 0
    private val thumbs = LruCache<Long, Bitmap>(80)
    private val loader = Executors.newSingleThreadExecutor()
    private val moreBtn = ImageButton(context).apply {
        setImageResource(R.drawable.ic_more_vert)
        contentDescription = "Sort options"
        background = rounded(0x18FFFFFF, 22, 0x22FFFFFF)
        setPadding(dp(7), dp(7), dp(7), dp(7))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { showSortDialog() }
    }
    private val rotateBtn = ImageButton(context).apply {
        setImageResource(R.drawable.ic_rotate)
        contentDescription = "Rotate screen"
        background = rounded(0x18FFFFFF, 22, 0x22FFFFFF)
        setPadding(dp(7), dp(7), dp(7), dp(7))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { onToggleOrientation() }
    }
    private val pcButton = ImageButton(context).apply {
        setImageResource(R.drawable.ic_pc_usb)
        contentDescription = "Connect to PC"
        background = rounded(0x18FFFFFF, 24, 0x22FFFFFF)
        alpha = 0.55f
        setColorFilter(Color.rgb(185, 185, 195))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { onOpenPc() }
    }
    private val heading = text(24f).apply {
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val status = text(13f).apply { setTextColor(0xAAFFFFFF.toInt()) }
    private val allow = button("Allow access to media") { onAllow() }
    private val back = ImageButton(context).apply {
        setImageResource(R.drawable.ic_arrow_back)
        contentDescription = "Back"
        background = rounded(0x26FFFFFF, 24)
        setPadding(dp(9), dp(9), dp(9), dp(9))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { closeFolder() }
    }
    private lateinit var tabVideos: TextView
    private lateinit var tabAudio: TextView

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val row = convert as? Row ?: Row()
            row.bind(items[position])
            return row
        }
    }

    private val list = ListView(context).apply {
        divider = null
        adapter = this@LibraryView.adapter
        setOnItemClickListener { _, _, position, _ -> items[position].open() }
    }

    private inner class Row : LinearLayout(context) {
        private val fallback = text(22f).apply {
            text = "♫"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(206, 126, 255))
        }
        private val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        private val thumbBox = FrameLayout(context).apply {
            background = rounded(Color.BLACK, 12, 0x26FFFFFF)
            clipToOutline = true
            addView(fallback, FrameLayout.LayoutParams(-1, -1))
            addView(image, FrameLayout.LayoutParams(-1, -1))
        }
        private val title = text(15f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val detail = text(12.5f).apply { setTextColor(0x99FFFFFF.toInt()) }

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            addView(thumbBox, LayoutParams(dp(116), dp(65)))
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(14), 0, 0, 0)
                addView(title)
                addView(detail, LayoutParams(-1, -2).apply { topMargin = dp(3) })
            }
            addView(column, LayoutParams(0, -2, 1f))
        }

        fun bind(item: Item) {
            val media = item.thumb
            title.text = item.title
            detail.text = item.detail
            val key = if (media.isAudio) -media.id else media.id
            fallback.visibility = if (media.isAudio) VISIBLE else GONE
            image.tag = key
            val cached = thumbs.get(key)
            image.setImageBitmap(cached)
            if (cached != null) fallback.visibility = GONE
            if (cached != null || Build.VERSION.SDK_INT < 29) return
            loader.execute {
                if (image.tag != key) return@execute // scrolled away
                val bitmap = try {
                    context.contentResolver.loadThumbnail(media.uri, Size(320, 180), null)
                } catch (_: Exception) {
                    return@execute
                }
                thumbs.put(key, bitmap)
                image.post {
                    if (image.tag == key) {
                        image.setImageBitmap(bitmap)
                        fallback.visibility = GONE
                    }
                }
            }
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(back, LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(10) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(heading)
                addView(status)
            }
            addView(titles, LayoutParams(0, -2, 1f))
            addView(pcButton, LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(5) })
            addView(rotateBtn, LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(5) })
            addView(button("Browse") { onBrowse() }.apply { setPadding(dp(12), dp(7), dp(12), dp(7)) })
            addView(moreBtn, LayoutParams(dp(34), dp(34)).apply { marginStart = dp(5) })
        }
        addView(header, LayoutParams(-1, -2))

        val tabs = LinearLayout(context).apply {
            setPadding(0, dp(10), 0, dp(2))
            tabVideos = tabButton("Videos") { selectTab(0) }
            tabAudio = tabButton("Music & Audio") { selectTab(1) }
            addView(tabVideos, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(tabAudio, LayoutParams(-2, -2))
        }
        addView(tabs, LayoutParams(-1, -2))
        addView(allow, LayoutParams(-2, -2).apply { topMargin = dp(16) })
        addView(list, LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })
        back.visibility = GONE
        styleTabs()
    }

    private fun selectTab(newTab: Int) {
        if (tab == newTab && openFolder == null) return
        tab = newTab
        openFolder = null
        onInFolder(false)
        styleTabs()
        show()
        list.setSelection(0)
    }

    fun applyTheme(isTrueBlack: Boolean) {
        trueBlack = isTrueBlack
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
        styleTabs()
    }

    private fun styleTabs() {
        fun style(btn: TextView, active: Boolean) {
            btn.setTextColor(Color.WHITE)
            btn.background = if (active) {
                rounded(Color.rgb(158, 43, 255), 18, Color.rgb(206, 126, 255))
            } else {
                rounded(if (trueBlack) Color.BLACK else 0x18FFFFFF, 18, 0x2CFFFFFF)
            }
            btn.alpha = if (active) 1f else 0.78f
        }
        style(tabVideos, tab == 0)
        style(tabAudio, tab == 1)
    }

    fun refresh(videoGranted: Boolean, audioGranted: Boolean = videoGranted) {
        videoGrantedState = videoGranted
        audioGrantedState = audioGranted
        val activeList = if (tab == 1) audios else videos
        if (activeList.isEmpty()) status.text = "Scanning…"
        thread {
            val foundVideos = if (videoGranted) try { scanVideos() } catch (_: Exception) { emptyList() } else emptyList()
            val foundAudios = if (audioGranted) try { scanAudio() } catch (_: Exception) { emptyList() } else emptyList()
            post {
                videos = foundVideos
                audios = foundAudios
                show()
            }
        }
    }

    fun setPcConnected(connected: Boolean, host: String = "") {
        if (connected) {
            pcButton.alpha = 1f
            pcButton.setColorFilter(Color.rgb(206, 126, 255))
            pcButton.background = rounded(0x389E2BFF, 24, 0x88CE7EFF.toInt())
            pcButton.contentDescription = "Open PC Files ($host)"
        } else {
            pcButton.alpha = 0.55f
            pcButton.setColorFilter(Color.rgb(185, 185, 195))
            pcButton.background = rounded(0x18FFFFFF, 24, 0x22FFFFFF)
            pcButton.contentDescription = "Connect to PC"
        }
    }

    fun setBottomSpace(px: Int) {
        list.clipToPadding = false
        list.setPadding(0, 0, 0, px)
    }

    fun closeFolder() {
        openFolder = null
        onInFolder(false)
        show()
        list.setSelection(folderScroll)
    }

    private fun show() {
        val isAudioTab = tab == 1
        val granted = if (isAudioTab) audioGrantedState else videoGrantedState
        allow.text = if (isAudioTab) "Allow access to music & audio" else "Allow access to videos"
        allow.visibility = if (granted) GONE else VISIBLE
        val currentList = if (isAudioTab) audios else videos
        val inside = sortMedia(currentList.filter { it.folder == openFolder })
        if (openFolder != null && inside.isEmpty()) {
            openFolder = null
            onInFolder(false)
        }
        if (openFolder == null) {
            val groups = currentList.groupBy { it.folder }.values
            val folders = when (sortMode) {
                LibSortMode.NEWEST -> groups.sortedByDescending { g -> g.maxOfOrNull { it.dateAdded } ?: 0L }
                LibSortMode.NAME_ASC -> groups.sortedBy { it.first().folder.lowercase() }
                LibSortMode.NAME_DESC -> groups.sortedByDescending { it.first().folder.lowercase() }
                LibSortMode.LARGEST -> groups.sortedByDescending { g -> g.sumOf { it.bytes } }
                LibSortMode.LONGEST -> groups.sortedByDescending { g -> g.sumOf { it.millis } }
            }
            items = folders.map { group ->
                val sortedGroup = sortMedia(group)
                val noun = if (isAudioTab) "track" else "video"
                val count = if (group.size == 1) "1 $noun" else "${group.size} ${noun}s"
                Item(group.first().folder, "$count  •  ${size(group.sumOf { it.bytes })}", sortedGroup.first()) {
                    folderScroll = list.firstVisiblePosition
                    openFolder = group.first().folder
                    onInFolder(true)
                    show()
                    list.setSelection(0)
                }
            }
            heading.text = "AnyVideo"
            val noun = if (isAudioTab) "tracks" else "videos"
            status.text = if (!granted) {
                if (isAudioTab) "Permission needed to list music & audio" else "Permission needed to list your videos"
            } else {
                "${folders.size} folders  •  ${currentList.size} $noun"
            }
            back.visibility = GONE
        } else {
            val queue = inside.map { PlaylistEntry(it.uri, it.name, it.bytes) }
            items = inside.mapIndexed { idx, v ->
                Item(v.name, "${DateUtils.formatElapsedTime(v.millis / 1000)}  •  ${size(v.bytes)}", v) {
                    onPlay(queue, idx)
                }
            }
            heading.text = inside.first().folder
            val unit = if (isAudioTab) "track" else "video"
            status.text = if (inside.size == 1) "1 $unit" else "${inside.size} ${unit}s"
            back.visibility = VISIBLE
        }
        adapter.notifyDataSetChanged()
    }

    private fun sortMedia(list: List<MediaItem>): List<MediaItem> = when (sortMode) {
        LibSortMode.NEWEST -> list.sortedByDescending { it.dateAdded }
        LibSortMode.NAME_ASC -> list.sortedBy { it.name.lowercase() }
        LibSortMode.NAME_DESC -> list.sortedByDescending { it.name.lowercase() }
        LibSortMode.LARGEST -> list.sortedByDescending { it.bytes }
        LibSortMode.LONGEST -> list.sortedByDescending { it.millis }
    }

    private fun showSortDialog() {
        val modes = LibSortMode.entries
        val labels = modes.map { m -> if (m == sortMode) "✓  ${m.label}" else m.label }.toTypedArray()
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Sort by")
            .setItems(labels) { _, which ->
                sortMode = modes[which]
                prefs.edit().putInt("lib_sort", sortMode.ordinal).apply()
                show()
            }
            .create()
        dlg.show()
        dlg.window?.setBackgroundDrawable(rounded(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20), 18, 0x44CE7EFF))
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    private fun scanVideos(): List<MediaItem> {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DATE_ADDED
        )
        val out = mutableListOf<MediaItem>()
        context.contentResolver.query(
            collection, columns, null, null, "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                out += MediaItem(
                    id, ContentUris.withAppendedId(collection, id), it.getString(1) ?: "Video",
                    it.getLong(2), it.getLong(3), it.getLong(5),
                    it.getString(4) ?: "Internal storage", isAudio = false
                )
            }
        }
        return out
    }

    private fun scanAudio(): List<MediaItem> {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val bucketCol = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Audio.Media.BUCKET_DISPLAY_NAME
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Audio.Media.DATA
        }
        val columns = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION,
            bucketCol,
            MediaStore.Audio.Media.DATE_ADDED
        )
        // Filter out ringtones, alarms, notifications, and short voice notes (< 15s unless tagged IS_MUSIC)
        val selection = "${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND " +
            "${MediaStore.Audio.Media.IS_NOTIFICATION} = 0 AND " +
            "${MediaStore.Audio.Media.IS_ALARM} = 0 AND " +
            "(${MediaStore.Audio.Media.IS_MUSIC} != 0 OR ${MediaStore.Audio.Media.DURATION} >= 15000)"
        val out = mutableListOf<MediaItem>()
        context.contentResolver.query(
            collection, columns, selection, null, "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        )?.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                val rawBucket = it.getString(4)
                val folder = if (Build.VERSION.SDK_INT >= 29) {
                    rawBucket?.takeIf { s -> s.isNotBlank() } ?: "Music"
                } else {
                    rawBucket?.let { p -> File(p).parentFile?.name } ?: "Music"
                }
                out += MediaItem(
                    id, ContentUris.withAppendedId(collection, id), it.getString(1) ?: "Audio",
                    it.getLong(2), it.getLong(3), it.getLong(5), folder, isAudio = true
                )
            }
        }
        return out
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun text(size: Float) = TextView(context).apply {
        textSize = size
        setTextColor(Color.WHITE)
    }

    private fun rounded(color: Int, radius: Int, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (strokeColor != 0) setStroke(dp(1), strokeColor)
    }

    private fun tabButton(value: String, action: () -> Unit) = text(13f).apply {
        text = value
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(16), dp(7), dp(16), dp(7))
        setOnClickListener { action() }
    }

    private fun button(value: String, action: () -> Unit) = text(14f).apply {
        text = value
        setPadding(dp(18), dp(9), dp(18), dp(9))
        background = rounded(0x28FFFFFF, 24)
        setOnClickListener { action() }
    }
}
