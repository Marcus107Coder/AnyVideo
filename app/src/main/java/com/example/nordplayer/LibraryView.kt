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
    val millis: Long, val dateAdded: Long, val folder: String, val isAudio: Boolean = false,
    val codec: String = "", val artist: String = "", val album: String = ""
)

private enum class LibSortMode(val label: String) {
    NEWEST("Newest first"),
    NAME_ASC("Name (A–Z)"),
    NAME_DESC("Name (Z–A)"),
    LARGEST("Largest first"),
    LONGEST("Longest first")
}

private enum class MusicSubTab(val label: String) {
    FOLDERS("Folders"),
    QUEUE("Queue")
}

private class Item(
    val title: String,
    val detail: String,
    val thumb: MediaItem,
    val codecBadge: String = "",
    val active: Boolean = false,
    val entry: PlaylistEntry? = null,
    val queueIndex: Int = -1,
    val open: () -> Unit
)

/** Folders that contain videos or music; tap a folder to see what's inside. */
@SuppressLint("ViewConstructor")
class LibraryView(
    context: Context,
    private val onPlay: (queue: List<PlaylistEntry>, index: Int) -> Unit,
    onBrowse: () -> Unit,
    private val onOpenPc: () -> Unit,
    private val onAllow: () -> Unit,
    private val onOpenVideoSettings: () -> Unit = {},
    private val onInFolder: (Boolean) -> Unit,
    private val onQueueNext: (PlaylistEntry) -> Unit = {},
    private val onQueueAdd: (PlaylistEntry) -> Unit = {},
    private val getQueue: () -> Pair<List<PlaylistEntry>, Int> = { emptyList<PlaylistEntry>() to -1 },
    private val onQueueShuffle: () -> Unit = {},
    private val onQueueRemove: (Int) -> Unit = {},
    private val onQueueMove: (from: Int, to: Int) -> Unit = { _, _ -> },
    private val onQueueClear: () -> Unit = {},
    private val onPlayFromQueue: (queue: List<PlaylistEntry>, index: Int) -> Unit = onPlay
) : LinearLayout(context) {
    private var videos = listOf<MediaItem>()
    private var audios = listOf<MediaItem>()
    private var videoItems = listOf<Item>()
    private var audioItems = listOf<Item>()
    private var tab = 0 // 0 = Videos, 1 = Music & Audio
    private var tabProgress = 0f // 0f = Videos, 1f = Music & Audio
    private var tabAnimator: android.animation.ValueAnimator? = null
    private val tabEase = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
    private var musicSubTab = MusicSubTab.FOLDERS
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
        contentDescription = "Library options"
        background = rounded(0x18FFFFFF, 22, 0x22FFFFFF)
        setPadding(dp(7), dp(7), dp(7), dp(7))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { showMoreMenu() }
    }
    private val videoSettingsBtn = ImageButton(context).apply {
        setImageResource(R.drawable.ic_settings_yt)
        contentDescription = "Picture Settings"
        background = rounded(0x18FFFFFF, 22, 0x22FFFFFF)
        setPadding(dp(7), dp(7), dp(7), dp(7))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { onOpenVideoSettings() }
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
    private lateinit var tabBarContainer: FrameLayout
    private lateinit var tabIndicator: View
    private lateinit var paneHost: FrameLayout
    private lateinit var musicFilterScroll: android.widget.HorizontalScrollView
    private lateinit var musicSubPills: Map<MusicSubTab, TextView>
    private lateinit var musicQueueActionsRow: LinearLayout
    private lateinit var musicActionPlayAll: TextView
    private lateinit var musicActionShuffle: TextView
    private lateinit var musicActionClear: TextView

    private var query = ""
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var isDraggingTabs = false
    private var dragStartProgress = 0f
    private var dragLastX = 0f
    private var dragStartTimeMs = 0L
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    fun clearSearchFocus() {
        searchBox.clearFocus()
    }

    private fun dismissKeyboard() {
        searchBox.clearFocus()
        val imm = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        try {
            imm?.hideSoftInputFromWindow(searchBox.windowToken, 0)
        } catch (_: Exception) {}
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                windowInsetsController?.hide(android.view.WindowInsets.Type.ime())
            } catch (_: Exception) {}
        }
    }

    private val searchBox = android.widget.EditText(context).apply {
        hint = "Search videos and music by name"
        textSize = 14f
        setSingleLine(true)
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        setPadding(dp(14), dp(9), dp(14), dp(9))
        background = rounded(0x14FFFFFF, 12, 0x33FFFFFF)
        setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO ||
                isEnter
            ) {
                dismissKeyboard()
                true
            } else false
        }
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                query = s?.toString()?.trim().orEmpty()
                show()
            }
        })
    }

    private fun makeAdapter(provider: () -> List<Item>) = object : BaseAdapter() {
        override fun getCount() = provider().size
        override fun getItem(position: Int) = provider()[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val row = convert as? Row ?: Row()
            row.bind(provider()[position])
            return row
        }
    }

    private val videoAdapter = makeAdapter { videoItems }
    private val audioAdapter = makeAdapter { audioItems }

    private val videoList = ListView(context).apply {
        divider = null
        adapter = videoAdapter
        setOnItemClickListener { _, _, position, _ -> videoItems.getOrNull(position)?.open() }
    }
    private val audioList = ListView(context).apply {
        divider = null
        adapter = audioAdapter
        visibility = GONE
        setOnItemClickListener { _, _, position, _ -> audioItems.getOrNull(position)?.open() }
    }

    private fun activeList(): ListView = if (tab == 1) audioList else videoList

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
        private val codecTag = text(10f).apply {
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(206, 126, 255))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = rounded(0x289E2BFF, 6, 0x66CE7EFF)
            visibility = GONE
        }
        private val detail = text(12.5f).apply { setTextColor(0x99FFFFFF.toInt()) }
        private val actionBtn = ImageButton(context).apply {
            setImageResource(R.drawable.ic_more_vert)
            contentDescription = "Track queue options"
            background = rounded(0x14FFFFFF, 16)
            setColorFilter(Color.rgb(206, 126, 255))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            scaleType = ImageView.ScaleType.FIT_CENTER
            isFocusable = false
            isFocusableInTouchMode = false
            visibility = GONE
        }

        init {
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            addView(thumbBox, LayoutParams(dp(116), dp(65)))
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(14), 0, dp(6), 0)
                addView(title)
                val metaRow = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(codecTag, LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                    addView(detail, LayoutParams(0, -2, 1f))
                }
                addView(metaRow, LayoutParams(-1, -2).apply { topMargin = dp(4) })
            }
            addView(column, LayoutParams(0, -2, 1f))
            addView(actionBtn, LayoutParams(dp(32), dp(32)))
        }

        fun bind(item: Item) {
            val media = item.thumb
            val compactSquare = media.isAudio
            val tLp = thumbBox.layoutParams as LayoutParams
            val wantW = if (compactSquare) dp(54) else dp(116)
            val wantH = if (compactSquare) dp(54) else dp(65)
            if (tLp.width != wantW || tLp.height != wantH) {
                tLp.width = wantW
                tLp.height = wantH
                thumbBox.layoutParams = tLp
            }
            thumbBox.background = rounded(
                Color.BLACK,
                if (compactSquare) 10 else 12,
                if (item.active) Color.rgb(206, 126, 255) else 0x26FFFFFF
            )
            title.text = item.title
            title.setTextColor(if (item.active) Color.rgb(206, 126, 255) else Color.WHITE)
            if (item.codecBadge.isNotEmpty()) {
                codecTag.text = item.codecBadge
                codecTag.visibility = VISIBLE
            } else {
                codecTag.visibility = GONE
            }
            detail.text = item.detail
            if (item.queueIndex >= 0) {
                actionBtn.setImageResource(R.drawable.ic_more_vert)
                actionBtn.contentDescription = "Queue item options"
                actionBtn.visibility = VISIBLE
                actionBtn.setOnClickListener { showQueueItemMenu(item.queueIndex, item.title) }
            } else if (item.entry != null) {
                actionBtn.setImageResource(R.drawable.ic_more_vert)
                actionBtn.contentDescription = "Queue options"
                actionBtn.visibility = VISIBLE
                actionBtn.setOnClickListener { showTrackQueueMenu(item.entry) }
            } else {
                actionBtn.visibility = GONE
            }
            val key = if (media.isAudio) -media.id else media.id
            fallback.visibility = if (media.isAudio) VISIBLE else GONE
            image.tag = key
            val cached = thumbs.get(key)
            image.setImageBitmap(cached)
            if (cached != null) fallback.visibility = GONE
            if (cached != null || Build.VERSION.SDK_INT < 29 || media.id <= 0L) return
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
            addView(videoSettingsBtn, LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(5) })
            addView(button("Browse") { onBrowse() }.apply { setPadding(dp(12), dp(7), dp(12), dp(7)) })
            addView(moreBtn, LayoutParams(dp(34), dp(34)).apply { marginStart = dp(5) })
        }
        addView(header, LayoutParams(-1, -2))

        val tabsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tabVideos = tabButton("Videos") { selectTab(0) }
            tabAudio = tabButton("Music & Audio") { selectTab(1) }
            addView(tabVideos, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(tabAudio, LayoutParams(-2, -2))
        }
        tabIndicator = View(context).apply {
            background = rounded(Color.rgb(158, 43, 255), 18, Color.rgb(206, 126, 255))
        }
        tabBarContainer = FrameLayout(context).apply {
            addView(tabIndicator, FrameLayout.LayoutParams(dp(84), dp(34), Gravity.TOP or Gravity.START))
            addView(tabsRow, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateTabIndicator(tabProgress) }
        }
        addView(tabBarContainer, LayoutParams(-1, -2).apply { topMargin = dp(10); bottomMargin = dp(2) })

        val musicPillRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pillMap = mutableMapOf<MusicSubTab, TextView>()
        MusicSubTab.entries.forEach { st ->
            val pill = text(12f).apply {
                text = st.label
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(5), dp(12), dp(5))
                setOnClickListener {
                    musicSubTab = st
                    openFolder = null
                    onInFolder(false)
                    styleTabs()
                    show()
                    activeList().setSelection(0)
                }
            }
            pillMap[st] = pill
            musicPillRow.addView(pill, LayoutParams(-2, -2).apply { marginEnd = dp(7) })
        }
        musicSubPills = pillMap
        musicFilterScroll = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = GONE
            addView(musicPillRow, FrameLayout.LayoutParams(-2, -2))
        }
        addView(musicFilterScroll, LayoutParams(-1, -2).apply { topMargin = dp(8) })

        musicActionPlayAll = text(12f).apply {
            text = "▶ Play All"
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = rounded(0x289E2BFF, 14, 0x66CE7EFF)
            setOnClickListener { playCurrentMusicList(shuffle = false) }
        }
        musicActionShuffle = text(12f).apply {
            text = "⇄ Shuffle"
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = rounded(0x14FFFFFF, 14, 0x33FFFFFF)
            setOnClickListener {
                if (musicSubTab == MusicSubTab.QUEUE) {
                    onQueueShuffle()
                    show()
                } else {
                    playCurrentMusicList(shuffle = true)
                }
            }
        }
        musicActionClear = text(12f).apply {
            text = "Clear Queue"
            setTextColor(Color.rgb(255, 130, 145))
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = rounded(0x1AFF4455, 14, 0x44FF5566)
            setOnClickListener {
                onQueueClear()
                show()
            }
        }
        musicQueueActionsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
            addView(musicActionPlayAll, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(musicActionShuffle, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(musicActionClear, LayoutParams(-2, -2))
        }
        addView(musicQueueActionsRow, LayoutParams(-1, -2).apply { topMargin = dp(7) })

        paneHost = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
            addView(videoList, FrameLayout.LayoutParams(-1, -1))
            addView(audioList, FrameLayout.LayoutParams(-1, -1))
        }
        addView(searchBox, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addView(allow, LayoutParams(-2, -2).apply { topMargin = dp(16) })
        addView(paneHost, LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })
        back.visibility = GONE
        styleTabs()
        post { updateTabIndicator(tabProgress) }
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.rawX
                touchDownY = ev.rawY
                dragLastX = ev.rawX
                dragStartTimeMs = ev.eventTime
                isDraggingTabs = false
                if (tabAnimator?.isRunning == true) {
                    tabAnimator?.cancel()
                }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (openFolder == null) {
                    val dx = ev.rawX - touchDownX
                    val dy = ev.rawY - touchDownY
                    if (!isDraggingTabs &&
                        kotlin.math.abs(dx) > touchSlop &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f
                    ) {
                        isDraggingTabs = true
                        dragStartProgress = tabProgress
                        val cancel = android.view.MotionEvent.obtain(ev).apply {
                            action = android.view.MotionEvent.ACTION_CANCEL
                        }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        showBothPanesForSlide()
                    }
                    if (isDraggingTabs) {
                        val w = paneHost.width.coerceAtLeast(1).toFloat()
                        val nextProgress = (dragStartProgress - dx / w).coerceIn(0f, 1f)
                        applyTabProgress(nextProgress)
                        dragLastX = ev.rawX
                        return true
                    }
                }
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (isDraggingTabs) {
                    isDraggingTabs = false
                    val dxTotal = ev.rawX - touchDownX
                    val elapsed = (ev.eventTime - dragStartTimeMs).coerceAtLeast(1L)
                    val velocity = dxTotal / elapsed // px/ms
                    val targetTab = when {
                        velocity < -0.45f -> 1
                        velocity > 0.45f -> 0
                        tabProgress >= 0.5f -> 1
                        else -> 0
                    }
                    animateToTab(targetTab)
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun showBothPanesForSlide() {
        populatePane(0)
        populatePane(1)
        videoList.visibility = VISIBLE
        audioList.visibility = VISIBLE
    }

    private fun applyTabProgress(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        tabProgress = p
        val w = paneHost.width.toFloat()
        if (w > 0f) {
            videoList.translationX = -p * w
            audioList.translationX = (1f - p) * w
        }
        updateTabIndicator(p)
        tabVideos.alpha = 1f - 0.25f * p
        tabAudio.alpha = 0.75f + 0.25f * p
    }

    private fun updateTabIndicator(progress: Float) {
        if (!::tabIndicator.isInitialized || !::tabVideos.isInitialized || !::tabAudio.isInitialized) return
        val vw = tabVideos.width
        val vh = tabVideos.height
        val aw = tabAudio.width
        if (vw <= 0 || aw <= 0 || vh <= 0) return
        val p = progress.coerceIn(0f, 1f)
        val x = tabVideos.x + (tabAudio.x - tabVideos.x) * p
        val w = (vw + (aw - vw) * p).toInt()
        val lp = tabIndicator.layoutParams
        if (lp.width != w || lp.height != vh) {
            lp.width = w
            lp.height = vh
            tabIndicator.layoutParams = lp
        }
        tabIndicator.translationX = x
        tabIndicator.translationY = tabVideos.y
    }

    private fun animateToTab(newTab: Int) {
        tabAnimator?.cancel()
        val changed = tab != newTab
        tab = newTab
        if (changed) {
            openFolder = null
            onInFolder(false)
        }
        showBothPanesForSlide()
        val start = tabProgress
        val end = newTab.toFloat()
        if (kotlin.math.abs(end - start) < 0.005f) {
            applyTabProgress(end)
            finishTabTransition()
            return
        }
        tabAnimator = android.animation.ValueAnimator.ofFloat(start, end).apply {
            duration = 240L
            interpolator = tabEase
            addUpdateListener { anim ->
                applyTabProgress(anim.animatedValue as Float)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (tabAnimator === this@apply) {
                        tabAnimator = null
                        finishTabTransition()
                    }
                }
            })
            start()
        }
    }

    private fun finishTabTransition() {
        videoList.translationX = 0f
        audioList.translationX = 0f
        videoList.visibility = if (tab == 0) VISIBLE else GONE
        audioList.visibility = if (tab == 1) VISIBLE else GONE
        styleTabs()
        show()
    }

    private fun selectTab(newTab: Int) {
        dismissKeyboard()
        if (tab == newTab && openFolder == null && tabAnimator == null) return
        if (openFolder != null) {
            openFolder = null
            onInFolder(false)
        }
        animateToTab(newTab)
    }

    fun applyTheme(isTrueBlack: Boolean) {
        trueBlack = isTrueBlack
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
        styleTabs()
    }

    private fun styleTabs() {
        // Inactive pills stay outlined/transparent; gliding tabIndicator supplies the active fill
        fun style(btn: TextView, active: Boolean) {
            btn.setTextColor(Color.WHITE)
            btn.background = rounded(Color.TRANSPARENT, 18, 0x2CFFFFFF)
            btn.alpha = if (active) 1f else 0.78f
        }
        style(tabVideos, tab == 0)
        style(tabAudio, tab == 1)
        if (::tabIndicator.isInitialized) {
            tabIndicator.background = rounded(Color.rgb(158, 43, 255), 18, Color.rgb(206, 126, 255))
            if (tabAnimator == null && !isDraggingTabs) {
                tabProgress = tab.toFloat()
                updateTabIndicator(tabProgress)
            }
        }
        if (::musicFilterScroll.isInitialized) {
            musicFilterScroll.visibility = if (tab == 1) VISIBLE else GONE
            val qSize = getQueue().first.size
            musicSubPills.forEach { (st, pill) ->
                val active = st == musicSubTab
                pill.text = if (st == MusicSubTab.QUEUE) "Queue ($qSize)" else st.label
                pill.setTextColor(if (active) Color.rgb(206, 126, 255) else Color.WHITE)
                pill.background = if (active) {
                    rounded(0x309E2BFF, 14, Color.rgb(206, 126, 255))
                } else {
                    rounded(Color.BLACK, 14, 0x2EFFFFFF)
                }
            }
            musicQueueActionsRow.visibility = if (tab == 1 && musicSubTab != MusicSubTab.FOLDERS) VISIBLE else GONE
            musicActionPlayAll.visibility = if (musicSubTab == MusicSubTab.QUEUE) GONE else VISIBLE
            musicActionClear.visibility = if (musicSubTab == MusicSubTab.QUEUE && qSize > 0) VISIBLE else GONE
        }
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
        videoList.clipToPadding = false
        videoList.setPadding(0, 0, 0, px)
        audioList.clipToPadding = false
        audioList.setPadding(0, 0, 0, px)
    }

    fun closeFolder() {
        dismissKeyboard()
        openFolder = null
        onInFolder(false)
        show()
        activeList().setSelection(folderScroll)
    }

    private fun showQueueItemMenu(index: Int, title: String) {
        val qSize = getQueue().first.size
        val opts = mutableListOf<Pair<String, () -> Unit>>()
        if (index > 0) opts += "Move up" to { onQueueMove(index, index - 1) }
        if (index < qSize - 1) opts += "Move down" to { onQueueMove(index, index + 1) }
        opts += "Remove from queue" to { onQueueRemove(index) }
        val labels = opts.map { it.first }.toTypedArray()
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setItems(labels) { _, which ->
                opts[which].second()
                styleTabs()
                show()
            }
            .create()
        dlg.show()
        dlg.window?.setBackgroundDrawable(rounded(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20), 18, 0x44CE7EFF))
    }

    private fun showTrackQueueMenu(entry: PlaylistEntry) {
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(entry.name)
            .setItems(arrayOf("Play next in queue", "Add to end of queue")) { _, which ->
                when (which) {
                    0 -> onQueueNext(entry)
                    1 -> onQueueAdd(entry)
                }
                styleTabs()
            }
            .create()
        dlg.show()
        dlg.window?.setBackgroundDrawable(rounded(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20), 18, 0x44CE7EFF))
    }

    private fun playCurrentMusicList(shuffle: Boolean) {
        val base = when (musicSubTab) {
            MusicSubTab.FOLDERS -> if (openFolder != null) sortMedia(audios.filter { it.folder == openFolder }) else sortMedia(audios)
            MusicSubTab.QUEUE -> emptyList()
        }
        if (base.isEmpty()) return
        val ordered = if (shuffle) base.shuffled() else base
        val queue = ordered.map { PlaylistEntry(it.uri, it.name, it.bytes) }
        onPlay(queue, 0)
    }

    fun refreshQueueUi() {
        styleTabs()
        if (tab == 1 && musicSubTab == MusicSubTab.QUEUE) show()
    }

    private fun populatePane(paneTab: Int): Pair<String, String> {
        val isAudioTab = paneTab == 1
        val granted = if (isAudioTab) audioGrantedState else videoGrantedState
        val currentList = if (isAudioTab) audios else videos
        val targetList = if (isAudioTab) audioList else videoList
        val targetAdapter = if (isAudioTab) audioAdapter else videoAdapter

        fun commit(newItems: List<Item>) {
            if (isAudioTab) audioItems = newItems else videoItems = newItems
            targetAdapter.notifyDataSetChanged()
        }

        if (query.isNotEmpty()) {
            val hits = sortMedia(currentList.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.artist.contains(query, ignoreCase = true) ||
                    it.album.contains(query, ignoreCase = true)
            })
            val queue = hits.map { PlaylistEntry(it.uri, it.name, it.bytes) }
            commit(hits.mapIndexed { idx, v ->
                val sub = listOfNotNull(
                    v.artist.takeIf { it.isNotBlank() },
                    v.folder,
                    size(v.bytes)
                ).joinToString("  •  ")
                Item(v.name, sub, v, codecBadge = if (v.isAudio) v.codec else "", entry = queue[idx]) {
                    onPlay(queue, idx)
                }
            })
            return "Search" to "${hits.size} found"
        }

        if (isAudioTab && musicSubTab == MusicSubTab.QUEUE) {
            val (liveQueue, liveIdx) = getQueue()
            val byUri = (audios + videos).associateBy { it.uri }
            commit(liveQueue.mapIndexed { idx, e ->
                val meta = byUri[e.uri] ?: MediaItem(
                    -idx.toLong() - 10L, e.uri, e.name, e.size, 0L, 0L, "Queue", isAudio = true,
                    codec = MediaExtras.audioCodecLabel(e.name)
                )
                val prefix = if (idx == liveIdx) "Now Playing  •  " else "#${idx + 1}  •  "
                val dur = if (meta.millis > 0) DateUtils.formatElapsedTime(meta.millis / 1000) else size(e.size.coerceAtLeast(0L))
                Item(
                    e.name,
                    "$prefix$dur",
                    meta,
                    codecBadge = if (meta.isAudio) meta.codec else "",
                    active = idx == liveIdx,
                    queueIndex = idx
                ) { onPlayFromQueue(liveQueue, idx) }
            })
            val st = if (liveQueue.isEmpty()) "Queue is empty — tap ⋮ on any track to add" else "${liveQueue.size} queued"
            return "Play Queue" to st
        }

        val folder = if (paneTab == tab) openFolder else null
        val inside = if (folder != null) sortMedia(currentList.filter { it.folder == folder }) else emptyList()
        if (folder == null || inside.isEmpty()) {
            val groups = currentList.groupBy { it.folder }.values
            val folders = when (sortMode) {
                LibSortMode.NEWEST -> groups.sortedByDescending { g -> g.maxOfOrNull { it.dateAdded } ?: 0L }
                LibSortMode.NAME_ASC -> groups.sortedBy { it.first().folder.lowercase() }
                LibSortMode.NAME_DESC -> groups.sortedByDescending { it.first().folder.lowercase() }
                LibSortMode.LARGEST -> groups.sortedByDescending { g -> g.sumOf { it.bytes } }
                LibSortMode.LONGEST -> groups.sortedByDescending { g -> g.sumOf { it.millis } }
            }
            commit(folders.map { group ->
                val sortedGroup = sortMedia(group)
                val noun = if (isAudioTab) "track" else "video"
                val count = if (group.size == 1) "1 $noun" else "${group.size} ${noun}s"
                val hiRes = if (isAudioTab) {
                    val c = group.count { it.codec == "FLAC" || it.codec == "OPUS" }
                    if (c > 0) " • $c Hi-Res/Opus" else ""
                } else ""
                Item(group.first().folder, "$count$hiRes  •  ${size(group.sumOf { it.bytes })}", sortedGroup.first()) {
                    dismissKeyboard()
                    folderScroll = targetList.firstVisiblePosition
                    openFolder = group.first().folder
                    onInFolder(true)
                    show()
                    targetList.setSelection(0)
                }
            })
            val noun = if (isAudioTab) "tracks" else "videos"
            val st = if (!granted) {
                if (isAudioTab) "Permission needed to list music & audio" else "Permission needed to list your videos"
            } else {
                "${folders.size} folders  •  ${currentList.size} $noun"
            }
            return "AnyVideo" to st
        } else {
            val queue = inside.map { PlaylistEntry(it.uri, it.name, it.bytes) }
            commit(inside.mapIndexed { idx, v ->
                val dur = if (v.millis > 0) DateUtils.formatElapsedTime(v.millis / 1000) else null
                val meta = listOfNotNull(
                    v.artist.takeIf { it.isNotBlank() && v.isAudio },
                    dur,
                    size(v.bytes)
                ).joinToString("  •  ")
                Item(v.name, meta, v, codecBadge = if (v.isAudio) v.codec else "", entry = queue[idx]) {
                    onPlay(queue, idx)
                }
            })
            val unit = if (isAudioTab) "track" else "video"
            val st = if (inside.size == 1) "1 $unit" else "${inside.size} ${unit}s"
            return inside.first().folder to st
        }
    }

    private fun show() {
        val isAudioTab = tab == 1
        styleTabs()
        val granted = if (isAudioTab) audioGrantedState else videoGrantedState
        allow.text = if (isAudioTab) "Allow access to music & audio" else "Allow access to videos"
        allow.visibility = if (granted) GONE else VISIBLE

        val currentList = if (isAudioTab) audios else videos
        val inside = sortMedia(currentList.filter { it.folder == openFolder })
        if (openFolder != null && inside.isEmpty()) {
            openFolder = null
            onInFolder(false)
        }

        val (head, stat) = populatePane(tab)
        heading.text = head
        status.text = stat
        back.visibility = if (query.isEmpty() && !(isAudioTab && musicSubTab == MusicSubTab.QUEUE) && openFolder != null) VISIBLE else GONE
        if (tabAnimator == null && !isDraggingTabs) {
            videoList.translationX = 0f
            audioList.translationX = 0f
            videoList.visibility = if (tab == 0) VISIBLE else GONE
            audioList.visibility = if (tab == 1) VISIBLE else GONE
        }
    }

    private fun sortMedia(list: List<MediaItem>): List<MediaItem> = when (sortMode) {
        LibSortMode.NEWEST -> list.sortedByDescending { it.dateAdded }
        LibSortMode.NAME_ASC -> list.sortedBy { it.name.lowercase() }
        LibSortMode.NAME_DESC -> list.sortedByDescending { it.name.lowercase() }
        LibSortMode.LARGEST -> list.sortedByDescending { it.bytes }
        LibSortMode.LONGEST -> list.sortedByDescending { it.millis }
    }

    private fun showMoreMenu() {
        val act = context as? android.app.Activity
        val autoLabel = if (Updates.isAutoCheckEnabled(context)) "ON" else "OFF"
        val items = arrayOf("Sort by  (${sortMode.label})", "Updates  (Auto: $autoLabel)")
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Options")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSortDialog()
                    1 -> act?.let { Updates.showSettings(it) }
                }
            }
            .create()
        dlg.show()
        dlg.window?.setBackgroundDrawable(rounded(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20), 18, 0x44CE7EFF))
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
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM
        )
        // Always include Opus & FLAC even if OEM scanners did not mark IS_MUSIC != 0, while excluding ringtones/alarms.
        val selection = "${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND " +
            "${MediaStore.Audio.Media.IS_NOTIFICATION} = 0 AND " +
            "${MediaStore.Audio.Media.IS_ALARM} = 0 AND " +
            "(${MediaStore.Audio.Media.IS_MUSIC} != 0 OR ${MediaStore.Audio.Media.DURATION} >= 15000 OR " +
            "LOWER(${MediaStore.Audio.Media.DISPLAY_NAME}) LIKE '%.opus' OR " +
            "LOWER(${MediaStore.Audio.Media.DISPLAY_NAME}) LIKE '%.flac')"
        val out = mutableListOf<MediaItem>()
        val seenKeys = mutableSetOf<String>()
        context.contentResolver.query(
            collection, columns, selection, null, "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        )?.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                val name = it.getString(1) ?: "Audio"
                val sizeBytes = it.getLong(2)
                val millis = it.getLong(3)
                val rawBucket = it.getString(4)
                val added = it.getLong(5)
                val mime = it.getString(6)
                val artist = it.getString(7)?.takeUnless { a -> a.equals("<unknown>", true) }.orEmpty()
                val album = it.getString(8)?.takeUnless { a -> a.equals("<unknown>", true) }.orEmpty()
                val folder = if (Build.VERSION.SDK_INT >= 29) {
                    rawBucket?.takeIf { s -> s.isNotBlank() } ?: "Music"
                } else {
                    rawBucket?.let { p -> File(p).parentFile?.name } ?: "Music"
                }
                seenKeys.add("${name.lowercase()}#$sizeBytes")
                out += MediaItem(
                    id, ContentUris.withAppendedId(collection, id), name,
                    sizeBytes, millis, added, folder, isAudio = true,
                    codec = MediaExtras.audioCodecLabel(name, mime),
                    artist = artist,
                    album = album
                )
            }
        }
        MediaExtras.scanSupplementOpusFlac(context, seenKeys).forEach { ex ->
            out += MediaItem(
                ex.id, ex.uri, ex.name, ex.bytes, ex.millis, ex.dateAdded, ex.folder,
                isAudio = true, codec = ex.codec, artist = ex.artist, album = ex.album
            )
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
