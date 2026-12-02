use crate::ffmpeg::{apply_background_flags, format_size};
use serde::Deserialize;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

const GITHUB_REPO_SLUG: &str = "aryan4502/jiodive-sbs-studio";

#[derive(Deserialize)]
struct GhRelease {
    tag_name: String,
    body: Option<String>,
    assets: Option<Vec<GhAsset>>,
}

#[derive(Deserialize)]
struct GhAsset {
    name: String,
    size: Option<u64>,
    browser_download_url: String,
}

#[derive(Clone, Debug)]
pub struct UpdateCheckResult {
    pub has_update: bool,
    pub latest_version: String,
    pub size_bytes: u64,
    pub download_url: String,
    pub notes: String,
}

pub struct DownloadProgress {
    pub progress: f32,
    pub status: String,
}

fn parse_semver(v: &str) -> (u32, u32, u32) {
    let clean = v.trim().trim_start_matches('v');
    let mut parts = clean.split('.');
    let maj = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    let min = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    let pat = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    (maj, min, pat)
}

pub fn check_github_update(current_version: &str) -> Result<UpdateCheckResult, String> {
    let url = format!("https://api.github.com/repos/{GITHUB_REPO_SLUG}/releases/latest");
    let ps = format!(
        "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; \
         $resp = Invoke-RestMethod -Uri '{url}' -Headers @{{'User-Agent'='JioDive-SBS-Studio'}}; \
         $resp | ConvertTo-Json -Depth 4 -Compress"
    );

    let mut cmd = Command::new("powershell");
    apply_background_flags(&mut cmd);
    cmd.args(["-NoProfile", "-Command", &ps])
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let out = cmd
        .output()
        .map_err(|e| format!("Update check failed: {e}"))?;
    if !out.status.success() {
        return Err("Unable to reach update server.".to_string());
    }

    let release: GhRelease = serde_json::from_slice(&out.stdout)
        .map_err(|_| "Failed to parse release metadata.".to_string())?;

    let latest_ver = release.tag_name.clone();
    let has_update = parse_semver(&latest_ver) > parse_semver(current_version);
    let asset = release
        .assets
        .unwrap_or_default()
        .into_iter()
        .find(|a| a.name.eq_ignore_ascii_case("JioDive_SBS_Studio.exe"));

    let (download_url, size_bytes) = match asset {
        Some(a) => (a.browser_download_url, a.size.unwrap_or(0)),
        None => (String::new(), 0),
    };

    let notes = release
        .body
        .unwrap_or_default()
        .lines()
        .map(|l| l.trim())
        .filter(|l| !l.is_empty())
        .take(5)
        .collect::<Vec<_>>()
        .join(" • ");

    Ok(UpdateCheckResult {
        has_update: has_update && !download_url.is_empty(),
        latest_version: latest_ver,
        size_bytes,
        download_url,
        notes,
    })
}

pub fn download_and_apply_update<F>(
    download_url: &str,
    total_bytes: u64,
    mut on_progress: F,
) -> Result<(), String>
where
    F: FnMut(DownloadProgress),
{
    let current_exe = std::env::current_exe()
        .map_err(|e| format!("Cannot locate current executable: {e}"))?;
    let temp_exe = std::env::temp_dir().join("JioDive_SBS_Studio_update.exe");
    let _ = std::fs::remove_file(&temp_exe);

    let ps_dl = format!(
        "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; \
         $ProgressPreference = 'SilentlyContinue'; \
         Invoke-WebRequest -Uri '{download_url}' -OutFile '{}'",
        temp_exe.display()
    );
    let mut dl_cmd = Command::new("powershell");
    apply_background_flags(&mut dl_cmd);
    let mut child = dl_cmd
        .args(["-NoProfile", "-Command", &ps_dl])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|e| format!("Download failed: {e}"))?;

    let start = Instant::now();
    loop {
        if let Ok(Some(status)) = child.try_wait() {
            if !status.success() || !temp_exe.is_file() {
                return Err("Failed to download update package.".to_string());
            }
            break;
        }
        let downloaded = std::fs::metadata(&temp_exe).map(|m| m.len()).unwrap_or(0);
        let elapsed = start.elapsed().as_secs_f64().max(0.1);
        let speed_mb_s = (downloaded as f64 / (1024.0 * 1024.0)) / elapsed;
        let frac = if total_bytes > 0 {
            (downloaded as f32 / total_bytes as f32).clamp(0.0, 0.99)
        } else {
            0.0
        };
        let pct = frac * 100.0;
        let total_str = if total_bytes > 0 {
            format_size(total_bytes)
        } else {
            "?".to_string()
        };
        on_progress(DownloadProgress {
            progress: frac,
            status: format!(
                "Downloading: {pct:.1}%  ({} / {total_str})  •  {speed_mb_s:.2} MB/s",
                format_size(downloaded)
            ),
        });
        std::thread::sleep(Duration::from_millis(200));
    }

    on_progress(DownloadProgress {
        progress: 1.0,
        status: "Installing update & restarting...".to_string(),
    });

    let pid = std::process::id();
    let ps_swap = format!(
        "while (Get-Process -Id {pid} -ErrorAction SilentlyContinue) {{ Start-Sleep -Milliseconds 200 }}; \
         Copy-Item -Force '{}' '{}'; \
         Remove-Item -Force '{}' -ErrorAction SilentlyContinue; \
         Start-Process '{}'",
        temp_exe.display(),
        current_exe.display(),
        temp_exe.display(),
        current_exe.display()
    );

    let mut swap_cmd = Command::new("powershell");
    apply_background_flags(&mut swap_cmd);
    swap_cmd
        .args(["-NoProfile", "-WindowStyle", "Hidden", "-Command", &ps_swap])
        .spawn()
        .map_err(|e| format!("Failed to launch updater: {e}"))?;

    std::process::exit(0);
}
