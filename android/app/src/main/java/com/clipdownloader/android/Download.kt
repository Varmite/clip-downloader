package com.clipdownloader.android

import android.net.Uri
import android.os.SystemClock
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.roundToLong

const val MP4 = 0
const val MKV = 1
const val MP3 = 2
const val M4A = 3
const val Q_MAX = 1
const val Q_720 = 2
const val Q_480 = 3
const val Q_360 = 4

fun formatTime(seconds: Double): String {
    val t = seconds.roundToLong().coerceAtLeast(0)
    val (h, m, s) = Triple(t / 3600, t / 60 % 60, t % 60)
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** The last "ERROR:" line of yt-dlp's output, or its last line. */
private fun lastError(text: String?): String {
    val lines = text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
    return lines.lastOrNull { it.startsWith("ERROR:") } ?: lines.lastOrNull().orEmpty()
}

private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }

class Info(val url: String) {
    var title: String? = null
    var channel: String? = null
    var thumbnail: String? = null
    var duration = 0.0
    var isLive = false
    var error: String? = null
    var friendlyError: String? = null
    var json: File? = null
    /** Tallest SDR video stream up to 4K, and tallest native H.264 one. */
    var maxHeight = 0L
    var maxH264Height = 0L

    fun fill(json: String) {
        val d = runCatching { JSONObject(json) }.getOrNull() ?: return
        title = d.text("title") ?: "(untitled)"
        channel = d.text("channel") ?: d.text("uploader")
        thumbnail = d.text("thumbnail")
        duration = d.optDouble("duration", 0.0).takeIf { !it.isNaN() } ?: 0.0
        isLive = d.optBoolean("is_live", false)
        val formats = d.optJSONArray("formats") ?: return
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            if (f.isNull("height")) continue
            val height = f.optLong("height")
            val vcodec = f.text("vcodec") ?: "none"
            if (vcodec == "none" || (f.text("dynamic_range") ?: "SDR") != "SDR" || height > 2160) continue
            maxHeight = maxOf(maxHeight, height)
            if (vcodec.startsWith("avc1") || vcodec.startsWith("h264")) maxH264Height = maxOf(maxH264Height, height)
        }
    }
}

/** Fetches video info in the background as soon as a link is pasted, so Download can start right away. */
class Prefetch(val url: String, site: String?, onUpdate: (Info) -> Unit) {
    val started = SystemClock.elapsedRealtime()
    private val id = "info-" + Engine.stamp()
    @Volatile private var canceled = false
    @Volatile private var result: Info? = null
    private val done = CountDownLatch(1)
    val isReady get() = done.count == 0L

    init {
        // YouTube and TikTok answer oEmbed in ~100 ms, showing title/channel/thumbnail while Python/yt-dlp extracts formats.
        if (site == Links.YOUTUBE || site == Links.TIKTOK) {
            thread {
                val fast = fetchOembed(site)
                if (fast != null && !canceled && result == null) onUpdate(fast)
            }
        }
        thread {
            val info = fetch()
            result = info
            done.countDown()
            if (!canceled) onUpdate(info)
        }
    }

    private fun fetchOembed(site: String?): Info? = runCatching {
        val enc = URLEncoder.encode(url, "UTF-8")
        val endpoint = when (site) {
            Links.YOUTUBE -> "https://www.youtube.com/oembed?url=$enc&format=json"
            Links.TIKTOK -> "https://www.tiktok.com/oembed?url=$enc"
            else -> return null
        }
        val c = URL(endpoint).openConnection() as HttpURLConnection
        c.connectTimeout = 3_000
        c.readTimeout = 3_000
        c.setRequestProperty("User-Agent", "ClipDownloader")
        val body = c.inputStream.bufferedReader().use { it.readText() }
        val d = JSONObject(body)
        val t = d.text("title") ?: return null
        Info(url).apply {
            title = t
            channel = d.text("author_name")
            thumbnail = d.text("thumbnail_url")
        }
    }.getOrNull()

    private fun fetch(): Info {
        val info = Info(url)
        for (attempt in 0..1) {
            if (canceled) break
            try {
                Engine.ready()
                val req = Engine.request(url, attempt == 0).addOption("--no-warnings").addOption("-J").addOption("--no-playlist")
                val out = YoutubeDL.execute(req, id).out
                info.fill(out)
                info.json = File(Engine.work, "info-${Engine.stamp()}.json").takeIf { runCatching { it.writeText(out) }.isSuccess }
                info.error = null
                return info
            } catch (e: YoutubeDL.CanceledException) {
                break
            } catch (e: Exception) {
                info.error = lastError(e.message).ifEmpty { "Couldn't start yt-dlp: $e" }
            }
            if (!Errors.isFormatError(info.error!!)) break
        }
        info.friendlyError = info.error?.let(Errors::friendly)
        return info
    }

    /** Waits for the info; null if [canceled] says to stop waiting. */
    fun await(canceled: () -> Boolean): Info? {
        while (!done.await(100, TimeUnit.MILLISECONDS)) if (canceled()) return null
        return result
    }

    fun cancel() {
        canceled = true
        YoutubeDL.destroyProcessById(id)
        result?.json?.delete()
    }
}

class Options(val url: String, val folder: String?, val format: Int, val quality: Int)

class Failure(message: String) : Exception(message)
class Canceled : Exception()

class Outcome(val files: List<Uri>, val names: List<String>, val partial: Boolean)

/** One download: runs yt-dlp, makes sure video ends up as H.264, and saves the files. */
class DownloadJob(private val o: Options, private val report: (String, Int) -> Unit) {
    private val log = StringBuffer()
    private val id = "job-" + Engine.stamp()
    @Volatile private var canceled = false
    @Volatile private var process: Process? = null
    @Volatile private var lastError: String? = null
    @Volatile private var prefix = ""
    private var maxHeight = 0L
    private var maxH264Height = 0L
    private val isVideo get() = o.format == MP4 || o.format == MKV

    fun logText() = log.toString()

    fun cancel() {
        canceled = true
        YoutubeDL.destroyProcessById(id)
        process?.destroy()
    }

    private fun check() {
        if (canceled) throw Canceled()
    }

    private fun log(line: String) {
        log.append(line).append('\n')
    }

    fun execute(pf: Prefetch?): Outcome {
        val tmp = File(Engine.work, "job-${Engine.stamp()}").apply { mkdirs() }
        try {
            report("Getting ready…", -1)
            Engine.ready()
            log("Clip Downloader ${Engine.appVersion} (Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.SUPPORTED_ABIS.first()}) | yt-dlp ${Engine.version}")
            val (downloaded, partial) = download(pf, tmp)
            val uris = mutableListOf<Uri>()
            val names = mutableListOf<String>()
            downloaded.forEachIndexed { i, item ->
                check()
                prefix = if (downloaded.size > 1) "(${i + 1}/${downloaded.size}) " else ""
                val path = if (isVideo) ensureH264(item.file, item.info) else item.file
                report("${prefix}Saving…", -1)
                val rel = path.relativeTo(tmp).invariantSeparatorsPath
                uris += try {
                    Engine.save(path, rel, o.folder)
                } catch (e: SecurityException) {
                    throw Failure("Can't write to the save folder. Pick another folder.")
                }
                names += path.name
                path.delete()
            }
            return Outcome(uris, names, partial)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun download(pf: Prefetch?, tmp: File): Pair<List<DownloadedFile>, Boolean> {
        var infoJson: File? = null
        if (pf != null) {
            report("Getting video info…", -1)
            val info = pf.await { canceled } ?: throw Canceled()
            if (info.json?.exists() == true && SystemClock.elapsedRealtime() - pf.started < 4 * 3600_000L) infoJson = info.json
            maxHeight = info.maxHeight
            maxH264Height = info.maxH264Height
        }
        // Mode 0 reuses the prefetched info, 1 extracts fresh (fast, no HLS), 2 extracts fresh with everything.
        var mode = if (infoJson != null) 0 else 1
        var updated = false
        while (true) {
            check()
            val resultFile = File(Engine.work, "result-${Engine.stamp()}.txt")
            val ok = runYtdlp(mode, infoJson, tmp, resultFile)
            val seen = HashSet<File>()
            val files = runCatching { resultFile.readLines() }.getOrDefault(emptyList())
                .filter { it.isNotEmpty() }
                .map { parseResultLine(it, o.format == MKV) }
                .filter { it.file.exists() && seen.add(it.file) }
            resultFile.delete()
            check()
            if (ok || files.isNotEmpty()) return files to !ok

            val err = lastError.orEmpty()
            when {
                mode == 0 -> mode = 1
                mode == 1 && Errors.isFormatError(err) -> mode = 2
                !updated && !Errors.isPermanentError(err) -> {
                    report("Checking for a downloader update…", -1)
                    if (!Engine.update()) throw Failure(Errors.friendly(err))
                    log("Updated yt-dlp to ${Engine.version}, retrying")
                    updated = true
                    mode = 1
                }
                else -> throw Failure(Errors.friendly(err))
            }
        }
    }

    private fun runYtdlp(mode: Int, infoJson: File?, tmp: File, resultFile: File): Boolean {
        lastError = null
        val analyzed = Links.analyze(o.url)
        val collection = analyzed?.collection == true
        // TikTok captions run long and Instagram titles repeat ("Video by ..."), so those get a shortened title plus the post id.
        // Direct files have no title of their own, so their file name is used as is.
        val name = if (analyzed?.site in listOf(Links.YOUTUBE, Links.DIRECT)) "%(title)s.%(ext)s" else "%(title).80B [%(id)s].%(ext)s"
        val reuse = mode == 0 && infoJson != null
        val a = mutableListOf(
            "--newline", "--no-mtime",
            "--windows-filenames", // names that every Android folder and SD card accepts
            "-N", "8", "-P", tmp.path,
            "-o", if (collection) "%(playlist_title,playlist_id|Playlist)s/$name" else name,
            "--progress-template", PROGRESS_TEMPLATE,
            "--print-to-file", AFTER_MOVE_TEMPLATE, resultFile.path,
        )
        a += formatArgs()
        if (reuse) a += listOf("--load-info-json", infoJson!!.path) else a += if (collection) "--lazy-playlist" else "--no-playlist"
        // Raw arguments keep their order; the library's option map can't hold an option with two values.
        val r = Engine.request(if (reuse) null else o.url, mode == 1).addCommands(a)
        log("> yt-dlp ${r.buildCommand().joinToString(" ")}")
        report(if (reuse) "Starting download…" else "Getting video info…", -1)
        return try {
            YoutubeDL.execute(r, id, true) { _, _, line -> onLine(line) }
            true
        } catch (e: YoutubeDL.CanceledException) {
            throw Canceled()
        } catch (e: Exception) {
            if (canceled) throw Canceled()
            if (lastError == null) lastError = lastError(e.message).ifEmpty { e.toString() }
            log(e.toString())
            false
        }
    }

    private fun formatArgs(): List<String> = when (o.format) {
        MP3 -> listOf("-f", "ba[acodec~='^(mp4a|opus)']/ba/b", "-x", "--audio-format", "mp3", "--audio-quality", "0", "--embed-metadata")
        M4A -> listOf("-f", "ba[acodec^=mp4a]/ba/b", "-x", "--audio-format", "m4a", "--embed-metadata")
        else -> listOf("-f", videoFormat(), "--merge-output-format", if (o.format == MKV) "mkv" else "mp4") +
            // Without prefetched info, still prefer native H.264 whenever it matches the best resolution.
            if (o.quality == Q_MAX && maxHeight == 0L) listOf("-S", "res,fps,vcodec:h264") else emptyList()
    }

    /** Prefers the site's native H.264 streams, which need no re-encode. "Max" takes the best stream up to 4K
     *  and re-encodes it, unless native H.264 already reaches that resolution. */
    private fun videoFormat(): String {
        val max = o.quality == Q_MAX && (maxHeight == 0L || maxH264Height < maxHeight)
        val h = when (o.quality) { Q_MAX -> 2160; Q_720 -> 720; Q_480 -> 480; Q_360 -> 360; else -> 1080 }
        val res = "[height<=$h]"
        val audio = if (o.format == MKV) "ba[acodec~='^(mp4a|opus)']" else "ba[acodec^=mp4a]"
        if (max) return "bv$res[dynamic_range=SDR]+$audio/bv$res+$audio/bv$res+ba/b$res/b"
        val h264 = "[vcodec~='^(avc1|h264)']" // YouTube says avc1, TikTok says h264
        return "bv$h264$res+$audio/bv$h264$res+ba/b$h264$res/bv$res+$audio/bv$res+ba/b$res/b"
    }

    private fun onLine(line: String) {
        if (line.startsWith("PROG|")) return onProgress(line)
        if (line.isBlank()) return
        log(line)
        when {
            line.startsWith("ERROR:") -> lastError = line
            line.startsWith("[download] Downloading item ") ->
                ITEM.find(line)?.let { prefix = "(${it.groupValues[1]}/${it.groupValues[2]}) " }
            line.startsWith("[Merger]") -> report("${prefix}Merging video and audio…", -1)
            line.startsWith("[ExtractAudio]") -> report(prefix + if (o.format == MP3) "Converting to MP3…" else "Saving M4A…", -1)
            line.startsWith("[Metadata]") || line.startsWith("[Fixup") -> report("${prefix}Finishing…", -1)
        }
    }

    private fun onProgress(line: String) {
        val p = line.split('|')
        if (p.size < 9) return
        val done = num(p[2]); var total = num(p[3]); val speed = num(p[5]); val eta = num(p[6]); val frag = num(p[7]); val frags = num(p[8])
        if (total <= 0) total = num(p[4])
        val permille = when { total > 0 -> (done * 1000 / total).toInt(); frags > 0 -> (frag * 1000 / frags).toInt(); else -> -1 }
        val what = if (!isVideo || p[1] == "none") "audio" else "video"
        val s = StringBuilder("${prefix}Downloading $what…")
        if (permille >= 0) s.append(" ${(permille / 10).coerceAtMost(100)}%")
        if (speed > 0) s.append("  ·  ").append(if (speed >= 1_048_576) "%.1f MB/s".format(speed / 1_048_576) else "%.0f KB/s".format(speed / 1024))
        if (eta > 0) s.append("  ·  ${formatTime(eta)} left")
        report(s.toString(), permille.coerceAtMost(1000))
    }

    /** Runs ffmpeg or ffprobe; every output line goes to [onLine]. Returns the exit code. */
    private fun runTool(name: String, args: List<String>, onLine: (String) -> Unit): Int {
        check()
        val p = Engine.tool(name, args).start()
        process = p
        if (canceled) p.destroy()
        p.inputStream.bufferedReader().forEachLine(onLine)
        return p.waitFor().also { process = null }
    }

    internal data class MediaInfo(var video: String? = null, val audio: MutableList<String> = mutableListOf(), var duration: Double = 0.0, var height: Int = 0)
    internal class DownloadedFile(val file: File, val info: MediaInfo?)

    private fun probe(path: File): MediaInfo {
        val mi = MediaInfo()
        var codec = ""
        runCatching {
            runTool("ffprobe", listOf("-v", "error", "-show_entries", "stream=codec_name,codec_type,height:format=duration", "-of", "default=nw=1", path.path)) { line ->
                when {
                    line.startsWith("codec_name=") -> codec = line.substringAfter('=')
                    // height comes right after codec_type, so it belongs to the stream just picked
                    line.startsWith("height=") -> if (mi.video != null && mi.height == 0) mi.height = line.substringAfter('=').toIntOrNull() ?: 0
                    line == "codec_type=video" -> if (mi.video == null && codec != "mjpeg" && codec != "png") mi.video = codec
                    line == "codec_type=audio" -> mi.audio += codec
                    line.startsWith("duration=") -> mi.duration = num(line.substringAfter('='))
                }
            }
        }
        return mi
    }

    /** Makes sure the file is H.264 in the chosen container, converting it (hardware encoder first) only when needed.
     *  Skips spawning ffprobe whenever yt-dlp already reported the stream codecs. */
    private fun ensureH264(path: File, known: MediaInfo?): File {
        val mi = known ?: probe(path)
        check()
        val video = mi.video ?: return path
        val ext = if (o.format == MKV) "mkv" else "mp4"
        val h264 = video == "h264"
        val audioOk = o.format == MKV || mi.audio.all { it in MP4_AUDIO }
        if (h264 && audioOk && path.extension.equals(ext, true)) return path

        val temp = File(path.parentFile, "${path.nameWithoutExtension}.converting.$ext")
        val final = File(path.parentFile, "${path.nameWithoutExtension}.$ext")
        val audioArgs = if (audioOk) listOf("-c:a", "copy") else listOf("-c:a", "aac", "-b:a", "192k")
        val attempts = if (h264) listOf("copy") else {
            report("${prefix}Checking for a hardware encoder…", -1)
            listOf(Engine.encoder(), Engine.SOFTWARE).distinct()
        }
        var hardwareFailed = false
        for (enc in attempts) {
            check()
            val label = if (h264) "${prefix}Remuxing…" else "${prefix}Converting to H.264 (${if (enc == Engine.HARDWARE) "hardware" else "CPU"})…"
            val codec = if (enc == "copy") listOf("-c:v", "copy") else Engine.encoderArgs(enc, mi.height)
            val a = listOf("-hide_banner", "-nostdin", "-y", "-loglevel", "error", "-progress", "pipe:1", "-nostats",
                "-i", path.path, "-map", "0:v:0", "-map", "0:a?") + codec + audioArgs + temp.path
            if (runFfmpeg(a, mi.duration, label)) {
                if (hardwareFailed && enc == Engine.SOFTWARE) Engine.forgetEncoder()
                path.delete()
                final.delete()
                temp.renameTo(final)
                return final
            }
            check()
            temp.delete()
            if (enc == Engine.HARDWARE) hardwareFailed = true
        }
        throw Failure("Couldn't convert the video to H.264. Tap \"Show log\" for details.")
    }

    private fun runFfmpeg(args: List<String>, duration: Double, label: String): Boolean {
        report(label, if (duration > 0) 0 else -1)
        log("> ffmpeg ${args.joinToString(" ")}")
        var speed = ""
        val code = runCatching {
            runTool("ffmpeg", args) { line ->
                when {
                    line.startsWith("speed=") && line.endsWith("x") -> speed = "  ·  ${line.substringAfter('=').trim()}"
                    line.startsWith("out_time_us=") -> {
                        val us = num(line.substringAfter('='))
                        if (duration > 0 && us >= 0) {
                            val permille = (us / 1000 / duration).coerceAtMost(1000.0).toInt()
                            report("$label ${permille / 10}%$speed", permille)
                        }
                    }
                    line.contains('=') && !line.contains(' ') -> Unit // other -progress keys
                    else -> log(line)
                }
            }
        }.getOrDefault(-1)
        return code == 0
    }

    companion object {
        private const val PROGRESS_TEMPLATE = "download:PROG|%(info.vcodec)s|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|" +
            "%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s|%(progress.fragment_index)s|%(progress.fragment_count)s"
        private const val AFTER_MOVE_TEMPLATE = "after_move:%(filepath)s\t%(vcodec)s\t%(acodec)s\t%(duration)s\t%(height)s"
        private val MP4_AUDIO = setOf("aac", "mp3", "ac3", "eac3", "alac")
        private val ITEM = Regex("item (\\d+) of (\\d+)")
        private fun num(s: String) = s.trim().toDoubleOrNull() ?: -1.0

        private fun isUnknown(s: String) = s.isEmpty() || s.equals("NA", true) || s.equals("unknown", true)

        internal fun parseResultLine(line: String, isMkv: Boolean): DownloadedFile {
            // Split the 4 trailing metadata fields from the right so filepath stays untouched.
            var end = line.length
            val tail = arrayOfNulls<String>(4)
            for (i in 3 downTo 0) {
                val tab = line.lastIndexOf('\t', end - 1)
                if (tab <= 0) return DownloadedFile(File(line), null)
                tail[i] = line.substring(tab + 1, end)
                end = tab
            }
            val file = File(line.substring(0, end))
            val vraw = tail[0]!!.trim()
            val araw = tail[1]!!.trim()
            val draw = tail[2]!!
            val hraw = tail[3]!!
            if (isUnknown(vraw) || (!isMkv && isUnknown(araw))) return DownloadedFile(file, null)
            val vl = vraw.lowercase()
            val video = when {
                vl == "none" -> null
                vl.startsWith("avc1") || vl.startsWith("avc3") || vl == "h264" -> "h264"
                else -> vl
            }
            val al = araw.lowercase()
            val audio = when {
                al == "none" || isUnknown(araw) -> mutableListOf()
                al.startsWith("mp4a") || al.startsWith("aac") -> mutableListOf("aac")
                al.startsWith("mp3") -> mutableListOf("mp3")
                al.startsWith("ec-3") || al.startsWith("eac3") -> mutableListOf("eac3")
                al.startsWith("ac-3") || al.startsWith("ac3") -> mutableListOf("ac3")
                al.startsWith("alac") -> mutableListOf("alac")
                else -> mutableListOf(al)
            }
            val duration = num(draw).coerceAtLeast(0.0)
            val height = hraw.trim().toIntOrNull() ?: 0
            if (video != null && video != "h264" && (duration <= 0.0 || height <= 0)) return DownloadedFile(file, null)
            return DownloadedFile(file, MediaInfo(video, audio, duration, height))
        }
    }
}
