package com.example.nordplayer

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private class PcRowData(
    val iconRes: Int,
    val title: String,
    val subtitle: String,
    val accent: Boolean = false,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null
)

private enum class PcSortMode(val label: String) {
    NAME_ASC("Name (A–Z)"),
    NAME_DESC("Name (Z–A)"),
    NEWEST("Newest first"),
    LARGEST("Largest first")
}

/** Full two-way PC File Browser backed by [PcBridgeClient] over USB, Same Wi-Fi, or Different Wi-Fi. */
@SuppressLint("ViewConstructor")
class PcBrowserView(
    context: Context,
    private val client: PcBridgeClient,
    private val onPlayRemote: (queue: List<PlaylistEntry>, index: Int) -> Unit,
    private val onPickUploadFile: () -> Unit,
    private val onSwitchPc: () -> Unit,
    private val onDisconnectPc: () -> Unit,
    private val onBlockPc: (host: String) -> Unit,
    private val onAuthRequired: () -> Unit,
    private val onBrowsingFolder: () -> Unit,
    private val onClose: () -> Unit,
    private val onQueueNext: (PlaylistEntry) -> Unit = {},
    private val onQueueAdd: (PlaylistEntry) -> Unit = {}
) : LinearLayout(context) {

    private var rows = listOf<PcRowData>()
    private var lastListing: PcListing? = null
    private var playableQueue = listOf<PlaylistEntry>()
    private val prefs = context.getSharedPreferences("player_ui", Context.MODE_PRIVATE)
    private var trueBlack = prefs.getBoolean("true_black_oled", true)
    private var sortMode = PcSortMode.entries.getOrElse(prefs.getInt("pc_sort", 0)) { PcSortMode.NAME_ASC }
    private var currentPath: String? = null
    private var parentPath: String = ""
    private var pcHost: String = "PC"
    private var lastLoadedBaseUrl: String = ""
    private var disconnected = false
    private val navSeq = AtomicInteger(0)

    private val heading = text(22f).apply {
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        text = "PC Files"
    }
    private val status = text(12f).apply {
        setTextColor(0x99FFFFFF.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }
    private val uploadBtn = iconBtn(R.drawable.ic_upload, "Upload file from phone to PC") {
        val dir = currentPath
        if (dir == null) {
            OledToast.show(context, "Open a PC folder first to upload into it", OledToast.LENGTH_SHORT)
        } else {
            onPickUploadFile()
        }
    }
    private val mkdirBtn = iconBtn(R.drawable.ic_folder_add, "New folder on PC") {
        val dir = currentPath
        if (dir == null) {
            OledToast.show(context, "Open a PC folder first", OledToast.LENGTH_SHORT)
        } else {
            promptNewFolder(dir)
        }
    }
    private val refreshBtn = iconBtn(R.drawable.ic_refresh, "Refresh") { reload() }
    private val switchPcBtn = iconBtn(R.drawable.ic_pc_usb, "Switch PC / Connect Wi-Fi") { onSwitchPc() }
    private val moreBtn = iconBtn(R.drawable.ic_more_vert, "More options") { showHeaderActionsMenu() }
    private val closeBtn = iconBtn(R.drawable.ic_close, "Back to home library") { exitToLibrary() }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val row = convert as? RowView ?: RowView()
            row.bind(rows[position])
            return row
        }
    }

    private val list = ListView(context).apply {
        divider = null
        adapter = this@PcBrowserView.adapter
        setOnItemClickListener { _, _, pos, _ -> rows[pos].onClick() }
        setOnItemLongClickListener { _, _, pos, _ ->
            val action = rows[pos].onLongClick ?: return@setOnItemLongClickListener false
            action()
            true
        }
    }

    private inner class RowView : LinearLayout(context) {
        private val iconWrap = FrameLayout(context).apply {
            background = rounded(Color.BLACK, 14, 0x26FFFFFF)
        }
        private val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        private val title = text(15f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val sub = text(12f).apply { setTextColor(0x99FFFFFF.toInt()) }

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            iconWrap.addView(iconView, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            addView(iconWrap, LayoutParams(dp(46), dp(46)))
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(14), 0, 0, 0)
                addView(title)
                addView(sub, LayoutParams(-1, -2).apply { topMargin = dp(2) })
            }
            addView(col, LayoutParams(0, -2, 1f))
        }

        fun bind(data: PcRowData) {
            iconView.setImageResource(data.iconRes)
            if (data.accent) {
                iconWrap.background = rounded(0x2E9E2BFF, 14, 0x66CE7EFF)
                iconView.setColorFilter(Color.rgb(206, 126, 255))
                title.setTextColor(Color.rgb(225, 175, 255))
            } else {
                iconWrap.background = rounded(if (trueBlack) Color.BLACK else 0x1AFFFFFF, 14, 0x26FFFFFF)
                iconView.setColorFilter(Color.rgb(220, 222, 232))
                title.setTextColor(Color.WHITE)
            }
            title.text = data.title
            sub.text = data.subtitle
        }
    }

    fun applyTheme(isTrueBlack: Boolean) {
        trueBlack = isTrueBlack
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
        adapter.notifyDataSetChanged()
    }

    private fun styleOledDialog(dlg: AlertDialog) {
        dlg.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))
                setStroke(dp(1), 0x44CE7EFF)
                cornerRadius = dp(18).toFloat()
            }
        )
    }

    fun clearSearchFocus() {
        searchBox.clearFocus()
    }

    private fun dismissKeyboard(v: View = searchBox) {
        v.clearFocus()
        val imm = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        try {
            imm?.hideSoftInputFromWindow(v.windowToken, 0)
        } catch (_: Exception) {}
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                windowInsetsController?.hide(android.view.WindowInsets.Type.ime())
            } catch (_: Exception) {}
        }
    }

    private var query = ""
    private val searchBox = android.widget.EditText(context).apply {
        hint = "Search this folder"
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
                dismissKeyboard(this)
                true
            } else false
        }
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                query = s?.toString()?.trim().orEmpty()
                if (currentPath != null) lastListing?.let { renderListing(it) }
            }
        })
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(if (trueBlack) Color.BLACK else Color.rgb(14, 12, 20))

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val back = iconBtn(R.drawable.ic_arrow_back, "Back") { navigateBack() }
            addView(back, LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(0, 0, dp(8), 0)
                addView(heading)
                addView(status, LayoutParams(-1, -2).apply { topMargin = dp(2) })
            }
            addView(titles, LayoutParams(0, -2, 1f))
            addView(uploadBtn, LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) })
            addView(mkdirBtn, LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) })
            addView(refreshBtn, LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) })
            addView(switchPcBtn, LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) })
            addView(moreBtn, LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) })
            addView(closeBtn, LayoutParams(dp(38), dp(38)))
        }
        addView(header, LayoutParams(-1, -2))

        val connBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
            val disconnectBtn = labelPill("Disconnect", 0x269E2BFF, Color.rgb(212, 145, 255)) {
                onDisconnectPc()
            }
            val blockBtn = labelPill("Block PC", 0x24FF5566, Color.rgb(255, 130, 145)) {
                val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Block $pcHost?")
                    .setMessage("Disconnect and block $pcHost on this phone? You can unblock it later in Connect to PC.")
                    .setPositiveButton("Block") { _, _ -> onBlockPc(pcHost) }
                    .setNegativeButton("Cancel", null)
                    .create()
                dlg.show()
                styleOledDialog(dlg)
            }
            addView(disconnectBtn, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(blockBtn, LayoutParams(-2, -2))
        }
        addView(connBar, LayoutParams(-1, -2))
        addView(searchBox, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(list, LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
        syncHeaderButtons(resources.displayMetrics.widthPixels)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw && w > 0) post { syncHeaderButtons(w) }
    }

    private fun syncHeaderButtons(widthPx: Int) {
        val compact = widthPx < dp(540)
        val inlineVis = if (compact) GONE else VISIBLE
        uploadBtn.visibility = inlineVis
        mkdirBtn.visibility = inlineVis
        refreshBtn.visibility = inlineVis
        switchPcBtn.visibility = inlineVis
        moreBtn.visibility = VISIBLE
    }

    private fun showHeaderActionsMenu() {
        val compact = width < dp(540)
        val actions = mutableListOf<String>()
        if (compact) {
            if (currentPath != null) {
                actions += "Upload from phone"
                actions += "New folder on PC"
            }
            actions += "Refresh"
            actions += "Switch PC / Connect"
        }
        actions += "Sort by (${sortMode.label})"
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(heading.text.toString().ifBlank { "PC Options" })
            .setItems(actions.toTypedArray()) { _, idx ->
                when (actions[idx]) {
                    "Upload from phone" -> onPickUploadFile()
                    "New folder on PC" -> currentPath?.let { promptNewFolder(it) }
                    "Refresh" -> reload()
                    "Switch PC / Connect" -> onSwitchPc()
                    else -> showSortDialog()
                }
            }
            .show()
    }

    private fun showSortDialog() {
        val modes = PcSortMode.entries
        val labels = modes.map { m -> if (m == sortMode) "✓  ${m.label}" else m.label }.toTypedArray()
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Sort directory by")
            .setItems(labels) { _, which ->
                sortMode = modes[which]
                prefs.edit().putInt("pc_sort", sortMode.ordinal).apply()
                lastListing?.let { renderListing(it) }
            }
            .show()
    }

    fun isDisconnected(): Boolean = disconnected

    private fun exitToLibrary() {
        dismissKeyboard()
        navSeq.incrementAndGet()
        onClose()
    }

    fun hasActiveStateFor(baseUrl: String, host: String = ""): Boolean {
        if (disconnected || rows.isEmpty()) return false
        if (lastLoadedBaseUrl.equals(baseUrl.trimEnd('/'), ignoreCase = true)) return true
        return host.isNotBlank() && pcHost.isNotBlank() && pcHost.equals(host, ignoreCase = true)
    }

    fun reloadOnReconnect() {
        val dir = currentPath
        if (dir == null) {
            openRoot()
        } else {
            openFolder(dir, exitOnDisconnect = false, fallbackToRootOnNotFound = true)
        }
    }

    fun resetBrowserState() {
        currentPath = null
        parentPath = ""
        lastLoadedBaseUrl = ""
        lastListing = null
        rows = emptyList()
        adapter.notifyDataSetChanged()
    }

    fun setBottomSpace(px: Int) {
        list.clipToPadding = false
        list.setPadding(0, 0, 0, px)
    }

    fun openRoot() {
        dismissKeyboard()
        disconnected = false
        lastListing = null
        currentPath = null
        parentPath = ""
        loadRoots()
    }

    /** Returns true if it handled navigation; exits straight to library if PC Bridge disconnected. */
    fun navigateBack(): Boolean {
        dismissKeyboard()
        val dir = currentPath
        if (dir == null || disconnected) {
            exitToLibrary()
            return true
        }
        if (parentPath.isEmpty()) {
            openRoot()
        } else {
            openFolder(parentPath, exitOnDisconnect = true)
        }
        return true
    }

    fun reload() {
        val dir = currentPath
        if (dir == null) loadRoots() else openFolder(dir)
    }

    fun uploadFileToCurrentFolder(uri: Uri) {
        val dir = currentPath ?: run {
            OledToast.show(context, "Open a PC folder first", OledToast.LENGTH_SHORT)
            return
        }
        runTransferDialog("Uploading to PC", "Starting upload…") { cancel, onProgress ->
            val savedName = client.uploadFromPhone(uri, dir, cancel, onProgress)
            post {
                OledToast.show(context, "Uploaded: $savedName", OledToast.LENGTH_SHORT)
                reload()
            }
        }
    }

    private fun loadRoots() {
        val seq = navSeq.incrementAndGet()
        heading.text = "PC Files"
        status.text = "Connecting to ${client.baseUrl}…"
        uploadBtn.alpha = 0.35f
        mkdirBtn.alpha = 0.35f
        thread {
            try {
                val roots = client.roots()
                post {
                    if (navSeq.get() != seq) return@post
                    disconnected = false
                    lastLoadedBaseUrl = client.baseUrl.trimEnd('/')
                    pcHost = roots.host
                    heading.text = roots.host
                    val connKind = if (client.baseUrl.contains("127.0.0.1")) "USB Cable" else "Wi-Fi / Remote"
                    status.text = "$connKind  •  Tap a drive or folder  •  Long-press for actions"
                    val listRows = mutableListOf<PcRowData>()
                    roots.shortcuts.forEach { s ->
                        listRows += PcRowData(
                            iconRes = R.drawable.ic_star,
                            title = s.name,
                            subtitle = s.path,
                            accent = true,
                            onClick = { openFolder(s.path) }
                        )
                    }
                    roots.drives.forEach { d ->
                        val free = Formatter.formatShortFileSize(context, d.free)
                        val total = Formatter.formatShortFileSize(context, d.total)
                        listRows += PcRowData(
                            iconRes = R.drawable.ic_drive,
                            title = d.name,
                            subtitle = "$free free of $total",
                            onClick = { openFolder(d.path) }
                        )
                    }
                    rows = listRows
                    adapter.notifyDataSetChanged()
                }
            } catch (e: PcBlockedException) {
                post {
                    if (navSeq.get() != seq) return@post
                    disconnected = true
                    OledToast.show(context, e.message ?: "Blocked by PC", OledToast.LENGTH_LONG)
                    onDisconnectPc()
                }
            } catch (e: PcAuthException) {
                post {
                    if (navSeq.get() != seq) return@post
                    disconnected = true
                    status.text = "Pairing code needed…"
                    onAuthRequired()
                }
            } catch (e: Exception) {
                post {
                    if (navSeq.get() != seq) return@post
                    disconnected = true
                    status.text = "Disconnected — tap the PC icon above to switch/scan"
                    rows = emptyList()
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun sortEntries(entries: List<PcEntry>): List<PcEntry> {
        val dirs = entries.filter { it.isDir }
        val files = entries.filter { !it.isDir }
        val sortedDirs = when (sortMode) {
            PcSortMode.NAME_DESC -> dirs.sortedByDescending { it.name.lowercase() }
            PcSortMode.NEWEST -> dirs.sortedByDescending { it.mtime }
            else -> dirs.sortedBy { it.name.lowercase() }
        }
        val sortedFiles = when (sortMode) {
            PcSortMode.NAME_ASC -> files.sortedBy { it.name.lowercase() }
            PcSortMode.NAME_DESC -> files.sortedByDescending { it.name.lowercase() }
            PcSortMode.NEWEST -> files.sortedByDescending { it.mtime }
            PcSortMode.LARGEST -> files.sortedByDescending { it.size }
        }
        return sortedDirs + sortedFiles
    }

    private fun renderListing(listing: PcListing) {
        val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
        val sorted = sortEntries(listing.entries).filter { query.isEmpty() || it.name.contains(query, ignoreCase = true) }
        val playableEntries = sorted.filter { it.isVideo || it.isAudio }
        val queue = playableEntries.map { PlaylistEntry(client.fileStreamUrl(it.path), it.name, it.size) }
        playableQueue = queue
        rows = sorted.map { e ->
            val detail = if (e.isDir) {
                "Folder  •  ${df.format(Date(e.mtime))}"
            } else {
                val sz = Formatter.formatShortFileSize(context, e.size)
                val tag = when {
                    e.isVideo -> "Video  •  "
                    e.isAudio -> "${MediaExtras.audioCodecLabel(e.name, e.mime)} Audio  •  "
                    else -> ""
                }
                "$tag$sz  •  ${df.format(Date(e.mtime))}"
            }
            val playable = e.isVideo || e.isAudio
            val playIdx = if (playable) playableEntries.indexOfFirst { it.path == e.path }.coerceAtLeast(0) else 0
            PcRowData(
                iconRes = when {
                    e.isDir -> R.drawable.ic_folder
                    e.isVideo -> R.drawable.ic_video_file
                    e.isAudio -> R.drawable.ic_headphones
                    else -> R.drawable.ic_file
                },
                title = e.name,
                subtitle = detail,
                accent = playable,
                onClick = {
                    if (e.isDir) openFolder(e.path)
                    else if (playable) onPlayRemote(queue, playIdx)
                    else showEntryMenu(e)
                },
                onLongClick = { showEntryMenu(e) }
            )
        }
        adapter.notifyDataSetChanged()
    }

    private fun openFolder(
        path: String,
        exitOnDisconnect: Boolean = false,
        fallbackToRootOnNotFound: Boolean = false
    ) {
        val seq = navSeq.incrementAndGet()
        status.text = "Loading…"
        uploadBtn.alpha = 1f
        mkdirBtn.alpha = 1f
        thread {
            try {
                val listing = client.list(path)
                post {
                    if (navSeq.get() != seq) return@post
                    disconnected = false
                    lastLoadedBaseUrl = client.baseUrl.trimEnd('/')
                    onBrowsingFolder()
                    if (currentPath != listing.path) {
                        query = ""
                        searchBox.setText("")
                    }
                    currentPath = listing.path
                    parentPath = listing.parent
                    heading.text = listing.path.trimEnd('\\', '/').substringAfterLast('\\')
                        .substringAfterLast('/').ifEmpty { listing.path }
                    status.text = "${listing.path}  •  ${listing.entries.size} items"
                    lastListing = listing
                    renderListing(listing)
                    list.setSelection(0)
                }
            } catch (e: PcBlockedException) {
                post {
                    if (navSeq.get() != seq) return@post
                    disconnected = true
                    OledToast.show(context, e.message ?: "Blocked by PC", OledToast.LENGTH_LONG)
                    onDisconnectPc()
                }
            } catch (e: PcAuthException) {
                post {
                    if (navSeq.get() != seq) return@post
                    disconnected = true
                    status.text = "Pairing code needed…"
                    onAuthRequired()
                }
            } catch (e: Exception) {
                post {
                    if (navSeq.get() != seq) return@post
                    if (fallbackToRootOnNotFound && (e.message?.contains("not found", ignoreCase = true) == true || e.message?.contains("not shared", ignoreCase = true) == true)) {
                        openRoot()
                        return@post
                    }
                    disconnected = true
                    if (exitOnDisconnect) {
                        OledToast.show(context, "PC Bridge disconnected", OledToast.LENGTH_SHORT)
                        exitToLibrary()
                    } else {
                        status.text = "Disconnected (tap close or Back): ${e.message}"
                        OledToast.show(context, "PC Bridge unreachable: ${e.message}", OledToast.LENGTH_SHORT)
                    }
                }
            }
        }
    }

    private fun showEntryMenu(entry: PcEntry) {
        val actions = mutableListOf<String>()
        if (entry.isVideo || entry.isAudio) {
            actions += "Play directly (no copy)"
            actions += "Play next in queue"
            actions += "Add to queue"
        }
        if (!entry.isDir) actions += "Download to phone (Downloads/AnyVideo)"
        actions += "Rename"
        actions += "Delete from PC"

        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(entry.name)
            .setItems(actions.toTypedArray()) { _, idx ->
                val pe = PlaylistEntry(client.fileStreamUrl(entry.path), entry.name, entry.size)
                when (actions[idx]) {
                    "Play directly (no copy)" -> {
                        val q = playableQueue
                        val pos = q.indexOfFirst { it.name == entry.name }.coerceAtLeast(0)
                        val queue = if (q.isNotEmpty()) q else listOf(pe)
                        onPlayRemote(queue, pos)
                    }
                    "Play next in queue" -> onQueueNext(pe)
                    "Add to queue" -> onQueueAdd(pe)
                    "Download to phone (Downloads/AnyVideo)" -> startDownload(entry)
                    "Rename" -> promptRename(entry)
                    "Delete from PC" -> confirmDelete(entry)
                }
            }
            .create()
        dlg.show()
        styleOledDialog(dlg)
    }

    private fun startDownload(entry: PcEntry) {
        runTransferDialog("Downloading to phone", entry.name) { cancel, onProgress ->
            val dest = client.downloadToPhone(entry, cancel, onProgress)
            post {
                OledToast.show(context, "Saved to $dest", OledToast.LENGTH_LONG)
            }
        }
    }

    private fun runTransferDialog(
        title: String,
        subtitle: String,
        work: (cancel: AtomicBoolean, onProgress: (done: Long, total: Long) -> Unit) -> Unit
    ) {
        val cancel = AtomicBoolean(false)
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(22), dp(16), dp(22), dp(8))
        }
        val msg = text(13f).apply { text = subtitle }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
            keepScreenOn = true
        }
        val pct = text(12f).apply { alpha = 0.7f; text = "Preparing…" }
        box.addView(msg)
        box.addView(bar, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        box.addView(pct, LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> cancel.set(true) }
            .create()
        dialog.show()
        styleOledDialog(dialog)

        thread {
            val startMs = System.currentTimeMillis()
            try {
                work(cancel) { done, total ->
                    val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.2)
                    val mbps = (done * 8.0) / (elapsedSec * 1_000_000.0)
                    val speedStr = if (mbps >= 1.0) String.format("%.1f Mbps", mbps) else ""
                    post {
                        if (total > 0) {
                            bar.isIndeterminate = false
                            bar.progress = ((done * 1000L) / total).toInt().coerceIn(0, 1000)
                            val d = Formatter.formatShortFileSize(context, done)
                            val t = Formatter.formatShortFileSize(context, total)
                            val sp = if (speedStr.isNotEmpty()) "  •  $speedStr" else ""
                            pct.text = "$d / $t (${done * 100 / total}%)$sp"
                        } else {
                            bar.isIndeterminate = true
                            pct.text = Formatter.formatShortFileSize(context, done)
                        }
                    }
                }
                post { dialog.dismiss() }
            } catch (_: InterruptedException) {
                post {
                    dialog.dismiss()
                    OledToast.show(context, "Cancelled", OledToast.LENGTH_SHORT)
                }
            } catch (e: PcAuthException) {
                post {
                    dialog.dismiss()
                    onAuthRequired()
                }
            } catch (e: Exception) {
                post {
                    dialog.dismiss()
                    OledToast.show(context, "Transfer failed: ${e.message}", OledToast.LENGTH_LONG)
                }
            }
        }
    }

    private fun promptNewFolder(parentDir: String) {
        val input = EditText(context).apply {
            hint = "Folder name"
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
        }
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("New folder on PC")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                dismissKeyboard(input)
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                thread {
                    try {
                        client.mkdir(parentDir, name)
                        post { reload() }
                    } catch (e: Exception) {
                        post { OledToast.show(context, "Error: ${e.message}", OledToast.LENGTH_LONG) }
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> dismissKeyboard(input) }
            .setOnDismissListener { dismissKeyboard(input) }
            .create()
        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE || isEnter) {
                dismissKeyboard(input)
                dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
                true
            } else false
        }
        dlg.show()
        styleOledDialog(dlg)
    }

    private fun promptRename(entry: PcEntry) {
        val input = EditText(context).apply {
            setText(entry.name)
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setTextColor(Color.WHITE)
        }
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Rename")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                dismissKeyboard(input)
                val newName = input.text.toString().trim()
                if (newName.isEmpty() || newName == entry.name) return@setPositiveButton
                thread {
                    try {
                        client.rename(entry.path, newName)
                        post { reload() }
                    } catch (e: Exception) {
                        post { OledToast.show(context, "Error: ${e.message}", OledToast.LENGTH_LONG) }
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> dismissKeyboard(input) }
            .setOnDismissListener { dismissKeyboard(input) }
            .create()
        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE || isEnter) {
                dismissKeyboard(input)
                dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
                true
            } else false
        }
        dlg.show()
        styleOledDialog(dlg)
    }

    private fun confirmDelete(entry: PcEntry) {
        val kind = if (entry.isDir) "folder and all its contents" else "file"
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Delete from PC?")
            .setMessage("Permanently delete this $kind from $pcHost?\n\n${entry.name}")
            .setPositiveButton("Delete") { _, _ ->
                thread {
                    try {
                        client.delete(entry.path)
                        post {
                            OledToast.show(context, "Deleted", OledToast.LENGTH_SHORT)
                            reload()
                        }
                    } catch (e: Exception) {
                        post { OledToast.show(context, "Error: ${e.message}", OledToast.LENGTH_LONG) }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        dlg.show()
        styleOledDialog(dlg)
    }

    fun currentFolderSubtitlesFor(videoName: String): List<Pair<String, Uri>> {
        val entries = lastListing?.entries ?: return emptyList()
        val stem = videoName.substringBeforeLast('.').lowercase()
        if (stem.isBlank()) return emptyList()
        val matches = entries.filter { e ->
            if (e.isDir || !MediaExtras.isSubtitleFile(e.name)) return@filter false
            val subStem = e.name.substringBeforeLast('.').lowercase()
            subStem == stem || subStem.startsWith("$stem.") || subStem.startsWith("${stem}_") || subStem.startsWith("${stem}-")
        }.sortedBy { if (it.name.substringBeforeLast('.').equals(stem, true)) 0 else 1 }
        return matches.mapNotNull { e ->
            val u = runCatching { client.fileStreamUrl(e.path) }.getOrNull() ?: return@mapNotNull null
            e.name to u
        }
    }

    fun currentFolderLrcFor(audioName: String): Uri? {
        val entries = lastListing?.entries ?: return null
        val stem = audioName.substringBeforeLast('.').lowercase()
        if (stem.isBlank()) return null
        val match = entries.firstOrNull { e ->
            !e.isDir && e.name.equals("$stem.lrc", ignoreCase = true)
        } ?: entries.firstOrNull { e ->
            !e.isDir && e.name.lowercase().endsWith(".lrc") && e.name.lowercase().startsWith("$stem.")
        } ?: return null
        return runCatching { client.fileStreamUrl(match.path) }.getOrNull()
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

    private fun iconBtn(res: Int, desc: String, action: () -> Unit) = ImageButton(context).apply {
        setImageResource(res)
        contentDescription = desc
        background = rounded(0x22FFFFFF, 20)
        setPadding(dp(9), dp(9), dp(9), dp(9))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { action() }
    }

    private fun labelPill(label: String, bgColor: Int, fgColor: Int, action: () -> Unit) =
        text(12.5f).apply {
            text = label
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fgColor)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(bgColor, 16)
            setOnClickListener { action() }
        }
}
