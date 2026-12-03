#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod ffmpeg;
mod preview;
mod updater;

use ffmpeg::{
    are_corners_clipped, available_disk_bytes, concat_segments, detect_gpu_encoders,
    estimate_output_bytes, find_binary, find_vlc, format_duration, format_size,
    notify_completion, prepare_safe_subtitle_file, probe_movie, run_export,
    safe_lens_scale_for_movie, suspend_or_resume_pid, ConvertOptions, GpuCapabilities, MovieInfo,
};
use preview::{extract_preview_frame, stream_preview_audio, stream_preview_frames};
use serde::{Deserialize, Serialize};
use slint::{ComponentHandle, ModelRc, Timer, TimerMode, VecModel};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use sysinfo::{Pid, ProcessRefreshKind, ProcessesToUpdate, System};

slint::include_modules!();

#[derive(Clone, Serialize, Deserialize)]
struct QueueJob {
    movie: MovieInfo,
    output_path: PathBuf,
    opts: ConvertOptions,
    status: String,
}

#[derive(Clone, Serialize, Deserialize)]
struct ExportCheckpoint {
    jobs: Vec<QueueJob>,
    current_idx: usize,
    parts: Vec<PathBuf>,
    processed_secs: f64,
}

fn checkpoint_path() -> PathBuf {
    let base = std::env::var("LOCALAPPDATA").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(base).join("JioDiveSBSStudio").join("checkpoint.json")
}

fn save_checkpoint(cp: &ExportCheckpoint) {
    let path = checkpoint_path();
    if let Some(p) = path.parent() {
        let _ = std::fs::create_dir_all(p);
    }
    if let Ok(json) = serde_json::to_string(cp) {
        let _ = std::fs::write(path, json);
    }
}

fn load_checkpoint() -> Option<ExportCheckpoint> {
    let data = std::fs::read_to_string(checkpoint_path()).ok()?;
    serde_json::from_str(&data).ok()
}

fn clear_checkpoint() {
    let _ = std::fs::remove_file(checkpoint_path());
}

fn sync_queue_ui(ui: &AppWindow, queue: &[QueueJob]) {
    let rows: Vec<QueueRow> = queue
        .iter()
        .map(|q| QueueRow {
            title: q.movie.filename.clone().into(),
            summary: format!("{}%", q.opts.screen_scale.round()).into(),
            status: q.status.clone().into(),
        })
        .collect();
    ui.set_queue_count(rows.len() as i32);
    ui.set_queue_items(ModelRc::new(VecModel::from(rows)));
}

struct AppState {
    ffmpeg_path: Option<PathBuf>,
    ffprobe_path: Option<PathBuf>,
    gpu_caps: GpuCapabilities,
    movie: Option<MovieInfo>,
    output_path: Option<PathBuf>,
    custom_output_dir: Option<PathBuf>,
    external_sub_path: Option<PathBuf>,
    audio_track_idx: usize,
    queue: Vec<QueueJob>,
    cancel_flag: Arc<AtomicBool>,
    save_stop_flag: Arc<AtomicBool>,
    is_export_paused: bool,
    play_stop_flag: Arc<AtomicBool>,
    preview_gen: Arc<AtomicU64>,
    active_ffmpeg_pid: Arc<AtomicU32>,
    pending_update_url: Option<String>,
    pending_update_size: u64,
    saved_checkpoint: Option<ExportCheckpoint>,
}

fn read_options(ui: &AppWindow, state: &AppState) -> ConvertOptions {
    ConvertOptions {
        device_preset: ui.get_device_preset(),
        cinema_zoom: ui.get_cinema_zoom(),
        screen_scale: ui.get_screen_scale(),
        eye_inward_px: ui.get_eye_inward_px().round() as i32,
        barrel_strength: ui.get_barrel_strength(),
        audio_stream_idx: state.audio_track_idx,
        night_mode_audio: ui.get_night_mode_audio(),
        subtitle_mode: ui.get_subtitle_mode(),
        external_sub_path: state.external_sub_path.clone(),
    }
}

fn default_output_path(movie: &MovieInfo, custom_dir: Option<&PathBuf>, is_test: bool) -> PathBuf {
    let stem = movie
        .path
        .file_stem()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "movie".to_string());
    let parent = custom_dir
        .cloned()
        .or_else(|| movie.path.parent().map(|p| p.to_path_buf()))
        .unwrap_or_else(|| PathBuf::from("."));
    if is_test {
        parent.join(format!("{stem}_JioDive_TEST_30s.mp4"))
    } else {
        parent.join(format!("{stem}_JioDive_SBS.mp4"))
    }
}

fn stop_playback(ui: &AppWindow, state: &AppState) {
    state.play_stop_flag.store(true, Ordering::SeqCst);
    ui.set_is_playing(false);
}

fn trigger_preview(ui_weak: slint::Weak<AppWindow>, state: Arc<Mutex<AppState>>, ts: f64) {
    let (ffmpeg_path, movie_path, opts, sbs_mode, preview_gen, my_gen) = {
        let st = state.lock().unwrap();
        let Some(ffmpeg) = st.ffmpeg_path.clone() else { return };
        let Some(movie) = st.movie.as_ref() else { return };
        let Some(ui) = ui_weak.upgrade() else { return };
        let gen_id = st.preview_gen.fetch_add(1, Ordering::SeqCst) + 1;
        (
            ffmpeg,
            movie.path.clone(),
            read_options(&ui, &st),
            ui.get_preview_view_mode() != 1,
            st.preview_gen.clone(),
            gen_id,
        )
    };

    std::thread::spawn(move || {
        let safe_sub = prepare_safe_subtitle_file(&ffmpeg_path, &movie_path, &opts, Some(ts));
        let res = extract_preview_frame(
            &ffmpeg_path,
            &movie_path,
            ts,
            &opts,
            safe_sub.as_deref(),
            sbs_mode,
        );
        if let Some(p) = safe_sub {
            let _ = std::fs::remove_file(p);
        }
        if preview_gen.load(Ordering::SeqCst) != my_gen {
            return;
        }
        let _ = slint::invoke_from_event_loop(move || {
            if preview_gen.load(Ordering::SeqCst) != my_gen {
                return;
            }
            if let Some(ui) = ui_weak.upgrade() {
                if let Ok(frame) = res {
                    ui.set_preview_image(frame.into_slint_image());
                    ui.set_has_preview(true);
                }
            }
        });
    });
}

fn run_jobs_thread(
    ui_weak: slint::Weak<AppWindow>,
    state: Arc<Mutex<AppState>>,
    ffmpeg_path: PathBuf,
    gpu_caps: GpuCapabilities,
    mut jobs: Vec<QueueJob>,
    start_idx: usize,
    mut existing_parts: Vec<PathBuf>,
    resume_secs: Option<f64>,
    sample_start_secs: Option<f64>,
    cancel_flag: Arc<AtomicBool>,
    save_stop_flag: Arc<AtomicBool>,
    active_ffmpeg_pid: Arc<AtomicU32>,
) {
    let is_test = sample_start_secs.is_some();
    let total_jobs = jobs.len();
    let mut final_output: Option<PathBuf> = None;

    for idx in start_idx..total_jobs {
        if cancel_flag.load(Ordering::Relaxed) || save_stop_flag.load(Ordering::Relaxed) {
            break;
        }
        let job = jobs[idx].clone();
        let source_bytes = job.movie.size_bytes;
        let total_dur = job.movie.duration_secs;
        let part_idx = existing_parts.len();
        let part_path = if is_test {
            job.output_path.clone()
        } else {
            let stem = job
                .output_path
                .file_stem()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_else(|| "out".to_string());
            job.output_path
                .with_file_name(format!("{stem}_part_{part_idx}.mkv"))
        };

        if !is_test {
            existing_parts.push(part_path.clone());
        }

        let offset_for_job = if idx == start_idx { resume_secs } else { None };
        let mut last_cp_save = Instant::now();
        let cp_jobs = jobs.clone();
        let cp_parts = existing_parts.clone();
        let ui_prog = ui_weak.clone();

        let res = run_export(
            &ffmpeg_path,
            &job.movie,
            &part_path,
            &job.opts,
            &gpu_caps,
            sample_start_secs,
            offset_for_job,
            cancel_flag.clone(),
            save_stop_flag.clone(),
            active_ffmpeg_pid.clone(),
            move |upd| {
                if !is_test && last_cp_save.elapsed().as_secs() >= 5 {
                    last_cp_save = Instant::now();
                    save_checkpoint(&ExportCheckpoint {
                        jobs: cp_jobs.clone(),
                        current_idx: idx,
                        parts: cp_parts.clone(),
                        processed_secs: upd.processed_secs,
                    });
                }
                let ui_inner = ui_prog.clone();
                let prefix = if total_jobs > 1 {
                    format!("[{}/{}] ", idx + 1, total_jobs)
                } else {
                    String::new()
                };
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_inner.upgrade() {
                        ui.set_convert_progress(upd.progress);
                        ui.set_convert_percent_str(
                            format!("{:.1}%", upd.progress * 100.0).into(),
                        );
                        ui.set_convert_speed_str(
                            format!(
                                "Speed: {} ({})  •  {} / {}",
                                upd.fps,
                                upd.speed,
                                format_duration(upd.processed_secs),
                                format_duration(total_dur)
                            )
                            .into(),
                        );
                        ui.set_size_comparison_str(
                            format!(
                                "Input: {}  →  Writing: {}",
                                format_size(source_bytes),
                                format_size(upd.written_bytes)
                            )
                            .into(),
                        );
                        let eta_str = upd
                            .eta_secs
                            .map(format_duration)
                            .unwrap_or_else(|| "--:--:--".to_string());
                        ui.set_convert_time_str(
                            format!(
                                "Elapsed {}  |  ETA {}",
                                format_duration(upd.elapsed_secs),
                                eta_str
                            )
                            .into(),
                        );
                        ui.set_convert_status_str(format!("{prefix}{}", upd.status).into());
                    }
                });
            },
        );

        match res {
            Ok(()) => {
                if !is_test {
                    let _ = slint::invoke_from_event_loop({
                        let ui_m = ui_weak.clone();
                        move || {
                            if let Some(ui) = ui_m.upgrade() {
                                ui.set_convert_status_str("Finalizing MP4 (faststart)...".into());
                            }
                        }
                    });
                    if let Err(e) = concat_segments(&ffmpeg_path, &existing_parts, &job.output_path) {
                        let _ = slint::invoke_from_event_loop({
                            let ui_e = ui_weak.clone();
                            move || {
                                if let Some(ui) = ui_e.upgrade() {
                                    ui.set_is_converting(false);
                                    ui.set_convert_status_str(e.into());
                                }
                            }
                        });
                        return;
                    }
                    existing_parts.clear();
                    jobs[idx].status = "Done".to_string();
                }
                final_output = Some(job.output_path.clone());
                let final_bytes = std::fs::metadata(&job.output_path).map(|m| m.len()).unwrap_or(0);
                notify_completion(
                    "JioDive Export Complete",
                    &format!("{} ({}) is ready for Pixel 9a & VLC!", job.movie.filename, format_size(final_bytes)),
                );
            }
            Err(msg) => {
                if !save_stop_flag.load(Ordering::Relaxed) {
                    clear_checkpoint();
                    for p in &existing_parts {
                        let _ = std::fs::remove_file(p);
                    }
                }
                let _ = slint::invoke_from_event_loop({
                    let ui_e = ui_weak.clone();
                    move || {
                        if let Some(ui) = ui_e.upgrade() {
                            ui.set_is_converting(false);
                            ui.set_is_export_paused(false);
                            ui.set_convert_status_str(msg.into());
                        }
                    }
                });
                return;
            }
        }
    }

    if !is_test {
        clear_checkpoint();
    }
    let last_out_bytes = final_output
        .as_ref()
        .and_then(|p| std::fs::metadata(p).ok())
        .map(|m| m.len())
        .unwrap_or(0);

    let _ = slint::invoke_from_event_loop(move || {
        if let Some(st_out) = final_output {
            state.lock().unwrap().output_path = Some(st_out);
        }
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_is_converting(false);
            ui.set_is_export_paused(false);
            ui.set_convert_progress(1.0);
            ui.set_convert_percent_str("100.0%".into());
            ui.set_convert_finished(true);
            if last_out_bytes > 0 {
                ui.set_size_comparison_str(
                    format!("Final Output: {}", format_size(last_out_bytes)).into(),
                );
            }
            ui.set_convert_status_str("Done — Ready for Pixel 9a & VLC".into());
        }
    });
}

fn start_export(
    ui_weak: slint::Weak<AppWindow>,
    state: Arc<Mutex<AppState>>,
    sample_start_secs: Option<f64>,
) {
    let Some(ui) = ui_weak.upgrade() else { return };
    let (ffmpeg_path, gpu_caps, jobs, cancel_flag, save_stop_flag, active_ffmpeg_pid) = {
        let mut st = state.lock().unwrap();
        stop_playback(&ui, &st);
        let Some(ffmpeg) = st.ffmpeg_path.clone() else { return };

        let jobs = if sample_start_secs.is_none() && !st.queue.is_empty() {
            st.queue.clone()
        } else {
            let Some(movie) = st.movie.clone() else { return };
            let out = default_output_path(&movie, st.custom_output_dir.as_ref(), sample_start_secs.is_some());
            st.output_path = Some(out.clone());
            vec![QueueJob {
                movie,
                output_path: out,
                opts: read_options(&ui, &st),
                status: "Queued".to_string(),
            }]
        };

        st.cancel_flag.store(false, Ordering::SeqCst);
        st.save_stop_flag.store(false, Ordering::SeqCst);
        st.is_export_paused = false;
        (
            ffmpeg,
            st.gpu_caps.clone(),
            jobs,
            st.cancel_flag.clone(),
            st.save_stop_flag.clone(),
            st.active_ffmpeg_pid.clone(),
        )
    };

    if sample_start_secs.is_none() {
        if let Some(first) = jobs.first() {
            let est_needed = estimate_output_bytes(first.movie.duration_secs, first.movie.size_bytes) + 200 * 1024 * 1024;
            if let Some(free_bytes) = available_disk_bytes(&first.output_path) {
                if free_bytes < est_needed {
                    ui.set_convert_status_str(
                        format!(
                            "Low disk space: {} free (need ~{})",
                            format_size(free_bytes),
                            format_size(est_needed)
                        )
                        .into(),
                    );
                    return;
                }
            }
        }
    }

    ui.set_is_converting(true);
    ui.set_is_export_paused(false);
    ui.set_convert_finished(false);
    ui.set_convert_progress(0.0);
    ui.set_convert_percent_str("0.0%".into());
    ui.set_convert_status_str(if sample_start_secs.is_some() {
        "Exporting 30s test clip...".into()
    } else {
        "Starting export...".into()
    });

    let ui_thread = ui.as_weak();
    let state_thread = state.clone();
    std::thread::spawn(move || {
        run_jobs_thread(
            ui_thread,
            state_thread,
            ffmpeg_path,
            gpu_caps,
            jobs,
            0,
            Vec::new(),
            None,
            sample_start_secs,
            cancel_flag,
            save_stop_flag,
            active_ffmpeg_pid,
        );
    });
}

fn main() -> Result<(), slint::PlatformError> {
    let ui = AppWindow::new()?;

    let ffmpeg_path = find_binary("ffmpeg");
    let ffprobe_path = find_binary("ffprobe");
    let tools_ok = ffmpeg_path.is_some() && ffprobe_path.is_some();

    let gpu_caps = ffmpeg_path
        .as_deref()
        .map(detect_gpu_encoders)
        .unwrap_or_default();

    ui.set_app_version(concat!("v", env!("CARGO_PKG_VERSION")).into());
    ui.set_ffmpeg_available(tools_ok);
    ui.set_gpu_status_text(if tools_ok {
        gpu_caps.best_label().into()
    } else {
        "FFmpeg Missing".into()
    });

    let saved_cp = load_checkpoint();
    if let Some(cp) = &saved_cp {
        if let Some(job) = cp.jobs.get(cp.current_idx) {
            ui.set_has_resume_checkpoint(true);
            ui.set_resume_info_text(
                format!(
                    "Movie: {}\nSaved at: {} / {}  ({} job(s) in queue)",
                    job.movie.filename,
                    format_duration(cp.processed_secs),
                    format_duration(job.movie.duration_secs),
                    cp.jobs.len().saturating_sub(cp.current_idx)
                )
                .into(),
            );
        }
    }

    let state = Arc::new(Mutex::new(AppState {
        ffmpeg_path,
        ffprobe_path,
        gpu_caps,
        movie: None,
        output_path: None,
        custom_output_dir: None,
        external_sub_path: None,
        audio_track_idx: 0,
        queue: Vec::new(),
        cancel_flag: Arc::new(AtomicBool::new(false)),
        save_stop_flag: Arc::new(AtomicBool::new(false)),
        is_export_paused: false,
        play_stop_flag: Arc::new(AtomicBool::new(true)),
        preview_gen: Arc::new(AtomicU64::new(0)),
        active_ffmpeg_pid: Arc::new(AtomicU32::new(0)),
        pending_update_url: None,
        pending_update_size: 0,
        saved_checkpoint: saved_cp,
    }));

    // Real OS RAM & CPU telemetry (App + active FFmpeg child process)
    let mut sys = System::new();
    let pid = Pid::from_u32(std::process::id());
    sys.refresh_processes_specifics(
        ProcessesToUpdate::Some(&[pid]),
        true,
        ProcessRefreshKind::nothing().with_memory().with_cpu(),
    );
    if let Some(proc_info) = sys.process(pid) {
        let ram_mb = proc_info.memory() as f64 / (1024.0 * 1024.0);
        ui.set_system_stats_text(format!("RAM: {ram_mb:.1} MB  |  CPU: 0.0%").into());
    }

    let stats_timer = Timer::default();
    let ui_weak_stats = ui.as_weak();
    let ffmpeg_pid_ref = state.lock().unwrap().active_ffmpeg_pid.clone();
    stats_timer.start(TimerMode::Repeated, Duration::from_secs(3), move || {
        let ff_pid_u32 = ffmpeg_pid_ref.load(Ordering::Relaxed);
        let mut pids = vec![pid];
        if ff_pid_u32 > 0 {
            pids.push(Pid::from_u32(ff_pid_u32));
        }
        sys.refresh_processes_specifics(
            ProcessesToUpdate::Some(&pids),
            false,
            ProcessRefreshKind::nothing().with_memory().with_cpu(),
        );
        if let Some(ui) = ui_weak_stats.upgrade() {
            let mut total_ram_bytes = 0u64;
            let mut total_cpu = 0.0f32;
            if let Some(p) = sys.process(pid) {
                total_ram_bytes += p.memory();
                total_cpu += p.cpu_usage();
            }
            if ff_pid_u32 > 0 {
                if let Some(fp) = sys.process(Pid::from_u32(ff_pid_u32)) {
                    total_ram_bytes += fp.memory();
                    total_cpu += fp.cpu_usage();
                }
            }
            let ram_mb = total_ram_bytes as f64 / (1024.0 * 1024.0);
            ui.set_system_stats_text(format!("RAM: {ram_mb:.1} MB  |  CPU: {total_cpu:.1}%").into());
        }
    });

    // Select Movie (Non-blocking background ffprobe)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_select_movie_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let file = rfd::FileDialog::new()
                .add_filter("All Files (Videos & No Extension)", &["*"])
                .add_filter("Video Files", &["mp4", "mkv", "avi", "mov", "webm", "m4v", "ts", "m2ts", "flv", "wmv"])
                .pick_file();

            let Some(path) = file else { return };
            let ffprobe = {
                let st = state.lock().unwrap();
                stop_playback(&ui, &st);
                st.ffprobe_path.clone()
            };
            let Some(ffprobe) = ffprobe else {
                ui.set_load_progress(0.0);
                ui.set_load_status_text("ffprobe.exe not found".into());
                return;
            };

            ui.set_load_progress(0.35);
            ui.set_load_status_text("Probing streams in background...".into());

            let ui_weak_bg = ui.as_weak();
            let state_bg = state.clone();
            std::thread::spawn(move || {
                let t0 = Instant::now();
                let res = probe_movie(&ffprobe, &path);
                let elapsed = t0.elapsed().as_secs_f32();
                let _ = slint::invoke_from_event_loop(move || {
                    let Some(ui) = ui_weak_bg.upgrade() else { return };
                    match res {
                        Ok(info) => {
                            let custom_dir = state_bg.lock().unwrap().custom_output_dir.clone();
                            let out_path = default_output_path(&info, custom_dir.as_ref(), false);
                            ui.set_has_movie(true);
                            ui.set_movie_filename(info.filename.clone().into());
                            ui.set_movie_badge(format!("{}x{} • {}", info.width, info.height, info.codec).into());
                            ui.set_movie_duration_str(format_duration(info.duration_secs).into());
                            ui.set_movie_resolution_str(format!("{}x{}", info.width, info.height).into());
                            ui.set_movie_fps_str(info.fps.clone().into());
                            ui.set_movie_size_str(format_size(info.size_bytes).into());
                            let est_out = estimate_output_bytes(info.duration_secs, info.size_bytes);
                            ui.set_size_comparison_str(
                                format!(
                                    "Input: {}  →  Est. Output: ~{}",
                                    format_size(info.size_bytes),
                                    format_size(est_out)
                                )
                                .into(),
                            );
                            ui.set_movie_duration_secs(info.duration_secs as f32);
                            ui.set_has_embedded_subs(info.has_embedded_subs);
                            ui.set_subtitle_mode(if info.has_embedded_subs { 1 } else { 0 });
                            ui.set_audio_track_count(info.audio_tracks.len() as i32);
                            ui.set_audio_track_label(
                                info.audio_tracks
                                    .first()
                                    .map(|a| a.label.clone())
                                    .unwrap_or_else(|| "Default".to_string())
                                    .into(),
                            );
                            ui.set_has_preview(false);
                            ui.set_convert_finished(false);
                            ui.set_convert_speed_str(
                                format!("Speed: Ready  •  00:00:00 / {}", format_duration(info.duration_secs)).into(),
                            );
                            ui.set_convert_status_str("Ready for Pixel 9a + JioDive".into());
                            let safe_s = safe_lens_scale_for_movie(
                                &info,
                                ui.get_device_preset(),
                                ui.get_cinema_zoom(),
                                ui.get_sim_lens_mm(),
                            );
                            ui.set_screen_scale(safe_s);
                            ui.set_corners_clipped(false);
                            ui.set_load_progress(1.0);
                            ui.set_load_status_text(format!("Calibrated & ready in {elapsed:.2}s").into());

                            let preview_ts = (info.duration_secs * 0.1).min(30.0);
                            ui.set_current_time_secs(preview_ts as f32);
                            ui.set_current_time_str(format_duration(preview_ts).into());

                            {
                                let mut st = state_bg.lock().unwrap();
                                st.audio_track_idx = 0;
                                st.movie = Some(info);
                                st.output_path = Some(out_path);
                            }
                            trigger_preview(ui.as_weak(), state_bg, preview_ts);
                        }
                        Err(err) => {
                            ui.set_load_progress(0.0);
                            ui.set_load_status_text(err.into());
                        }
                    }
                });
            });
        });
    }

    // Cycle Audio Track (for dual-audio movies)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_cycle_audio_track(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let mut st = state.lock().unwrap();
            let count = st.movie.as_ref().map(|m| m.audio_tracks.len()).unwrap_or(0);
            if count > 1 {
                st.audio_track_idx = (st.audio_track_idx + 1) % count;
                if let Some(m) = &st.movie {
                    ui.set_audio_track_label(m.audio_tracks[st.audio_track_idx].label.clone().into());
                }
            }
        });
    }

    // External Subtitle Picker
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_select_external_sub_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let file = rfd::FileDialog::new()
                .add_filter("Subtitles", &["srt", "ass", "ssa", "vtt"])
                .pick_file();
            if let Some(path) = file {
                let name = path
                    .file_name()
                    .map(|n| n.to_string_lossy().to_string())
                    .unwrap_or_else(|| "subtitle.srt".to_string());
                ui.set_has_external_sub(true);
                ui.set_external_sub_name(name.into());
                state.lock().unwrap().external_sub_path = Some(path);
                let ts = ui.get_current_time_secs() as f64;
                trigger_preview(ui.as_weak(), state.clone(), ts);
            } else if state.lock().unwrap().external_sub_path.is_none() {
                ui.set_subtitle_mode(0);
            }
        });
    }

    // Change Output Save Folder
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_change_output_folder_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            if let Some(folder) = rfd::FileDialog::new().pick_folder() {
                ui.set_convert_status_str(
                    format!("Save to: {}", folder.to_string_lossy()).into(),
                );
                state.lock().unwrap().custom_output_dir = Some(folder);
            }
        });
    }

    // Sync Export to JioDive Physical Wheels (IPD mm + Lens FOV mm -> exact Pixel 9a px)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_match_wheels_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let ipd_mm = ui.get_sim_ipd_mm();
            let lens_mm = ui.get_sim_lens_mm();
            // Pixel 9a native screen = 145.0 mm = 2424 px -> 16.7172 px/mm
            let inward = (606.0 - (ipd_mm / 2.0) * 16.7172).round().clamp(0.0, 150.0);
            let scale = {
                let st = state.lock().unwrap();
                stop_playback(&ui, &st);
                st.movie
                    .as_ref()
                    .map(|m| {
                        safe_lens_scale_for_movie(m, ui.get_device_preset(), ui.get_cinema_zoom(), lens_mm)
                    })
                    .unwrap_or(64.0)
            };
            ui.set_eye_inward_px(inward);
            ui.set_screen_scale(scale);
            ui.set_corners_clipped(false);
            let ts = ui.get_current_time_secs() as f64;
            trigger_preview(ui.as_weak(), state.clone(), ts);
        });
    }

    // Auto-Correct Corners (inscribes all 4 movie corners strictly inside the JioDive 90° lens circle)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_auto_correct_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let safe_scale = {
                let st = state.lock().unwrap();
                stop_playback(&ui, &st);
                st.movie.as_ref().map(|m| {
                    safe_lens_scale_for_movie(
                        m,
                        ui.get_device_preset(),
                        ui.get_cinema_zoom(),
                        ui.get_sim_lens_mm(),
                    )
                })
            };
            if let Some(s) = safe_scale {
                ui.set_screen_scale(s);
                ui.set_corners_clipped(false);
                let ts = ui.get_current_time_secs() as f64;
                trigger_preview(ui.as_weak(), state.clone(), ts);
            }
        });
    }

    // Far-Lens HD Preset (Zero Pixelation: 3840x1710, 82% scale, +130px, 6% mild warp)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_far_lens_preset_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            ui.set_device_preset(3);
            ui.set_cinema_zoom(false);
            ui.set_sim_ipd_mm(62.5);
            ui.set_sim_lens_mm(48.0);
            ui.set_eye_inward_px(130.0);
            ui.set_barrel_strength(0.06);
            ui.set_screen_scale(82.0);
            ui.set_corners_clipped(false);
            let ts = ui.get_current_time_secs() as f64;
            trigger_preview(ui.as_weak(), state.clone(), ts);
        });
    }

    // Pixel 9a First Preset (Immutable Built-in Preset: Pixel 9a, Fit Full, 70%, +90 px, 14% warp)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_reset_calibration_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            ui.set_device_preset(0);
            ui.set_cinema_zoom(false);
            ui.set_sim_ipd_mm(61.7);
            ui.set_sim_lens_mm(54.0);
            ui.set_eye_inward_px(90.0);
            ui.set_barrel_strength(0.14);
            ui.set_screen_scale(70.0);
            ui.set_corners_clipped(false);
            let ts = ui.get_current_time_secs() as f64;
            trigger_preview(ui.as_weak(), state.clone(), ts);
        });
    }

    // Settings Changed -> refresh preview
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_settings_changed(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            {
                let st = state.lock().unwrap();
                stop_playback(&ui, &st);
                let clipped = st
                    .movie
                    .as_ref()
                    .map(|m| {
                        are_corners_clipped(
                            m,
                            ui.get_device_preset(),
                            ui.get_cinema_zoom(),
                            ui.get_screen_scale(),
                            ui.get_sim_lens_mm(),
                        )
                    })
                    .unwrap_or(false);
                ui.set_corners_clipped(clipped);
            }
            let ts = ui.get_current_time_secs() as f64;
            trigger_preview(ui.as_weak(), state.clone(), ts);
        });
    }

    // Seek preview (drag) vs Seek commit (release)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_seek_preview(move |secs| {
            let Some(ui) = ui_weak.upgrade() else { return };
            stop_playback(&ui, &state.lock().unwrap());
            ui.set_current_time_str(format_duration(secs as f64).into());
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_seek_commit(move |secs| {
            let Some(ui) = ui_weak.upgrade() else { return };
            ui.set_current_time_str(format_duration(secs as f64).into());
            trigger_preview(ui.as_weak(), state.clone(), secs as f64);
        });
    }

    // Step -10s / +10s
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_step_back_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            stop_playback(&ui, &state.lock().unwrap());
            let next = (ui.get_current_time_secs() - 10.0).max(0.0);
            ui.set_current_time_secs(next);
            ui.set_current_time_str(format_duration(next as f64).into());
            trigger_preview(ui.as_weak(), state.clone(), next as f64);
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_step_forward_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            stop_playback(&ui, &state.lock().unwrap());
            let max_s = ui.get_movie_duration_secs();
            let next = (ui.get_current_time_secs() + 10.0).min(max_s);
            ui.set_current_time_secs(next);
            ui.set_current_time_str(format_duration(next as f64).into());
            trigger_preview(ui.as_weak(), state.clone(), next as f64);
        });
    }

    // Smooth 12 FPS Play / Pause Stream
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_toggle_play_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            if ui.get_is_playing() {
                stop_playback(&ui, &state.lock().unwrap());
                return;
            }

            let (ffmpeg_path, movie_path, opts, sbs_mode, start_secs, stop_flag, audio_idx, night_mode) = {
                let st = state.lock().unwrap();
                let Some(ffmpeg) = st.ffmpeg_path.clone() else { return };
                let Some(movie) = st.movie.as_ref() else { return };
                st.play_stop_flag.store(false, Ordering::SeqCst);
                (
                    ffmpeg,
                    movie.path.clone(),
                    read_options(&ui, &st),
                    ui.get_preview_view_mode() != 1,
                    ui.get_current_time_secs() as f64,
                    st.play_stop_flag.clone(),
                    st.audio_track_idx,
                    ui.get_night_mode_audio(),
                )
            };

            ui.set_is_playing(true);

            // Spawn audio playback thread (WASAPI via rodio)
            {
                let ff_a = ffmpeg_path.clone();
                let mp_a = movie_path.clone();
                let sf_a = stop_flag.clone();
                std::thread::spawn(move || {
                    stream_preview_audio(&ff_a, &mp_a, start_secs, audio_idx, night_mode, sf_a);
                });
            }

            let ui_stream = ui.as_weak();
            std::thread::spawn(move || {
                stream_preview_frames(
                    &ffmpeg_path,
                    &movie_path,
                    start_secs,
                    &opts,
                    sbs_mode,
                    stop_flag.clone(),
                    move |frame, ts| {
                        let ui_inner = ui_stream.clone();
                        let sf = stop_flag.clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if sf.load(Ordering::Relaxed) {
                                return;
                            }
                            if let Some(ui) = ui_inner.upgrade() {
                                ui.set_preview_image(frame.into_slint_image());
                                ui.set_has_preview(true);
                                ui.set_current_time_secs(ts as f32);
                                ui.set_current_time_str(format_duration(ts).into());
                            }
                        });
                    },
                );
            });
        });
    }

    // Export Full Movie & Test 10s Clip
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_convert_clicked(move || {
            start_export(ui_weak.clone(), state.clone(), None);
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_test_clip_clicked(move || {
            let ts = ui_weak
                .upgrade()
                .map(|u| u.get_current_time_secs() as f64)
                .unwrap_or(0.0);
            start_export(ui_weak.clone(), state.clone(), Some(ts));
        });
    }

    // Batch Queue handlers (Add, Move Up/Down, Remove, Clear)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_add_to_queue_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let mut st = state.lock().unwrap();
            if let Some(movie) = st.movie.clone() {
                let out = default_output_path(&movie, st.custom_output_dir.as_ref(), false);
                let opts = read_options(&ui, &st);
                st.queue.push(QueueJob {
                    movie,
                    output_path: out,
                    opts,
                    status: "Queued".to_string(),
                });
                sync_queue_ui(&ui, &st.queue);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_move_queue_up(move |idx| {
            let Some(ui) = ui_weak.upgrade() else { return };
            let i = idx as usize;
            let mut st = state.lock().unwrap();
            if i > 0 && i < st.queue.len() {
                st.queue.swap(i, i - 1);
                sync_queue_ui(&ui, &st.queue);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_move_queue_down(move |idx| {
            let Some(ui) = ui_weak.upgrade() else { return };
            let i = idx as usize;
            let mut st = state.lock().unwrap();
            if i + 1 < st.queue.len() {
                st.queue.swap(i, i + 1);
                sync_queue_ui(&ui, &st.queue);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_remove_queue_item(move |idx| {
            let Some(ui) = ui_weak.upgrade() else { return };
            let i = idx as usize;
            let mut st = state.lock().unwrap();
            if i < st.queue.len() {
                st.queue.remove(i);
                sync_queue_ui(&ui, &st.queue);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_clear_queue_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let mut st = state.lock().unwrap();
            st.queue.clear();
            sync_queue_ui(&ui, &st.queue);
        });
    }

    // True Pause / Resume Export (NtSuspendProcess / NtResumeProcess)
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_pause_export_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let mut st = state.lock().unwrap();
            let pid = st.active_ffmpeg_pid.load(Ordering::SeqCst);
            if pid > 0 {
                st.is_export_paused = !st.is_export_paused;
                suspend_or_resume_pid(pid, st.is_export_paused);
                ui.set_is_export_paused(st.is_export_paused);
                ui.set_convert_status_str(
                    if st.is_export_paused {
                        "Export Paused (RAM frozen safely)".into()
                    } else {
                        "Resuming export...".into()
                    },
                );
            }
        });
    }

    // Resume / Discard Interrupted Export Checkpoint
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_resume_checkpoint_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let (cp, ffmpeg_path, gpu_caps, cancel_flag, save_stop_flag, active_ffmpeg_pid) = {
                let mut st = state.lock().unwrap();
                let Some(cp) = st.saved_checkpoint.take() else { return };
                let Some(ffmpeg) = st.ffmpeg_path.clone() else { return };
                st.cancel_flag.store(false, Ordering::SeqCst);
                st.save_stop_flag.store(false, Ordering::SeqCst);
                (
                    cp,
                    ffmpeg,
                    st.gpu_caps.clone(),
                    st.cancel_flag.clone(),
                    st.save_stop_flag.clone(),
                    st.active_ffmpeg_pid.clone(),
                )
            };
            ui.set_has_resume_checkpoint(false);
            ui.set_is_converting(true);
            ui.set_convert_status_str("Resuming from checkpoint...".into());
            let ui_t = ui.as_weak();
            let state_t = state.clone();
            std::thread::spawn(move || {
                run_jobs_thread(
                    ui_t,
                    state_t,
                    ffmpeg_path,
                    gpu_caps,
                    cp.jobs,
                    cp.current_idx,
                    cp.parts,
                    Some(cp.processed_secs),
                    None,
                    cancel_flag,
                    save_stop_flag,
                    active_ffmpeg_pid,
                );
            });
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_discard_checkpoint_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            if let Some(cp) = state.lock().unwrap().saved_checkpoint.take() {
                for p in cp.parts {
                    let _ = std::fs::remove_file(p);
                }
            }
            clear_checkpoint();
            ui.set_has_resume_checkpoint(false);
        });
    }

    // Cancel
    {
        let state = state.clone();
        ui.on_cancel_clicked(move || {
            let st = state.lock().unwrap();
            let pid = st.active_ffmpeg_pid.load(Ordering::SeqCst);
            if st.is_export_paused && pid > 0 {
                suspend_or_resume_pid(pid, false);
            }
            st.cancel_flag.store(true, Ordering::SeqCst);
        });
    }

    // Open Output Folder & Play in VLC
    {
        let state = state.clone();
        ui.on_open_output_folder_clicked(move || {
            if let Some(out) = &state.lock().unwrap().output_path {
                #[cfg(windows)]
                {
                    let _ = std::process::Command::new("explorer")
                        .arg(format!("/select,{}", out.display()))
                        .spawn();
                }
            }
        });
    }
    {
        let state = state.clone();
        ui.on_play_vlc_clicked(move || {
            if let Some(out) = &state.lock().unwrap().output_path {
                if let Some(vlc) = find_vlc() {
                    let _ = std::process::Command::new(vlc).arg(out).spawn();
                } else {
                    #[cfg(windows)]
                    {
                        let _ = std::process::Command::new("cmd")
                            .args(["/C", "start", ""])
                            .arg(out)
                            .spawn();
                    }
                }
            }
        });
    }

    // Automatic background OTA check on startup (shows full-screen lock if update is available)
    {
        let ui_bg = ui.as_weak();
        let state_bg = state.clone();
        std::thread::spawn(move || {
            if let Ok(info) = updater::check_github_update(env!("CARGO_PKG_VERSION")) {
                if info.has_update {
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_bg.upgrade() {
                            {
                                let mut st = state_bg.lock().unwrap();
                                st.pending_update_url = Some(info.download_url);
                                st.pending_update_size = info.size_bytes;
                            }
                            let size_str = if info.size_bytes > 0 {
                                format_size(info.size_bytes)
                            } else {
                                "Unknown size".to_string()
                            };
                            ui.set_update_version_size_str(
                                format!("{}  •  {size_str}", info.latest_version).into(),
                            );
                            ui.set_update_notes_str(info.notes.into());
                            ui.set_update_available(true);
                        }
                    });
                }
            }
        });
    }

    // Check & Install OTA Updates from Settings
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_check_update_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            ui.set_update_checking(true);
            ui.set_update_status_text("Checking for updates...".into());

            let ui_bg = ui.as_weak();
            let state_bg = state.clone();
            std::thread::spawn(move || {
                let res = updater::check_github_update(env!("CARGO_PKG_VERSION"));
                let _ = slint::invoke_from_event_loop(move || {
                    let Some(ui) = ui_bg.upgrade() else { return };
                    ui.set_update_checking(false);
                    match res {
                        Ok(info) => {
                            if info.has_update {
                                {
                                    let mut st = state_bg.lock().unwrap();
                                    st.pending_update_url = Some(info.download_url);
                                    st.pending_update_size = info.size_bytes;
                                }
                                let size_str = if info.size_bytes > 0 {
                                    format_size(info.size_bytes)
                                } else {
                                    "Unknown size".to_string()
                                };
                                ui.set_update_version_size_str(
                                    format!("{}  •  {size_str}", info.latest_version).into(),
                                );
                                ui.set_update_notes_str(info.notes.into());
                                ui.set_update_available(true);
                            } else {
                                ui.set_update_status_text(
                                    format!("You are on the latest version ({}).", info.latest_version).into(),
                                );
                            }
                        }
                        Err(e) => {
                            ui.set_update_status_text(e.into());
                        }
                    }
                });
            });
        });
    }
    {
        let ui_weak = ui.as_weak();
        let state = state.clone();
        ui.on_install_update_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let (url, total_size) = {
                let st = state.lock().unwrap();
                (st.pending_update_url.clone(), st.pending_update_size)
            };
            let Some(url) = url else { return };
            ui.set_update_downloading(true);
            ui.set_update_download_progress(0.0);
            ui.set_update_download_status("Starting download...".into());
            let ui_bg = ui.as_weak();
            std::thread::spawn(move || {
                let ui_prog = ui_bg.clone();
                let res = updater::download_and_apply_update(&url, total_size, move |dp| {
                    let ui_inner = ui_prog.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_inner.upgrade() {
                            ui.set_update_download_progress(dp.progress);
                            ui.set_update_download_status(dp.status.into());
                        }
                    });
                });
                if let Err(e) = res {
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_bg.upgrade() {
                            ui.set_update_downloading(false);
                            ui.set_update_download_status(e.into());
                        }
                    });
                }
            });
        });
    }

    ui.run()
}
