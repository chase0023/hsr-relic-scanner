# HSR Relic Scanner

An Android app that turns a screen recording of your Honkai: Star Rail relic inventory into
HSR-Scanner v4 JSON for Fribbels HSR Optimizer. Everything runs on the phone: no live capture,
no overlay, no game file access, and the app requests no internet permission.

The project is built in four stages, and each stage is verified before the next starts:

1. **Stage 1 — Frame selection** *(current)*: import a recording, find each relic detail panel
   that is held still, keep the sharpest frame for it, and show the captured panels for review.
2. Stage 2 — Reading one relic with on-device ML Kit OCR.
3. Stage 3 — Parsing relics into HSR-Scanner v4 structures.
4. Stage 4 — Review/edit UI and JSON export.

## What Stage 1 does

- Picks a video with the system file picker (no storage permission needed).
- Decodes it frame by frame with `MediaCodec` (`YUV_420_888`, luma plane only for analysis).
  Only the chosen frames are converted to `Bitmap` and written to the app cache.
- Samples about every 50–65 ms of video. A relic is captured only after the detail panel
  **and** the inventory grid have both been still for three consecutive samples (about
  0.1–0.2 s), so quick tap-throughs are still picked up.
- Every frame in a stable run is scored for sharpness (Laplacian variance on the panel); the
  sharpest one becomes the capture.
- Skips cross-fades and motion into a new panel, skips runs that settle after a grid scroll,
  and reports a re-tap of the same relic (same panel text and same selected grid tile) as a
  duplicate. Re-tap detection compares actual changed pixels, not just average brightness,
  so two look-alike relics (same set and slot, a few digits different) stay separate.
- Keeps a grid selection move with an unchanged panel as a new capture, so adjacent relics
  with identical stats are not merged.
- Writes `relic_NNN_panel.jpg` (detail panel crop) and `relic_NNN_full.jpg` for each kept relic,
  replacing the previous scan's cache on every new scan.

## Recording guide

- Record in **landscape**.
- In the relic inventory, tap a relic, pause briefly (a quarter second is enough), then tap
  the next one. You can tap through steadily; you do not need to hold each relic for a long time.
- Scrolling is fine; the view that settles right after a scroll is skipped on purpose. Tap a
  relic afterwards when you want it captured.

## Get the APK

**Stage 1 build (debug-signed, v0.1.1):**
[download `hsr-relic-scanner-v0.1.1-stage1.apk`](https://github.com/chase0023/hsr-relic-scanner/releases/download/v0.1.1-stage1/hsr-relic-scanner-v0.1.1-stage1.apk)
(9.6 MB, `minSdk 26`, Android 8.0+).

Open the link on your phone, download the APK, and open it. Android will ask you to allow
installing apps from your browser or file manager the first time.

- **Releases:** every version tag gets an APK on the [Releases](../../releases) page.
- **CI:** the workflow in `.github/workflows/android.yml` runs unit tests, builds the debug APK
  on every push, and publishes the release APK on `v*` tags. It needs a GitHub token with the
  `workflow` scope to be pushed.
- **Local build:** `gradlew.bat assembleDebug` puts the APK at
  `app/build/outputs/apk/debug/app-debug.apk`.

## Project layout

```
app/src/main/java/com/chase/hsrelicscanner/
  core/      GrayPatch comparison, FrameSelector state machine (pure Kotlin, unit tested)
  video/     ScanRegions, YUV buffer helpers, MediaCodec/MediaExtractor decoder
  scanner/   ScanEngine (decode -> analyze -> select -> save), capture store and models
  ui/        Jetpack Compose screen + ViewModel
app/src/test/       JVM unit tests for the frame selector
app/src/androidTest/ on-device smoke test of the full pipeline (not run in CI)
data/               updatable HSR data files added in Stage 3 (not yet present)
```

## Build and test locally

Requirements: JDK 17 or newer (Android Studio's JBR works) and the Android SDK
(`ANDROID_HOME` or `local.properties` with `sdk.dir`).

```bat
gradlew.bat testDebugUnitTest assembleDebug
```

On-device smoke test (optional, needs a running emulator or phone and `adb`):

```bat
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb install -r app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb push sample.mp4 /sdcard/Android/data/com.chase.hsrelicscanner/files/sample.mp4
adb shell am instrument -w -e class com.chase.hsrelicscanner.scanner.ScanEngineInstrumentedTest ^
  com.chase.hsrelicscanner.test/androidx.test.runner.AndroidJUnitRunner
```

The test video is not committed. See `ScanEngineInstrumentedTest.kt` for the expected clip
(two different panels with a cross-fade between them, then the first panel shown again).

## Status and known limits

- Stage 1 geometry (panel and grid regions in `ScanRegions.kt`) is derived from HSR's standard
  landscape inventory layout. It has been checked on a synthetic 16:9 clip on an emulator;
  real phone recordings still need a tuning pass once a sample recording is available.
- HDR/10-bit or 60 fps recordings are decoded on a best-effort basis; any rotation metadata is
  honored. Portrait recordings are rejected with a message.
- OCR, relic parsing, review and JSON export are intentionally not in this build.
