package com.clipdownloader.android

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** yt-dlp, ffmpeg, settings and saving: everything the screen and the jobs share. */
object Engine {
    lateinit var app: Context
        private set
    lateinit var work: File
        private set
    @Volatile var version = ""
        private set
    private val counter = AtomicLong()

    /** Once per process. Moves old work leftovers aside off the UI thread and unpacks Python/ffmpeg in the background. */
    fun setup(context: Context, onVersion: () -> Unit) {
        if (::app.isInitialized) return
        app = context.applicationContext
        // Kick off SharedPreferences async load immediately before views query settings.
        prefs
        work = File(app.filesDir, "work")
        val stale = if (work.exists()) File(app.filesDir, "work-old-${System.nanoTime()}").takeIf { work.renameTo(it) } else null
        work.mkdirs()
        thread {
            stale?.deleteRecursively()
            app.filesDir.listFiles()?.filter { it.name.startsWith("work-old-") }?.forEach { it.deleteRecursively() }
            runCatching { ready() }
            version = YoutubeDL.version(app) ?: runCatching {
                YoutubeDL.execute(YoutubeDLRequest(emptyList()).addOption("--version")).out.trim()
            }.getOrDefault("")
            onVersion()
            // Defer encoder probing and update checks so cold start and immediate link shares have zero contention.
            Thread.sleep(3_000)
            if (Downloads.job == null && Downloads.prefetch == null && !prefs.contains("encoder")) {
                runCatching { encoder() }
            }
            if (Downloads.job == null && System.currentTimeMillis() - prefs.getLong("lastUpdateCheck", 0) > 12 * 3600_000L && update()) {
                onVersion()
            }
        }
    }

    /** Blocks until yt-dlp and ffmpeg are unpacked. */
    @Synchronized
    fun ready() {
        YoutubeDL.init(app)
        FFmpeg.init(app)
    }

    val appVersion: String by lazy { app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty() }

    fun stamp() = "${System.nanoTime()}-${counter.incrementAndGet()}"

    // ---- Settings
    val prefs by lazy { app.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var format: Int
        get() = prefs.getInt("format", 0).takeIf { it in 0..3 } ?: 0
        set(v) = prefs.edit().putInt("format", v).apply()
    var quality: Int
        get() = prefs.getInt("quality", 0).takeIf { it in 0..4 } ?: 0
        set(v) = prefs.edit().putInt("quality", v).apply()
    /** A folder picked with the system folder picker, or null for Download/Clip Downloader. */
    var folder: String?
        get() = prefs.getString("folder", null)
        set(v) = prefs.edit().putString("folder", v).apply()

    // ---- yt-dlp
    fun request(url: String?, skipHls: Boolean): YoutubeDLRequest =
        YoutubeDLRequest(listOfNotNull(url))
            .addOption("--ignore-config")
            // Keeps YouTube's player code between runs, which saves a couple of seconds per video.
            .addOption("--cache-dir", File(app.cacheDir, "yt-dlp").path)
            .apply { if (skipHls) addOption("--extractor-args", "youtube:skip=hls") } // HLS is only needed for live streams

    /** Installs the newest yt-dlp release if there is one. Sites change often, and a newer yt-dlp usually fixes them. */
    fun update(): Boolean {
        prefs.edit().putLong("lastUpdateCheck", System.currentTimeMillis()).apply()
        val updated = runCatching { ready(); YoutubeDL.updateYoutubeDL(app) == YoutubeDL.UpdateStatus.DONE }
            .onFailure { android.util.Log.w("ClipDownloader", "yt-dlp update failed", it) }.getOrDefault(false)
        if (updated) version = YoutubeDL.version(app) ?: version
        return updated
    }

    // ---- ffmpeg / ffprobe, run the same way the library runs them for yt-dlp
    fun tool(name: String, args: List<String>): ProcessBuilder {
        val packages = File(app.noBackupFilesDir, "youtubedl-android/packages")
        return ProcessBuilder(listOf(File(app.applicationInfo.nativeLibraryDir, "lib$name.so").path) + args)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = "$packages/ffmpeg/usr/lib:$packages/python/usr/lib"
                environment()["TMPDIR"] = app.cacheDir.path
            }
    }

    const val SOFTWARE = "libx264"
    const val HARDWARE = "h264_mediacodec"

    /** The phone's hardware H.264 encoder if it works through ffmpeg, else x264. Tested once, then remembered. */
    fun encoder(): String = prefs.getString("encoder", null) ?: run {
        val test = listOf("-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "color=black:s=640x360:d=0.05", "-frames:v", "1") +
            encoderArgs(HARDWARE, 360) + listOf("-f", "null", "-")
        val works = runCatching {
            val p = tool("ffmpeg", test).start()
            p.inputStream.readBytes()
            p.waitFor() == 0
        }.getOrDefault(false)
        (if (works) HARDWARE else SOFTWARE).also { prefs.edit().putString("encoder", it).apply() }
    }

    fun forgetEncoder() = prefs.edit().remove("encoder").apply()

    fun encoderArgs(enc: String, height: Int): List<String> = if (enc == HARDWARE) {
        val rate = when { height >= 2160 -> "40M"; height >= 1440 -> "20M"; height >= 1080 -> "10M"; height >= 720 -> "6M"; else -> "3M" }
        listOf("-c:v", HARDWARE, "-ndk_codec", "1", "-b:v", rate, "-pix_fmt", "yuv420p")
    } else {
        listOf("-c:v", SOFTWARE, "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p")
    }

    // ---- Saving
    fun folderLabel(folder: String?): String = if (folder == null) "Download/Clip Downloader" else
        runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(folder)) }.getOrDefault("")
            .let { id -> if (id.startsWith("primary:")) id.removePrefix("primary:").ifEmpty { "Phone storage" } else id.replace(':', '/') }

    fun mime(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase()) ?: "application/octet-stream"

    /** Copies a finished file to the save folder; [rel] may start with a playlist subfolder. Returns its content uri. */
    fun save(src: File, rel: String, folder: String?): Uri {
        val cr = app.contentResolver
        val sub = rel.substringBeforeLast('/', "")
        val name = rel.substringAfterLast('/')
        val uri: Uri
        if (folder == null) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Clip Downloader" + if (sub.isEmpty()) "" else "/$sub")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Can't save to Downloads.")
        } else {
            val tree = Uri.parse(folder)
            var dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            if (sub.isNotEmpty()) dir = childDir(tree, dir, sub)
            uri = DocumentsContract.createDocument(cr, dir, mime(name), name) ?: throw IOException("Can't write to the save folder.")
        }
        try {
            cr.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 20) } }
        } catch (e: Exception) {
            runCatching { if (folder == null) cr.delete(uri, null, null) else DocumentsContract.deleteDocument(cr, uri) }
            throw e
        }
        if (folder == null) cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    private fun childDir(tree: Uri, dir: Uri, name: String): Uri {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(dir))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        app.contentResolver.query(children, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name && c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                }
            }
        }
        return DocumentsContract.createDocument(app.contentResolver, dir, DocumentsContract.Document.MIME_TYPE_DIR, name)
            ?: throw IOException("Can't write to the save folder.")
    }
}
