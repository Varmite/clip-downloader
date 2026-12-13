package com.clipdownloader.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity(), Downloads.Ui {
    private val url by lazy { findViewById<EditText>(R.id.url) }
    private val paste by lazy { findViewById<Button>(R.id.paste) }
    private val badge by lazy { findViewById<TextView>(R.id.badge) }
    private val sites by lazy { listOf(R.id.siteYouTube, R.id.siteTikTok, R.id.siteInstagram).map { findViewById<TextView>(it) } }
    private val thumb by lazy { findViewById<ImageView>(R.id.thumb) }
    private val duration by lazy { findViewById<TextView>(R.id.duration) }
    private val title by lazy { findViewById<TextView>(R.id.title) }
    private val meta by lazy { findViewById<TextView>(R.id.meta) }
    private val preview by lazy { findViewById<View>(R.id.preview) }
    private val format by lazy { findViewById<LinearLayout>(R.id.format) }
    private val formatHint by lazy { findViewById<TextView>(R.id.formatHint) }
    private val quality by lazy { findViewById<Spinner>(R.id.quality) }
    private val folder by lazy { findViewById<TextView>(R.id.folder) }
    private val browse by lazy { findViewById<Button>(R.id.browse) }
    private val bar by lazy { findViewById<ProgressBar>(R.id.bar) }
    private val status by lazy { findViewById<TextView>(R.id.status) }
    private val logLink by lazy { findViewById<TextView>(R.id.logLink) }
    private val engine by lazy { findViewById<TextView>(R.id.engine) }
    private val open by lazy { findViewById<Button>(R.id.open) }
    private val download by lazy { findViewById<Button>(R.id.download) }

    private var current: String? = null
    private var collection = false
    private var thumbUrl: String? = null
    private var lastLength = 0
    private var debouncePending = false
    private val debounce = Runnable { debouncePending = false; onUrlChanged() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Engine.setup(this) { Downloads.main.post { Downloads.ui?.render() } }

        quality.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Best H.264 (up to 1080p)", "Max – up to 4K (slower)", "720p", "480p", "360p"),
        )
        quality.setSelection(Engine.quality)
        quality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { Engine.quality = pos }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        for (i in 0 until format.childCount) format.getChildAt(i).setOnClickListener {
            if (Downloads.job == null) setFormat(i).also { Engine.format = i }
        }
        setFormat(Engine.format)
        folder.text = Engine.folderLabel(Engine.folder)

        url.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                val pasted = kotlin.math.abs(s.length - lastLength) > 5
                lastLength = s.length
                url.removeCallbacks(debounce)
                debouncePending = !pasted
                if (pasted) onUrlChanged() else url.postDelayed(debounce, 400)
            }
        })
        url.setOnEditorActionListener { _, action, _ -> (action == EditorInfo.IME_ACTION_GO).also { if (it) download.performClick() } }
        paste.setOnClickListener { clipText()?.let(::setUrl) ?: url.requestFocus() }
        browse.setOnClickListener { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER) }
        open.setOnClickListener { openFolder() }
        logLink.setOnClickListener { showLog() }
        download.setOnClickListener { if (Downloads.job != null) Downloads.cancel() else startDownload() }

        lastLength = url.length()
        onUrlChanged(redraw = true)
        if (savedInstanceState == null) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onStart() {
        super.onStart()
        Downloads.ui = this
        render()
    }

    override fun onStop() {
        super.onStop()
        if (Downloads.ui === this) Downloads.ui = null
    }

    // Picks up a supported link from the clipboard when the app comes to the front.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || Downloads.job != null) return
        val text = clipText()?.trim() ?: return
        if (text.isEmpty() || text == Downloads.lastClipboard || text.length > 500 || text == url.text.toString().trim()) return
        Downloads.lastClipboard = text
        if (Links.analyze(text)?.site != null) setUrl(text)
    }

    /** "Share" from another app: the text often has words around the link, so take the link out of it. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || Downloads.job != null) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        setUrl(Regex("https?://\\S+").find(text)?.value ?: text)
    }

    private fun clipText(): String? =
        getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()

    // ---- Link handling
    private fun setUrl(text: String) {
        url.setText(text.trim())
        url.setSelection(url.length())
        lastLength = url.length()
        url.removeCallbacks(debounce)
        debouncePending = false
        onUrlChanged()
        download.requestFocus()
    }

    private fun onUrlChanged(redraw: Boolean = false) {
        val a = Links.analyze(url.text.toString())
        if (Downloads.inspect(a) && !redraw) return
        current = a?.url
        collection = a?.collection == true
        val site = a?.site
        setSite(site)
        setThumb(a?.videoId?.let { "https://i.ytimg.com/vi/$it/mqdefault.jpg" })
        setDuration(null)
        when {
            a == null -> showInfo(EMPTY_TITLE, EMPTY_META)
            collection -> showInfo(
                "${if (site == Links.TIKTOK) "TikTok profile" else "Playlist or channel"} link",
                "Every video in it will be downloaded into a subfolder.",
            )
            else -> Downloads.info?.let(::onPrefetch) ?: showInfo(
                "Loading ${site ?: "video"} info…",
                if (site == null) "This site isn't officially supported, but it may still work." else "",
                loading = true,
            )
        }
    }

    override fun onPrefetch(info: Info) {
        if (info.url != current) return
        if (info.title != null) {
            showInfo(info.title!!, info.channel ?: " ")
            if (info.isLive) setDuration("LIVE", live = true) else if (info.duration > 0) setDuration(formatTime(info.duration))
            if (thumbUrl == null && info.thumbnail != null) setThumb(info.thumbnail)
        } else {
            showInfo("Couldn't load video info", info.friendlyError ?: "Something went wrong.", error = true)
        }
    }

    private fun showInfo(t: String, m: String, error: Boolean = false, loading: Boolean = false) {
        title.text = t
        meta.text = m
        meta.setTextColor(getColor(if (error) R.color.error else R.color.muted))
        preview.alpha = if (loading) 0.7f else 1f
    }

    private fun setThumb(src: String?) {
        if (src == thumbUrl && (src == null || thumb.visibility == View.VISIBLE)) return
        thumbUrl = src
        if (src == null) {
            thumb.visibility = View.GONE
            thumb.setImageDrawable(null)
            return
        }
        thumbs.get(src)?.let {
            thumb.setImageBitmap(it)
            thumb.visibility = View.VISIBLE
            return
        }
        thumb.visibility = View.GONE
        thumb.setImageDrawable(null)
        thread {
            val bmp = loadBitmap(src)?.also { thumbs.put(src, it) }
            runOnUiThread {
                if (thumbUrl != src) return@runOnUiThread
                if (bmp == null) thumbUrl = null
                else { thumb.setImageBitmap(bmp); thumb.visibility = View.VISIBLE }
            }
        }
    }

    private fun setDuration(text: String?, live: Boolean = false) {
        duration.visibility = if (text == null) View.GONE else View.VISIBLE
        duration.text = text
        duration.setBackgroundColor(if (live) getColor(R.color.yt) else 0xb3000000.toInt())
    }

    private fun setSite(site: String?) {
        badge.visibility = if (site == null) View.GONE else View.VISIBLE
        badge.text = site
        val color = siteColor(site)
        (badge.background.mutate() as GradientDrawable).setColor(color)
        badge.setTextColor(if (site == Links.TIKTOK) getColor(R.color.bg) else 0xffffffff.toInt())
        sites.forEach {
            val on = it.text == site
            it.setTextColor(if (on) siteColor(site) else getColor(R.color.muted))
            (it.background.mutate() as GradientDrawable).setStroke(dp(1), if (on) siteColor(site) else getColor(R.color.border))
        }
    }

    private fun siteColor(site: String?) = getColor(
        when (site) { Links.YOUTUBE -> R.color.yt; Links.TIKTOK -> R.color.tt; Links.INSTAGRAM -> R.color.ig; else -> R.color.accent },
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---- Options
    private fun setFormat(v: Int) {
        for (i in 0 until format.childCount) format.getChildAt(i).isSelected = i == v
        formatHint.text = FORMAT_HINTS[v]
        quality.isEnabled = Downloads.job == null && v < MP3
    }

    private val formatValue get() = (0 until format.childCount).first { format.getChildAt(it).isSelected }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val tree = data?.data
        if (requestCode != PICK_FOLDER || resultCode != RESULT_OK || tree == null) return
        contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        Engine.folder = tree.toString()
        folder.text = Engine.folderLabel(Engine.folder)
    }

    private fun openFolder() {
        val f = Downloads.lastFile
        val folderUri = Engine.folder?.let { Uri.parse(it) }
        val intents = listOfNotNull(
            f?.let { Intent(Intent.ACTION_VIEW).setDataAndType(it, Engine.mime(Downloads.lastName)) },
            folderUri?.let {
                Intent(Intent.ACTION_VIEW).setDataAndType(
                    DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it)), DocumentsContract.Document.MIME_TYPE_DIR,
                )
            },
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS),
        )
        for (i in intents) {
            try {
                return startActivity(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: Exception) {
            }
        }
        setStatus("No app can open the folder.", "error")
    }

    private fun showLog() {
        val log = Downloads.log ?: return
        AlertDialog.Builder(this)
            .setTitle("Log")
            .setMessage(log)
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Clip Downloader log", log))
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---- Download
    private fun startDownload() {
        if (debouncePending || (url.text.isNotBlank() && current == null)) {
            url.removeCallbacks(debounce)
            debouncePending = false
            onUrlChanged()
        }
        val u = current ?: run {
            setStatus("Paste a YouTube, TikTok or Instagram link first.", "error")
            url.requestFocus()
            return
        }
        if (!collection) return go(u)
        AlertDialog.Builder(this)
            .setMessage("This is a playlist, channel or profile link. Download every video in it?")
            .setPositiveButton("Download") { _, _ -> go(u) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun go(u: String) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        Downloads.start(this, Options(u, Engine.folder, formatValue, quality.selectedItemPosition))?.let { return setStatus(it, "error") }
        render()
    }

    override fun render() {
        val busy = Downloads.job != null
        url.isEnabled = !busy
        paste.isEnabled = !busy
        browse.isEnabled = !busy
        for (i in 0 until format.childCount) format.getChildAt(i).isEnabled = !busy
        quality.isEnabled = !busy && formatValue < MP3
        download.text = if (busy) "Cancel" else "Download"
        download.isEnabled = Downloads.status != "Canceling…" || !busy
        open.text = if (Downloads.lastFile != null) "Open file" else "Open folder"
        setStatus(Downloads.status, Downloads.statusKind)
        logLink.visibility = if (!busy && Downloads.log != null) View.VISIBLE else View.GONE
        val pm = Downloads.permille
        bar.isIndeterminate = pm < 0
        if (pm >= 0) bar.progress = pm.coerceIn(0, 1000)
        bar.progressTintList = ColorStateList.valueOf(getColor(if (Downloads.statusKind == "success") R.color.success else R.color.accent))
        engine.text = if (Engine.version.isEmpty()) "" else "yt-dlp ${Engine.version}"
    }

    private fun setStatus(text: String, kind: String) {
        status.text = text
        status.setTextColor(getColor(when (kind) { "success" -> R.color.success; "error" -> R.color.error; else -> R.color.muted }))
    }

    companion object {
        private const val PICK_FOLDER = 2
        private const val EMPTY_TITLE = "Paste a link to get started"
        private const val EMPTY_META = "Video details show up here automatically."
        private val FORMAT_HINTS = listOf(
            "H.264 video that plays everywhere.",
            "H.264 video, keeps original audio.",
            "Audio only, best quality MP3.",
            "Audio only, original quality, fastest.",
        )
        private val thumbs = LruCache<String, Bitmap>(8)

        /** Downloads a thumbnail, scaled down so a large one doesn't waste memory. */
        private fun loadBitmap(src: String): Bitmap? = runCatching {
            val c = URL(src).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            val bytes = c.inputStream.use { it.readBytes() }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var sample = 1
            while (o.outWidth / (sample * 2) >= 400) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }
}
