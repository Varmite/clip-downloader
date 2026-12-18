//! Fetches video info in the background as soon as a link is pasted, so Download can start right away.
use crate::process::{self, Job};
use crate::{engine, errors, links, paths};
use serde::Serialize;
use serde_json::Value;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, LazyLock, Mutex};
use std::time::{Duration, Instant};

static OEMBED_AGENT: LazyLock<ureq::Agent> = LazyLock::new(|| {
    ureq::AgentBuilder::new()
        .user_agent("ClipDownloader")
        .timeout_connect(Duration::from_secs(3))
        .timeout(Duration::from_secs(3))
        .build()
});

#[derive(Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Info {
    pub url: String,
    pub title: Option<String>,
    pub channel: Option<String>,
    pub thumbnail: Option<String>,
    pub duration: f64,
    pub is_live: bool,
    pub error: Option<String>,
    pub friendly_error: Option<String>,
    #[serde(skip)]
    pub json_path: Option<PathBuf>,
    /// Tallest SDR video stream up to 4K, and tallest native H.264 one.
    #[serde(skip)]
    pub max_height: i64,
    #[serde(skip)]
    pub max_h264_height: i64,
}

pub struct Prefetch {
    pub url: String,
    pub started: Instant,
    job: Job,
    canceled: AtomicBool,
    preview: Mutex<Option<Info>>,
    result: Mutex<Option<Info>>,
    finished: Condvar,
}

impl Prefetch {
    pub fn start(url: String, site: Option<&'static str>, on_update: impl Fn(&Info) + Send + Sync + 'static) -> Arc<Prefetch> {
        let p = Arc::new(Prefetch {
            url,
            started: Instant::now(),
            job: Job::new(),
            canceled: AtomicBool::new(false),
            preview: Mutex::new(None),
            result: Mutex::new(None),
            finished: Condvar::new(),
        });
        let cb: Arc<dyn Fn(&Info) + Send + Sync> = Arc::new(on_update);

        // YouTube and TikTok answer oEmbed in ~100 ms, giving an instant title/channel/thumbnail while yt-dlp extracts formats.
        if matches!(site, Some(links::YOUTUBE | links::TIKTOK)) {
            let fast = p.clone();
            let cb_fast = cb.clone();
            std::thread::spawn(move || {
                if let Some(info) = fast.fetch_oembed(site) {
                    if !fast.is_canceled() && fast.result.lock().unwrap().is_none() {
                        *fast.preview.lock().unwrap() = Some(info.clone());
                        cb_fast(&info);
                    }
                }
            });
        }

        let worker = p.clone();
        std::thread::spawn(move || {
            let info = worker.fetch();
            *worker.result.lock().unwrap() = Some(info.clone());
            worker.finished.notify_all();
            if !worker.is_canceled() {
                cb(&info);
            }
        });
        p
    }

    fn is_canceled(&self) -> bool {
        self.canceled.load(Ordering::SeqCst)
    }

    pub fn is_ready(&self) -> bool {
        self.result.lock().unwrap().is_some()
    }

    pub fn peek(&self) -> Option<Info> {
        self.result.lock().unwrap().clone().or_else(|| self.preview.lock().unwrap().clone())
    }

    fn fetch_oembed(&self, site: Option<&'static str>) -> Option<Info> {
        let encoded: String = url::form_urlencoded::byte_serialize(self.url.as_bytes()).collect();
        let endpoint = match site {
            Some(links::YOUTUBE) => format!("https://www.youtube.com/oembed?url={encoded}&format=json"),
            Some(links::TIKTOK) => format!("https://www.tiktok.com/oembed?url={encoded}"),
            _ => return None,
        };
        let body = OEMBED_AGENT.get(&endpoint).call().ok()?.into_string().ok()?;
        let d: Value = serde_json::from_str(&body).ok()?;
        let text = |key: &str| d.get(key).and_then(Value::as_str).filter(|s| !s.is_empty()).map(String::from);
        let title = text("title")?;
        Some(Info {
            url: self.url.clone(),
            title: Some(title),
            channel: text("author_name"),
            thumbnail: text("thumbnail_url"),
            ..Default::default()
        })
    }

    fn fetch(&self) -> Info {
        let mut info = Info { url: self.url.clone(), ..Default::default() };
        let mut attempt = 0;
        loop {
            if self.is_canceled() {
                break;
            }
            let json = Mutex::new(String::new());
            let last_error = Mutex::new(None::<String>);
            let mut args = process::ytdlp_args(attempt == 0);
            args.extend(["--no-warnings".into(), "-J".into(), "--no-playlist".into(), "--".into(), self.url.clone()]);
            let code = process::run(
                &engine::exe_path(),
                &args,
                Some(&self.job),
                &|line: &str| json.lock().unwrap().push_str(line),
                &|line: &str| {
                    if line.starts_with("ERROR:") {
                        *last_error.lock().unwrap() = Some(line.to_string());
                    }
                },
            );
            if self.is_canceled() {
                break;
            }
            let json = json.into_inner().unwrap();
            match code {
                Ok(0) if !json.is_empty() => {
                    fill(&mut info, &json);
                    let _ = fs::create_dir_all(&paths::get().temp);
                    let path = paths::get().temp.join(format!("info-{}.json", crate::stamp()));
                    if fs::write(&path, &json).is_ok() {
                        info.json_path = Some(path);
                    }
                    info.error = None;
                    return info;
                }
                Ok(code) => {
                    info.error = Some(last_error.into_inner().unwrap().unwrap_or(format!("yt-dlp exited with code {code}")))
                }
                Err(e) => info.error = Some(format!("Couldn't start yt-dlp: {e}")),
            }
            let err = info.error.as_deref().unwrap_or_default();
            if attempt == 0 && errors::is_format_error(err) {
                attempt = 1;
            } else if !process::try_next_cookies(err) {
                break;
            }
        }
        info.friendly_error = info.error.as_deref().map(errors::friendly_error);
        info
    }

    /// Waits for the info; None if `canceled` says to stop waiting.
    pub fn wait(&self, canceled: &dyn Fn() -> bool) -> Option<Info> {
        let mut guard = self.result.lock().unwrap();
        loop {
            if let Some(info) = guard.as_ref() {
                return Some(info.clone());
            }
            if canceled() {
                return None;
            }
            guard = self.finished.wait_timeout(guard, Duration::from_millis(100)).unwrap().0;
        }
    }

    pub fn cancel(&self) {
        self.canceled.store(true, Ordering::SeqCst);
        self.job.kill();
        if let Some(path) = self.result.lock().unwrap().as_ref().and_then(|i| i.json_path.as_ref()) {
            let _ = fs::remove_file(path);
        }
    }
}

fn fill(info: &mut Info, json: &str) {
    let Ok(d) = serde_json::from_str::<Value>(json) else { return };
    let text = |v: &Value, key: &str| v.get(key).and_then(Value::as_str).filter(|s| !s.is_empty()).map(String::from);
    info.title = Some(text(&d, "title").unwrap_or_else(|| "(untitled)".into()));
    info.channel = text(&d, "channel").or_else(|| text(&d, "uploader"));
    info.thumbnail = text(&d, "thumbnail");
    info.duration = d.get("duration").and_then(Value::as_f64).unwrap_or(0.0);
    info.is_live = d.get("is_live").and_then(Value::as_bool).unwrap_or(false);
    for f in d.get("formats").and_then(Value::as_array).into_iter().flatten() {
        let vcodec = text(f, "vcodec").unwrap_or_else(|| "none".into());
        let range = text(f, "dynamic_range").unwrap_or_else(|| "SDR".into());
        let Some(height) = f.get("height").and_then(Value::as_i64) else { continue };
        if vcodec == "none" || range != "SDR" || height > 2160 {
            continue;
        }
        info.max_height = info.max_height.max(height);
        if vcodec.starts_with("avc1") || vcodec.starts_with("h264") {
            info.max_h264_height = info.max_h264_height.max(height);
        }
    }
}
