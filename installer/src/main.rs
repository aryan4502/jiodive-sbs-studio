#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use slint::ComponentHandle;
use std::path::PathBuf;
use std::process::Command;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

slint::include_modules!();

const APP_EXE_BYTES: &[u8] = include_bytes!("../../target/release/jiodive-sbs-studio.exe");
const ICON_BYTES: &[u8] = include_bytes!("../../assets/icon.ico");

fn install_dir() -> PathBuf {
    let local = std::env::var("LOCALAPPDATA").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(local)
        .join("Programs")
        .join("JioDive SBS Studio")
}

#[cfg(windows)]
fn create_shortcut(target_exe: &PathBuf, icon_path: &PathBuf, shortcut_path: &PathBuf) {
    let ps = format!(
        "$ws = New-Object -ComObject WScript.Shell; \
         $s = $ws.CreateShortcut('{}'); \
         $s.TargetPath = '{}'; \
         $s.WorkingDirectory = '{}'; \
         $s.IconLocation = '{}'; \
         $s.Description = 'JioDive SBS Studio — VR Movie Converter'; \
         $s.Save()",
        shortcut_path.display(),
        target_exe.display(),
        target_exe.parent().unwrap_or(target_exe).display(),
        icon_path.display()
    );
    let mut cmd = Command::new("powershell");
    cmd.creation_flags(0x08000000);
    let _ = cmd.args(["-NoProfile", "-Command", &ps]).status();
}

fn main() -> Result<(), slint::PlatformError> {
    let ui = InstallerWindow::new()?;
    let target_dir = install_dir();
    ui.set_install_path(target_dir.to_string_lossy().to_string().into());

    {
        let ui_weak = ui.as_weak();
        let dir = target_dir.clone();
        ui.on_install_clicked(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            let make_desktop = ui.get_create_desktop_shortcut();
            let make_start = ui.get_create_start_shortcut();
            ui.set_installing(true);
            ui.set_progress(0.25);
            ui.set_status_text("Extracting JioDive SBS Studio...".into());

            let dir_bg = dir.clone();
            let ui_bg = ui.as_weak();
            std::thread::spawn(move || {
                let res: Result<(), String> = (|| {
                    std::fs::create_dir_all(&dir_bg).map_err(|e| e.to_string())?;
                    let exe_path = dir_bg.join("JioDive_SBS_Studio.exe");
                    let icon_path = dir_bg.join("icon.ico");
                    std::fs::write(&exe_path, APP_EXE_BYTES).map_err(|e| e.to_string())?;
                    std::fs::write(&icon_path, ICON_BYTES).map_err(|e| e.to_string())?;

                    #[cfg(windows)]
                    {
                        if make_desktop {
                            let ps_desk = Command::new("powershell")
                                .creation_flags(0x08000000)
                                .args(["-NoProfile", "-Command", "[Environment]::GetFolderPath('Desktop')"])
                                .output();
                            if let Ok(out) = ps_desk {
                                let desk = String::from_utf8_lossy(&out.stdout).trim().to_string();
                                if !desk.is_empty() {
                                    let lnk = PathBuf::from(desk).join("JioDive SBS Studio.lnk");
                                    create_shortcut(&exe_path, &icon_path, &lnk);
                                }
                            }
                        }
                        if make_start {
                            if let Ok(appdata) = std::env::var("APPDATA") {
                                let start_dir = PathBuf::from(appdata)
                                    .join("Microsoft")
                                    .join("Windows")
                                    .join("Start Menu")
                                    .join("Programs");
                                let _ = std::fs::create_dir_all(&start_dir);
                                let lnk = start_dir.join("JioDive SBS Studio.lnk");
                                create_shortcut(&exe_path, &icon_path, &lnk);
                            }
                        }
                    }
                    Ok(())
                })();

                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_bg.upgrade() {
                        ui.set_installing(false);
                        match res {
                            Ok(()) => {
                                ui.set_progress(1.0);
                                ui.set_finished(true);
                                ui.set_status_text("Installed! Desktop & Start Menu shortcuts created.".into());
                            }
                            Err(e) => {
                                ui.set_progress(0.0);
                                ui.set_status_text(format!("Install failed: {e}").into());
                            }
                        }
                    }
                });
            });
        });
    }

    {
        let dir = target_dir.clone();
        ui.on_launch_clicked(move || {
            let exe_path = dir.join("JioDive_SBS_Studio.exe");
            let _ = Command::new(exe_path).spawn();
            std::process::exit(0);
        });
    }

    ui.on_close_clicked(|| {
        std::process::exit(0);
    });

    ui.run()
}
