# MP3 Player

A simple Android MP3 player. It lists every MP3 on the phone (newest first), with a
Downloads-only filter, background playback, lock screen controls, and "Open with" support.

Every push to `main` builds the APK with GitHub Actions and publishes it under Releases.

## Features

- **Library**: lists the MP3 files on the phone, newest first. Tap Refresh to rescan.
- **Filter**: All or Downloads. The choice is remembered between launches.
- **Playback**: previous, play, pause, next and shuffle. Playback continues in the background from a media notification.
- **Open with**: an MP3 opened from another app plays here (`audio/mpeg`, `audio/mp3` and `audio/x-mpeg`).
- **Add files**: the + button opens the system file picker, with multiple selection. Picked files are copied into the app's own storage, so they stay playable, and they appear under Added. Use this when a work profile hides files from the app. Long-press an added track to remove it.

## Install

1. On the phone, open the repository's Releases page and download `mp3-player.apk` from the latest build.
2. Open the downloaded file to install it.
3. On first launch, allow access to music and audio files. The app asks for the `READ_MEDIA_AUDIO` permission on Android 13 and later, and `READ_EXTERNAL_STORAGE` on Android 12 and earlier. It also asks for notifications, which it uses for the playback controls.

## Build

The `Build APK` workflow (`.github/workflows/build.yml`) runs on every push to `main` and on manual dispatch. It uses JDK 17 (Temurin) and Gradle 8.9, runs `gradle --no-daemon assembleDebug`, uploads the `mp3-player-apk` artifact, and creates a release named `MP3 Player build <run number>` with `mp3-player.apk` attached.

To build locally you need the Android SDK (compile and target SDK 34) and Gradle 8.9. The repository has no Gradle wrapper.

```
gradle --no-daemon assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Details

- Application id `app.simplemp3.player`, version 1.1, minimum Android 8.0 (API 26).
- Source is in `app/src/main/java/app/simplemp3/player/`: `MainActivity` (library and controls), `PlayerService` (background playback) and `Track`.
