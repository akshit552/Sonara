<p align="center">
  <img src="assets/img.png" width="150" alt="Sonara Logo">
</p>

<h1 align="center">Sonara</h1>

<p align="center">
  <em>Sound, refined — a fast, open-source music player for Android, Windows PC, and Android TV.</em>
</p>

<p align="center">
  <a href="https://github.com/akshit552/Sonara/releases/latest"><img src="https://img.shields.io/github/v/release/akshit552/Sonara?label=release&style=for-the-badge&labelColor=0d1117&color=F5B700" alt="Latest release"></a>
  <a href="https://github.com/akshit552/Sonara/releases"><img src="https://img.shields.io/badge/platform-Android%20%C2%B7%20Windows%2010%2F11%20%C2%B7%20Android%20TV-F5B700?style=for-the-badge&labelColor=0d1117" alt="Android, Windows 10/11, and Android TV"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-F5B700?style=for-the-badge&labelColor=0d1117" alt="License: GPL-3.0"></a>
</p>

---

## Overview

Welcome to **Sonara** (`v1.0.601`). Sonara brings one unified, high-craft music experience across every screen you listen on:

- **Sonara for Android** — Kotlin & Jetpack Compose with Brina Glass UI, synced karaoke lyrics, offline downloads, 10-band equalizer, spatial audio, Android Auto, Wear OS companion, and Connect handoff.
- **Sonara for Windows PC** — Compose Multiplatform desktop app powered by `libmpv`, Nova dual-deck **ONNX Automix** (Beat This + Open-Unmix + Signalsmith Stretch LoopMix), WASAPI exclusive mode, Dolby passthrough, music videos up to 2160p, system tray & media keys, Discord Rich Presence, and Last.fm / ListenBrainz scrobbling.
- **Sonara for Android TV (Low-End TV Ready)** — Full-featured Leanback & D-pad remote edition tailored for both Google TV and budget 1–2 GB RAM / 32-bit `armeabi-v7a` TV boxes, automatically disabling heavy glass blur and live shaders while keeping every playback, lyrics, library, search, network storage, equalizer, and Listen Together feature working smoothly.

## Screenshots

### Android

<p align="center">
  <img src="assets/screenshots/home.jpg" width="19%" alt="Home" />
  <img src="assets/screenshots/player.jpg" width="19%" alt="Now playing" />
  <img src="assets/screenshots/lyrics.jpg" width="19%" alt="Synced lyrics" />
  <img src="assets/screenshots/about.jpg" width="19%" alt="About" />
  <img src="assets/screenshots/listen-now.jpg" width="19%" alt="Listen Now" />
</p>

### Windows PC

<p align="center">
  <img src="assets/screenshots/desktop-home.jpg" width="98%" alt="Sonara for Windows: Home" />
</p>
<p align="center">
  <img src="assets/screenshots/desktop-player.jpg" width="49%" alt="Sonara for Windows: Now playing" />
  <img src="assets/screenshots/desktop-lyrics.jpg" width="49%" alt="Sonara for Windows: Synced lyrics" />
</p>
<p align="center">
  <img src="assets/screenshots/desktop-artist.jpg" width="49%" alt="Sonara for Windows: Artist page" />
  <img src="assets/screenshots/desktop-about.jpg" width="49%" alt="Sonara for Windows: Settings, About" />
</p>

### Android TV

<p align="center">
  <img src="assets/tv-banner.png" width="320" alt="Sonara for Android TV Banner" />
</p>

## Features

**Look & feel**

- **Brina Glass UI** — live, dynamic backdrop blurs (powered by [Haze](https://github.com/chrisbanes/haze) and Kyant Backdrop), with automatic fallback to lightweight frosted plates on low-RAM devices and low-end TVs.
- **Dynamic theming** — colors adapt to whatever album art is on screen, plus custom themes and presets.
- **Always-on display & Ambient Mode** — clean now-playing display when idle.

**Listening & Audio Engine**

- **Stream & offline** — play directly or download tracks for offline listening, plus lossless FLAC/ALAC/WAV via OpenFLAC and local/network SMB & WebDAV storage.
- **Synced lyrics** — real-time, word-by-word karaoke and line-by-line lyrics from multiple providers with romanization and AI translation support.
- **Built-in 10-band equalizer & DSP** — shape your sound with presets, 8D audio, silence skipping, normalization, and speed/pitch presets.
- **Nova Automix (Windows PC)** — beat- and phrase-matched DJ transitions powered by ONNX beat tracking, vocal masking, and Signalsmith Stretch loop mixing.
- **Serious Desktop Audio** — Dolby passthrough to your receiver or soundbar, WASAPI exclusive mode, and high-quality resampling.

**Multi-Screen & Social**

- **Sonara Connect** — pair your Android phone and Windows PC over Wi-Fi to mirror playback and hand off queues mid-song.
- **Sonara for Android TV** — full D-pad remote focus rings, hardware media key shortcuts (`Play/Pause`, `Next`, `Prev`, `FF`, `Rewind`, `Search`, `Menu`, `Info`), persistent TV sidebar, and **Low-End TV Optimization** (`Auto / On / Off` in *Settings → Appearance*).
- **Sonara for Wear OS & Android Auto** — control playback and read lyrics on your watch or in your car.
- **Scrobbling & Rich Presence** — Last.fm, ListenBrainz, and Discord Rich Presence.
- **Listen Together** — listen in sync with friends via room codes.
- **Backup & restore** — export and import your library, playlists, and preferences.

## Downloads & Installation

Check the [Releases](https://github.com/akshit552/Sonara/releases) page for pre-built installers and APKs:

| Platform | File | Notes |
| --- | --- | --- |
| **Android (Phone / Tablet)** | `Sonara-1.0.601.apk` | Android 8.0+ (API 26+); `universal` (64-bit) & `arm32` variants |
| **Android TV / Low-End TV** | `Sonara-TV-1.0.601-arm32.apk` | Leanback + D-pad UI, `arm32` (`armeabi-v7a`) for budget TV boxes; `Sonara-TV-1.0.601-universal.apk` for 64-bit / universal |
| **Windows 10 / 11 (64-bit)** | `Sonara-Setup-1.0.601.exe` | Per-user installer (no admin required) or portable `Sonara-Portable` |

## Building from Source

You'll need **JDK 21** and **Android SDK Platform 37** (with NDK `27.0.12077973`).

### Android (Phone / Tablet)

```bash
./gradlew :app:assembleUniversalFossDebug
./gradlew :app:testUniversalFossDebugUnitTest
```

### Android TV (Low-End & Standard TVs)

```bash
# Low-end 32-bit ARM TV boxes & smart TVs (armeabi-v7a, works on most 64-bit TVs too)
./gradlew :app:assembleArm32TvRelease

# 64-bit / emulator Android TV build
./gradlew :app:assembleUniversalTvRelease

# TV unit tests
./gradlew :app:testArm32TvDebugUnitTest
```

### Windows PC

Requires **JDK 21** (with `jpackage`, e.g. Temurin JDK 21 or JetBrains Runtime 21) and `libmpv-2.dll`:

```powershell
powershell -ExecutionPolicy Bypass -File desktop\scripts\fetch-libmpv.ps1   # fetches libmpv-2.dll once
.\gradlew.bat -p desktop :app:run                                         # run desktop app
.\gradlew.bat -p desktop :app:test                                        # run desktop unit tests
powershell -ExecutionPolicy Bypass -File desktop\scripts\build-installer.ps1 -Unsigned
```

More details in the [Contributing Guidelines](.github/CONTRIBUTING.md) and [Windows Desktop Guide](desktop/README.md).

## Credits

- **Lead Developer:** [Akshit Uikey (@akshit552)](https://github.com/akshit552)
- Built upon open-source foundations including [OpenTune by Arturo254](https://github.com/Arturo254/OpenTune), [Convx](https://github.com/cosmictaserdev-creator/Convx), `libmpv`, Compose Multiplatform, Media3, NewPipe Extractor, Haze, and Kyant Backdrop.

## Contributing

Pull requests are always welcome — bug fixes, UI refinements, TV remote enhancements, or translations. See the [Contributing Guidelines](.github/CONTRIBUTING.md) and [Code of Conduct](CODE_OF_CONDUCT.md).

## Privacy

Sonara has no account of its own, no ads, and no analytics. It connects only to the services that play and describe your music, and optional integrations (Last.fm, ListenBrainz, Discord) remain disabled until you enable them.

## License

Sonara is released under the [GNU GPL v3](LICENSE).

---

<p align="center">
  Sound, refined — built for Android, Windows PC, and Android TV.
</p>
