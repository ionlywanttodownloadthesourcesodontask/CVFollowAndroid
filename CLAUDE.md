# RoboFollow

Android app that follows an AprilTag at a set distance and drives a robot base over USB serial.

## Build

- `.\gradlew.bat assembleDebug` (needs `JAVA_HOME` = Android Studio's `jbr`, already set as a user env var)
- APK: `app\build\outputs\apk\debug\app-debug.apk`. The user sideloads it onto their phone: **no emulator** on this machine (VM without GPU).
- Kotlin + Jetpack Compose, AGP 9 (built-in Kotlin), compileSdk 37.2, minSdk 28, targetSdk 37.

## Structure (`app/src/main/java/com/robofollow/app/`)

- `camera/`: `CameraConfig` (user choices, saved in SharedPreferences, shared by all camera screens), `CameraInventory` (cameras/lenses and their properties), `CameraSession` (CameraX + Camera2 interop: binds preview + YUV analysis, applies focus/exposure/etc., publishes stats; `frameListener` hook for later stages).
- `camera/CameraReport`: text dump of every camera ID (including unlisted IDs that answer), shared from the Camera Report screen. Ask the user for it when debugging device-specific camera issues.
- Test phones: Galaxy A32 5G (main target), Galaxy S24 (sanity checks only), Honor 50 (backup for heavier ML).
  - A32 5G (MT6853, Android 13): apps only get the main back camera (ID 0, 4.6 mm, ~70° HFOV, max analysis 2560×1440) plus two modes of the selfie camera. Hardware level LIMITED with no MANUAL_SENSOR / READ_SENSOR_SETTINGS: no manual focus or exposure (use FocusMode.LOCK), and capture results may not report exposure/ISO. Its "factory calibration" (2875, 2875, 2000, 1500) is just nominal focal length ÷ sensor size, so real calibration is needed there.
  - Honor 50 is the China-market version (MagicOS, ~Android 13): **no Google Play services**. Don't add libraries that need GMS (e.g. Play-services LiteRT/ML Kit variants); use bundled runtimes.
  - S24: logical camera 0 = lenses 2 (ultra-wide, fixed focus), 5 (main), 6 (3× tele), with real per-unit factory calibration. IDs 1 and 3 are the same selfie sensor (3 is a cropped mode).
- `ui/`: one file per screen, plus shared `SettingRows`. Navigation is a simple `Screen` enum in `MainActivity`.
- Planned: `calibration/`, `vision/` (tag detection + pose), `robot/` (serial link + fake link), `control/` (follow logic). Keep vision/control free of Android dependencies so they can be unit-tested on the PC.

## Conventions

- On the robot the phone can't be connected to a PC, so show diagnostics on screen rather than relying on logcat.
- Robot safety: send stop on disconnect, on app pause, and when commands stop arriving.
