# CODM 4K Screen Recorder (Android / Kotlin)

A lightweight, hardware-accelerated Android screen recorder built specifically for **Call of Duty: Mobile (CODM)** gameplay at up to **4K (3840x2160) 60 FPS** with minimal frame-pacing overhead.

## Why It Minimizes Lag
- **Zero-Copy Surface Pipeline**: `VirtualDisplay` renders directly into `MediaCodec.createInputSurface()`. Frames stay on the GPU / hardware video encoder DSP with zero CPU frame copies.
- **Hardware H.265 (HEVC) First**: Automatically selects your SoC's hardware encoder (`c2.qti.hevc.encoder`, `c2.mtk.hevc.encoder`, `c2.exynos.hevc.encoder`) with `KEY_PRIORITY = 0` (realtime) and `KEY_OPERATING_RATE = fps`.
- **Internal Game Audio (Android 10+)**: Uses `AudioPlaybackCaptureConfiguration` (`USAGE_GAME` + `USAGE_MEDIA`) to record clean 48 kHz stereo AAC game audio directly from CODM without speaker echo.
- **Scoped Storage Direct Muxing**: Writes directly to `Movies/CODM_Recordings/` via `MediaStore` without extra file copies.
- **Quick Settings Tile**: Add the **CODM 4K Rec** tile to your Android notification shade to start or stop recordings from inside the CODM lobby.

## How to Build & Install on Your Phone
1. Unzip `Codm4KRecorder-Android.zip`.
2. Open the `Codm4KRecorder` folder in **Android Studio** (Ladybug / 2024.2+ recommended).
3. Wait for Gradle Sync to download the AndroidX / Compose dependencies.
4. On your Android phone (Android 10+ required):
   - Enable **Developer Options** and turn on **USB Debugging**.
   - Connect your phone via USB and accept the debugging prompt.
5. Click **Run (▶)** in Android Studio (or choose **Build > Build Bundle(s) / APK(s) > Build APK(s)** to generate an installable APK).

## Tips for True Lag-Free 4K CODM Gameplay
True zero-lag 4K 60 FPS depends on both the app and your phone's hardware headroom:
- **Check the Encoder Card on Launch**: The app inspects your phone's actual `MediaCodecList` and tells you if your SoC supports 4K @ 60 FPS in hardware (e.g., Snapdragon 8 Gen 2/3/Elite, Dimensity 9200+/9300/9400). If your chip caps 4K at 30 FPS, switch to the **2K Ranked (1440p 60 FPS)** or **1080p Zero-Lag** preset.
- **Prevent Thermal Throttling**: 4K encoding + CODM max graphics generates significant heat. Keep CODM Graphics on **Medium/Low** with **Ultra/Max Frame Rate** and consider a phone cooler for long ranked sessions.
- **Bitrate Sweet Spot**: For H.265/HEVC at 4K 60 FPS, **35–45 Mbps** gives crisp foliage/sniping detail without saturating storage write speeds.
- **Android 14/15 Screen Share Prompt**: When Android asks what to record, pick **Entire screen** (rather than a single app) if you plan to switch apps or launch CODM right after pressing Start.
