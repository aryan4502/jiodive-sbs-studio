use crate::ffmpeg::{apply_background_flags, build_eye_filter, build_sbs_filter, ConvertOptions};
use rodio::{OutputStream, Sink, Source};
use slint::{Image, Rgba8Pixel, SharedPixelBuffer};
use std::io::Read;
use std::path::Path;
use std::process::{ChildStdout, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

pub struct PreviewFrame {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

impl PreviewFrame {
    pub fn into_slint_image(self) -> Image {
        let mut buffer = SharedPixelBuffer::<Rgba8Pixel>::new(self.width, self.height);
        let dest = buffer.make_mut_bytes();
        if dest.len() == self.rgba.len() {
            dest.copy_from_slice(&self.rgba);
        }
        Image::from_rgba8(buffer)
    }
}

fn build_preview_vf(
    opts: &ConvertOptions,
    safe_sub_path: Option<&Path>,
    sbs_mode: bool,
) -> (String, u32, u32) {
    let base_filter = if sbs_mode {
        build_sbs_filter(opts, safe_sub_path)
    } else {
        build_eye_filter(opts, safe_sub_path, 0)
    };

    let (box_w, box_h) = if sbs_mode { (960u32, 428u32) } else { (480u32, 428u32) };
    let fixed_vf = format!(
        "{base_filter},scale={box_w}:{box_h}:force_original_aspect_ratio=decrease:flags=bilinear,\
         pad={box_w}:{box_h}:(ow-iw)/2:(oh-ih)/2:color=#05070B"
    );
    (fixed_vf, box_w, box_h)
}

/// Fast lightweight filter for smooth 12 FPS live playback (runs at preview resolution directly).
fn build_fast_playback_vf(opts: &ConvertOptions, sbs_mode: bool) -> (String, u32, u32) {
    let eye_w = 480u32;
    let eye_h = 428u32;
    let scale_pct = (opts.screen_scale.clamp(55.0, 94.0)) / 100.0;
    let inner_w = (((eye_w as f32 * scale_pct) / 2.0).round() as u32) * 2;
    let inner_h = (((eye_h as f32 * scale_pct) / 2.0).round() as u32) * 2;

    let mut pre = String::new();
    if opts.cinema_zoom {
        pre.push_str("crop=w='min(iw,ih*16/9)':h='min(ih,iw*9/16)',");
    }

    let max_shift = ((eye_w.saturating_sub(inner_w)) / 2) as i32;
    let shift_scale = if opts.device_preset == 3 { 0.25 } else { 0.396 };
    let shift = ((opts.eye_inward_px as f32 * shift_scale).round() as i32).clamp(-max_shift, max_shift);

    if opts.barrel_strength > 0.002 {
        let k1 = -opts.barrel_strength.clamp(0.0, 0.25);
        let k2 = k1 * 0.25;
        let cx = 0.5 + (shift as f32 / eye_w as f32);
        let fast_eye_l = format!(
            "{pre}scale={inner_w}:{inner_h}:force_original_aspect_ratio=decrease:flags=bilinear,\
             pad={eye_w}:{eye_h}:(ow-iw)/2+({shift}):(oh-ih)/2:color=#05070B,lenscorrection=cx={cx:.3}:cy=0.5:k1={k1:.4}:k2={k2:.4}"
        );
        let cx_r = 0.5 - (shift as f32 / eye_w as f32);
        let fast_eye_r = format!(
            "{pre}scale={inner_w}:{inner_h}:force_original_aspect_ratio=decrease:flags=bilinear,\
             pad={eye_w}:{eye_h}:(ow-iw)/2+({}):(oh-ih)/2:color=#05070B,lenscorrection=cx={cx_r:.3}:cy=0.5:k1={k1:.4}:k2={k2:.4}",
            -shift
        );
        if sbs_mode {
            return (format!("split[s0][s1];[s0]{fast_eye_l}[l];[s1]{fast_eye_r}[r];[l][r]hstack=inputs=2,fps=12"), 960, 428);
        } else {
            return (format!("{fast_eye_l},fps=12"), 480, 428);
        }
    }
    if sbs_mode && shift != 0 {
        let left = format!(
            "{pre}scale={inner_w}:{inner_h}:force_original_aspect_ratio=decrease:flags=bilinear,\
             pad={eye_w}:{eye_h}:(ow-iw)/2+({shift}):(oh-ih)/2:color=#05070B"
        );
        let right = format!(
            "{pre}scale={inner_w}:{inner_h}:force_original_aspect_ratio=decrease:flags=bilinear,\
             pad={eye_w}:{eye_h}:(ow-iw)/2+({}):(oh-ih)/2:color=#05070B",
            -shift
        );
        (format!("split[s0][s1];[s0]{left}[l];[s1]{right}[r];[l][r]hstack=inputs=2,fps=12"), 960, 428)
    } else {
        let eye = format!(
            "{pre}scale={inner_w}:{inner_h}:force_original_aspect_ratio=decrease:flags=bilinear,\
             pad={eye_w}:{eye_h}:(ow-iw)/2:(oh-ih)/2:color=#05070B"
        );
        if sbs_mode {
            (format!("{eye},split[l][r];[l][r]hstack=inputs=2,fps=12"), 960, 428)
        } else {
            (format!("{eye},fps=12"), 480, 428)
        }
    }
}

fn run_single_frame_cmd(
    ffmpeg_path: &Path,
    movie_path: &Path,
    timestamp_secs: f64,
    fixed_vf: &str,
    box_w: u32,
    box_h: u32,
) -> Result<PreviewFrame, String> {
    let ts = format!("{:.3}", timestamp_secs.max(0.0));
    let mut cmd = Command::new(ffmpeg_path);
    apply_background_flags(&mut cmd);
    cmd.args(["-ss", &ts, "-i"])
        .arg(movie_path)
        .args([
            "-frames:v",
            "1",
            "-vf",
            fixed_vf,
            "-f",
            "rawvideo",
            "-pix_fmt",
            "rgba",
            "-threads",
            "2",
            "pipe:1",
        ])
        .stdout(Stdio::piped())
        .stderr(Stdio::null());

    let output = cmd
        .output()
        .map_err(|e| format!("Preview ffmpeg failed: {e}"))?;

    let expected_len = (box_w * box_h * 4) as usize;
    if output.stdout.len() != expected_len {
        return Err("Preview frame incomplete".to_string());
    }

    Ok(PreviewFrame {
        width: box_w,
        height: box_h,
        rgba: output.stdout,
    })
}

pub fn extract_preview_frame(
    ffmpeg_path: &Path,
    movie_path: &Path,
    timestamp_secs: f64,
    opts: &ConvertOptions,
    safe_sub_path: Option<&Path>,
    sbs_mode: bool,
) -> Result<PreviewFrame, String> {
    let (fixed_vf, box_w, box_h) = build_preview_vf(opts, safe_sub_path, sbs_mode);
    match run_single_frame_cmd(ffmpeg_path, movie_path, timestamp_secs, &fixed_vf, box_w, box_h) {
        Ok(frame) => Ok(frame),
        Err(_) if safe_sub_path.is_some() => {
            let (fallback_vf, fw, fh) = build_preview_vf(opts, None, sbs_mode);
            run_single_frame_cmd(ffmpeg_path, movie_path, timestamp_secs, &fallback_vf, fw, fh)
        }
        Err(e) => Err(e),
    }
}

pub fn stream_preview_frames<F>(
    ffmpeg_path: &Path,
    movie_path: &Path,
    start_secs: f64,
    opts: &ConvertOptions,
    sbs_mode: bool,
    stop_flag: Arc<AtomicBool>,
    mut on_frame: F,
) where
    F: FnMut(PreviewFrame, f64),
{
    let (vf_with_fps, box_w, box_h) = build_fast_playback_vf(opts, sbs_mode);
    let ts = format!("{:.3}", start_secs.max(0.0));

    let mut cmd = Command::new(ffmpeg_path);
    apply_background_flags(&mut cmd);
    cmd.args(["-ss", &ts, "-i"])
        .arg(movie_path)
        .args([
            "-vf",
            &vf_with_fps,
            "-f",
            "rawvideo",
            "-pix_fmt",
            "rgba",
            "-threads",
            "2",
            "pipe:1",
        ])
        .stdout(Stdio::piped())
        .stderr(Stdio::null());

    let Ok(mut child) = cmd.spawn() else { return };
    let Some(mut stdout) = child.stdout.take() else {
        let _ = child.kill();
        let _ = child.wait();
        return;
    };

    let frame_bytes = (box_w * box_h * 4) as usize;
    let mut buf = vec![0u8; frame_bytes];
    let frame_interval = Duration::from_millis(83);
    let mut frame_idx = 0usize;

    while !stop_flag.load(Ordering::Relaxed) {
        let t0 = Instant::now();
        if stdout.read_exact(&mut buf).is_err() {
            break;
        }
        if stop_flag.load(Ordering::Relaxed) {
            break;
        }
        let current_ts = start_secs + (frame_idx as f64 / 12.0);
        frame_idx += 1;
        on_frame(
            PreviewFrame {
                width: box_w,
                height: box_h,
                rgba: buf.clone(),
            },
            current_ts,
        );
        let elapsed = t0.elapsed();
        if elapsed < frame_interval {
            std::thread::sleep(frame_interval - elapsed);
        }
    }

    let _ = child.kill();
    let _ = child.wait();
}

struct PcmPipeSource {
    stdout: ChildStdout,
    stop_flag: Arc<AtomicBool>,
    buf: Vec<u8>,
    pos: usize,
    len: usize,
}

impl PcmPipeSource {
    fn new(stdout: ChildStdout, stop_flag: Arc<AtomicBool>) -> Self {
        Self {
            stdout,
            stop_flag,
            buf: vec![0u8; 8192],
            pos: 0,
            len: 0,
        }
    }
}

impl Iterator for PcmPipeSource {
    type Item = i16;

    fn next(&mut self) -> Option<Self::Item> {
        if self.stop_flag.load(Ordering::Relaxed) {
            return None;
        }
        if self.pos + 1 >= self.len {
            let n = self.stdout.read(&mut self.buf).ok()?;
            if n < 2 {
                return None;
            }
            self.len = n - (n % 2);
            self.pos = 0;
        }
        let sample = i16::from_le_bytes([self.buf[self.pos], self.buf[self.pos + 1]]);
        self.pos += 2;
        Some(sample)
    }
}

impl Source for PcmPipeSource {
    fn current_frame_len(&self) -> Option<usize> {
        None
    }
    fn channels(&self) -> u16 {
        2
    }
    fn sample_rate(&self) -> u32 {
        44100
    }
    fn total_duration(&self) -> Option<Duration> {
        None
    }
}

/// Streams real-time stereo audio from `ffmpeg` into Windows WASAPI via `rodio` until `stop_flag` is set.
pub fn stream_preview_audio(
    ffmpeg_path: &Path,
    movie_path: &Path,
    start_secs: f64,
    audio_idx: usize,
    night_mode: bool,
    stop_flag: Arc<AtomicBool>,
) {
    let ts = format!("{:.3}", start_secs.max(0.0));
    let audio_map = format!("0:a:{audio_idx}?");

    let mut cmd = Command::new(ffmpeg_path);
    apply_background_flags(&mut cmd);
    cmd.args(["-ss", &ts, "-i"])
        .arg(movie_path)
        .args(["-map", &audio_map, "-vn", "-ac", "2", "-ar", "44100"]);

    if night_mode {
        cmd.args(["-af", "dynaudnorm=f=150:g=15"]);
    }

    cmd.args(["-f", "s16le", "-threads", "1", "pipe:1"])
        .stdout(Stdio::piped())
        .stderr(Stdio::null());

    let Ok(mut child) = cmd.spawn() else { return };
    let Some(stdout) = child.stdout.take() else {
        let _ = child.kill();
        let _ = child.wait();
        return;
    };

    if let Ok((_stream, stream_handle)) = OutputStream::try_default() {
        if let Ok(sink) = Sink::try_new(&stream_handle) {
            sink.append(PcmPipeSource::new(stdout, stop_flag.clone()));
            while !stop_flag.load(Ordering::Relaxed) && !sink.empty() {
                std::thread::sleep(Duration::from_millis(50));
            }
            sink.stop();
        }
    }

    let _ = child.kill();
    let _ = child.wait();
}
