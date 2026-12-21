<p align="center">
  <img src="assets/icon.png" width="128" height="128" alt="JK Media Player Icon" style="border-radius: 28px;" />
</p>

<h1 align="center">JK Media Player — Open-Source Music &amp; Video Player for Android</h1>

<p align="center">
  A free, ad-free, open-source music and video player for Android built with Kotlin, Jetpack Compose
  (Material 3), and the LibVLC Android NDK engine. Play local audio and video offline, stream over
  your local Wi-Fi or optional extensions, and stay completely free of accounts, ads, or trackers.
</p>

<p align="center">
  <a href="https://github.com/DARKBOYJYOTI/jk-media-player/releases/latest"><img src="https://img.shields.io/github/v/release/DARKBOYJYOTI/jk-media-player?style=flat-square&color=FA2D48&logo=android&label=Release" alt="Latest Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-536DFE?style=flat-square" alt="License: GPLv3" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.2.10-7F52FF?style=flat-square&logo=kotlin" alt="Kotlin" /></a>
  <a href="https://developer.android.com/jetpack/compose"><img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?style=flat-square&logo=jetpackcompose" alt="Jetpack Compose" /></a>
  <a href="https://www.videolan.org/vlc/download-android.html"><img src="https://img.shields.io/badge/Core-LibVLC%203.7.8-FF8800?style=flat-square&logo=vlcmediaplayer" alt="LibVLC" /></a>
</p>

---

## Overview

**JK Media Player** combines a dedicated music player and a full-featured video player into one lightweight APK using a **Dual-Launcher Architecture**:

- **JK Music (`.MusicLauncher`)**: Opens directly into an audio-first music experience with dynamic mesh artwork gradients, synchronized lyrics, bit-perfect playback, and persistent queue/position resume.
- **JK Videos (`.VideoLauncher`)**: Opens directly into a folder-based video explorer with gesture controls, +200% LibVLC software preamp boost, live keyframe scrubbing, hardware decoding, and multi-script subtitle rendering.

Both launchers share the same local metadata engine, extension catalog, and two-way sync layer while staying cleanly separated.

---

## Key Features

### Music Experience
- **Audio-First Library**: Strict audio filtering keeps video files out of your music library, with support for Songs, Albums, Artists, Folders, Playlists, and Blacklisting.
- **Now-Playing Sheet**: Dynamic mesh ambient gradients extracted from album art, smooth 1:1 drag physics, and full Light/Dark theme support.
- **Persistent Playback & Position Resume**: Automatically saves your active track, queue, and exact playback position (`positionMs`) across pauses, seeks, and app restarts.
- **Synchronized Lyrics**: Free online karaoke lyrics via public LRCLIB integration with tap-to-seek support.
- **Bit-Perfect Audio & Up Next Queue**: Direct native Android `AudioTrack` output, drag-to-reorder Up Next queue, and built-in millisecond-precision **Ringtone Maker**.
- **Play Party (Beta)**: Listen together across multiple Android devices over local Wi-Fi or Mobile Hotspot with 4-digit room pairing, local audio caching, read-only guest lock, and optional Host volume sync.
- **Resilient Online Playback**: End-to-end Cloudflare DNS-over-HTTPS (`1.1.1.1`) with IPv4-first resolution, localhost stream proxy, and automatic offline caching for liked online songs.

### Video Experience
- **Universal Codec Decoding**: Powered by LibVLC 3.7.8 for MKV, MP4, AVI, FLV, WMV, MOV, TS, WebM, and more.
- **Hardware Acceleration & Live Scrubbing**: MediaCodec hardware decoding with automatic software fallback, plus throttled live keyframe scrubbing with automatic scrub audio muting.
- **Intuitive Gestures**:
  - Left edge swipe: Screen brightness.
  - Right edge swipe: Volume (0–100%) and LibVLC software boost (101–200%).
  - Horizontal swipe: Precision timeline scrubbing.
  - Double tap: ±10s seeking.
- **Aspect Ratio, Zoom & Picture Profiles**: Fit / Stretch / Cropped modes, smooth pinch-to-zoom, and native Standard / Vivid / Cinema color profiles.
- **Multi-Script Subtitles & Audio Tracks**: Embedded `.ass` / `.ssa` / `.srt` tracks (Devanagari, Bengali, Arabic, CJK via Fontconfig) and external `.srt` / `.vtt` files.
- **PiP, Background Audio & Media Info**: Seamless Picture-in-Picture (with optional Auto-PiP), background audio playback, and a theme-aware on-device Media Info dialog.

### Official Extensions Ecosystem
JK Media Player stays 100% offline-first out of the box. Install official companion extensions from [**DARKBOYJYOTI/jkm-extension**](https://github.com/DARKBOYJYOTI/jkm-extension) and manage them directly under **Settings → Extensions** (in both JK Music and JK Videos):

| Extension | Target | Highlights |
| :--- | :--- | :--- |
| **JKM Online Music** | JK Music | Online search, Quick Picks, Mood mixes, Trending, New Releases, Up Next radio, and offline caching for liked online tracks |
| **JK Media Server** | JK Music & JK Videos | Local Wi-Fi streaming to desktop & mobile browsers via a Svelte 5 Web UI, live fMP4 audio remuxing (AC3/EAC3/DTS/Dual-Audio), FFmpeg embedded & external WebVTT subtitles, mDNS (`jkmedia.local`), password-protected sessions, and real-time two-way sync (music queue/position, likes, playlists, and video watch progress) |

---

## Repository Structure

```text
jk-media-player/
├── app/                     # Main Android application module (Kotlin + Jetpack Compose)
├── assets/                  # App icons and branding assets
├── licenses/                # Third-party font and library licenses
├── .github/workflows/
│   ├── dev-build.yml        # Automated signed dev builds on push to `dev`
│   └── android.yml          # Manual release workflow (creates signed GitHub Releases)
├── build.gradle.kts
└── settings.gradle.kts
```

### Branching & Release Workflow
- **`main`**: Production-ready branch used for official tagged GitHub Releases (`vX.Y.Z`).
- **`dev`**: Active development branch; pushes trigger automated `Dev build` CI artifacts.
- **Releasing**: Fast-forward merge `dev` into `main`, bump `versionCode` / `versionName` in `app/build.gradle.kts`, and run the **Android build** workflow (`build_type: release`, `release_tag: vX.Y.Z`).

---

## Tech Stack

| Component | Technology |
| :--- | :--- |
| **Language** | Kotlin 2.2.10 |
| **UI Framework** | Jetpack Compose (BOM 2024.10.00) + Material 3 |
| **Media Core** | LibVLC Android NDK (`org.videolan.android:libvlc-all:3.7.8`) |
| **Networking** | OkHttp + Cloudflare DoH (`1.1.1.1`) + Localhost Stream Proxy |
| **Image Loading** | Coil 2.7.0 (with `VideoFrameDecoder`) |
| **Build Toolchain** | Android Gradle Plugin 8.10.1 / Gradle 8.11.1 |
| **SDK Levels** | Compile SDK 36 (Android 16) / Target SDK 35 / Min SDK 24 (Android 7.0) |

---

## Building from Source

### Prerequisites
- Android Studio Ladybug (or newer)
- JDK 17+
- Android SDK Platform 36

### Build Commands
```bash
git clone https://github.com/DARKBOYJYOTI/jk-media-player.git
cd jk-media-player

# Debug APK
./gradlew assembleDebug

# Signed Release APK (requires signing env vars or keystore.properties)
./gradlew assembleRelease
```

---

## Privacy & Permissions

- **No telemetry, ads, or analytics.**
- **No user accounts or cloud lock-in.**
- Optional online artwork and lyrics use public endpoints (LRCLIB, iTunes Search API, Deezer).
- Storage permissions are used strictly to discover and play local media files.

---

## License

Licensed under the **GNU General Public License v3.0 (GPLv3)**. See [LICENSE](LICENSE) for full terms.

### Third-Party Acknowledgments
- **LibVLC / VideoLAN** (LGPL v2.1+ / GPL v3)
- **JAudiotagger** (LGPL v2.1+)
- **Inter** typeface by Rasmus Andersson ([SIL OFL 1.1](licenses/Inter-OFL.txt))
- **LRCLIB**, **Coil** (Apache 2.0), **OkHttp** (Apache 2.0), **AndroidX / Jetpack Compose** (Apache 2.0)
