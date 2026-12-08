# Sonara for Windows

Compose Multiplatform (JVM) desktop app that shares `:innertube`, `:openflac`, `:connect`, and Listen Together protocol code with the Android app. Audio playback uses `libmpv` via JNA alongside Nova Automix (dual-deck FFmpeg/JavaCPP + ONNX Runtime BeatThis & Open-Unmix + Signalsmith Stretch LoopMix + WASAPI/JavaSound output).

## First-time setup

```powershell
# ~120 MB, gitignored
powershell -ExecutionPolicy Bypass -File desktop/scripts/fetch-libmpv.ps1
```

JDK 21 is required (Temurin JDK 21 or Android Studio / JetBrains Runtime 21).

## Run / test / package

```powershell
.\gradlew.bat -p desktop :app:run
.\gradlew.bat -p desktop :app:test
.\gradlew.bat -p desktop :app:createDistributable
powershell -ExecutionPolicy Bypass -File desktop/scripts/build-installer.ps1 -Unsigned
```

You can also use the root helper script:

```bat
build_desktop_helper.bat :app:test
```

## Layout

| Path | What |
| --- | --- |
| `app/.../Main.kt` | Window setup, Direct3D/GPU config, tray, Windows Media Session, single-instance guard |
| `app/.../automix/` | Nova dual-deck Automix audio engine, ONNX beat/vocal trackers, native LoopMix & WASAPI sink |
| `app/.../player/Mpv.kt` | JNA binding to `libmpv-2.dll` (load, pause, seek, Dolby passthrough, video, events) |
| `app/.../player/StreamResolver.kt` | Video ID to stream URL resolution & lossless matching |
| `app/.../player/DesktopPlayer.kt` | Queue, transport state, and effects state as `StateFlow` |
| `app/.../ui/` | Theme, Brina Glass & Lite graphics mode, Home, Search, Library, Full Player, Lyrics, Settings |
| `installer/SonaraSetup.cs` | Native WPF Windows Setup & Uninstaller |
