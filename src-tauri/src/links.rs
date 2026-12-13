use regex::Regex;
use std::sync::LazyLock;
use url::Url;

pub const YOUTUBE: &str = "YouTube";
pub const TIKTOK: &str = "TikTok";
pub const INSTAGRAM: &str = "Instagram";
/// A plain link straight to a video file or stream on any site.
pub const DIRECT: &str = "Video file";

static SHORT_ID: LazyLock<Regex> = LazyLock::new(|| Regex::new("^/([A-Za-z0-9_-]{11})$").unwrap());
static PATH_ID: LazyLock<Regex> =
    LazyLock::new(|| Regex::new("^/(?:shorts|live|embed|v|e)/([A-Za-z0-9_-]{11})(?:/|$)").unwrap());
static ID: LazyLock<Regex> = LazyLock::new(|| Regex::new("^[A-Za-z0-9_-]{11}$").unwrap());
static VIDEO_FILE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)\.(mp4|m4v|webm|mkv|mov|avi|flv|wmv|3gp|m3u8|mpd)$").unwrap());
static TIKTOK_PROFILE: LazyLock<Regex> = LazyLock::new(|| Regex::new("^/@[^/]+/?$").unwrap());

pub struct Analyzed {
    pub url: String,
    pub site: Option<&'static str>,
    pub video_id: Option<String>,
    pub collection: bool,
}

fn is_host(h: &str, domain: &str) -> bool {
    h == domain || h.len() > domain.len() && h.ends_with(domain) && h.as_bytes()[h.len() - domain.len() - 1] == b'.'
}

/// Parses and classifies pasted text in a single pass, or None if it isn't a web link.
pub fn analyze(text: &str) -> Option<Analyzed> {
    let t = text.trim();
    if t.is_empty() || t.len() > 2000 || t.chars().any(char::is_whitespace) {
        return None;
    }
    let has_scheme = |p: &str| t.get(..p.len()).is_some_and(|s| s.eq_ignore_ascii_case(p));
    let url = if has_scheme("http://") || has_scheme("https://") { t.to_string() } else { format!("https://{t}") };
    let u = Url::parse(&url).ok()?;
    let raw_host = u.host_str()?;
    if !raw_host.contains('.') {
        return None;
    }
    let h = raw_host.to_ascii_lowercase();
    let path = u.path();
    let site = if h == "youtu.be" || is_host(&h, "youtube.com") || is_host(&h, "youtube-nocookie.com") {
        Some(YOUTUBE)
    } else if is_host(&h, "tiktok.com") {
        Some(TIKTOK)
    } else if is_host(&h, "instagram.com") || h == "instagr.am" {
        Some(INSTAGRAM)
    } else if VIDEO_FILE.is_match(path) {
        Some(DIRECT)
    } else {
        None
    };
    let video_id = if site == Some(YOUTUBE) {
        let capture = |re: &Regex| re.captures(path).map(|c| c[1].to_string());
        if h == "youtu.be" {
            capture(&SHORT_ID)
        } else {
            u.query_pairs()
                .find(|(k, v)| k == "v" && ID.is_match(v))
                .map(|(_, v)| v.into_owned())
                .or_else(|| capture(&PATH_ID))
        }
    } else {
        None
    };
    let collection = match site {
        Some(YOUTUBE) => video_id.is_none(),
        Some(TIKTOK) => TIKTOK_PROFILE.is_match(path),
        _ => false,
    };
    Some(Analyzed { url, site, video_id, collection })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn normalize(text: &str) -> Option<String> {
        analyze(text).map(|a| a.url)
    }

    fn platform(url: &str) -> Option<&'static str> {
        analyze(url).and_then(|a| a.site)
    }

    fn video_id(url: &str) -> Option<String> {
        analyze(url).and_then(|a| a.video_id)
    }

    fn is_collection(url: &str) -> bool {
        analyze(url).is_some_and(|a| a.collection)
    }

    #[test]
    fn detects_sites() {
        let n = |s: &str| normalize(s).unwrap();
        assert_eq!(platform(&n("youtu.be/dQw4w9WgXcQ")), Some(YOUTUBE));
        assert_eq!(platform(&n("https://m.youtube.com/watch?v=dQw4w9WgXcQ")), Some(YOUTUBE));
        assert_eq!(platform(&n("https://vm.tiktok.com/ZMabc123/")), Some(TIKTOK));
        assert_eq!(platform(&n("https://www.instagram.com/reel/CqJ8fFPOZ9J/")), Some(INSTAGRAM));
        assert_eq!(platform(&n("https://instagr.am/p/abc/")), Some(INSTAGRAM));
        assert_eq!(platform(&n("https://notyoutube.com/watch")), None);
        assert_eq!(platform(&n("https://cdn.example.com/clips/a.MP4?token=1")), Some(DIRECT));
        assert_eq!(platform(&n("example.com/live/index.m3u8")), Some(DIRECT));
        assert_eq!(platform(&n("https://example.com/mp4")), None);
        assert_eq!(normalize("not a link"), None);
    }

    #[test]
    fn finds_ids_and_collections() {
        assert_eq!(video_id("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1").as_deref(), Some("dQw4w9WgXcQ"));
        assert_eq!(video_id("https://youtube.com/shorts/dQw4w9WgXcQ").as_deref(), Some("dQw4w9WgXcQ"));
        assert!(is_collection("https://www.youtube.com/playlist?list=PL123"));
        assert!(is_collection("https://www.tiktok.com/@someone"));
        assert!(!is_collection("https://www.tiktok.com/@someone/video/7106594312292453675"));
        assert!(!is_collection("https://www.instagram.com/reel/CqJ8fFPOZ9J/"));
    }
}
