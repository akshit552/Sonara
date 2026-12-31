<p align="center">
  <img src="assets/img.png" width="150" alt="Sonara Logo">
</p>

<h1 align="center">Sonara</h1>

<p align="center">
  <em>Sound, refined — a fast, open-source music player for Android and Windows PC.</em>
</p>

<p align="center">
  <a href="https://github.com/akshit552/Sonara/releases/latest"><img src="https://img.shields.io/github/v/release/akshit552/Sonara?label=release&style=for-the-badge&labelColor=0d1117&color=F5B700" alt="Latest release"></a>
  <a href="https://github.com/akshit552/Sonara/releases"><img src="https://img.shields.io/badge/platform-Android%20%C2%B7%20Windows%2010%2F11-F5B700?style=for-the-badge&labelColor=0d1117" alt="Android and Windows 10/11"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-F5B700?style=for-the-badge&labelColor=0d1117" alt="License: GPL-3.0"></a>
</p>

---

## Overview

Welcome to **Sonara** (`v1.0.703`), rebranded and maintained by **akshit552** and **SkyPop18** on [GitHub](https://github.com/akshit552/Sonara).

Sonara unifies mobile and desktop around a dark emerald and candlelit-gold visual language, a rebuilt Windows PC player and cinema video window, Immersive Lyrics, bit-perfect audio output, and fixed Discord Rich Presence on both platforms.

## What's New in v1.0.703 (from v1.0.601 / v1.0.602)

### Android
- **Bit-perfect output:** Direct USB driver support, exclusive mode, and mixer bypass for DACs (`playback/audio/bitperfect`), plus a reworked Sound Output sheet.
- **Player & Immersive Lyrics:** Reversible 420 ms Now Playing ↔ lyrics gesture, cover docking from lyrics & queue, artwork-colored seek bar, credits trimmed from top, and quick re-sync button.
- **Lyric sharing:** Export lyrics as a card, story image, or word-synced video.
- **Video:** Quality picker and pinch to fill or fit.
- **Interface & dock:** Dark emerald & candlelit-gold theme, spring-driven dock physics, shared glass material with refraction and top-lit rims, redesigned Settings/About/Software Update.
- **Sync & stability:** Upload local playlists from phone to desktop, Sound Chem cloud sync/export/import without double counting, back-gesture jump fixes, and crash fixes for More Options, Theme settings, and Equalizer.
- **Discord Rich Presence:** Rebranded buttons (`Listen on Sonara` / `Visit Sonara`) pointing to `https://github.com/akshit552/Sonara`.

### Windows PC (Desktop)
- **Rebuilt player:** Full-bleed cover stage, cover flight from dock, split-view lyrics, artwork-tinted progress bars, and artist info cards.
- **Immersive Lyrics:** Words fly forward in step with edge beams, clock overlay, and word icons, powered by the shared parallel lyrics engine (~2 s to first lyrics).
- **Floating cinema video player:** Glass controls, color-matched glow, captions, and compact detached small-window mode.
- **Glass system:** Expanded desktop glass surfaces driven by a single intensity slider.
- **Mini player & shortcuts:** Always-on-top mini player, tray panel, `Ctrl+K` quick search, editable keyboard shortcuts, Home moods, Listen Again, and reorderable sections.
- **Audio & performance:** Beat-matched mixing between songs, reworked Sound Output popup, persistent shader cache (~15 ms popups vs ~150–200 ms), zero rendering while minimized, first frame improved from ~2.3 s → ~0.5 s.
- **Installer (EXE):** Rebranded to **Sonara Setup** / **Uninstall Sonara** while keeping the **exact same visual design, layout, animations, and artwork** as Exhale.
- **Discord Rich Presence (Fixed):** Fixed `DiscordIpc` falsely reporting success when Discord returned an `ERROR` frame, added valid clickable buttons (`Listen on Sonara` / `Visit Sonara`), and updated icon/website URLs to `akshit552/Sonara`.

### Shared (Android & PC)
- **Sound Chem:** Listening minutes counted across phone and PC with cloud sync, export, import, and no double counting.
- **Parallel search:** Queries every source in parallel, ranks results directly, forgives typos and alternate scripts, and plays searched tracks' own mix.
- **Unified setup & splash:** Two-page first-launch setup with live theme picker and matching 1.5 s animated splash.
- **Resumable downloads** on dropped connections.

## Credits & Links

- **Maintainers:** [akshit552](https://github.com/akshit552/), [SkyPop18](https://github.com/SkyPop18)
- **Support:** [Buy us a tea](https://supportme-akshat.netlify.app/)
- **Repository:** [https://github.com/akshit552/Sonara](https://github.com/akshit552/Sonara)
- **Releases:** [https://github.com/akshit552/Sonara/releases](https://github.com/akshit552/Sonara/releases)
- **Issues:** [https://github.com/akshit552/Sonara/issues](https://github.com/akshit552/Sonara/issues)
- **Upstream base & open-source credits:** Built on GPL-3.0 open-source work including Exhale (`ozyern`), Convx, BitChord, Kizzy, BetterLyrics, LRCLIB, KuGou, NewPipe Extractor, Kyant Backdrop, and libmpv.

## License

Sonara is licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE) and [NOTICE](NOTICE) for details.
