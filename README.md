# AriaDroid

Android Kotlin + Jetpack Compose GUI wrapper for `aria2c` (`libaria2c.so`) with IDM-style multi-chunk parallel downloads, a local HTTP/1.1 range server for chunked LAN transfers, ShareIt-style UDP LAN discovery, and CameraX + ZXing QR pairing compatible with **AriaWin**.

## Architecture

- **Protocol v1**:
  - Pairing URI: `ariashare://pair?host=<ip>&port=53318&token=<32hex>&name=<device>&v=1`
  - UDP LAN Discovery: port `53319` every 2s, 10s peer expiry TTL
  - HTTP/1.1 Range & Upload Server: port `53318` (`GET /api/v1/info`, `POST /api/v1/offer`, `HEAD`/`GET /files/<id>/<idx>`, `POST /api/v1/upload/init`, `PUT /api/v1/upload/<id>/chunk/<idx>`, `POST /api/v1/upload/<id>/complete`)
- **Download Engine**: Launches bundled `libaria2c.so` with JSON-RPC 2.0 (`1..16` splits) and falls back to `ParallelRangeDownloader` (pure Kotlin multi-range coroutines) when `libaria2c.so` is absent on the device ABI.

## CI Build

GitHub Actions (`.github/workflows/build-android.yml`) downloads the official `aarch64-linux-android` `aria2c` binary into `app/src/main/jniLibs/arm64-v8a/libaria2c.so`, runs `./gradlew testDebugUnitTest assembleDebug`, and uploads the APK artifact.
