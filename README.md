# AnyVideo

An Android hardware-accelerated video & audio player built on Media3/ExoPlayer + bundled FFmpeg audio decoders, with an OpenGL ES 3.0 BT.2390 HDR-to-SDR tone-mapper and a zero-URL PC File Bridge for streaming or transferring large files over USB or Wi-Fi.

## Highlights
- **Hardware Video + Software Audio:** Hardware decoding for HEVC/H.265, H.264, and AV1 (where supported), paired with Media3 FFmpeg extensions for AC-3, E-AC-3, TrueHD, DTS, FLAC, and Opus.
- **HDR / SDR Live Toggle:** Switches seamlessly between native HDR (`SurfaceView` + BT.2020 PQ/HLG) and an OpenGL ES 3.0 BT.2390 SDR tone-mapping shader (`HdrToneMapView`).
- **Dolby Vision Base-Layer Fallback:** Falls back to the HEVC HDR10 base layer on devices without a dedicated Dolby Vision hardware decoder, with clear warnings for unsupported formats (DV Profile 5 / AC-4).
- **Smooth Player & Mini-Player:** Frosted capsule controls, Screen Lock, playback speed (`0.5×`–`2×`), Fit / Crop / 1:1 / pinch-zoom, draggable/resizable in-app mini-player, and System PiP.
- **Audio Playback Support:** Dedicated `Music & Audio` library tab and portrait-friendly audio player card.
- **Unified PC Bridge (USB + Wi-Fi):** Browse PC folders, stream multi-GB MKVs directly without copying, and transfer files both ways over USB cable, USB Tethering, or Same Wi-Fi using automatic discovery or a single 6-digit pairing code.

## Downloads
- **Android APK:** [`releases/AnyVideo-v1.4.apk`](releases/AnyVideo-v1.4.apk)
- **Windows PC Bridge:** [`pc-bridge/AnyVideo-PC-Bridge.exe`](pc-bridge/AnyVideo-PC-Bridge.exe) (standalone `.NET 4.x`, no Python required)

## Using the PC Bridge (`pc-bridge/`)
1. Copy the `pc-bridge/` folder to any Windows PC and run **`AnyVideo-PC-Bridge.exe`** or **`Start-PC-Bridge.bat`** (handles both USB and Wi-Fi together).
2. *(Optional)* Run **`Enable-Auto-Start.bat`** once to keep the bridge running silently in the Windows System Tray at sign-in.
3. On macOS/Linux, run:
   ```bash
   python3 pc-bridge/pc_bridge.py
   ```
4. Open **AnyVideo** on your phone → tap the **PC** icon → pick your PC under **Nearby PCs** or enter the 6-digit pairing code shown on the PC.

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
Open-source under GNU GPL-3.0 (compatible with bundled FFmpeg / Media3 extension libraries). See [NOTICE](NOTICE) for third-party library credits.
