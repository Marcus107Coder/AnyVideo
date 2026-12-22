package com.example.nordplayer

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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.concurrent.thread

private class Video(
    val id: Long, val uri: Uri, val name: String, val bytes: Long,
    val millis: Long, val folderId: Long, val folder: String
)

private class Item(val title: String, val detail: String, val thumb: Video, val open: () -> Unit)

/** Folders that contain videos; tap a folder to see what's inside. */
@SuppressLint("ViewConstructor")
class LibraryView(
    context: Context,
    private val onPlay: (Uri) -> Unit,
    onBrowse: () -> Unit,
    private val onOpenPc: () -> Unit,
    private val onAllow: () -> Unit,
    private val onInFolder: (Boolean) -> Unit
) : LinearLayout(context) {
    private var videos = listOf<Video>()
    private var items = listOf<Item>()
    private var openFolder: String? = null
    private var folderScroll = 0
    private val thumbs = LruCache<Long, Bitmap>(80)
    private val loader = Executors.newSingleThreadExecutor()
    private val pcButton = android.widget.ImageButton(context).apply {
        setImageResource(R.drawable.ic_pc_usb)
        contentDescription = "PC USB Files"
        background = rounded(0x22FFFFFF, 24)
        alpha = 0.35f
        setColorFilter(Color.rgb(150, 150, 150))
        setOnClickListener { onOpenPc() }
    }
    private val heading = text(26f).apply {
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val status = text(13f).apply { alpha = 0.6f }
    private val allow = button("Allow access to videos") { onAllow() }
    private val back = button("←") { closeFolder() }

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
        private val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(0x22FFFFFF, 10)
            clipToOutline = true
        }
        private val title = text(15f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val detail = text(12f).apply { alpha = 0.6f }

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            addView(image, LayoutParams(dp(112), dp(63)))
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(14), 0, 0, 0)
                addView(title)
                addView(detail)
            }
            addView(column, LayoutParams(0, -2, 1f))
        }

        fun bind(item: Item) {
            val video = item.thumb
            title.text = item.title
            detail.text = item.detail
            image.tag = video.id
            image.setImageBitmap(thumbs.get(video.id))
            if (thumbs.get(video.id) != null || Build.VERSION.SDK_INT < 29) return
            loader.execute {
                if (image.tag != video.id) return@execute // scrolled away
                val bitmap = try {
                    context.contentResolver.loadThumbnail(video.uri, Size(320, 180), null)
                } catch (e: Exception) {
                    return@execute
                }
                thumbs.put(video.id, bitmap)
                image.post { if (image.tag == video.id) image.setImageBitmap(bitmap) }
            }
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(14, 12, 20))
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(back, LayoutParams(-2, -2).apply { marginEnd = dp(12) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(heading)
                addView(status)
            }
            addView(titles, LayoutParams(0, -2, 1f))
            addView(pcButton, LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(8) })
            addView(button("Browse") { onBrowse() })
        }
        addView(header, LayoutParams(-1, -2))
        addView(allow, LayoutParams(-2, -2).apply { topMargin = dp(16) })
        addView(list, LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        back.visibility = GONE
    }

    fun refresh(granted: Boolean) {
        allow.visibility = if (granted) GONE else VISIBLE
        if (videos.isEmpty()) status.text = "Scanning…"
        thread {
            val found = try {
                scan()
            } catch (e: Exception) {
                emptyList()
            }
            post {
                videos = found
                show()
                if (!granted) status.text = "Permission needed to list your videos"
            }
        }
    }

    fun setPcConnected(connected: Boolean, host: String = "") {
        if (connected) {
            pcButton.alpha = 1f
            pcButton.clearColorFilter()
            pcButton.background = rounded(0x44FFB300, 24)
            pcButton.contentDescription = "Open PC Files ($host)"
        } else {
            pcButton.alpha = 0.35f
            pcButton.setColorFilter(Color.rgb(145, 145, 145))
            pcButton.background = rounded(0x1AFFFFFF, 24)
            pcButton.contentDescription = "PC not connected"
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
        val inside = videos.filter { it.folder == openFolder }
        if (openFolder != null && inside.isEmpty()) {
            openFolder = null
            onInFolder(false)
        }
        if (openFolder == null) {
            val folders = videos.groupBy { it.folder }.values
                .sortedBy { it.first().folder.lowercase() }
            items = folders.map { group ->
                val count = if (group.size == 1) "1 video" else "${group.size} videos"
                Item(group.first().folder, "$count  •  ${size(group.sumOf { it.bytes })}", group.first()) {
                    folderScroll = list.firstVisiblePosition
                    openFolder = group.first().folder
                    onInFolder(true)
                    show()
                    list.setSelection(0)
                }
            }
            heading.text = "AnyVideo"
            status.text = "${folders.size} folders  •  ${videos.size} videos"
            back.visibility = GONE
        } else {
            items = inside.map { v ->
                Item(v.name, "${DateUtils.formatElapsedTime(v.millis / 1000)}  •  ${size(v.bytes)}", v) {
                    onPlay(v.uri)
                }
            }
            heading.text = inside.first().folder
            status.text = if (inside.size == 1) "1 video" else "${inside.size} videos"
            back.visibility = VISIBLE
        }
        adapter.notifyDataSetChanged()
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    private fun scan(): List<Video> {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.BUCKET_ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME
        )
        val out = mutableListOf<Video>()
        context.contentResolver.query(
            collection, columns, null, null, "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                out += Video(
                    id, ContentUris.withAppendedId(collection, id), it.getString(1) ?: "Video",
                    it.getLong(2), it.getLong(3), it.getLong(4), it.getString(5) ?: "Internal storage"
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

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun button(value: String, action: () -> Unit) = text(14f).apply {
        text = value
        setPadding(dp(18), dp(9), dp(18), dp(9))
        background = rounded(0x33FFFFFF, 24)
        setOnClickListener { action() }
    }
}
