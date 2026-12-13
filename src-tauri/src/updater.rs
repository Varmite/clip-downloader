//! Keeps yt-dlp current: sites change often, and a newer yt-dlp usually fixes broken downloads.
use crate::{engine, paths, process, settings};
use flate2::read::DeflateDecoder;
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io;
#[cfg(unix)]
use std::io::Read;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

static RUNNING: AtomicBool = AtomicBool::new(false);
const USER_AGENT: &str = "ClipDownloader";

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

pub fn is_due() -> bool {
    now().saturating_sub(settings::get().last_update_check) > 12 * 3600
}

/// The unpacked (--onedir) yt-dlp release archive for this platform, avoiding --onefile temp extraction on every run.
fn asset() -> Option<&'static str> {
    if cfg!(windows) {
        Some("yt-dlp_win.zip")
    } else if cfg!(target_os = "macos") {
        Some("yt-dlp_macos.zip")
    } else if cfg!(all(target_os = "linux", target_arch = "x86_64")) {
        Some("yt-dlp_linux.zip")
    } else if cfg!(all(target_os = "linux", target_arch = "aarch64")) {
        Some("yt-dlp_linux_aarch64.zip")
    } else {
        None
    }
}

/// Installs the latest yt-dlp release if it is newer than ours. Returns true if it did.
pub fn check_and_update() -> bool {
    if RUNNING.swap(true, Ordering::SeqCst) {
        return false;
    }
    settings::update(|s| s.last_update_check = now());
    let updated = install_latest().unwrap_or(false);
    RUNNING.store(false, Ordering::SeqCst);
    updated
}

fn install_latest() -> Result<bool, Box<dyn std::error::Error>> {
    let Some(asset) = asset() else { return Ok(false) };
    let Some(tag) = latest_tag() else { return Ok(false) };
    if tag <= engine::version() {
        return Ok(false);
    }

    let base = format!("https://github.com/yt-dlp/yt-dlp/releases/download/{tag}/");
    let agent = ureq::AgentBuilder::new().user_agent(USER_AGENT).timeout_connect(Duration::from_secs(15)).build();
    let sums = agent.get(&format!("{base}SHA2-256SUMS")).call()?.into_string()?;
    let Some(expected) = sums.lines().find_map(|line| {
        let mut parts = line.split_whitespace();
        let (hash, name) = (parts.next()?, parts.next()?);
        (name == asset).then(|| hash.to_ascii_lowercase())
    }) else {
        return Ok(false);
    };

    let root = paths::get().engine_root();
    let tmp = root.join(format!("{tag}.tmp"));
    let dest = root.join(&tag);
    let _ = fs::remove_dir_all(&tmp);
    fs::create_dir_all(&tmp)?;
    let result = (|| -> Result<bool, Box<dyn std::error::Error>> {
        let archive = tmp.join("yt-dlp.zip");
        let mut reader = agent.get(&format!("{base}{asset}")).call()?.into_reader();
        io::copy(&mut reader, &mut File::create(&archive)?)?;
        if sha256(&archive)? != expected {
            return Ok(false);
        }
        extract_zip(&archive, &tmp)?;
        let _ = fs::remove_file(&archive);

        let bin = tmp.join(paths::exe("yt-dlp"));
        if !bin.exists() {
            for alt in ["yt-dlp_macos", "yt-dlp_linux", "yt-dlp_linux_aarch64"] {
                let candidate = tmp.join(alt);
                if candidate.exists() {
                    fs::rename(candidate, &bin)?;
                    break;
                }
            }
        }
        make_executable(&bin)?;
        // Verify the extracted binary runs and pre-warm OS/AV file caches before swapping it in.
        if !matches!(process::run(&bin, &["--version".into()], None, &|_| {}, &|_| {}), Ok(0)) {
            return Ok(false);
        }
        fs::write(tmp.join("version.txt"), &tag)?;
        let _ = fs::remove_dir_all(&dest);
        fs::rename(&tmp, &dest)?;
        engine::resolve();
        Ok(true)
    })();
    let _ = fs::remove_dir_all(&tmp);
    result
}

fn latest_tag() -> Option<String> {
    let agent = ureq::AgentBuilder::new().redirects(0).user_agent(USER_AGENT).timeout(Duration::from_secs(15)).build();
    let resp = agent.head("https://github.com/yt-dlp/yt-dlp/releases/latest").call().ok()?;
    let location = resp.header("location")?;
    let tag = location.rsplit("/tag/").next()?;
    let valid = !tag.is_empty() && tag.len() <= 16 && tag.chars().all(|c| c.is_ascii_digit() || c == '.');
    valid.then(|| tag.to_string())
}

fn sha256(file: &Path) -> io::Result<String> {
    let mut hasher = Sha256::new();
    io::copy(&mut File::open(file)?, &mut hasher)?;
    Ok(hasher.finalize().iter().map(|b| format!("{b:02x}")).collect())
}

fn u16_le(d: &[u8], at: usize) -> io::Result<u16> {
    let b: [u8; 2] = d.get(at..at + 2).and_then(|s| s.try_into().ok()).ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?;
    Ok(u16::from_le_bytes(b))
}

fn u32_le(d: &[u8], at: usize) -> io::Result<u32> {
    let b: [u8; 4] = d.get(at..at + 4).and_then(|s| s.try_into().ok()).ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?;
    Ok(u32::from_le_bytes(b))
}

fn safe_rel_path(raw: &str) -> io::Result<PathBuf> {
    let mut clean = PathBuf::new();
    for comp in Path::new(raw).components() {
        match comp {
            Component::Normal(p) => clean.push(p),
            Component::CurDir => {}
            _ => return Err(io::Error::new(io::ErrorKind::InvalidData, "unsafe zip path")),
        }
    }
    Ok(clean)
}

/// Extracts a standard Deflate/Store ZIP archive via its Central Directory.
pub(crate) fn extract_zip(archive: &Path, dest: &Path) -> io::Result<()> {
    let data = fs::read(archive)?;
    if data.len() < 22 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "zip too short"));
    }
    let min_eocd = data.len().saturating_sub(65557);
    let eocd = (min_eocd..=data.len() - 22)
        .rev()
        .find(|&i| data[i..i + 4] == [0x50, 0x4b, 0x05, 0x06] && u16_le(&data, i + 20).is_ok_and(|c| i + 22 + c as usize == data.len()))
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "zip EOCD not found"))?;

    let count = u16_le(&data, eocd + 10)? as usize;
    let mut cd = u32_le(&data, eocd + 16)? as usize;

    for _ in 0..count {
        if data.get(cd..cd + 4) != Some(&[0x50, 0x4b, 0x01, 0x02]) {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "bad zip central header"));
        }
        let made_by = u16_le(&data, cd + 4)?;
        let method = u16_le(&data, cd + 10)?;
        let comp_size = u32_le(&data, cd + 20)? as usize;
        let uncomp_size = u32_le(&data, cd + 24)? as usize;
        let name_len = u16_le(&data, cd + 28)? as usize;
        let extra_len = u16_le(&data, cd + 30)? as usize;
        let comment_len = u16_le(&data, cd + 32)? as usize;
        let ext_attr = u32_le(&data, cd + 38)?;
        let lf_off = u32_le(&data, cd + 42)? as usize;

        let raw_name = std::str::from_utf8(
            data.get(cd + 46..cd + 46 + name_len).ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?,
        )
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        cd += 46 + name_len + extra_len + comment_len;

        let rel = safe_rel_path(raw_name)?;
        if rel.as_os_str().is_empty() {
            continue;
        }
        let out_path = dest.join(&rel);
        if raw_name.ends_with('/') || raw_name.ends_with('\\') {
            fs::create_dir_all(&out_path)?;
            continue;
        }
        if let Some(parent) = out_path.parent() {
            fs::create_dir_all(parent)?;
        }

        if data.get(lf_off..lf_off + 4) != Some(&[0x50, 0x4b, 0x03, 0x04]) {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "bad zip local header"));
        }
        let lf_name = u16_le(&data, lf_off + 26)? as usize;
        let lf_extra = u16_le(&data, lf_off + 28)? as usize;
        let start = lf_off + 30 + lf_name + lf_extra;
        let payload = data.get(start..start + comp_size).ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?;

        let unix_mode = if (made_by >> 8) == 3 { ext_attr >> 16 } else { 0 };
        #[cfg(unix)]
        if (unix_mode & 0o170000) == 0o120000 {
            let mut link_bytes = Vec::with_capacity(uncomp_size);
            match method {
                0 => link_bytes.extend_from_slice(payload),
                8 => {
                    DeflateDecoder::new(payload).read_to_end(&mut link_bytes)?;
                }
                _ => return Err(io::Error::new(io::ErrorKind::InvalidData, "unsupported zip method")),
            }
            let target = std::str::from_utf8(&link_bytes).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
            let _ = fs::remove_file(&out_path);
            std::os::unix::fs::symlink(target, &out_path)?;
            continue;
        }

        let mut out_file = File::create(&out_path)?;
        match method {
            0 => io::copy(&mut &*payload, &mut out_file)?,
            8 => io::copy(&mut DeflateDecoder::new(payload), &mut out_file)?,
            _ => return Err(io::Error::new(io::ErrorKind::InvalidData, "unsupported zip method")),
        };
        drop(out_file);
        let _ = (uncomp_size, unix_mode);
        #[cfg(unix)]
        if (unix_mode & 0o111) != 0 {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&out_path, fs::Permissions::from_mode(unix_mode & 0o7777))?;
        }
    }
    Ok(())
}

#[allow(unused_variables)]
pub fn make_executable(file: &Path) -> io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(file, fs::Permissions::from_mode(0o755))?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_traversal_paths() {
        assert!(safe_rel_path("../evil.exe").is_err());
        assert!(safe_rel_path("a/../../evil").is_err());
        assert_eq!(safe_rel_path("./_internal/python3.dll").unwrap(), PathBuf::from("_internal").join("python3.dll"));
    }

    #[test]
    fn extracts_real_onedir_zip_if_provided() {
        let Ok(zip_path) = std::env::var("CLIP_TEST_ZIP") else { return };
        let out = std::env::temp_dir().join(format!("clip-zip-test-{}", crate::stamp()));
        extract_zip(Path::new(&zip_path), &out).expect("extract_zip failed");
        let exe = out.join(paths::exe("yt-dlp"));
        assert!(exe.exists(), "extracted yt-dlp binary missing");
        assert!(out.join("_internal").is_dir(), "extracted _internal dir missing");
        let code = process::run(&exe, &["--version".into()], None, &|_| {}, &|_| {}).expect("run failed");
        assert_eq!(code, 0);
        let _ = fs::remove_dir_all(&out);
    }
}
