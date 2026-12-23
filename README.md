<p align="center">
  <img src="docs/icon.png" alt="AnyVideo App Icon" width="110" />
</p>

<h1 align="center">AnyVideo</h1>

<p align="center">
  Hardware-accelerated Android video &amp; audio player built on Media3/ExoPlayer + bundled FFmpeg audio decoders, featuring an OpenGL ES 3.0 BT.2390 HDR-to-SDR tone-mapper and a zero-URL PC File Bridge for USB &amp; Wi-Fi streaming.
</p>

---

## Screenshots

| Fullscreen Player (HDR / SDR / Lock / Speed) | Connect to PC (USB &amp; Wi-Fi Code) | Audio-Only Player |
| :---: | :---: | :---: |
| <img src="docs/screenshots/player_ui.png" width="420" alt="AnyVideo Fullscreen Player UI" /> | <img src="docs/screenshots/pc_connect.png" width="210" alt="Connect to PC Screen" /> | <img src="docs/screenshots/audio_player.png" width="210" alt="Audio-Only Playback UI" /> |

*(All screenshots are privacy-clean and contain zero personal folders, media files, or private network details.)*

---

## Highlights
- **Hardware Video + Software Audio:** Hardware decoding for HEVC/H.265, H.264, and AV1 (where supported), paired with Media3 FFmpeg extensions for AC-3, E-AC-3, TrueHD, DTS, FLAC, and Opus.
- **HDR / SDR Live Toggle:** Switches seamlessly between native HDR (`SurfaceView` + BT.2020 PQ/HLG) and an OpenGL ES 3.0 BT.2390 SDR tone-mapping shader (`HdrToneMapView`) without decoder restarts.
- **Dolby Vision Base-Layer Fallback:** Falls back to the HEVC HDR10 base layer on devices without a dedicated Dolby Vision hardware decoder, with clear warnings for unsupported formats (DV Profile 5 / AC-4).
- **Modern Controls & Mini-Player:** Frosted capsule controls, Screen Lock, playback speed (`0.5×`–`2×`), Fit / Crop / 1:1 / pinch-zoom, draggable/resizable in-app mini-player, and System PiP.
- **Audio Playback Support:** Dedicated `Music & Audio` library tab and portrait-friendly audio player card.
- **Unified PC Bridge (USB + Wi-Fi):** Browse PC drives, stream multi-GB MKVs directly without copying, and transfer files both ways over USB cable, USB Tethering, or Same Wi-Fi using automatic discovery or a single 6-digit pairing code.

---

## Downloads
- **Android APK:** [`releases/AnyVideo-v1.4.apk`](releases/AnyVideo-v1.4.apk)
- **Windows PC Bridge:** [`pc-bridge/AnyVideo-PC-Bridge.exe`](pc-bridge/AnyVideo-PC-Bridge.exe) (standalone `.NET 4.x`, no Python required)

---

## Using the PC Bridge (`pc-bridge/`)
1. Copy the `pc-bridge/` folder to any Windows PC and run **`AnyVideo-PC-Bridge.exe`** or **`Start-PC-Bridge.bat`** (combines both **USB** and **Wi-Fi** in one launcher).
2. *(Optional)* Run **`Enable-Auto-Start.bat`** once to keep the bridge running silently in the Windows System Tray on login.
3. On macOS/Linux, run:
   ```bash
   python3 pc-bridge/pc_bridge.py
   ```
4. Open **AnyVideo** on your phone → tap the **PC** icon → pick your PC under **Nearby PCs** or enter the 6-digit pairing code shown on the PC.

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
