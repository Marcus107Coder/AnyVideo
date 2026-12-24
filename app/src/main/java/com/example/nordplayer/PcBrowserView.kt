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
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private class PcRowData(
    val icon: String,
    val title: String,
    val subtitle: String,
    val accent: Boolean = false,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null
)

/** Full two-way PC File Browser backed by [PcBridgeClient] over reverse USB or LAN. */
@SuppressLint("ViewConstructor")
class PcBrowserView(
    context: Context,
    private val client: PcBridgeClient,
    private val onPlayRemote: (uri: Uri, name: String, sizeBytes: Long) -> Unit,
    private val onPickUploadFile: () -> Unit,
    private val onSwitchPc: () -> Unit,
    private val onDisconnectPc: () -> Unit,
    private val onBlockPc: (host: String) -> Unit,
    private val onAuthRequired: () -> Unit,
    private val onBrowsingFolder: () -> Unit,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private var rows = listOf<PcRowData>()
    private var currentPath: String? = null
    private var parentPath: String = ""
    private var pcHost: String = "PC"
    private var lastLoadedBaseUrl: String = ""

    private val heading = text(22f).apply {
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        text = "PC Files"
    }
    private val status = text(12f).apply { alpha = 0.65f }
    private val uploadBtn = iconBtn(R.drawable.ic_upload, "Upload file from phone to PC") {
        val dir = currentPath
        if (dir == null) {
            Toast.makeText(context, "Open a PC folder first to upload into it", Toast.LENGTH_SHORT).show()
        } else {
            onPickUploadFile()
        }
    }
    private val mkdirBtn = iconBtn(R.drawable.ic_folder_add, "New folder on PC") {
        val dir = currentPath
        if (dir == null) {
            Toast.makeText(context, "Open a PC folder first", Toast.LENGTH_SHORT).show()
        } else {
            promptNewFolder(dir)
        }
    }
    private val refreshBtn = iconBtn(R.drawable.ic_refresh, "Refresh") { reload() }
    private val switchPcBtn = iconBtn(R.drawable.ic_pc_usb, "Switch PC / Connect Wi-Fi") { onSwitchPc() }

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
        private val badge = text(20f).apply {
            gravity = Gravity.CENTER
            background = rounded(0x22FFFFFF, 10)
        }
        private val title = text(15f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val sub = text(12f).apply { alpha = 0.6f }

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            addView(badge, LayoutParams(dp(48), dp(48)))
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(14), 0, 0, 0)
                addView(title)
                addView(sub)
            }
            addView(col, LayoutParams(0, -2, 1f))
        }

        fun bind(data: PcRowData) {
            badge.text = data.icon
            badge.setBackgroundColor(Color.TRANSPARENT)
            badge.background = rounded(if (data.accent) 0x33FFB300 else 0x22FFFFFF, 10)
            title.text = data.title
            title.setTextColor(if (data.accent) Color.rgb(255, 208, 96) else Color.WHITE)
            sub.text = data.subtitle
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(14, 12, 20))

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val back = text(16f).apply {
                text = "←"
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = rounded(0x33FFFFFF, 24)
                setOnClickListener { navigateBack() }
            }
            addView(back, LayoutParams(-2, -2).apply { marginEnd = dp(10) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(heading)
                addView(status)
            }
            addView(titles, LayoutParams(0, -2, 1f))
            addView(uploadBtn, LayoutParams(dp(40), dp(40)))
            addView(mkdirBtn, LayoutParams(dp(40), dp(40)))
            addView(refreshBtn, LayoutParams(dp(40), dp(40)))
            addView(switchPcBtn, LayoutParams(dp(40), dp(40)))
        }
        addView(header, LayoutParams(-1, -2))

        val connBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
            val disconnectBtn = labelPill("Disconnect", 0x26FFB300, Color.rgb(255, 195, 70)) {
                onDisconnectPc()
            }
            val blockBtn = labelPill("Block PC", 0x24FF5566, Color.rgb(255, 130, 145)) {
                AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Block $pcHost?")
                    .setMessage("Disconnect and block $pcHost on this phone? You can unblock it later in Connect to PC.")
                    .setPositiveButton("Block") { _, _ -> onBlockPc(pcHost) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            addView(disconnectBtn, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(blockBtn, LayoutParams(-2, -2))
        }
        addView(connBar, LayoutParams(-1, -2))
        addView(list, LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
    }

    fun hasActiveStateFor(baseUrl: String): Boolean =
        lastLoadedBaseUrl.equals(baseUrl.trimEnd('/'), ignoreCase = true) && rows.isNotEmpty()

    fun resetBrowserState() {
        currentPath = null
        parentPath = ""
        lastLoadedBaseUrl = ""
        rows = emptyList()
        adapter.notifyDataSetChanged()
    }

    fun setBottomSpace(px: Int) {
        list.clipToPadding = false
        list.setPadding(0, 0, 0, px)
    }

    fun openRoot() {
        currentPath = null
        parentPath = ""
        loadRoots()
    }

    /** Returns true if it navigated up inside the PC browser; false if caller should close it. */
    fun navigateBack(): Boolean {
        val dir = currentPath
        if (dir == null) {
            onClose()
            return true
        }
        if (parentPath.isEmpty()) {
            openRoot()
        } else {
            openFolder(parentPath)
        }
        return true
    }

    fun reload() {
        val dir = currentPath
        if (dir == null) loadRoots() else openFolder(dir)
    }

    fun uploadFileToCurrentFolder(uri: Uri) {
        val dir = currentPath ?: run {
            Toast.makeText(context, "Open a PC folder first", Toast.LENGTH_SHORT).show()
            return
        }
        runTransferDialog("Uploading to PC", "Starting upload…") { cancel, onProgress ->
            val savedName = client.uploadFromPhone(uri, dir, cancel, onProgress)
            post {
                Toast.makeText(context, "Uploaded: $savedName", Toast.LENGTH_SHORT).show()
                reload()
            }
        }
    }

    private fun loadRoots() {
        heading.text = "PC Files"
        status.text = "Connecting to PC…"
        uploadBtn.alpha = 0.35f
        mkdirBtn.alpha = 0.35f
        thread {
            try {
                val roots = client.roots()
                post {
                    lastLoadedBaseUrl = client.baseUrl.trimEnd('/')
                    pcHost = roots.host
                    heading.text = roots.host
                    val connKind = if (client.baseUrl.contains("127.0.0.1")) "USB Cable" else "Wi-Fi / Remote"
                    status.text = "$connKind  •  Tap a drive or folder  •  Long-press for actions"
                    val listRows = mutableListOf<PcRowData>()
                    roots.shortcuts.forEach { s ->
                        listRows += PcRowData(
                            icon = "★",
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
                            icon = "💾",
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
                    Toast.makeText(context, e.message ?: "Blocked by PC", Toast.LENGTH_LONG).show()
                    onDisconnectPc()
                }
            } catch (e: PcAuthException) {
                post {
                    status.text = "Pairing code needed…"
                    onAuthRequired()
                }
            } catch (e: Exception) {
                post {
                    status.text = "Disconnected — tap the PC icon above to switch/scan"
                    rows = emptyList()
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun openFolder(path: String) {
        status.text = "Loading…"
        uploadBtn.alpha = 1f
        mkdirBtn.alpha = 1f
        thread {
            try {
                val listing = client.list(path)
                val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
                post {
                    lastLoadedBaseUrl = client.baseUrl.trimEnd('/')
                    onBrowsingFolder()
                    currentPath = listing.path
                    parentPath = listing.parent
                    heading.text = listing.path.trimEnd('\\', '/').substringAfterLast('\\')
                        .substringAfterLast('/').ifEmpty { listing.path }
                    status.text = "${listing.path}  •  ${listing.entries.size} items"
                    rows = listing.entries.map { e ->
                        val detail = if (e.isDir) {
                            "Folder  •  ${df.format(Date(e.mtime))}"
                        } else {
                            val sz = Formatter.formatShortFileSize(context, e.size)
                            val tag = when {
                                e.isVideo -> "Video  •  "
                                e.isAudio -> "Audio  •  "
                                else -> ""
                            }
                            "$tag$sz  •  ${df.format(Date(e.mtime))}"
                        }
                        val playable = e.isVideo || e.isAudio
                        PcRowData(
                            icon = when {
                                e.isDir -> "📁"
                                e.isVideo -> "▶"
                                e.isAudio -> "♫"
                                else -> "📄"
                            },
                            title = e.name,
                            subtitle = detail,
                            accent = playable,
                            onClick = {
                                if (e.isDir) openFolder(e.path)
                                else if (playable) onPlayRemote(client.fileStreamUrl(e.path), e.name, e.size)
                                else showEntryMenu(e)
                            },
                            onLongClick = { showEntryMenu(e) }
                        )
                    }
                    adapter.notifyDataSetChanged()
                    list.setSelection(0)
                }
            } catch (e: PcBlockedException) {
                post {
                    Toast.makeText(context, e.message ?: "Blocked by PC", Toast.LENGTH_LONG).show()
                    onDisconnectPc()
                }
            } catch (e: PcAuthException) {
                post {
                    status.text = "Pairing code needed…"
                    onAuthRequired()
                }
            } catch (e: Exception) {
                post {
                    status.text = "Error: ${e.message}"
                    Toast.makeText(context, "Couldn't open folder: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showEntryMenu(entry: PcEntry) {
        val actions = mutableListOf<String>()
        if (entry.isVideo || entry.isAudio) actions += "Play directly (no copy)"
        if (!entry.isDir) actions += "Download to phone (Downloads/AnyVideo)"
        actions += "Rename"
        actions += "Delete from PC"

        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(entry.name)
            .setItems(actions.toTypedArray()) { _, idx ->
                when (actions[idx]) {
                    "Play directly (no copy)" ->
                        onPlayRemote(client.fileStreamUrl(entry.path), entry.name, entry.size)
                    "Download to phone (Downloads/AnyVideo)" -> startDownload(entry)
                    "Rename" -> promptRename(entry)
                    "Delete from PC" -> confirmDelete(entry)
                }
            }
            .show()
    }

    private fun startDownload(entry: PcEntry) {
        runTransferDialog("Downloading to phone", entry.name) { cancel, onProgress ->
            val dest = client.downloadToPhone(entry, cancel, onProgress)
            post {
                Toast.makeText(context, "Saved to $dest", Toast.LENGTH_LONG).show()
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
            .show()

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
                    Toast.makeText(context, "Cancelled", Toast.LENGTH_SHORT).show()
                }
            } catch (e: PcAuthException) {
                post {
                    dialog.dismiss()
                    onAuthRequired()
                }
            } catch (e: Exception) {
                post {
                    dialog.dismiss()
                    Toast.makeText(context, "Transfer failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun promptNewFolder(parentDir: String) {
        val input = EditText(context).apply {
            hint = "Folder name"
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
        }
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("New folder on PC")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                thread {
                    try {
                        client.mkdir(parentDir, name)
                        post { reload() }
                    } catch (e: Exception) {
                        post { Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptRename(entry: PcEntry) {
        val input = EditText(context).apply {
            setText(entry.name)
            setTextColor(Color.WHITE)
        }
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Rename")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isEmpty() || newName == entry.name) return@setPositiveButton
                thread {
                    try {
                        client.rename(entry.path, newName)
                        post { reload() }
                    } catch (e: Exception) {
                        post { Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(entry: PcEntry) {
        val kind = if (entry.isDir) "folder and all its contents" else "file"
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Delete from PC?")
            .setMessage("Permanently delete this $kind from $pcHost?\n\n${entry.name}")
            .setPositiveButton("Delete") { _, _ ->
                thread {
                    try {
                        client.delete(entry.path)
                        post {
                            Toast.makeText(context, "Deleted", Toast.LENGTH_SHORT).show()
                            reload()
                        }
                    } catch (e: Exception) {
                        post { Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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

    private fun iconBtn(res: Int, desc: String, action: () -> Unit) = ImageButton(context).apply {
        setImageResource(res)
        contentDescription = desc
        val ripple = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
        setBackgroundResource(ripple.resourceId)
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
