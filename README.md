# JioDive SBS Studio (Pixel 9a Edition)

> [!IMPORTANT]
> ### ⬇️ 1-Click Windows Download (Latest Release)
>
> | Package | Description | Direct 1-Click Download |
> |---|---|---|
> | **Windows Installer (Recommended)** | Installs **JioDive SBS Studio** with Desktop & Start Menu VR icons | [**Download `JioDive_SBS_Studio_Setup.exe`**](https://github.com/aryan4502/jiodive-sbs-studio/releases/latest/download/JioDive_SBS_Studio_Setup.exe) |
> | **Portable Executable** | Standalone single-file launcher (no install needed) | [**Download `JioDive_SBS_Studio.exe`**](https://github.com/aryan4502/jiodive-sbs-studio/releases/latest/download/JioDive_SBS_Studio.exe) |
>
> *All releases & changelogs: [GitHub Releases](https://github.com/aryan4502/jiodive-sbs-studio/releases)*

Native Windows desktop application built with **Rust + Slint** for converting movies into Side-by-Side (SBS) VR format calibrated for **Google Pixel 9a** and the **JioDive VR** headset.

## Features
- **Pixel 9a First Preset (Immutable Built-in)**: `Pixel 9a (2424×1080)`, `Fit Full`, `70%` Safe Screen Size, `+90 px` Eye Inward Shift (63mm IPD), `14%` YouTube VR Barrel Warp.
- **GPU Hardware Acceleration**: Auto-detects NVIDIA NVENC (`h264_nvenc`), AMD AMF, Intel QSV, or `libx264` CPU fallback with `-hwaccel auto`.
- **Real-Scale JioDive VR Simulator**: Live Pixel 9a (`154.7 × 73.3 mm`) + JioDive IPD/Focus scroll wheel preview.
- **Live Audio & Subtitle Preview**: Real-time `rodio` stereo preview audio, dual-audio track switcher, and embedded / `.srt` subtitle burn-in.
- **VLC-Ready Full-Movie & 30s Test Export**: Exports `.mp4` (`yuv420p`, `aac` stereo, `+faststart`) with live FPS/speed/size telemetry and supports extensionless/large video files.
- **In-App OTA Updates**: Check and install future updates directly from **Settings → Check for Updates**.

## Build from Source
```powershell
cargo build --release
```
