<p align="center">
  <img src="docs/icon.png" alt="AnyVideo App Icon" width="110" />
</p>

<h1 align="center">AnyVideo</h1>

<p align="center">
  Hardware-accelerated Android video &amp; audio player built on Media3/ExoPlayer + bundled FFmpeg audio decoders, featuring native HDR/SDR tone-mapping and a unified Windows &amp; Linux PC File Bridge for USB, Same Wi-Fi, and Different Wi-Fi streaming.
</p>

---

## Screenshots

| Home Library (`Videos` &amp; `Music & Audio`) | Fullscreen Player (`HDR` / `SDR` / `Lock` / `Speed`) |
| :---: | :---: |
| <img src="docs/screenshots/home_library.png" width="230" alt="AnyVideo Home Library" /> | <img src="docs/screenshots/player_ui.png" width="460" alt="AnyVideo Fullscreen Player UI" /> |

| Connect to PC (USB &amp; 6-Digit Wi-Fi Code) | Audio-Only Player |
| :---: | :---: |
| <img src="docs/screenshots/pc_connect.png" width="230" alt="Connect to PC Screen" /> | <img src="docs/screenshots/audio_player.png" width="230" alt="Audio-Only Playback UI" /> |

---

## Highlights & Architecture
- **Hardware Video + Software Audio:** Uses platform hardware `MediaCodec` decoders for HEVC/H.265, H.264, and AV1 (when present), paired with Jellyfin `media3-ffmpeg-decoder` (`1.9.0+1`) for software audio decoding (AC-3, E-AC-3, TrueHD, DTS, FLAC, Opus, Vorbis, PCM).
- **Native HDR ↔ SDR Live Switching:**
  - **HDR mode:** Zero-copy `SurfaceView` with `COLOR_MODE_HDR` passthrough for HDR10 / HLG streams.
  - **SDR mode:** Single-pass decoder-only restart requesting `COLOR_TRANSFER_SDR_VIDEO` on supported MediaCodec decoders (`COLOR_MODE_DEFAULT`) without tearing down the player or losing buffer.
- **Fast Large-File Seeking (`300 MB` Buffer + `ChunkedHttpDataSource`):** Configures a `300 MB` `DefaultLoadControl` buffer (`15s` back-buffer) plus [`MatroskaSeekFix.kt`](app/src/main/java/com/example/nordplayer/MatroskaSeekFix.kt) (`2 MiB` USB / `16 MiB` Wi-Fi Range windows + HTTP/1.1 Keep-Alive) for responsive seeking inside 50–90 GB MKV Remuxes.
- **Modern Player & Mini-Player:** Frosted capsule controls, Screen Lock, playback speed (`0.5×`–`2×`), Fit / Crop / Original / pinch-zoom, draggable in-app mini-player, System PiP, and a dedicated `Music & Audio` tab.
- **Unified PC Companion App (`v1.1` — Windows & Linux):** Modern dark PySide6 GUI ([`pc_bridge_app.py`](pc-bridge/pc_bridge_app.py)) with System Tray icon, Start-on-Boot toggle, selected shared folders, live Connected Devices list with per-device **Disconnect** and **Block / Unblock**, and manual 6-digit pairing across **USB**, **Same Wi-Fi**, and **Different Wi-Fi** (UPnP IGD / Tailscale).

---

## Downloads
- **Android APK (`v1.1`):** [`releases/AnyVideo-v1.1.apk`](releases/AnyVideo-v1.1.apk)
- **Android APK (`v1.0` Legacy):** [`releases/AnyVideo-v1.0.apk`](releases/AnyVideo-v1.0.apk)
- **Windows & Linux PC Bridge (`v1.1`):** Available on the [Releases](releases) page (`AnyVideo-PC-Bridge-v1.1-win64.exe`, `AnyVideo-PC-Bridge-v1.1-linux.tar.gz`) or inside [`pc-bridge/`](pc-bridge/).

---

## Using the PC Bridge (`pc-bridge/`)
- **Windows:** Download **`AnyVideo-PC-Bridge-v1.1-win64.exe`** from Releases, or copy `pc-bridge/` and run **`Start-PC-Bridge.bat`** (requires Python + `pip install -r pc-bridge/requirements.txt`).
- **Linux:** Extract `AnyVideo-PC-Bridge-v1.1-linux.tar.gz` and run `./linux/Start-PC-Bridge.sh` after `pip install -r requirements.txt`, or build a portable AppImage on Linux with `./linux/build_appimage.sh`.
- **Connect from Android:** Open **AnyVideo** → tap the **PC** icon → choose **USB Cable**, **Nearby PCs (Same Wi-Fi)**, or **Different Wi-Fi** and enter the 6-digit pairing code shown on your PC.

---

## Building From Source
Built with Android Gradle Plugin (`compileSdk 36`, `minSdk 26`, Java 17):
```bash
gradle assembleDebug
```

## License
Open-source under GNU GPL-3.0 (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
