<p align="center">
  <img src="docs/icon.png" alt="AnyVideo App Icon" width="110" />
</p>

<h1 align="center">AnyVideo</h1>

<p align="center">
  Hardware-accelerated Android video &amp; audio player built on Media3/ExoPlayer + bundled FFmpeg audio decoders, styled in True Black (`#000000`) OLED with neon purple accents, native HDR/SDR tone-mapping, and a unified Windows &amp; Linux PC File Bridge for USB, Same Wi-Fi, and Different Wi-Fi streaming.
</p>

---

## Screenshots

| Home Library (`Videos` &amp; `Music & Audio`) | Fullscreen Player (`HDR` / `SDR` / `Lock` / `Speed`) |
| :---: | :---: |
| <img src="docs/screenshots/home_library.png" width="230" alt="AnyVideo Home Library" /> | <img src="docs/screenshots/player_ui.png" width="460" alt="AnyVideo Fullscreen Player UI" /> |

| Connect to PC (USB &amp; Code Pairing) | Audio-Only Player |
| :---: | :---: |
| <img src="docs/screenshots/pc_connect.png" width="230" alt="Connect to PC Screen" /> | <img src="docs/screenshots/audio_player.png" width="230" alt="Audio-Only Playback UI" /> |

| Picture Settings (Home) | Picture Settings (HDR Playback) |
| :---: | :---: |
| <img src="docs/screenshots/home_settings.png" width="230" alt="Picture Settings from Home" /> | <img src="docs/screenshots/hdr_settings.png" width="460" alt="Picture Settings during HDR playback" /> |

<p align="center">
  <img src="docs/screenshots/pc_bridge_app.png" width="680" alt="AnyVideo PC Bridge Desktop GUI (True Black OLED)" />
</p>

---

## Highlights & Architecture
- **True Black (`#000000`) OLED & Neon Purple UI:** Always-on pure `#000000` AMOLED surfaces across screens, sheets, dialogs, and launch splash, paired with neon purple accents, tabular playback timestamps, customizable double-tap seek (`5s`–`60s`), and in-library search.
- **Hardware Video + Software Audio:** Uses platform hardware `MediaCodec` decoders for HEVC/H.265, H.264, and AV1 (when present), paired with Jellyfin `media3-ffmpeg-decoder` (`1.9.0+1`) for software audio decoding (AC-3, E-AC-3, TrueHD, DTS, DTS-HD, FLAC, Opus, Vorbis, PCM).
- **HDR ↔ SDR Live Switching & Dolby Vision Fallback:**
  - **HDR mode:** Zero-copy `SurfaceView` with `COLOR_MODE_HDR` passthrough for HDR10 / HLG streams and full BT.2020 + CTA-861.3 SEI metadata.
  - **SDR mode:** Single-pass decoder-only restart supplying full HDR input color metadata + requesting `COLOR_TRANSFER_SDR_VIDEO` (`COLOR_MODE_DEFAULT`), with an automatic RenderEngine `TextureView` tone-mapping fallback whenever a hardware decoder (`c2.qti.*` / `c2.mtk.*`) outputs un-converted PQ/HLG buffers.
  - **Dolby Vision Profiles 4/7/8 Fallback:** Automatically falls back to the HEVC/HDR10 base layer on devices without a native Dolby Vision decoder.
- **Gyro Rotation + Home Rotate Button:** Accelerometer/gyro orientation tracking inside the player, plus a manual **Rotate** button on both the home screen and player (including PC folder browsing).
- **Fast Large-File Seeking (`400 MB` Buffer + `ChunkedHttpDataSource`):** Configures a `400 MB` `DefaultLoadControl` buffer (`30s` back-buffer) plus [`MatroskaSeekFix.kt`](app/src/main/java/com/example/nordplayer/MatroskaSeekFix.kt) (`1 MiB` initial / `16 MiB` USB / `32 MiB` Wi-Fi Range windows + Keep-Alive + coalesced scrubbing) for responsive seeking inside 50–90 GB MKV Remuxes.
- **PC File Bridge (`v1.4` — Windows & Linux):**
  - Modern True Black PySide6 desktop app ([`pc_bridge_app.py`](pc-bridge/pc_bridge_app.py)) with matching AnyVideo app icon, System Tray controls, Start-on-Boot toggle, fast `mtime`/entry-cached folder indexing, and built-in GitHub update check.
  - **256-Bit Single-Use Secret + QR Pairing (Zero Third-Party Uploads):** Different-Wi-Fi / Remote Tunnel pairing generates a 256-bit random single-use secret embedded in an offline `AV2.` QR code / pasteable pairing token—never published to any online paste service—and rotates automatically after every pairing or shared-folder change.
  - **Least-Privilege Shared Folders & Per-Request Bearer Auth:** Shares only user media folders (`Videos`, `Movies`, `Music`) by default (`share_all = False`), authenticates API requests with per-session Bearer tokens, and limits 6-digit numeric code pairing strictly to USB, local LAN, or Tailscale.
  - **1-PC-1-Connection & Instant Disconnect:** One active session per physical PC at a time; disconnecting stops active playback immediately, and closing the Android app drops the PC session automatically.
- **In-App Update Checker:** Built-in GitHub Releases version check (with optional startup check toggle) in both Android **Options / Settings → Updates** and **PC Bridge → Settings / Tray**.

---

## Downloads
- **Android APK (`v1.4` — Latest Prebuilt APK):** [`releases/AnyVideo-v1.4.apk`](https://github.com/Marcus107Coder/AnyVideo/releases/download/v1.4/AnyVideo-v1.4.apk)
- **Android APK (`v1.3`):** [`releases/AnyVideo-v1.3.apk`](releases/AnyVideo-v1.3.apk)
- **Android APK (`v1.2`):** [`releases/AnyVideo-v1.2.apk`](releases/AnyVideo-v1.2.apk)
- **Android APK (`v1.1`):** [`releases/AnyVideo-v1.1.apk`](releases/AnyVideo-v1.1.apk)
- **Android APK (`v1.0` Legacy):** [`releases/AnyVideo-v1.0.apk`](releases/AnyVideo-v1.0.apk)
- **Windows & Linux PC Bridge:** Available on the GitHub Releases page or inside [`pc-bridge/`](pc-bridge/).

---

## Using the PC Bridge (`pc-bridge/`)
- **Windows:** Download **`AnyVideo-PC-Bridge-v1.3-win64.exe`** from Releases, or copy `pc-bridge/` and run **`Start-PC-Bridge.bat`** (requires Python + `pip install -r pc-bridge/requirements.txt`).
- **Linux:** Extract the Linux release archive and run `./linux/Start-PC-Bridge.sh` after `pip install -r requirements.txt`, or build a portable AppImage on Linux with `./linux/build_appimage.sh`.
- **Connect from Android:** Open **AnyVideo** → tap the **PC** icon → either pick a scanned **USB Cable** / **Same Wi-Fi** PC and enter the 6-digit code, or tap **Scan QR code on PC** / paste the offline `AV2.` pairing token for **Different Wi-Fi / Remote Tunnel**.

---

## Building From Source
Built with Android Gradle Plugin (`compileSdk 36`, `minSdk 26`, Java 17) using the bundled Gradle 8.13 wrapper:
```bash
# Linux / macOS
./gradlew assembleDebug
./gradlew assembleRelease

# Windows
gradlew.bat assembleDebug
gradlew.bat assembleRelease
```
For signed release APKs, create a git-ignored `keystore.properties` or set `ANYVIDEO_KEYSTORE*` environment variables.

## License
Open-source under GNU GPL-3.0 (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
