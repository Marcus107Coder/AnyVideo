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

<p align="center">
  <img src="docs/screenshots/pc_bridge_app.png" width="680" alt="AnyVideo PC Bridge Desktop GUI (True Black OLED)" />
</p>

---

## Highlights & Architecture
- **True Black (OLED) & Neon Purple UI + Pitch-Black Splash:** Pure `#000000` AMOLED surfaces across screens, sheets, dialogs, and launch splash, paired with neon purple accents and an in-app **True Black (OLED)** toggle.
- **Hardware Video + Software Audio:** Uses platform hardware `MediaCodec` decoders for HEVC/H.265, H.264, and AV1 (when present), paired with Jellyfin `media3-ffmpeg-decoder` (`1.9.0+1`) for software audio decoding (AC-3, E-AC-3, TrueHD, DTS, DTS-HD, FLAC, Opus, Vorbis, PCM).
- **Native HDR ↔ SDR Live Switching & Dolby Vision Fallback:**
  - **HDR mode:** Zero-copy `SurfaceView` with `COLOR_MODE_HDR` passthrough for HDR10 / HLG streams.
  - **SDR mode:** Single-pass decoder-only restart requesting `COLOR_TRANSFER_SDR_VIDEO` on supported MediaCodec decoders (`COLOR_MODE_DEFAULT`) without tearing down the player or losing buffer.
  - **Dolby Vision Profiles 4/7/8 Fallback:** Automatically falls back to the HEVC/HDR10 base layer on devices without a native Dolby Vision decoder.
- **Gyro Rotation + Home Rotate Button:** Accelerometer/gyro orientation tracking inside the player, plus a manual **Rotate** button on both the home screen and player (never locked in landscape when exiting).
- **Fast Large-File Seeking (`400 MB` Buffer + `ChunkedHttpDataSource`):** Configures a `400 MB` `DefaultLoadControl` buffer (`30s` back-buffer) plus [`MatroskaSeekFix.kt`](app/src/main/java/com/example/nordplayer/MatroskaSeekFix.kt) (`1 MiB` initial / `16 MiB` USB / `32 MiB` Wi-Fi Range windows + HTTP/1.1 Keep-Alive) for responsive seeking inside 50–90 GB MKV Remuxes.
- **Zero-URL 2-Code PC File Bridge (`v1.2` — Windows & Linux):**
  - Modern True Black PySide6 app ([`pc_bridge_app.py`](pc-bridge/pc_bridge_app.py)) with matching AnyVideo app icon in the window, taskbar, and System Tray, plus Start-on-Boot toggle and custom Shared Folders.
  - **1-PC-1-Connection & Auto-Rotating Codes:** One active session per physical PC at a time; hides already-connected PCs from scan results and automatically rotates both the 6-digit Authorization Code and Different Wi-Fi Connection Code after every pairing.
  - **Different Wi-Fi 2-Code Remote Tunnel:** Built-in Remote Tunnel generates a short encrypted **Connection Code** (zero URL typing over cellular/remote networks).
  - **Instant Disconnect & Live Presence:** Disconnecting stops active video/audio playback immediately, and closing the Android app drops the PC session automatically.

---

## Downloads
- **Android APK (`v1.2` — Latest):** [`releases/AnyVideo-v1.2.apk`](releases/AnyVideo-v1.2.apk)
- **Android APK (`v1.1`):** [`releases/AnyVideo-v1.1.apk`](releases/AnyVideo-v1.1.apk)
- **Android APK (`v1.0` Legacy):** [`releases/AnyVideo-v1.0.apk`](releases/AnyVideo-v1.0.apk)
- **Windows & Linux PC Bridge (`v1.2`):** Available on the GitHub Releases page (`AnyVideo-PC-Bridge-v1.2-win64.exe`, `AnyVideo-PC-Bridge-v1.2-linux.tar.gz`) or inside [`pc-bridge/`](pc-bridge/).

---

## Using the PC Bridge (`pc-bridge/`)
- **Windows:** Download **`AnyVideo-PC-Bridge-v1.2-win64.exe`** from Releases, or copy `pc-bridge/` and run **`Start-PC-Bridge.bat`** (requires Python + `pip install -r pc-bridge/requirements.txt`).
- **Linux:** Extract `AnyVideo-PC-Bridge-v1.2-linux.tar.gz` and run `./linux/Start-PC-Bridge.sh` after `pip install -r requirements.txt`, or build a portable AppImage on Linux with `./linux/build_appimage.sh`.
- **Connect from Android:** Open **AnyVideo** → tap the **PC** icon → pick a scanned **USB Cable** / **Same Wi-Fi** PC and enter the 6-digit **Authorization Code** (or enter both the **Connection Code** and 6-digit **Authorization Code** for **Different Wi-Fi**).

---

## Building From Source
Built with Android Gradle Plugin (`compileSdk 36`, `minSdk 26`, Java 17):
```bash
gradle assembleDebug
```

## License
Open-source under GNU GPL-3.0 (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
