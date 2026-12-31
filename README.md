<p align="center">
  <img src="docs/logo.png" alt="Hydra logo" width="140">
</p>

<h1 align="center">HydraNG</h1>

<p align="center">
  <strong>An Android download manager built on the Hydra download engine.</strong><br>
  Kotlin + Jetpack Compose over <code>libhydra</code>, modelled on the desktop Hydra Download Manager.
</p>

<p align="center">
  <a href="https://github.com/giddyargusfish/hydra-android/actions/workflows/android.yml"><img src="https://github.com/giddyargusfish/hydra-android/actions/workflows/android.yml/badge.svg?branch=main" alt="Android build"></a>
  <img src="https://img.shields.io/badge/app-0.5.0-blue?style=flat-square" alt="Version 0.5.0">
  <img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square" alt="Android 7.0+">
  <a href="LICENSING.md"><img src="https://img.shields.io/badge/app-GPL--3.0--or--later-blue?style=flat-square" alt="App licence"></a>
</p>

---

## Contents

- [What HydraNG is](#what-hydrang-is)
- [Status](#status)
- [Features](#features)
- [Requirements](#requirements)
- [Install](#install)
- [Build from source](#build-from-source)
- [Architecture](#architecture)
- [Changes versus upstream Hydra](#changes-versus-upstream-hydra)
- [Roadmap](#roadmap)
- [Licence](#licence)
- [Credits](#credits)

## What HydraNG is

HydraNG brings the [Hydra](https://github.com/Sensifai-BV/hydra) download engine to Android. Hydra is a fast,
multi-connection download engine and desktop download manager written in Rust by Javad Rajabzadeh; its repository
now lives at Sensifai-BV/hydra (formerly ja7ad/hydra). HydraNG is a fork that adds an Android app on top of the
engine's C ABI (`libhydra`), with the look and features of the desktop manager rebuilt in Kotlin and Jetpack Compose.

It is not distributed through Google Play.

## Status

- App version **0.5.0** (versionCode 28), package `io.github.giddyargusfish.hydrang`.
- Most other features are implemented and build in CI but are **not yet tested on a device**. The per-feature
  status (verified, implemented but untested, not done) is kept in [docs/port-plan.md](docs/port-plan.md).
- The first signed release is **0.5.0** (see [Install](#install)).

## Features

**Downloads**
- Multi-connection file downloads through libhydra, with robust pause and resume from the saved range map.
- Foreground download service; downloads continue with the screen off and survive the app being swiped away.
- Pauses on network loss and resumes on the new network after a Wi-Fi ↔ mobile switch.
- Automatic retries with exponential backoff (5 s doubling, capped at 5 min) for transient failures.
- Clear pause reasons: paused by you, no network, VPN required, Wi-Fi only, low battery, low storage, quota,
  outside the download window.
- Expired-link recovery: a 403/410 or "link expired" response stops the download with a **Refresh address**
  action. A new link is accepted only if it is the same file (size, ETag / Last-Modified), and the partial data is kept.

**Desktop-style manager**
- Hydra logo, desktop palette (light and dark) plus Ocean, Forest, Plum and Sunset palettes, Dynamic Color on
  Android 12+, UI scale 85–130 %.
- Toolbar, categories, sortable columns, customisable toolbar and columns.
- Queues and scheduler, speed limits and speed-limit profiles, quotas, download window, proxy settings.
- Properties per download, metalink, batch add, import list, settings export/import, logs.

**Video (yt-dlp)**
- Via youtubedl-android: format picker, ffmpeg merge, subtitles (embedded or .srt), thumbnail, metadata,
  SponsorBlock.
- yt-dlp self-update, verified against yt-dlp's release signing key.

**Torrents (libtorrent4j)**
- Magnet links, .torrent links and files; file selection; DHT, LSD, UPnP/NAT-PMP; encryption; peer and speed
  limits; sequential download; seeding rules (ratio and/or time); create .torrent files.
- Seeding runs only while HydraNG's service is alive (no background seeding service).

**Other**
- Share/open intents for links, `magnet:` links and `.torrent` files.
- Opt-in browser-extension receiver on localhost (127.0.0.1:6799, fallback 16799); every link is approved in a
  notification.
- UI strings for 29 locales, partly translated, with English fallback.

## Requirements

- Android 7.0 or newer (minSdk 24, targetSdk 36).
- Three APKs per release: arm64-v8a, armeabi-v7a and universal (arm64-v8a, armeabi-v7a and x86_64; 32-bit x86 is not supported).
- Permissions: internet and network state, foreground service (dataSync on Android 10–13, specialUse on 14+),
  wake lock and Wi-Fi state while transferring, notifications, exact alarms (scheduler) and start on boot (resume
  scheduled queues).

## Install

**Releases:** [HydraNG 0.5.0](https://github.com/giddyargusfish/hydra-android/releases/tag/hydrang-v0.5.0)
is the first signed release: install `HydraNG-0.5.0-arm64-v8a.apk` on most phones and tablets,
`HydraNG-0.5.0-armeabi-v7a.apk` on 32-bit ARM devices, or `HydraNG-0.5.0-universal.apk` on any of them and
x86_64.

**CI test builds:** every push builds a debug APK in the
[Android (HydraNG) workflow](.github/workflows/android.yml), uploaded as the
`HydraNG-<version>-universal-debug-apk` artifact (downloading artifacts needs a GitHub sign-in). Debug builds are
signed with a throwaway key per run, so uninstall the previous build before installing a new one, and uninstall
any debug build once before installing a signed release.

## Build from source

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --locked
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/30.0.16248370
scripts/build-android-jni.sh          # builds libhydrang.so into android/app/src/main/jniLibs
gradle -p android assembleDebug       # Gradle 8.14+, JDK 17
```

The APK lands in `android/app/build/outputs/apk/debug/`. More detail, including how UI strings and translations
are generated, is in [android/README.md](android/README.md).

## Architecture

```
Kotlin / Jetpack Compose app (android/)           GPL-3.0-or-later
  ui/          screens, menus, dialogs, theme
  Download*    manager, foreground service, scheduler, reliability (locks, retries, pause reasons)
  video/       yt-dlp via youtubedl-android (Python, yt-dlp, ffmpeg)
  torrent/     libtorrent4j
        │  JNI (HydraNative.kt)
        ▼
libhydrang.so  ← crates/hydra-jni                 MIT OR Apache-2.0
        │  statically links
        ▼
libhydra       ← crates/hydra-ffi (C ABI, include/hydra.h)
  hya-core (scheduler) · hya-net (transport)
```

- `crates/hydra-jni` links only the permissive engine crates and must never depend on the GPL crates
  (`hya-cli`, `hya-gui`, `hya-host`, `hya-updater`); the Android workflow checks this on every build.
- The desktop GUI (`crates/hydra-gui`) is used only as a behavioural reference; no code is copied from it.
- The other crates, the desktop apps, browser extensions, plugins and packaging come from upstream and are not
  part of the Android app.

## Changes versus upstream Hydra

- **Added:** the Android app (`android/`), the JNI bridge (`crates/hydra-jni`), `scripts/build-android-jni.sh`,
  the Android workflow (`.github/workflows/android.yml`) and the port plan (`docs/port-plan.md`).
- **Engine (libhydra):** a typed `HYDRA_ERR_LINK_EXPIRED` error and `hydra_job_set_url`, which probes a new link
  and adopts it only for the same file (`crates/hydra-ffi`, `crates/hydra-net/src/relink.rs`, `include/hydra.h`,
  with ABI tests).
- **Licensing:** LICENSING.md and the notices cover HydraNG; `.cargo/audit.toml` and `Cargo.lock` updated for
  security advisories.
- The upstream README is kept (only its relative links adjusted) in [docs/UPSTREAM-README.md](docs/UPSTREAM-README.md).

## Roadmap

From [docs/port-plan.md](docs/port-plan.md):

- Test the implemented features on devices and mark them verified.
- First signed release (0.5.0) with a permanent key.
- Re-resolve the originally added URL automatically before asking for a new link.
- Not planned or not possible through libhydra's C ABI today: per-connection table, Reed–Solomon bitrot
  protection, site grabber, PAC proxy scripts, browser cookies; desktop-only items such as the floating drop target.

## Licence

| Part | Licence |
|---|---|
| HydraNG Android app (`android/`) | GPL-3.0-or-later (it bundles youtubedl-android, an ffmpeg build with GPL parts and mutagen) |
| `hydra-jni` and the engine crates (`hya-ffi`, `hya-core`, `hya-net`) | MIT OR Apache-2.0 |
| Upstream desktop apps and other crates | as listed in [LICENSING.md](LICENSING.md) |

Licence texts: [LICENSE](LICENSE) (GPL-3.0), [LICENSE-MIT](LICENSE-MIT), [LICENSE-APACHE](LICENSE-APACHE).
Third-party notices: [android/THIRD-PARTY-NOTICES.md](android/THIRD-PARTY-NOTICES.md) and
[THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

## Credits

Hydra, its engine, desktop apps and logo are the work of **Javad Rajabzadeh** and the Hydra contributors
([Sensifai-BV/hydra](https://github.com/Sensifai-BV/hydra), formerly ja7ad/hydra), under the licences in
[LICENSING.md](LICENSING.md). HydraNG would not exist without their engine. The original author's note from the
upstream README, unchanged:

> ### Project Archived — A Personal Note
> 
> It is with genuine regret that I have decided to archive Hydra and discontinue its active development.
> 
> Hydra started as a research-driven project. For nearly a year, I focused on exploring new ideas and developing its core engine and networking architecture. It was never originally intended to become another download manager, but I eventually wanted to make its technology accessible through CLI and GUI applications.
> 
> Unfortunately, I now have to dedicate my time and focus to a much larger project related to my professional work, making it impossible to continue maintaining Hydra.
> 
> The software landscape has also changed considerably, with AI-assisted development making it easier than ever to create new download managers. Although I still believe in the engineering ideas behind Hydra, I can no longer give it the attention it deserves.
> 
> I'm genuinely sorry that I couldn't take this project further. I had bigger plans for Hydra and hoped to see its core engine used by more people and projects.
> 
> Thank you to everyone who supported, tested, or showed interest in Hydra. I hope the work and ideas behind it will remain useful to others.
> 
> **Thank you for being part of this journey.**
> 
> — Javad Rajabzadeh
