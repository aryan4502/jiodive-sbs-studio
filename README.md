# JioDive SBS Studio (Windows & Android)

> [!IMPORTANT]
> ### ⬇️ 1-Click Downloads (Latest Release)
>
> | Platform | Package | Description | Direct 1-Click Download |
> |---|---|---|---|
> | **Android (Phone)** | **Live VR Player (`.apk`)** | Instant **60 FPS Live SBS** playback on Pixel 9a (Zero Export!) | [**Download `JioDive_VR_Player.apk`**](https://github.com/aryan4502/jiodive-sbs-studio/releases/latest/download/JioDive_VR_Player.apk) |
> | **Windows** | **Installer (Recommended)** | Installs **JioDive SBS Studio** with Desktop & Start Menu VR icons | [**Download `JioDive_SBS_Studio_Setup.exe`**](https://github.com/aryan4502/jiodive-sbs-studio/releases/latest/download/JioDive_SBS_Studio_Setup.exe) |
> | **Windows** | **Portable Executable** | Standalone single-file launcher (no install needed) | [**Download `JioDive_SBS_Studio.exe`**](https://github.com/aryan4502/jiodive-sbs-studio/releases/latest/download/JioDive_SBS_Studio.exe) |
>
> *All releases & changelogs: [GitHub Releases](https://github.com/aryan4502/jiodive-sbs-studio/releases)*

## Android Live VR Player (`android/`)
Built with **Kotlin + Jetpack Media3 ExoPlayer + OpenGL ES 3.0 GLSL Shaders** for **zero-export, 60 FPS live Side-by-Side playback** directly on your phone:
- **`Pixel 9a First Preset`** (`70%` scale, `+90 px` inward IPD, `14%` YouTube VR barrel warp) & **`Far-Lens HD Preset`** (`82%` scale, `+82 px`, `6%` warp).
- Live **Optics Sliders** (adjust Screen Size, IPD Shift, Barrel Warp while watching in real time).
- Supports `.mp4`, `.mkv`, and extensionless video files, dual-audio track switching, and dual-eye mirrored embedded/`.srt` subtitles.

## Windows Desktop Studio (`src/`, `ui/`)
Native **Rust + Slint** desktop studio with RTX NVENC GPU acceleration, Multi-Movie Batch Queue, True Pause/Resume, Restart Checkpoint Resume, and In-App OTA Updates.
