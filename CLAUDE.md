# RoboFollow

Android app that follows an AprilTag at a set distance and drives a robot base over USB serial.

## Build

- `.\gradlew.bat assembleDebug` (needs `JAVA_HOME` = Android Studio's `jbr`, already set as a user env var)
- APK: `app\build\outputs\apk\debug\app-debug.apk`. The user sideloads it onto their phone: **no emulator** on this machine (VM without GPU).
- Kotlin + Jetpack Compose, AGP 9 (built-in Kotlin), compileSdk 37.2, minSdk 28, targetSdk 37.

## Structure (`app/src/main/java/com/robofollow/app/`)

- `camera/`: `CameraConfig` (user choices, saved in SharedPreferences, shared by all camera screens), `CameraInventory` (cameras/lenses and their properties), `CameraSession` (CameraX + Camera2 interop: binds preview + YUV analysis, applies focus/exposure/etc., publishes stats; `frameListener` hook for later stages).
- `camera/CameraReport`: text dump of every camera ID (including unlisted IDs that answer), shared from the Camera Report screen. Ask the user for it when debugging device-specific camera issues.
- Test phones: Galaxy A32 5G (main target; no working manual focus, so use FocusMode.LOCK), Galaxy S24 (sanity checks only), Honor 50 (backup for heavier ML).
- `ui/`: one file per screen, plus shared `SettingRows`. Navigation is a simple `Screen` enum in `MainActivity`.
- Planned: `calibration/`, `vision/` (tag detection + pose), `robot/` (serial link + fake link), `control/` (follow logic). Keep vision/control free of Android dependencies so they can be unit-tested on the PC.

## Conventions

- On the robot the phone can't be connected to a PC, so show diagnostics on screen rather than relying on logcat.
- Robot safety: send stop on disconnect, on app pause, and when commands stop arriving.
