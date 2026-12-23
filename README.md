<p align="center">
  <img src="docs/icon.png" alt="AnyVideo App Icon" width="110" />
</p>

<h1 align="center">AnyVideo (v1.0)</h1>

<p align="center">
  Hardware-accelerated Android video &amp; audio player built on Media3/ExoPlayer + bundled FFmpeg audio decoders, featuring an OpenGL ES 3.0 BT.2390 HDR-to-SDR tone-mapper and a zero-URL PC File Bridge for USB &amp; Wi-Fi streaming.
</p>

---

## Screenshots

| Home Library (`Videos` &amp; `Music & Audio`) | Fullscreen Player (`HDR` / `SDR` / `Lock` / `Speed`) |
| :---: | :---: |
| <img src="docs/screenshots/home_library.png" width="230" alt="AnyVideo Home Library" /> | <img src="docs/screenshots/player_ui.png" width="460" alt="AnyVideo Fullscreen Player UI" /> |

| Connect to PC (USB &amp; 6-Digit Wi-Fi Code) | Audio-Only Player |
| :---: | :---: |
| <img src="docs/screenshots/pc_connect.png" width="230" alt="Connect to PC Screen" /> | <img src="docs/screenshots/audio_player.png" width="230" alt="Audio-Only Playback UI" /> |

*(All screenshots are privacy-clean and contain zero personal folders, media files, or private network details.)*

---

## Highlights & Architecture
- **Hardware Video + Software Audio:** Uses platform hardware `MediaCodec` decoders for HEVC/H.265, H.264, and AV1 (when present), paired with Jellyfin `media3-ffmpeg-decoder` (`1.9.0+1`) for software audio decoding (AC-3, E-AC-3, TrueHD, DTS, FLAC, Opus, Vorbis, PCM).
- **Instant HDR ↔ SDR Live Toggle:**
  - **HDR mode:** Zero-copy `SurfaceView` with BT.2020 PQ/HLG metadata injection (`COLOR_MODE_HDR`) so HDR works even when MKV container colour tags are missing.
  - **SDR mode:** Hides the HDR `SurfaceView` layer and renders through [`HdrToneMapView.kt`](app/src/main/java/com/example/nordplayer/HdrToneMapView.kt) (OpenGL ES 3.0 ST.2084/HLG → BT.2020→709 → BT.2390 filmic curve → sRGB), eliminating grey washout and OS HDR dimming without restarting the decoder.
- **Dolby Vision Base-Layer Fallback:** Devices without a native `video/dolby-vision` decoder automatically fall back to `video/hevc` HDR10 base-layer playback for Profile 7/8 streams.
- **Fast Large-File Seeking (`300 MB` Buffer + `ChunkedHttpDataSource`):** Configures a `300 MB` `DefaultLoadControl` buffer (`15s` back-buffer) plus [`MatroskaSeekFix.kt`](app/src/main/java/com/example/nordplayer/MatroskaSeekFix.kt) (`2 MiB` USB / `16 MiB` Wi-Fi Range windows + HTTP/1.1 Keep-Alive) for responsive seeking inside 50–90 GB MKV Remuxes.
- **Modern Player & Mini-Player:** Frosted capsule controls, Screen Lock, playback speed (`0.5×`–`2×`), Fit / Crop / 1:1 / pinch-zoom, draggable/resizable in-app mini-player, System PiP, and a dedicated `Music & Audio` tab.
- **Unified PC Bridge (`USB + Wi-Fi`):** Browse PC drives, stream directly without copying, and transfer files both ways over USB cable, USB Tethering, or Same Wi-Fi using automatic discovery or a single 6-digit pairing code (unlimited tries).

---

## Known Limitations & Problems Encountered
- **Dolby Vision Profile 5 (`dvhe.05`) & Dolby AC-4:** Not supported without a device hardware decoder—AnyVideo detects these tracks and displays a clear unsupported notice instead of broken video/silence.
- **Spatial Atmos Audio:** E-AC-3 JOC / TrueHD Atmos tracks decode via FFmpeg to standard multichannel/stereo PCM speaker output without proprietary spatial virtualization.
- **4K AV1 on Devices Without AV1 Hardware Decoding:** Devices lacking an AV1 hardware block (e.g. some Snapdragon 7/8-series phones) fall back to CPU software decode and trigger a warning toast on 4K AV1 streams.
- **PC Bridge Must Run on the PC:** Android cannot browse or stream a laptop's internal drives unless a server/share is running on the PC (either run [`AnyVideo-PC-Bridge.exe`](pc-bridge/AnyVideo-PC-Bridge.exe) or enable Auto-Start once via [`Enable-Auto-Start.bat`](pc-bridge/Enable-Auto-Start.bat)).
- **Different Wi-Fi / Mobile Data Streaming:** Automatic LAN discovery (`UDP 8766` + `/24` sweep) works only on the same Wi-Fi/USB-Tether subnet. Across different networks, use **Different Wi-Fi** in the app with a remote share link/tunnel pointing to the PC Bridge (`https://...`).

---

## Downloads (Release v1.0)
- **Android APK:** [`releases/AnyVideo-v1.0.apk`](releases/AnyVideo-v1.0.apk)
- **Windows PC Bridge:** [`pc-bridge/AnyVideo-PC-Bridge.exe`](pc-bridge/AnyVideo-PC-Bridge.exe) (standalone `.NET 4.x`, no Python required)

---

## Using the PC Bridge (`pc-bridge/`)
1. Copy the `pc-bridge/` folder to any Windows PC and run **`AnyVideo-PC-Bridge.exe`** or **`Start-PC-Bridge.bat`** (combines **USB** and **Wi-Fi** in one launcher).
2. *(Optional)* Run **`Enable-Auto-Start.bat`** once to keep the bridge running silently in your Windows System Tray at sign-in.
3. On macOS/Linux, run:
   ```bash
   python3 pc-bridge/pc_bridge.py
   ```
4. Open **AnyVideo** on your phone → tap the **PC** icon → tap your PC under **Nearby PCs** or enter the 6-digit pairing code shown on the PC.

---

## Building From Source
Built with Android Gradle Plugin (`compileSdk 36`, `minSdk 26`, Java 17):
```bash
gradle assembleDebug
```
To recompile the standalone Windows PC Bridge on Windows:
```bat
%SystemRoot%\Microsoft.NET\Framework64\v4.0.30319\csc.exe /nologo /optimize+ /r:System.Windows.Forms.dll /r:System.Drawing.dll /out:pc-bridge\AnyVideo-PC-Bridge.exe pc-bridge\AnyVideo-PC-Bridge.cs
```

## License
Open-source under GNU GPL-3.0 (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
