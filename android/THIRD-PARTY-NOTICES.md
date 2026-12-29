# HydraNG (Android) third-party notices

The HydraNG APK is distributed under **GPL-3.0-or-later** (see
[LICENSING.md](../LICENSING.md)). It bundles the components below, each under
its own terms. The app shows the same list under Help > About HydraNG >
Third-party notices.

The JNI library `libhydrang.so` (crate `crates/hydra-jni`) links only
`hya-ffi`, `hya-core`, `hya-net` and `hya-stream` (MIT OR Apache-2.0) and the
permissive Rust crates listed in the repository's
[THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md). CI fails if it ever
depends on a GPL crate.

| Component | Version | Licence | Source |
|---|---|---|---|
| libhydra (hya-ffi, hya-core, hya-net, hya-stream) | 1.2.x | MIT OR Apache-2.0 | https://github.com/ja7ad/hydra |
| youtubedl-android (library, ffmpeg, common) | 0.18.1 | GPL-3.0 | https://github.com/JunkFood02/youtubedl-android |
| yt-dlp (bundled, self-updating) | as bundled / updated | Unlicense | https://github.com/yt-dlp/yt-dlp |
| CPython (inside youtubedl-android) | as bundled | PSF-2.0 | https://www.python.org/ |
| FFmpeg, ffprobe (inside youtubedl-android) | as bundled | GPL-3.0 build (FFmpeg is LGPL-2.1+ with GPL parts enabled) | https://ffmpeg.org/ |
| QuickJS (inside youtubedl-android) | as bundled | MIT | https://bellard.org/quickjs/ |
| mutagen (Python, used by yt-dlp) | as bundled | GPL-2.0-or-later | https://github.com/quodlibet/mutagen |
| certifi (Python CA bundle) | as bundled | MPL-2.0 | https://github.com/certifi/python-certifi |
| libtorrent4j (+ android-arm64/arm/x86_64 natives) | 2.1.0-39 | MIT | https://github.com/aldenml/libtorrent4j |
| libtorrent (rasterbar), inside libtorrent4j | 2.0.x | BSD-3-Clause | https://libtorrent.org/ |
| Boost, inside libtorrent4j | — | BSL-1.0 | https://www.boost.org/ |
| OpenSSL, inside libtorrent4j | 3.x | Apache-2.0 | https://www.openssl.org/ |
| Jackson databind/annotations | 2.11.x | Apache-2.0 | https://github.com/FasterXML/jackson |
| Apache Commons IO, Commons Compress | 2.5 / 1.12 | Apache-2.0 | https://commons.apache.org/ |
| AndroidX, Jetpack Compose, Material icons | see build.gradle.kts | Apache-2.0 | https://developer.android.com/jetpack |
| Kotlin stdlib, kotlinx.coroutines | 2.2 / 1.10 | Apache-2.0 | https://kotlinlang.org/ |
| Hydra logo (launcher icon) | — | from the Hydra project | https://github.com/ja7ad/hydra |

"As bundled" versions come from the youtubedl-android release; yt-dlp can be
updated in the app (Settings > YouTube) from the official yt-dlp releases,
verified against yt-dlp's release signing key
(`app/src/main/assets/ytdlp/public.key`).

## Corresponding source

GPL-3.0 requires that recipients can obtain the corresponding source. For
HydraNG that is this repository at the tag or commit the APK was built from;
for the bundled GPL components it is the upstream source at the links above,
at the versions listed.
