use crate::ffmpeg::apply_background_flags;
use serde::Deserialize;
use std::process::{Command, Stdio};

#[derive(Deserialize)]
struct GhRelease {
    tag_name: String,
    body: Option<String>,
    assets: Option<Vec<GhAsset>>,
}

#[derive(Deserialize)]
struct GhAsset {
    name: String,
    browser_download_url: String,
}

#[derive(Clone, Debug)]
pub struct UpdateCheckResult {
    pub has_update: bool,
    pub latest_version: String,
    pub download_url: String,
    pub notes: String,
}

fn parse_semver(v: &str) -> (u32, u32, u32) {
    let clean = v.trim().trim_start_matches('v');
    let mut parts = clean.split('.');
    let maj = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    let min = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    let pat = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    (maj, min, pat)
}

pub fn check_github_update(repo_slug: &str, current_version: &str) -> Result<UpdateCheckResult, String> {
    let slug = repo_slug.trim().trim_matches('/');
    if !slug.contains('/') {
        return Err("Enter GitHub repo as owner/repo".to_string());
    }
    let url = format!("https://api.github.com/repos/{slug}/releases/latest");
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
        return Err("No published release found or network unavailable.".to_string());
    }

    let release: GhRelease = serde_json::from_slice(&out.stdout)
        .map_err(|_| "Failed to parse GitHub release metadata.".to_string())?;

    let latest_ver = release.tag_name.clone();
    let has_update = parse_semver(&latest_ver) > parse_semver(current_version);
    let download_url = release
        .assets
        .unwrap_or_default()
        .into_iter()
        .find(|a| a.name.eq_ignore_ascii_case("JioDive_SBS_Studio.exe"))
        .map(|a| a.browser_download_url)
        .unwrap_or_default();

    let notes = release
        .body
        .unwrap_or_default()
        .lines()
        .take(4)
        .collect::<Vec<_>>()
        .join(" ");

    Ok(UpdateCheckResult {
        has_update: has_update && !download_url.is_empty(),
        latest_version: latest_ver,
        download_url,
        notes,
    })
}

pub fn download_and_apply_update(download_url: &str) -> Result<(), String> {
    let current_exe = std::env::current_exe()
        .map_err(|e| format!("Cannot locate current executable: {e}"))?;
    let temp_exe = std::env::temp_dir().join("JioDive_SBS_Studio_update.exe");

    let ps_dl = format!(
        "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; \
         Invoke-WebRequest -Uri '{download_url}' -OutFile '{}'",
        temp_exe.display()
    );
    let mut dl_cmd = Command::new("powershell");
    apply_background_flags(&mut dl_cmd);
    let status = dl_cmd
        .args(["-NoProfile", "-Command", &ps_dl])
        .status()
        .map_err(|e| format!("Download failed: {e}"))?;

    if !status.success() || !temp_exe.is_file() {
        return Err("Failed to download update binary from GitHub.".to_string());
    }

    // Self-replace after current process exits, then relaunch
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
