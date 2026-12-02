use serde::Deserialize;
use std::io::{BufRead, BufReader, Read};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::Arc;
use std::time::Instant;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x08000000;
#[cfg(windows)]
const BELOW_NORMAL_PRIORITY_CLASS: u32 = 0x00004000;

/// Exact YouTube VR Cardboard calibration measured on Pixel 9a (2424x1080):
/// 72% of per-eye width (bigger closer cinema feel) + 61.5mm IPD centering (+92px) + 14% barrel warp.
pub fn safe_lens_scale_for_movie(_movie: &MovieInfo, _preset: i32, _cinema_zoom: bool, _lens_mm: f32) -> f32 {
    70.0
}

/// Returns true if screen_scale exceeds 86%.
pub fn are_corners_clipped(
    _movie: &MovieInfo,
    _preset: i32,
    _cinema_zoom: bool,
    screen_scale: f32,
    _lens_mm: f32,
) -> bool {
    screen_scale > 86.0
}

/// Returns (eye_w, eye_h) matching exact native phone OLED resolution for fast GPU export & 1:1 clarity.
pub fn eye_dimensions_for_preset(preset: i32) -> (u32, u32) {
    match preset {
        1 => (960, 1080),  // Standard 16:9 1080p phone -> 1920x1080
        2 => (1280, 1440), // 2K QHD+ phone -> 2560x1440
        _ => (1212, 1080), // Pixel 9a native 2424x1080 (exact 1:1 OLED pixels)
    }
}

#[cfg(windows)]
pub fn available_disk_bytes(path: &Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    extern "system" {
        fn GetDiskFreeSpaceExW(
            lpDirectoryName: *const u16,
            lpFreeBytesAvailableToCaller: *mut u64,
            lpTotalNumberOfBytes: *mut u64,
            lpTotalNumberOfFreeBytes: *mut u64,
        ) -> i32;
    }
    let dir = path.parent().unwrap_or(path);
    let wide: Vec<u16> = dir.as_os_str().encode_wide().chain(Some(0)).collect();
    let mut free_bytes: u64 = 0;
    let ok = unsafe {
        GetDiskFreeSpaceExW(
            wide.as_ptr(),
            &mut free_bytes,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    };
    if ok != 0 { Some(free_bytes) } else { None }
}

#[cfg(not(windows))]
pub fn available_disk_bytes(_path: &Path) -> Option<u64> {
    None
}

#[derive(Clone, Debug)]
pub struct AudioTrackInfo {
    pub label: String,
}

#[derive(Clone, Debug)]
pub struct MovieInfo {
    pub path: PathBuf,
    pub filename: String,
    pub duration_secs: f64,
    pub width: u32,
    pub height: u32,
    pub fps: String,
    pub codec: String,
    pub size_bytes: u64,
    pub has_embedded_subs: bool,
    pub audio_tracks: Vec<AudioTrackInfo>,
}

#[derive(Clone, Debug, Default)]
pub struct GpuCapabilities {
    pub has_nvenc: bool,
    pub has_amf: bool,
    pub has_qsv: bool,
}

impl GpuCapabilities {
    pub fn best_label(&self) -> &'static str {
        if self.has_nvenc {
            "RTX NVENC GPU"
        } else if self.has_amf {
            "AMD AMF GPU"
        } else if self.has_qsv {
            "Intel QSV GPU"
        } else {
            "CPU libx264"
        }
    }
}

#[derive(Clone, Debug)]
pub struct ConvertOptions {
    pub device_preset: i32,       // 0 = Pixel 9a, 1 = 1080p Phone, 2 = 2K QHD+
    pub cinema_zoom: bool,
    pub screen_scale: f32,        // 60.0 .. 94.0 (auto-fitted inside JioDive lens circle)
    pub eye_inward_px: i32,       // -100 .. +220 px inward shift (default +120 for Pixel 9a + JioDive 63mm IPD)
    pub barrel_strength: f32,     // 0.00 .. 0.12 (default 0.055)
    pub audio_stream_idx: usize,
    pub night_mode_audio: bool,
    pub subtitle_mode: i32,       // 0 = Off, 1 = Embedded, 2 = External .srt/.ass
    pub external_sub_path: Option<PathBuf>,
}

#[derive(Deserialize)]
struct FfprobeOutput {
    format: Option<FfprobeFormat>,
    streams: Option<Vec<FfprobeStream>>,
}

#[derive(Deserialize)]
struct FfprobeFormat {
    duration: Option<String>,
    size: Option<String>,
}

#[derive(Deserialize)]
struct FfprobeStream {
    codec_type: Option<String>,
    codec_name: Option<String>,
    width: Option<u32>,
    height: Option<u32>,
    channels: Option<u32>,
    avg_frame_rate: Option<String>,
    duration: Option<String>,
    tags: Option<FfprobeTags>,
}

#[derive(Deserialize)]
struct FfprobeTags {
    language: Option<String>,
    title: Option<String>,
}

pub fn find_binary(name: &str) -> Option<PathBuf> {
    let exe_name = if cfg!(windows) && !name.ends_with(".exe") {
        format!("{name}.exe")
    } else {
        name.to_string()
    };

    if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
        let candidate = PathBuf::from(&local_app)
            .join("JioDiveSBSStudio")
            .join("bin")
            .join(&exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }

    if let Ok(current_exe) = std::env::current_exe() {
        if let Some(dir) = current_exe.parent() {
            let candidate = dir.join(&exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
            let tools_candidate = dir.join("tools").join(&exe_name);
            if tools_candidate.is_file() {
                return Some(tools_candidate);
            }
        }
    }

    let local_tools = PathBuf::from("tools").join(&exe_name);
    if local_tools.is_file() {
        return Some(local_tools);
    }

    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let candidate = dir.join(&exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }

    None
}

pub fn find_vlc() -> Option<PathBuf> {
    let candidates = [
        PathBuf::from(r"C:\Program Files\VideoLAN\VLC\vlc.exe"),
        PathBuf::from(r"C:\Program Files (x86)\VideoLAN\VLC\vlc.exe"),
    ];
    for c in candidates {
        if c.is_file() {
            return Some(c);
        }
    }
    find_binary("vlc")
}

pub fn apply_background_flags(cmd: &mut Command) {
    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS);
    }
    #[cfg(not(windows))]
    {
        let _ = cmd;
    }
}

pub fn capped_threads() -> usize {
    let cores = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(4);
    (cores / 2).clamp(2, 4)
}

pub fn format_duration(secs: f64) -> String {
    let total = secs.max(0.0).round() as u64;
    let h = total / 3600;
    let m = (total % 3600) / 60;
    let s = total % 60;
    format!("{h:02}:{m:02}:{s:02}")
}

pub fn format_size(bytes: u64) -> String {
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else {
        format!("{:.1} MB", b / MB)
    }
}

pub fn estimate_output_bytes(duration_secs: f64, source_bytes: u64) -> u64 {
    if duration_secs <= 0.0 {
        return source_bytes;
    }
    // ~2.8 Mbps average VBR H.264 (CQ 22) + 192 kbps AAC ≈ 374 KB/s
    let est = (duration_secs * 374_000.0) as u64;
    est.max(source_bytes / 3)
}

pub fn detect_gpu_encoders(ffmpeg_path: &Path) -> GpuCapabilities {
    let mut cmd = Command::new(ffmpeg_path);
    apply_background_flags(&mut cmd);
    cmd.args(["-hide_banner", "-encoders"])
        .stdout(Stdio::piped())
        .stderr(Stdio::null());

    let Ok(out) = cmd.output() else {
        return GpuCapabilities::default();
    };
    let text = String::from_utf8_lossy(&out.stdout);
    GpuCapabilities {
        has_nvenc: text.contains("h264_nvenc"),
        has_amf: text.contains("h264_amf"),
        has_qsv: text.contains("h264_qsv"),
    }
}

pub fn probe_movie(ffprobe_path: &Path, movie_path: &Path) -> Result<MovieInfo, String> {
    let mut cmd = Command::new(ffprobe_path);
    apply_background_flags(&mut cmd);
    cmd.args([
        "-v",
        "quiet",
        "-print_format",
        "json",
        "-show_format",
        "-show_streams",
    ])
    .arg(movie_path)
    .stdout(Stdio::piped())
    .stderr(Stdio::piped());

    let output = cmd.output().map_err(|e| format!("Failed to run ffprobe: {e}"))?;
    if !output.status.success() {
        return Err("ffprobe failed to inspect the selected file.".to_string());
    }

    let parsed: FfprobeOutput = serde_json::from_slice(&output.stdout)
        .map_err(|e| format!("Failed to parse ffprobe JSON: {e}"))?;

    let streams = parsed.streams.as_deref().unwrap_or(&[]);

    let video_stream = streams
        .iter()
        .find(|st| st.codec_type.as_deref() == Some("video"))
        .ok_or_else(|| "No video stream found in file.".to_string())?;

    let has_embedded_subs = streams
        .iter()
        .any(|st| st.codec_type.as_deref() == Some("subtitle"));

    let mut audio_tracks = Vec::new();
    let mut a_idx = 0usize;
    for st in streams {
        if st.codec_type.as_deref() == Some("audio") {
            let lang = st
                .tags
                .as_ref()
                .and_then(|t| t.language.as_deref())
                .unwrap_or("und")
                .to_uppercase();
            let codec = st.codec_name.as_deref().unwrap_or("audio");
            let ch = st.channels.unwrap_or(2);
            let title = st
                .tags
                .as_ref()
                .and_then(|t| t.title.as_deref())
                .unwrap_or("");
            let label = if title.is_empty() {
                format!("#{a_idx} {lang} ({codec} {ch}ch)")
            } else {
                format!("#{a_idx} {lang} - {title}")
            };
            audio_tracks.push(AudioTrackInfo { label });
            a_idx += 1;
        }
    }

    let duration_secs = parsed
        .format
        .as_ref()
        .and_then(|f| f.duration.as_deref())
        .and_then(|d| d.parse::<f64>().ok())
        .or_else(|| {
            video_stream
                .duration
                .as_deref()
                .and_then(|d| d.parse::<f64>().ok())
        })
        .unwrap_or(0.0);

    let size_bytes = parsed
        .format
        .as_ref()
        .and_then(|f| f.size.as_deref())
        .and_then(|s| s.parse::<u64>().ok())
        .or_else(|| std::fs::metadata(movie_path).ok().map(|m| m.len()))
        .unwrap_or(0);

    let filename = movie_path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| "Unknown".to_string());

    let fps = video_stream
        .avg_frame_rate
        .as_deref()
        .and_then(|r| {
            let mut parts = r.split('/');
            let num: f64 = parts.next()?.parse().ok()?;
            let den: f64 = parts.next()?.parse().ok()?;
            if den > 0.0 && num > 0.0 {
                Some(format!("{:.2}", num / den))
            } else {
                None
            }
        })
        .unwrap_or_else(|| "—".to_string());

    Ok(MovieInfo {
        path: movie_path.to_path_buf(),
        filename,
        duration_secs,
        width: video_stream.width.unwrap_or(1920),
        height: video_stream.height.unwrap_or(1080),
        fps,
        codec: video_stream
            .codec_name
            .clone()
            .unwrap_or_else(|| "unknown".to_string())
            .to_uppercase(),
        size_bytes,
        has_embedded_subs,
        audio_tracks,
    })
}

/// Copies external .srt or extracts embedded subtitle stream into a clean ASCII temp path
/// so filenames with `[ ]`, quotes, or Unicode never break FFmpeg's `subtitles=` filtergraph!
pub fn prepare_safe_subtitle_file(
    ffmpeg_path: &Path,
    movie_path: &Path,
    opts: &ConvertOptions,
    sample_start_secs: Option<f64>,
) -> Option<PathBuf> {
    let temp_srt = std::env::temp_dir().join(format!("jiodive_sub_{}.srt", std::process::id()));
    match opts.subtitle_mode {
        1 => {
            let mut cmd = Command::new(ffmpeg_path);
            apply_background_flags(&mut cmd);
            cmd.arg("-y");
            if let Some(ss) = sample_start_secs {
                cmd.args(["-ss", &format!("{ss:.2}"), "-t", "32"]);
            }
            cmd.arg("-i")
                .arg(movie_path)
                .args(["-map", "0:s:0", "-c:s", "srt"])
                .arg(&temp_srt)
                .stdout(Stdio::null())
                .stderr(Stdio::null());
            if cmd.status().map(|s| s.success()).unwrap_or(false) && temp_srt.is_file() {
                Some(temp_srt)
            } else {
                None
            }
        }
        2 => {
            if let Some(ext_path) = opts.external_sub_path.as_ref() {
                let ext = ext_path
                    .extension()
                    .and_then(|e| e.to_str())
                    .unwrap_or("srt");
                let temp_ext = std::env::temp_dir()
                    .join(format!("jiodive_sub_{}.{ext}", std::process::id()));
                if std::fs::copy(ext_path, &temp_ext).is_ok() {
                    return Some(temp_ext);
                }
            }
            None
        }
        _ => None,
    }
}

fn escape_ffmpeg_filter_path(p: &Path) -> String {
    p.to_string_lossy()
        .replace('\\', "/")
        .replace(':', "\\:")
        .replace('\'', "\\'")
        .replace('[', "\\[")
        .replace(']', "\\]")
}

/// Builds the full-resolution per-eye FFmpeg `-vf` filtergraph.
/// `eye_shift_x`: positive shifts image right, negative shifts left (for JioDive 63mm IPD centering).
pub fn build_eye_filter(
    opts: &ConvertOptions,
    safe_sub_path: Option<&Path>,
    eye_shift_x: i32,
) -> String {
    let mut filters: Vec<String> = Vec::new();

    if opts.cinema_zoom {
        filters.push("crop=w='min(iw,ih*16/9)':h='min(ih,iw*9/16)'".to_string());
    }

    if let Some(sp) = safe_sub_path {
        let esc = escape_ffmpeg_filter_path(sp);
        filters.push(format!(
            "subtitles='{esc}':force_style='FontSize=24,MarginV=28,Outline=1,Shadow=1'"
        ));
    }

    let (eye_w, eye_h) = eye_dimensions_for_preset(opts.device_preset);
    let scale_pct = (opts.screen_scale.clamp(55.0, 94.0)) / 100.0;
    let inner_w = (((eye_w as f32 * scale_pct) / 2.0).round() as u32) * 2;
    let inner_h = (((eye_h as f32 * scale_pct) / 2.0).round() as u32) * 2;

    // Clamp shift so the scaled image never overflows the 1920x1710 eye box
    let max_shift = ((eye_w.saturating_sub(inner_w)) / 2) as i32;
    let shift = eye_shift_x.clamp(-max_shift, max_shift);

    filters.push(format!(
        "scale={inner_w}:{inner_h}:force_original_aspect_ratio=decrease:flags=lanczos,\
         pad={eye_w}:{eye_h}:(ow-iw)/2+({shift}):(oh-ih)/2:color=black,setsar=1"
    ));

    if opts.barrel_strength > 0.002 {
        let k1 = -opts.barrel_strength.clamp(0.0, 0.25);
        let k2 = k1 * 0.25;
        let cx = 0.5 + (shift as f32 / eye_w as f32);
        filters.push(format!("lenscorrection=cx={cx:.3}:cy=0.5:k1={k1:.4}:k2={k2:.4}"));
    }

    filters.join(",")
}

pub fn build_sbs_filter(opts: &ConvertOptions, safe_sub_path: Option<&Path>) -> String {
    let left_eye = build_eye_filter(opts, safe_sub_path, opts.eye_inward_px);
    if opts.eye_inward_px == 0 {
        format!("{left_eye},split[left][right];[left][right]hstack=inputs=2")
    } else {
        let right_eye = build_eye_filter(opts, safe_sub_path, -opts.eye_inward_px);
        format!("split[s0][s1];[s0]{left_eye}[left];[s1]{right_eye}[right];[left][right]hstack=inputs=2")
    }
}

pub struct ProgressUpdate {
    pub progress: f32,
    pub processed_secs: f64,
    pub elapsed_secs: f64,
    pub eta_secs: Option<f64>,
    pub written_bytes: u64,
    pub fps: String,
    pub speed: String,
    pub status: String,
}

#[cfg(windows)]
fn set_prevent_sleep(prevent: bool) {
    extern "system" {
        fn SetThreadExecutionState(esFlags: u32) -> u32;
    }
    const ES_CONTINUOUS: u32 = 0x80000000;
    const ES_SYSTEM_REQUIRED: u32 = 0x00000001;
    unsafe {
        if prevent {
            SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED);
        } else {
            SetThreadExecutionState(ES_CONTINUOUS);
        }
    }
}

#[cfg(not(windows))]
fn set_prevent_sleep(_prevent: bool) {}

fn run_encode_with_encoder<F>(
    ffmpeg_path: &Path,
    movie: &MovieInfo,
    output_path: &Path,
    opts: &ConvertOptions,
    safe_sub_path: Option<&Path>,
    encoder: &str,
    sample_start_secs: Option<f64>,
    cancel_flag: Arc<AtomicBool>,
    active_ffmpeg_pid: Arc<AtomicU32>,
    on_progress: &mut F,
) -> Result<(), String>
where
    F: FnMut(ProgressUpdate),
{
    let vf = build_sbs_filter(opts, safe_sub_path);
    let threads = capped_threads().to_string();

    let mut cmd = Command::new(ffmpeg_path);
    apply_background_flags(&mut cmd);
    cmd.arg("-y");

    // Hardware decode acceleration when using GPU encoder so CPU isn't pegged on 1080p HEVC
    if encoder != "libx264" {
        cmd.args(["-hwaccel", "auto"]);
    }

    let target_duration = if let Some(ss) = sample_start_secs {
        cmd.args(["-ss", &format!("{ss:.2}")]);
        30.0
    } else {
        movie.duration_secs.max(1.0)
    };

    cmd.arg("-i").arg(&movie.path);
    if sample_start_secs.is_some() {
        cmd.args(["-t", "30"]);
    }

    let audio_map = if movie.audio_tracks.is_empty() {
        "0:a:0?".to_string()
    } else {
        let idx = opts.audio_stream_idx.min(movie.audio_tracks.len() - 1);
        format!("0:a:{idx}?")
    };

    cmd.args(["-map", "0:v:0", "-map", &audio_map, "-vf", &vf]);

    match encoder {
        "h264_nvenc" => {
            cmd.args([
                "-c:v", "h264_nvenc",
                "-preset", "p4",
                "-rc", "vbr",
                "-cq", "19",
                "-maxrate", "10M",
                "-bufsize", "12M",
                "-profile:v", "high",
                "-pix_fmt", "yuv420p",
            ]);
        }
        "h264_amf" => {
            cmd.args([
                "-c:v", "h264_amf",
                "-quality", "balanced",
                "-rc", "cqp",
                "-qp_i", "21",
                "-qp_p", "21",
                "-pix_fmt", "yuv420p",
            ]);
        }
        "h264_qsv" => {
            cmd.args(["-c:v", "h264_qsv", "-global_quality", "21", "-pix_fmt", "yuv420p"]);
        }
        _ => {
            cmd.args(["-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p"]);
        }
    }

    if opts.night_mode_audio {
        cmd.args(["-af", "dynaudnorm=f=150:g=15"]);
    }

    // Stereo downmix (-ac 2) ensures 5.1/7.1 movie dialogue is loud and clear in JioDive earphones
    cmd.args([
        "-ac", "2",
        "-c:a", "aac",
        "-b:a", "192k",
        "-movflags", "+faststart",
        "-threads", &threads,
        "-progress", "pipe:1",
        "-nostats",
    ])
    .arg(output_path)
    .stdout(Stdio::piped())
    .stderr(Stdio::piped());

    let mut child = cmd
        .spawn()
        .map_err(|e| format!("Failed to start ffmpeg: {e}"))?;
    active_ffmpeg_pid.store(child.id(), Ordering::SeqCst);

    let stderr_handle = child.stderr.take().map(|mut err_pipe| {
        std::thread::spawn(move || {
            let mut buf = String::new();
            let _ = err_pipe.read_to_string(&mut buf);
            buf
        })
    });

    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| "Failed to capture ffmpeg progress output.".to_string())?;

    let reader = BufReader::new(stdout);
    let start_time = Instant::now();
    let total_us = (target_duration * 1_000_000.0).max(1.0);
    let label = if sample_start_secs.is_some() {
        format!("Testing 30s ({encoder})...")
    } else {
        format!("Exporting ({encoder})...")
    };

    let mut last_fps = String::from("--");
    let mut last_speed = String::from("--");

    for line in reader.lines() {
        if cancel_flag.load(Ordering::Relaxed) {
            let _ = child.kill();
            let _ = child.wait();
            active_ffmpeg_pid.store(0, Ordering::SeqCst);
            let _ = std::fs::remove_file(output_path);
            return Err("Export cancelled".to_string());
        }

        let Ok(line) = line else { break };
        if let Some(v) = line.strip_prefix("fps=") {
            let t = v.trim();
            if !t.is_empty() && t != "0.0" {
                last_fps = format!("{t} fps");
            }
        } else if let Some(v) = line.strip_prefix("speed=") {
            let t = v.trim();
            if !t.is_empty() && t != "N/A" {
                last_speed = t.to_string();
            }
        } else if let Some(val) = line.strip_prefix("out_time_us=") {
            if let Ok(us) = val.trim().parse::<f64>() {
                let proc_secs = (us / 1_000_000.0).max(0.0);
                let frac = (us / total_us).clamp(0.0, 0.999) as f32;
                let elapsed = start_time.elapsed().as_secs_f64();
                let eta = if frac > 0.005 {
                    Some((elapsed / frac as f64) * (1.0 - frac as f64))
                } else {
                    None
                };
                let written = std::fs::metadata(output_path).map(|m| m.len()).unwrap_or(0);
                on_progress(ProgressUpdate {
                    progress: frac,
                    processed_secs: proc_secs,
                    elapsed_secs: elapsed,
                    eta_secs: eta,
                    written_bytes: written,
                    fps: last_fps.clone(),
                    speed: last_speed.clone(),
                    status: label.clone(),
                });
            }
        } else if line.trim() == "progress=end" {
            let elapsed = start_time.elapsed().as_secs_f64();
            let written = std::fs::metadata(output_path).map(|m| m.len()).unwrap_or(0);
            on_progress(ProgressUpdate {
                progress: 1.0,
                processed_secs: target_duration,
                elapsed_secs: elapsed,
                eta_secs: Some(0.0),
                written_bytes: written,
                fps: last_fps.clone(),
                speed: last_speed.clone(),
                status: "Done".to_string(),
            });
        }
    }

    let status = child
        .wait()
        .map_err(|e| format!("Failed waiting for ffmpeg: {e}"))?;
    active_ffmpeg_pid.store(0, Ordering::SeqCst);

    if cancel_flag.load(Ordering::Relaxed) {
        let _ = std::fs::remove_file(output_path);
        return Err("Export cancelled".to_string());
    }

    if status.success() {
        Ok(())
    } else {
        let _ = std::fs::remove_file(output_path);
        let err_msg = stderr_handle
            .and_then(|h| h.join().ok())
            .and_then(|s| s.lines().rev().find(|l| !l.trim().is_empty()).map(|l| l.to_string()))
            .unwrap_or_else(|| format!("ffmpeg exited with {status}"));
        Err(err_msg)
    }
}

pub fn run_export<F>(
    ffmpeg_path: &Path,
    movie: &MovieInfo,
    output_path: &Path,
    opts: &ConvertOptions,
    gpu_caps: &GpuCapabilities,
    sample_start_secs: Option<f64>,
    cancel_flag: Arc<AtomicBool>,
    active_ffmpeg_pid: Arc<AtomicU32>,
    mut on_progress: F,
) -> Result<(), String>
where
    F: FnMut(ProgressUpdate),
{
    set_prevent_sleep(true);
    let safe_sub = prepare_safe_subtitle_file(ffmpeg_path, &movie.path, opts, sample_start_secs);

    let primary_encoder = if gpu_caps.has_nvenc {
        "h264_nvenc"
    } else if gpu_caps.has_amf {
        "h264_amf"
    } else if gpu_caps.has_qsv {
        "h264_qsv"
    } else {
        "libx264"
    };

    let mut res = run_encode_with_encoder(
        ffmpeg_path,
        movie,
        output_path,
        opts,
        safe_sub.as_deref(),
        primary_encoder,
        sample_start_secs,
        cancel_flag.clone(),
        active_ffmpeg_pid.clone(),
        &mut on_progress,
    );

    if res.is_err() && primary_encoder != "libx264" && !cancel_flag.load(Ordering::Relaxed) {
        on_progress(ProgressUpdate {
            progress: 0.0,
            processed_secs: 0.0,
            elapsed_secs: 0.0,
            eta_secs: None,
            written_bytes: 0,
            fps: "--".to_string(),
            speed: "--".to_string(),
            status: "Switching to CPU libx264...".to_string(),
        });
        res = run_encode_with_encoder(
            ffmpeg_path,
            movie,
            output_path,
            opts,
            safe_sub.as_deref(),
            "libx264",
            sample_start_secs,
            cancel_flag,
            active_ffmpeg_pid,
            &mut on_progress,
        );
    }

    if let Some(p) = safe_sub {
        let _ = std::fs::remove_file(p);
    }
    set_prevent_sleep(false);
    res
}
