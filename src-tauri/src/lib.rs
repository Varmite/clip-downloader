// Clip Downloader - a small, fast desktop front-end for yt-dlp + ffmpeg.
mod cleanup;
mod download;
mod encoders;
mod engine;
mod errors;
mod links;
mod paths;
mod prefetch;
mod process;
mod settings;
mod updater;

use download::{DownloadJob, Failure, Options};
use prefetch::Prefetch;
use serde::Serialize;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tauri::{AppHandle, Emitter, Manager, RunEvent, WebviewWindowBuilder, WindowEvent};
use tauri_plugin_clipboard_manager::ClipboardExt;

static PREFETCH: Mutex<Option<Arc<Prefetch>>> = Mutex::new(None);
static JOB: Mutex<Option<Arc<DownloadJob>>> = Mutex::new(None);
static LOG_PATH: Mutex<Option<PathBuf>> = Mutex::new(None);

/// A unique, increasing name part for temp files.
pub(crate) fn stamp() -> String {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    format!("{nanos}-{}", COUNTER.fetch_add(1, Ordering::SeqCst))
}

pub(crate) fn format_time(seconds: f64) -> String {
    let t = seconds.round().max(0.0) as u64;
    let (h, m, s) = (t / 3600, t / 60 % 60, t % 60);
    if h > 0 {
        format!("{h}:{m:02}:{s:02}")
    } else {
        format!("{m}:{s:02}")
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ClipInit {
    text: String,
    info: LinkInfo,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct InitInfo {
    folder: String,
    format: usize,
    quality: usize,
    engine_version: String,
    app_version: String,
    clip: Option<ClipInit>,
}

fn build_init_info(app: &AppHandle, clip: Option<ClipInit>) -> InitInfo {
    let s = settings::get();
    let folder = if s.folder.trim().is_empty() { paths::get().downloads.display().to_string() } else { s.folder };
    InitInfo {
        folder,
        format: s.format,
        quality: s.quality,
        engine_version: engine::version(),
        app_version: app.package_info().version.to_string(),
        clip,
    }
}

#[tauri::command]
fn init_state(app: AppHandle) -> InitInfo {
    build_init_info(&app, None)
}

#[tauri::command]
fn current_prefetch() -> Option<prefetch::Info> {
    PREFETCH.lock().unwrap().as_ref().and_then(|p| p.peek())
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct LinkInfo {
    url: Option<String>,
    site: Option<&'static str>,
    collection: bool,
    video_id: Option<String>,
    /// The link is the one already being looked up, so the shown details still apply.
    same: bool,
}

fn inspect_inner(app: &AppHandle, text: &str, auto: bool) -> Option<LinkInfo> {
    let analyzed = links::analyze(text);
    if auto && analyzed.as_ref().and_then(|a| a.site).is_none() {
        return None;
    }
    let (url, site, collection, video_id) = match analyzed {
        Some(a) => (Some(a.url), a.site, a.collection, a.video_id),
        None => (None, None, false, None),
    };
    let mut current = PREFETCH.lock().unwrap();
    if url.is_some() && current.as_ref().is_some_and(|p| Some(&p.url) == url.as_ref()) {
        return Some(LinkInfo { url, site, collection, video_id, same: true });
    }
    if let Some(p) = current.take() {
        p.cancel();
    }
    if let Some(u) = url.as_ref().filter(|_| !collection) {
        let emitter = app.clone();
        *current = Some(Prefetch::start(u.clone(), site, move |info| {
            let _ = emitter.emit("prefetch", info);
        }));
    }
    Some(LinkInfo { url, site, collection, video_id, same: false })
}

/// Recognizes a pasted link and starts fetching its details in the background.
/// When `auto` is true (clipboard focus check), unsupported clipboard text is ignored without touching current state.
#[tauri::command]
fn inspect(app: AppHandle, text: String, auto: Option<bool>) -> Option<LinkInfo> {
    inspect_inner(&app, &text, auto.unwrap_or(false))
}

#[tauri::command]
fn save_settings(folder: String, format: usize, quality: usize) {
    settings::update(|s| {
        s.folder = folder.trim().to_string();
        s.format = format.min(3);
        s.quality = quality.min(4);
    });
}

#[derive(Serialize, Clone)]
#[serde(rename_all = "camelCase")]
struct Progress {
    text: String,
    permille: i32,
}

#[derive(Serialize, Clone, Default)]
#[serde(rename_all = "camelCase")]
struct Done {
    ok: bool,
    canceled: bool,
    files: Vec<String>,
    partial: bool,
    seconds: f64,
    message: Option<String>,
    has_log: bool,
}

#[tauri::command]
fn start_download(app: AppHandle, options: Options) -> Result<(), String> {
    let mut slot = JOB.lock().unwrap();
    if slot.is_some() {
        return Err("A download is already running.".into());
    }
    let folder = options.folder.trim().to_string();
    if folder.is_empty() || std::fs::create_dir_all(&folder).is_err() {
        return Err("Choose a folder to save to.".into());
    }
    save_settings(folder.clone(), options.format, options.quality);
    let options = Options { folder, ..options };

    let pf = {
        let mut guard = PREFETCH.lock().unwrap();
        match guard.as_ref().filter(|p| p.url == options.url) {
            // If prefetch just started (<250 ms ago), cancel it so Download runs a single yt-dlp pass instead of two.
            Some(p) if !p.is_ready() && p.started.elapsed() < Duration::from_millis(250) => {
                if let Some(old) = guard.take() {
                    old.cancel();
                }
                None
            }
            Some(p) => Some(p.clone()),
            None => None,
        }
    };

    // Called for every progress line; refresh the UI at most ~15 times a second.
    let last = Mutex::new(Instant::now() - Duration::from_secs(1));
    let emitter = app.clone();
    let report = move |text: &str, permille: i32| {
        let mut last = last.lock().unwrap();
        if (0..1000).contains(&permille) && last.elapsed() < Duration::from_millis(66) {
            return;
        }
        *last = Instant::now();
        let _ = emitter.emit("progress", Progress { text: text.to_string(), permille });
    };
    let job = Arc::new(DownloadJob::new(options, Box::new(report)));
    *slot = Some(job.clone());
    drop(slot);

    std::thread::spawn(move || {
        let started = Instant::now();
        let mut done = Done { seconds: 0.0, ..Default::default() };
        match job.execute(pf) {
            Ok(outcome) if !outcome.files.is_empty() => {
                done.ok = true;
                done.partial = outcome.partial;
                done.files = outcome.files.iter().map(|f| f.display().to_string()).collect();
            }
            Ok(_) => done.message = Some("Nothing was downloaded.".into()),
            Err(Failure::Canceled) => done.canceled = true,
            Err(Failure::Message(m)) => done.message = Some(m),
        }
        if done.message.is_some() {
            let log = job.save_log();
            done.has_log = log.is_some();
            *LOG_PATH.lock().unwrap() = log;
        }
        done.seconds = started.elapsed().as_secs_f64();
        *JOB.lock().unwrap() = None;
        let _ = app.emit("done", done);
    });
    Ok(())
}

#[tauri::command]
fn cancel_download() {
    if let Some(job) = JOB.lock().unwrap().clone() {
        job.cancel();
    }
}

#[tauri::command]
fn reveal(path: String) -> Result<(), String> {
    tauri_plugin_opener::reveal_item_in_dir(&path).map_err(|e| e.to_string())
}

#[tauri::command]
fn open_folder(path: String) -> Result<(), String> {
    std::fs::create_dir_all(&path).map_err(|e| e.to_string())?;
    tauri_plugin_opener::open_path(&path, None::<&str>).map_err(|e| e.to_string())
}

#[tauri::command]
fn open_log() -> Result<(), String> {
    let path = LOG_PATH.lock().unwrap().clone().ok_or("No log yet.")?;
    tauri_plugin_opener::open_path(path.display().to_string(), None::<&str>).map_err(|e| e.to_string())
}

/// Stops everything that is running and quits, after the user confirmed it.
#[tauri::command]
fn quit_app(app: AppHandle) {
    shutdown();
    let deadline = Instant::now() + Duration::from_secs(3);
    while JOB.lock().unwrap().is_some() && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(50));
    }
    app.exit(0);
}

fn system_bg_color() -> Option<tauri::window::Color> {
    #[cfg(windows)]
    unsafe {
        use windows_sys::Win32::System::Registry::{RegGetValueW, HKEY_CURRENT_USER, RRF_RT_REG_DWORD};
        let subkey: Vec<u16> = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize\0".encode_utf16().collect();
        let value: Vec<u16> = "AppsUseLightTheme\0".encode_utf16().collect();
        let mut light: u32 = 1;
        let mut size = std::mem::size_of::<u32>() as u32;
        let ok = RegGetValueW(
            HKEY_CURRENT_USER,
            subkey.as_ptr(),
            value.as_ptr(),
            RRF_RT_REG_DWORD,
            std::ptr::null_mut(),
            &mut light as *mut u32 as *mut core::ffi::c_void,
            &mut size,
        );
        let c = if ok == 0 && light == 0 {
            tauri::window::Color(0x12, 0x13, 0x16, 0xff)
        } else {
            tauri::window::Color(0xf4, 0xf5, 0xf7, 0xff)
        };
        return Some(c);
    }
    #[cfg(not(windows))]
    None
}

fn shutdown() {
    cancel_download();
    if let Some(p) = PREFETCH.lock().unwrap().take() {
        p.cancel();
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let started = SystemTime::now();
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            if let Some(w) = app.get_webview_window("main") {
                let _ = w.unminimize();
                let _ = w.set_focus();
            }
        }))
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_clipboard_manager::init())
        .setup(move |app| {
            let path = app.path();
            let home = path.home_dir().unwrap_or_default();
            let bin = dunce::simplified(&path.resource_dir()?).join("bin");
            let has_deno = bin.join(paths::exe("deno")).exists();
            paths::init(paths::Paths {
                bin,
                data: path.app_local_data_dir()?,
                config: path.app_config_dir()?,
                temp: std::env::temp_dir().join("ClipDownloader"),
                downloads: path.download_dir().unwrap_or_else(|_| home.join("Downloads")),
                has_deno,
            });
            settings::load();
            engine::resolve();

            // Start prefetching a supported clipboard link immediately in parallel with WebView startup.
            let clip = app
                .clipboard()
                .read_text()
                .ok()
                .map(|t| t.trim().to_string())
                .filter(|t| !t.is_empty() && t.len() <= 500)
                .and_then(|text| inspect_inner(app.handle(), &text, true).map(|info| ClipInit { text, info }));

            let init_json = serde_json::to_string(&build_init_info(app.handle(), clip))?.replace("</", "<\\/");
            let win_cfg = &app.config().app.windows[0];
            let mut builder = WebviewWindowBuilder::from_config(app.handle(), win_cfg)?
                .initialization_script(&format!("window.__INIT__ = {init_json};"));
            if let Some(bg) = system_bg_color() {
                // Exact OS light/dark --bg color prevents any white flash while showing the native window immediately.
                builder = builder.background_color(bg).visible(true);
            }
            builder.build()?;

            // The page shows the window once it has drawn; this is a fallback in case its script fails.
            let handle = app.handle().clone();
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_secs(2));
                if let Some(w) = handle.get_webview_window("main") {
                    if !w.is_visible().unwrap_or(true) {
                        let _ = w.show();
                    }
                }
            });

            // Defer disk/network housekeeping and background warmup until startup and initial user actions settle.
            let handle = app.handle().clone();
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_secs(3));
                cleanup::run(&settings::get().folder, started);
                if JOB.lock().unwrap().is_none() && PREFETCH.lock().unwrap().is_none() {
                    let exe = engine::exe_path();
                    if exe.exists() {
                        let _ = process::run(&exe, &["--version".into()], None, &|_| {}, &|_| {});
                    }
                    if settings::get().encoder.is_none() {
                        let _ = encoders::detect();
                    }
                }
                if updater::is_due() && JOB.lock().unwrap().is_none() && updater::check_and_update() {
                    let _ = handle.emit("engine", engine::version());
                }
            });
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                if JOB.lock().unwrap().is_some() {
                    api.prevent_close();
                    let _ = window.emit("confirm-close", ());
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            init_state,
            current_prefetch,
            inspect,
            save_settings,
            start_download,
            cancel_download,
            reveal,
            open_folder,
            open_log,
            quit_app
        ])
        .build(tauri::generate_context!())
        .expect("error while building Clip Downloader");
    app.run(|_, event| {
        if let RunEvent::Exit = event {
            shutdown();
        }
    });
}
