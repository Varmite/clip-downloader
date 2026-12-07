package com.clipdownloader.android

import java.net.URL

/** Link detection, same rules as the desktop app's links.rs. */
object Links {
    const val YOUTUBE = "YouTube"
    const val TIKTOK = "TikTok"
    const val INSTAGRAM = "Instagram"
    /** A plain link straight to a video file or stream on any site. */
    const val DIRECT = "Video file"

    private val SHORT_ID = Regex("^/([A-Za-z0-9_-]{11})$")
    private val PATH_ID = Regex("^/(?:shorts|live|embed|v|e)/([A-Za-z0-9_-]{11})(?:/|$)")
    private val ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val VIDEO_FILE = Regex("\\.(mp4|m4v|webm|mkv|mov|avi|flv|wmv|3gp|m3u8|mpd)$", RegexOption.IGNORE_CASE)
    private val TIKTOK_PROFILE = Regex("^/@[^/]+/?$")

    private fun parse(url: String): URL? = runCatching { URL(url) }.getOrNull()

    /** Turns pasted text into a full http(s) link, or null if it can't be one. */
    fun normalize(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000 || t.any { it.isWhitespace() }) return null
        val s = if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "https://$t"
        val host = parse(s)?.host ?: return null
        return if (host.contains('.')) s else null
    }

    private fun isHost(h: String, domain: String) = h == domain || h.endsWith(".$domain")

    fun platform(url: String): String? {
        val u = parse(url) ?: return null
        val h = u.host.lowercase()
        return when {
            h == "youtu.be" || isHost(h, "youtube.com") || isHost(h, "youtube-nocookie.com") -> YOUTUBE
            isHost(h, "tiktok.com") -> TIKTOK
            isHost(h, "instagram.com") || h == "instagr.am" -> INSTAGRAM
            VIDEO_FILE.containsMatchIn(u.path) -> DIRECT
            else -> null
        }
    }

    fun videoId(url: String): String? {
        if (platform(url) != YOUTUBE) return null
        val u = parse(url) ?: return null
        val path = u.path.ifEmpty { "/" }
        if (u.host.equals("youtu.be", true)) return SHORT_ID.find(path)?.groupValues?.get(1)
        val v = u.query?.split('&')?.firstNotNullOfOrNull { kv ->
            kv.split('=', limit = 2).takeIf { it.size == 2 && it[0] == "v" && ID.matches(it[1]) }?.get(1)
        }
        return v ?: PATH_ID.find(path)?.groupValues?.get(1)
    }

    /** A link that isn't a single video: a YouTube playlist or channel, or a TikTok profile. */
    fun isCollection(url: String): Boolean = when (platform(url)) {
        YOUTUBE -> videoId(url) == null
        TIKTOK -> parse(url)?.path?.let { TIKTOK_PROFILE.matches(it) } == true
        else -> false
    }
}

/** Turns yt-dlp's error lines into short messages people can act on (desktop errors.rs). */
object Errors {
    private val PREFIX = Regex("^ERROR:\\s*(\\[[^\\]]+\\]\\s*)?([\\w-]+:\\s*)?")

    private fun any(e: String, vararg parts: String) = parts.any { e.contains(it, ignoreCase = true) }

    fun isFormatError(e: String) = any(e, "Requested format is not available", "No video formats found", "Only images are available")

    fun isPermanentError(e: String) = any(
        e, "Private video", "members-only", "confirm your age", "Video unavailable", "video is unavailable",
        "video is not available", "has been removed", "Unsupported URL", "live event will begin", "Premieres in",
    )

    fun friendly(e: String): String = when {
        e.isEmpty() -> "Download failed. Tap \"Show log\" for details."
        any(e, "not a bot") -> "YouTube wants to confirm you're not a bot. Wait a few minutes and try again."
        any(e, "login required", "rate-limit reached", "empty media response", "log in") ->
            "The site wants you to sign in to see this. It may be private, or try again in a few minutes."
        any(e, "confirm your age", "age-restricted") -> "This video is age-restricted and needs a signed-in account."
        any(e, "Private video", "account is private") -> "This video is private."
        any(e, "IP address is blocked", "not available in your") -> "This video isn't available in your country."
        any(e, "members-only", "Join this channel") -> "This video is only for channel members."
        isFormatError(e) -> "No downloadable version of this video was found."
        any(e, "live event will begin", "Premieres in") -> "This live stream or premiere hasn't started yet."
        any(e, "HTTP Error 403") -> "The site refused the download (HTTP 403). Try again in a moment."
        any(e, "Video unavailable", "has been removed", "not available") -> "This video is unavailable."
        any(e, "Unsupported URL", "is not a valid URL") -> "That link isn't a supported video link."
        any(e, "No space left", "Errno 28") -> "The phone's storage is full."
        any(e, "Permission denied", "Errno 13") -> "Can't write to the save folder. Pick another folder."
        any(e, "getaddrinfo", "Failed to resolve", "timed out", "Unable to download", "Connection") ->
            "Network problem. Check your internet connection and try again."
        else -> PREFIX.replace(e, "").let { if (it.length > 160) it.take(160) + "…" else it }
    }
}
