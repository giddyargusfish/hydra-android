# HydraNG (Android) port plan

HydraNG is the Android app for the Hydra download engine: Kotlin + Jetpack
Compose on top of `libhydrang.so` (`crates/hydra-jni`), which links only the
permissive engine crates (`hya-ffi`, `hya-core`, `hya-net`). Since 0.5.0 the
app as a whole is **GPL-3.0-or-later** (it bundles youtubedl-android, an ffmpeg
build with GPL parts, and libtorrent4j); `hydra-jni` and the engine crates stay
MIT OR Apache-2.0 (see LICENSING.md). The desktop GUI
(`crates/hydra-gui`) is GPL-3.0 and is used **only as a behavioural
reference**: no code is copied from it, from `hya-cli`, `hya-host` or
`hya-updater`. Facts such as category names, file-type lists, palette colours
and queue/scheduler fields were re-typed as data.

| Milestone | Status |
|---|---|
| M0 spike: one download through libhydra, CI debug APK | merged (#1, #2) |
| M1 manager: list, robust pause/resume, FGS, network handover | merged (#3) |
| M2 desktop parity (this section) | merged (#4) |
| 0.5.0 Instinct 0.4.18 merge: video, torrents, menus, settings | merged (#5, #6) |
| Background reliability and expired-link recovery | merged (#7) |

Legend: `[x]` verified on a device · `[~]` implemented, builds in CI, **not
yet tested on a device** · `[ ]` not done, with the reason or plan.

## Desktop parity

Inventory source: `crates/hydra-gui/src/ui/{toolbar,categories,table,menu}.rs`,
`app.rs` (`OptTab`), `model.rs` (`Settings`, `Schedule`, `QueueDef`,
`SpeedProfile`, `DlQuota`, categories), `proxy.rs`, `plugins.rs`, `scan.rs`,
`sounds.rs`, `i18n.rs` + `assets/locale`, `hydata.rs`, `update.rs`,
`files.rs`, `windows/*`, and the README "Key Features".

### Look and feel
- [~] Hydra logo as the launcher icon: adaptive icon (white background, logo
  inside the 66 dp safe zone), monochrome layer for themed icons, legacy
  mdpi–xxxhdpi PNGs, round icon; logo in the top bar, drawer and About.
  Notification small icon is the logo silhouette.
- [~] Desktop palette (Win11 style: `#F0F0F0` chrome, white surfaces,
  `#0078D7` accent, `#CCE8FF` selection, hairline grid, green progress) as a
  Material 3 scheme, plus a dark palette.
- [~] Theme System default / Light / Dark (View > Theme and Options).
- [~] Toolbar with the desktop buttons and coloured icons: Add URL, Resume,
  Stop, Stop All, Delete, Delete Completed, Options, Scheduler, Start Queue,
  Stop Queue, Speed Limit; enabled/disabled from the selection; scrolls
  sideways on a phone.
- [~] Hide toolbar text (View menu / Options) and Customize toolbar (show/hide
  each button in Options > General). Reordering buttons: [ ] not done (low
  value on a phone).
- [~] Categories tree in a navigation drawer: All Downloads > Compressed,
  Documents, Music, Programs, Video, AI & Datasets (+ user categories);
  Unfinished and Finished (each expandable by category); Queues (each queue);
  counts on every node.
- [~] Download list rows: file name, size, status, time left, transfer rate,
  last try, queue, progress bar, category icon.
- [~] Table mode with the desktop columns (File Name, Q, Size, Status, Time
  left, Transfer rate, Last Try, Description); automatic on wide screens /
  landscape (>= 600 dp), or forced List/Table; tap a header to sort; Options
  > General chooses the visible columns. Column widths are fixed (no drag to
  resize).
- [~] Selection: tap selects, long-press starts multi-select, tapping a
  selected row opens Properties; per-row menu replaces right-click.
- [~] Find (search by file name or address).
- [~] Arrange Files: by order of addition, A–Z, Z–A, size, status, queue.
- [ ] View > Scale / font size: Android's system font and display size apply
  instead; no in-app scale.
- [ ] Show drop target (desktop floating window): N/A on Android; share/open
  link capture covers the same need.

### Menus (desktop Tasks / File / Downloads / View / Help)
- [~] Tasks: Add new download, Add batch download, Add batch download from
  clipboard, Add batch download from text file, Export download URLs,
  Import/export (Options > Backup), Exit (stops downloads and the service).
- [~] Downloads: Select all, Pause All, Stop All, Delete All Completed,
  Scheduler, Start/Stop each queue, Speed Limiter.
- [~] View: Theme, Arrange Files, Layout (list/table), Toolbar text,
  Language, Logs.
- [~] Help: About HydraNG, Check for updates, Hydra Home Page, Report an
  Issue, Contribute on GitHub.
- [~] Per-download menu: Open, Open folder, Share, Copy address, Resume/Stop
  Download, Redownload, Move to queue, Remove from queue, Move up/down in
  queue, Properties, Delete.
- [ ] Keyboard Shortcuts window: N/A (no keyboard on most phones).
- [ ] Run site grabber: not in libhydra's C ABI; would need a crawler
  written for HydraNG. Planned later.

### Adding downloads
- [~] Add URL dialog: clipboard prefill, address, Save as (suggested from the
  URL), category (automatic by type or chosen), queue, Start Download /
  Download Later.
- [~] More options: mirrors (one per line; passed to the engine as extra
  sources), description, login/password, Referer, Cookie, connections for
  this file, per-file speed limit, checksum (algorithm + expected digest),
  "Look up checksum on the server".
- [~] Batch add: paste any text (every link is used), or a pattern such as
  `file[001-120].jpg` / `[a-z]`; from clipboard or a text file; category and
  queue; start now or later.
- [~] Share-intent capture (`ACTION_SEND` text) and "Open with HydraNG" for
  http/https links (`ACTION_VIEW`); several links in one share open the batch
  dialog.
- [~] Clipboard monitor, Android style: when HydraNG comes to the foreground
  with a new link on the clipboard it offers it (Android 10+ blocks reading
  the clipboard in the background). Toggle in Options > General.
- [~] Duplicate-file handling: Ask / add a number / overwrite / skip
  (Options > Save to); the Add dialog asks when set to Ask.
- [~] Site logins (Options > Sites): host + login, applied automatically to
  matching downloads.

### Download control and details
- [~] Resume, Stop, Stop All, Pause All, Delete (with or without the file),
  Delete Completed, Redownload (restart from zero), Move/Rename (not while
  running; finished files are renamed in place in MediaStore/SAF).
- [~] All M1 robustness kept: engine state file + `wanted` set, reconcile
  loop, retry backoff, `dataSync` foreground service with `onTimeout`,
  NetworkCallback handover pause/resume, restore on process restart.
- [~] Properties screen (desktop progress/properties window): address,
  status, size, downloaded (%), transfer rate, average rate, time left,
  resume capability, connections (live + limit), sources, ranges, retries /
  stalls, progress bar, range bar, saved location, category, queue, added /
  last try / started / finished dates, description; Pause/Resume, Open, Open
  folder, Share, Copy address, Redownload, Move/Rename, Delete.
- [~] Per-source table (mirrors): bytes, speed, connections, latency,
  errors, active — from `hydra_job_get_sources`.
- [~] Per-download speed limiter (`hydra_job_set_max_bytes_per_second`,
  applies immediately) and login (`hydra_job_set_credentials`).
- [ ] Per-connection table (desktop "N. / Downloaded / Info" rows): the C
  ABI reports counts and per-source stats, not per-connection rows; the range
  bar and source table stand in for it.
- [~] Checksum: expected digest verified by the engine on completion
  (`hydra_checksum_t`: MD5, SHA-1, SHA-256, SHA-512, BLAKE3); remote lookup
  of `<url>.sha256|.sha512|.sha1|.md5` and `SHA256SUMS`/`checksums.txt`;
  "Verify file" on the phone (MD5/SHA-1/SHA-256/SHA-512) with match result.
  BLAKE3 can only be checked by the engine during download.
- [ ] Reed–Solomon bitrot protection: not exposed by the C ABI.

### Categories and saving
- [~] Auto-categorise by extension with the desktop's lists (Compressed,
  Documents, Music, Programs, Video, AI & Datasets; no extension ->
  Programs; otherwise General).
- [~] Options > File types: edit each category's extensions, add/remove user
  categories, restore defaults.
- [~] Finished files move to Download/HydraNG (MediaStore) or to a folder the
  user picks with the system folder picker (SAF), optionally in a subfolder
  per category.
- [ ] "Remember last folder" per download / per-category folders other than
  subfolders: the SAF picker covers one root; per-download destination
  pickers are planned.

### Queues and scheduler
- [~] Main download queue and Synchronization queue (built-in) plus user
  queues: create, rename, delete; files at once (1–16); start/stop now;
  members listed in order with move up/down/remove; queue state survives a
  process restart.
- [~] Scheduler per queue: start time, once or chosen days of the week, stop
  time, retries per failed file, "when done" action (nothing /
  notification / notification + sound / close the background service).
  Desktop shut-down/sleep/log-off actions are N/A on Android.
- [~] AlarmManager: `setExactAndAllowWhileIdle` when "Alarms & reminders"
  (`SCHEDULE_EXACT_ALARM`) is granted — exact alarms may start the download
  service from the background — else `setAndAllowWhileIdle` (Android may
  deliver up to ~1 h late) with a notification fallback when the service
  can't start. Verified against developer.android.com "Schedule alarms" and
  "Restrictions on starting a foreground service from the background".
- [~] Alarms re-booked after reboot, app update, time/zone change and when
  exact-alarm access changes.
- [ ] Periodic synchronization (desktop "Synchronization queue" re-checking
  files for changes): the queue exists, but re-download-if-changed needs
  server-date/ETag checks the C ABI doesn't expose. Planned.

### Speed, quota, connections, proxy
- [~] Global speed limiter on/off + KB/s (`hydra_engine_set_max_bytes_per_second`,
  applies immediately) and speed-limit profiles (Unlimited / Background /
  Night + user profiles).
- [~] Download quota: stop after N MB per H hours, continue next period.
- [~] Connections per download (1–32): per job at creation; the engine-wide
  ceiling applies at next start.
- [~] Automatic retries count (Options > Connection) and per-queue retries.
- [~] User agent override (sent as a header on new jobs; engine UA at next
  start).
- [~] Proxy: HTTP, SOCKS4, SOCKS4a, SOCKS5 with optional login (per job via
  `hydra_proxy_config_t`). The engine persists the proxy but never its
  password, so a restored job with an authenticated proxy needs re-adding.
- [ ] Proxy auto-config script (PAC) and per-download proxy choice: not in
  the C ABI. Planned only if requested.
- [ ] Cookies from browser (Options > Cookies): Android apps can't read other
  apps' cookie stores; a Cookie header can be set per download instead.
- [~] Wi-Fi only, downloads at once (1–10).

### Notifications, sounds, startup
- [~] Ongoing progress notification with Pause all (foreground service),
  finished notification with Open, failed notification, queue-done and
  scheduler notifications; toggles in Options > Notifications.
- [~] Sounds for download complete / failed / queue started / stopped:
  generated chimes, or any audio file per event; test buttons.
- [~] Desktop tray icon -> persistent notification; launch on startup ->
  boot receiver re-books alarms and offers to resume unfinished downloads
  (Android 15 forbids starting a `dataSync` service from BOOT_COMPLETED).
- [~] Updater -> "Check for updates" against this fork's GitHub releases
  (optional on startup); installs stay manual (no self-update of APKs).

### Settings, backup, logs, localisation
- [~] Options screen with the desktop tabs: General, File types, Save to,
  Downloads, Connection, Speed limit, Quota, Proxy, Sites, Sounds,
  Notifications, Permissions, Backup, Logs.
- [~] Permissions (desktop Permissions window): notifications, alarms &
  reminders, unrestricted battery, app settings.
- [~] Export/import settings (JSON, passwords left out — like `.hydata`),
  export/import the download list (JSON), export URLs (text).
- [~] Log viewer: HydraNG events + engine log (`hydra_engine_set_log_callback`
  into a ring buffer), level filter, copy, share, save, clear; engine log
  level in Options > Logs.
- [~] About with app and engine versions, licences and notices.
- [~] Localisation framework: UI text is looked up through generated string
  resources (`android/tools/gen_strings.py`), per-app language via
  `localeConfig` (Android 13+). The desktop locale JSONs live in the GPL
  `hydra-gui` crate, so they are **not** copied; translations are written
  fresh. Status of each language: see "Translations" below.

### Engine features via the C ABI
- [~] Multi-connection, adaptive concurrency, range stealing, stall
  detection: built into the engine, on by default.
- [~] Mirrors (multiple URLs per job) and per-source stats.
- [~] HTTP(S), FTP, SOCKS4/4a/5, CONNECT tunnelling: through the engine.
- [ ] HLS / DASH stream downloads: `hya-stream` (MIT/Apache) parses and plans
  but does no I/O; wiring it needs a segment fetcher on the Android side.
  Planned: JNI `hlsPlan` + Kotlin segment fetcher/AES-128 decrypt.
- [~] Metalink: a `.metalink`/`.meta4` URL in Add URL, or Tasks > "Add
  downloads from a Metalink file", adds every file in the document through
  `hydra_job_create_from_metalink` (mirrors, size, ranking and digest come
  from the document). Choosing a subset of files: [ ] (adds all for now).
- [ ] Plugins (`hya-plugin`, wasm host on `wasmi`): not attempted in this PR.
  It is MIT/Apache and pure Rust, so it should build for Android; the cost is
  APK size and a plugin manager UI. Plan: measure the .so size increase in a
  separate PR, then expose install/enable/run for wasm plugins only (native
  plugins can't be loaded from an APK's sandbox in a useful way).
- [ ] Virus scanner after download (desktop runs an external program): N/A —
  Android apps can't run other apps' binaries; Play Protect scans installed
  APKs.
- [~] ZIP preview: "Preview ZIP contents" in Properties for finished
  .zip/.apk/.jar files (lists entries and sizes).

### Not applicable on Android
- Browser extensions (Chrome/Edge/Firefox/Safari): replaced by share and
  "Open with HydraNG" link capture.
- Tray icon, start minimised, close to tray, hide from taskbar, GPU render,
  power-save (desktop), shut down/sleep when done, portable profile, native
  messaging host, macOS dock/menu integration.

### Translations
The desktop ships 30 locale files under `crates/hydra-gui/assets/locale`,
which is GPL-3.0, so none of their text was copied. HydraNG's translations
are written fresh in `android/tools/i18n/core.py` (generated into
`android/tools/i18n/<locale>.json` and `res/values-*/strings_ui.xml`).
- [~] English: all UI text (339 strings).
- [~] ar, cs, da, de, el, es, fa, fi, fr, he, hi, hu, id, it, ja, ko, nl, pl,
  pt, pt-BR, ro, ru, sv, th, tr, uk, vi, zh (Simplified), zh-Hant: the core
  UI — toolbar, categories tree, table columns, statuses, main dialogs and
  menus, theme names (85 of 339 strings). The rest (mostly Options and
  Properties explanations) falls back to English. Plan: extend `core.py`;
  native-speaker review welcome, the translations are machine-quality.

## Instinct 0.4.18 merge (0.5.0, PRs #5, #6)

Rebuilds, in our own code, the features of the HydraNG 0.4.18 APK built by
"Instinct AI" (APK only, no source). The APK and a screen recording of its
menus were the reference; the gallery plugin is not wanted and aria2 was left
out (yt-dlp downloads fragments itself, hydra handles plain files).

### Build and packaging
- [~] youtubedl-android 0.18.1 (`library`, `ffmpeg`): CPython, yt-dlp, QuickJS, ffmpeg/ffprobe
- [~] libtorrent4j 2.1.0-39 + native jars for arm64-v8a, armeabi-v7a, x86_64
- [~] `useLegacyPackaging = true`: youtubedl-android unpacks `lib*.zip.so` from the native-library folder, so libraries must be extracted on install (AGP: the flag replaces the `extractNativeLibs` manifest attribute; developer.android.com, AGP 4.2.0 notes)
- [~] versionName 0.5.0, versionCode 28
- [~] One universal APK (no ABI splits), ABIs arm64-v8a, armeabi-v7a, x86_64; 32-bit x86 left out because libhydrang is not built for it
- [~] CI artifact `HydraNG-<version>-universal-debug-apk`, size and ABIs in the job summary

### Adding downloads
- [~] Add dialog link type: Auto / File / YouTube / Torrent (Auto: magnet or .torrent link → Torrent; known video site → YouTube; else File)
- [~] Paste, Open .torrent, Import List (HydraNG list JSON, or a text list → batch dialog)
- [~] Video format picker (yt-dlp format list: resolution, codec, size), quality/container/audio format, subtitles, playlist
- [~] Share/open intents for `magnet:` links, `.torrent` files (VIEW content/file `application/x-bittorrent`, SEND)

### Video (yt-dlp)
- [~] yt-dlp jobs in the same list, queues, scheduler, network rules; pause = stop process, resume continues `.part` files
- [~] ffmpeg merge, subtitles (embed or .srt), thumbnail, metadata, SponsorBlock
- [~] Settings > YouTube: defaults, fragments, subtitle languages, post-processing, update channel (stable/nightly/master), auto-update, update/reinstall now
- [~] yt-dlp self-update verified against yt-dlp's release signing key (`assets/ytdlp/public.key`)

### Torrents (libtorrent4j)
- [~] Magnets, http(s) .torrent links, .torrent files
- [~] File selection (Properties > Files in this torrent), copy magnet link, re-check files
- [~] DHT, LSD, UPnP/NAT-PMP, encryption (prefer/require/disable), listening port
- [~] Global peer limit, peers per torrent, download/upload limits, per-torrent download limit, sequential download
- [~] Seeding after download, stop at ratio and/or time; local copy removed when seeding ends and files are saved
- [~] Resume data saved on pause, every minute when needed, and on process snapshot
- [~] Create .torrent (file, trackers, web seeds, comment, private) and save it
- [ ] Seeding only runs while HydraNG's process/service is alive (by design; no background seeding service)

### Main menu (as in the 0.4.18 recording)
- [~] Hamburger opens: Add Download, Create .torrent, then collapsible Tasks / Folder / Downloads / View / Help, then Options and About HydraNG
- [~] Folder: Find, Remove, Create .torrent, Export Settings, Import Settings
- [~] Downloads: Download Now, Stop Download, Redownload As A Copy, Pause All, Stop All, Delete Completed, Scheduler, Start Queue, Stop Queue, Speed Limiter, Speed Limit Profiles
- [~] View: Hide Categories, Hide Toolbar Text, Customize Toolbar, Columns, Arrange Files, Theme, Scale
- [~] Help: Hydra Home Page, Contribute On GitHub, Permissions, Logs, Report An Issue
- [~] Items that do not apply (no selection, nothing running, no finished files) are greyed out
- [~] "N downloading, N queued" status bar with total rate

### Settings and appearance
- [~] Options hub: General, Torrents, YouTube, Appearance, About
- [~] Palettes Hydra/Ocean/Forest/Plum/Sunset, Dynamic Color (Android 12+), UI scale 85–130 %
- [~] Customize toolbar (show/hide, order, text) and columns (show/hide, order)
- [~] Adaptive connections: at most 4 per file on metered networks, the full number on unmetered (live ramp-up needs an engine API hya-ffi does not have yet)
- [~] Download window (only between set hours)
- [~] Battery-optimisation prompt once, via `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (no `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` permission: Play allows direct exemption requests only for listed use cases; developer.android.com "Optimize for Doze and App Standby")
- [~] Browser-extension receiver: WebSocket on 127.0.0.1:6799 (fallback 16799), extension origins only, opt-in; each link asks approve/decline in a notification (no native host on Android, so no token)

### Translations and licence
- [~] Strings merged from 0.4.18's `assets/android-locales` (29 locales; exact and case-insensitive matches): about 114 of 463 UI strings now translated per locale, the rest fall back to English
- [~] App relicensed to GPL-3.0-or-later; hydra-jni and engine crates stay MIT OR Apache-2.0; CI licence guard checks hydra-jni's graph for GPL crates and licence changes
- [~] Third-party notices: in-app (About > Third-party notices) and `android/THIRD-PARTY-NOTICES.md`

## Background reliability and expired-link recovery (PR #7)

Independent implementation of behaviours seen in Pull and Maglev (both
GPL-3.0-only); ideas only, no code copied. See the PR description.

### Background
- [~] Partial wake lock and Wi-Fi lock (`WIFI_MODE_FULL_HIGH_PERF` below Android 14, `WIFI_MODE_FULL_LOW_LATENCY` from 14), held only while a download is transferring, each with a 10-minute timeout renewed every 8 minutes, released on idle and when the service stops
- [~] Foreground service type `specialUse` on Android 14+ (with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`), `dataSync` on 10–13: no six-hour daily cap on Android 15. Acceptable because HydraNG is not distributed through Google Play; revisit if that changes. `onTimeout` handling kept
- [~] Failed downloads go back in the queue on their own: exponential backoff (5 s doubling, capped at 5 min) with jitter into the upper half, up to the "Automatic retries" count; transient = network, timeout, 5xx, 408, 429
- [~] Pause reasons, shown as the row status and in the ongoing notification: paused by you, no network, VPN required, Wi-Fi only on a metered network, low battery, low storage, quota, outside the download window
- [~] New settings (Options > Downloads): VPN only (off), pause when the battery is low (off, 15 %, not while charging), pause when storage is almost full (on, 200 MB)

### Expired links
- [~] Engine: `HYDRA_ERR_LINK_EXPIRED` (403/410, or an error body saying the link expired), not retried automatically
- [~] Engine: `hydra_job_set_url` probes a new link and adopts it only if the size matches and the original's ETag / Last-Modified match; otherwise refused with the reason and the partial data kept. Persisted across restarts
- [~] App: "Refresh address" in the row menu and Properties for file downloads, in the failure notification, and when a shared or copied link matches a download whose link expired; the dialog pre-fills from the clipboard
- [ ] Re-resolving the originally added URL automatically (a redirector that hands out fresh signed links) before asking the user
