# Mini-Y2mate Pro (Y2A)

**English** · [Tiếng Việt](README.vi.md)

Download videos and audio from YouTube, Facebook and TikTok directly on your Android phone. yt-dlp and FFmpeg run on the device, so there is no server and no Termux.

---

## For users

### Install
1. Download the latest APK from the [Releases](../../releases) page.
2. Open it and allow "Install from this source" when Android asks.
3. Later updates can be installed from inside the app (see [Updating](#updating)).

Requires Android 10 or newer on a 64-bit (arm64) phone.

### Use
1. Copy a link and paste it into the app, or use **Share → Mini-Y2mate** from the YouTube, Facebook or TikTok app. The platform tab is selected automatically.
2. Check the preview (cover, title, channel, duration).
3. Choose **Video** or **Audio**, the format and the quality, then download.

| | Options |
|---|---|
| Video | mp4, webm, mkv, avi, mov, flv · 360p to 2160p (Facebook and TikTok offer fewer levels) |
| Audio | mp3, m4a, aac, flac, ogg, wav, opus · selectable bitrate |
| iPhone Compatible | H.264 + AAC in mp4, plays on iPhone |

Files are saved to `Download/Mini-Y2mate`. No storage permission is needed.

### Playlists
- **Playlist switch off** (default): only one video is downloaded. If you paste a pure playlist link, only its first video is downloaded.
- **Playlist switch on**: the whole playlist is downloaded into its own folder, numbered in order.

### Useful features
- Progress, speed and remaining time, with a notification and a Cancel button. Downloads keep running in the background.
- **Retry** resumes an interrupted download.
- History, with open and share buttons for each file.
- **cookies.txt** import, for age-restricted or members-only videos.
- An output panel with the yt-dlp log, which is handy when you report a problem.

### Updating
Open the **Cookies & yt-dlp** panel:
- **Check yt-dlp update**: reports whether the bundled yt-dlp is current.
- **Check app update**: downloads the new APK, saves a copy to `Download/` and opens the installer. Results appear inside the panel.

### Troubleshooting
| Problem | What to try |
|---|---|
| Some qualities are missing | Update the app. If it persists, send the output log. |
| The first download of a session is slow | YouTube's challenge is solved once per player version, then cached. Later downloads are much faster. |
| Webm was chosen but you got mkv or mp4 | Update to the latest version. |
| The update will not install | Allow "Install from this source" for the app. The APK is also in `Download/`. |
| Age-restricted or login-only video | Import `cookies.txt`. |

Only download content you have the right to download, and follow each platform's terms.

---

## For developers

### Stack
| Part | Technology |
|---|---|
| UI | Kotlin, Jetpack Compose (Material 3) |
| yt-dlp host | [Chaquopy](https://chaquo.com/chaquopy/) 17.2.0, Python 3.13. `yt-dlp`, `yt-dlp-ejs`, `certifi`, `cffi` and `curl_cffi` (browser impersonation) are installed with pip at build time, with `--no-deps` because `curl_cffi` asks for a newer `cffi` than the Chaquopy repo has. |
| Kotlin ↔ Python | `app/src/main/python/yt_dlp_bridge.py` receives an options JSON and returns progress and log lines. |
| FFmpeg | Termux arm64 binary and every library it needs, fetched at build time by `scripts/fetch-termux-ffmpeg.sh`, run through JNI (`app/src/main/cpp`). |
| Impersonation | `curl_cffi` (Android wheel from PyPI). Its libc++ dependency is placed in `jniLibs` by `scripts/fetch-curl-cffi-libs.sh`; the bridge imports it before yt-dlp and logs the real import error if it fails. Used for TikTok. |
| JS runtime | quickjs-ng (default v0.18.0), built by `scripts/build-quickjs.sh` and shipped as `libqjs.so`. |
| Updates | `UpdateChecker.kt` reads `docs/update.json` (GitHub Pages) or GitHub Releases. |

`applicationId` `com.nam2006.y2mate`, `minSdk` 29, `targetSdk` 34, `abiFilters` `arm64-v8a`.

### Build
The **Build APK** workflow (`.github/workflows/build-apk.yml`, manual `workflow_dispatch`) does the following:
1. Computes the next version code from `versioncode.txt`. The bump is committed only if the build succeeds.
2. `scripts/fetch-termux-ffmpeg.sh` downloads FFmpeg and resolves libraries recursively by `NEEDED`. If a library is missing it looks up the Termux package that provides it and fetches that too. The build fails if one still cannot be found.
3. `scripts/build-quickjs.sh` builds quickjs-ng for arm64.
4. Signs with `release.keystore`, then runs `gradle :app:assembleRelease`.
5. Publishes a GitHub Release `v<versionCode>` and updates `docs/update.json`.

Local build needs JDK 17, Python 3.13 (Chaquopy 17 needs the build Python to match the app's), the Android SDK and the NDK. Run the two scripts, then `gradle :app:assembleRelease`.

### APK size
- FFmpeg libraries are about 95 MB uncompressed and live in `assets/ffmpeg/lib`. Keep `so` out of `noCompress` in `app/build.gradle.kts`, otherwise they are stored uncompressed.
- Termux libraries are already stripped, so stripping again gains nothing.
- A much smaller APK needs a custom FFmpeg build with fewer codecs.

### Internals worth knowing
- **Client order (YouTube).** The default yt-dlp client is tried first, then `tv`, `web_safari` and `web_embedded` as fallbacks (none need a PO token). `android_vr` was removed because it needs a PO token and broke video/audio and especially playlists.
- **Challenge cache.** yt-dlp disables its preprocessed-player cache by default (`_ENABLE_PREPROCESSED_PLAYER_CACHE`). The bridge enables it and stores it in `filesDir/yt-dlp-cache` (the yt-dlp option is `cachedir`, not `cache_dir`). Only the two newest players are kept. The log line `[cache] … player đã tiền xử lý: N file` shows whether it works.
- **QuickJS timeout.** The bridge runs QuickJS with a 180 s timeout, which upstream does not have. If solving fails, times out or returns errors while a cached player is used, it deletes that player's cache and solves again once. A `[jsc] …` warning is logged.
- **Temp directory.** Chaquopy points `TMPDIR` at a directory that may not exist. The bridge creates it before yt-dlp runs. Without it QuickJS fails with `No usable temporary directory`.
- **Playlists.** yt-dlp has no `yes_playlist` option. The bridge sets `noplaylist` explicitly. For a pure playlist URL (no video id) `noplaylist` has no effect, so with the switch off it adds `playlist_items=1`.
- **Webm.** The format selector prefers VP9/AV1 + Opus streams so they can be remuxed. If the result is not webm, `FFmpegVideoConvertor` re-encodes it, which is slow on a phone.
- **Log timestamps.** Key log lines carry `[m:ss]`, so you can see which step is slow.

### Repository layout
```
app/src/main/java/com/nam2006/y2mate/   Kotlin UI, Downloader, DownloadService, UpdateChecker, stores
app/src/main/python/yt_dlp_bridge.py    yt-dlp bridge
app/src/main/cpp/                       JNI for ffmpeg
scripts/                                fetch-termux-ffmpeg.sh, build-quickjs.sh (the rest belong to the wheel pipeline, not the APK build)
docs/                                   GitHub Pages: update.json
.github/workflows/                      build-apk.yml, build-wheels.yml
versioncode.txt                         bumped by CI
```

The `release.keystore` in this repo is public. Only trust APKs downloaded from this repository's Releases.
