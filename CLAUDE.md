# CV Follow Android

Android app that follows an AprilTag at a set distance and drives a robot base over USB serial.

## Build

- `.\gradlew.bat assembleDebug` (needs `JAVA_HOME` = Android Studio's `jbr`, already set as a user env var)
- APK: `app\build\outputs\apk\debug\app-debug.apk`. The user sideloads it onto their phone: **no emulator** on this machine (VM without GPU).
- Package / applicationId: `com.cvfollow.android`. Native library `cvfollow_native`.
- Kotlin + Jetpack Compose, AGP 9 (built-in Kotlin), compileSdk 37.2, minSdk 28, targetSdk 37.

## Structure (`app/src/main/java/com/cvfollow/android/`)

- `camera/`: `CameraConfig` (user choices, saved in SharedPreferences, shared by all camera screens), `CameraInventory` (cameras/lenses and their properties), `CameraSession` (CameraX + Camera2 interop: binds preview + YUV analysis, applies focus/exposure/etc., publishes stats; `frameListener` hook for later stages).
- `camera/CameraReport`: text dump of every camera ID (including unlisted IDs that answer), shared from the Camera Report screen. Ask the user for it when debugging device-specific camera issues.
- Test phones: **Galaxy S23 Ultra** (main development phone; Snapdragon 8 Gen 2, NPU = Hexagon HTP V73), **Honor 50** (low-end target; Snapdragon 778G), Galaxy A32 5G (old, unstable), Galaxy S24 (sanity checks).
  - A32 5G (MT6853, Android 13): apps only get the main back camera (ID 0, 4.6 mm, ~70° HFOV, max analysis 2560×1440) plus two modes of the selfie camera. Hardware level LIMITED with no MANUAL_SENSOR / READ_SENSOR_SETTINGS: no manual focus or exposure (use FocusMode.LOCK), and capture results may not report exposure/ISO. Its "factory calibration" (2875, 2875, 2000, 1500) is just nominal focal length ÷ sensor size, so real calibration is needed there.
  - Honor 50: China-market version (MagicOS, ~Android 13); Google Play services confirmed working.
  - S24: logical camera 0 = lenses 2 (ultra-wide, fixed focus), 5 (main), 6 (3× tele), with real per-unit factory calibration. IDs 1 and 3 are the same selfie sensor (3 is a cropped mode).
- `vision/`: `AprilTag.kt` (JNI wrapper `AprilTagDetector`, `TagDetection`, `Intrinsics`, `bearing()`), `TagPipeline` (runs detection per frame, publishes `TagFrameResult` with rate/timing). Android-free.
- `calibration/`: `IntrinsicsResolver` picks camera values per frame size: saved checkerboard calibration (`CalibrationStore`, keyed by camera/lens/resolution/zoom) > factory > lens-spec estimate > guess. Distortion uses OpenCV order (k1, k2, p1, p2, k3).
- `app/src/main/cpp/`: vendored AprilTag 3.4.5 (unmodified, 4 families) + `apriltag_jni.c` (zero-copy Y plane, corner undistortion, pose). Always built `-O3`; arm64-v8a only. NDK 30.0.16248370, CMake 4.1.2.
- `tools/make_tag_pdf.py`: exact-size vector tag PDFs (patterns read from the vendored family .c, verified against official images); output in `print/`.
- `ui/`: one file per screen, plus shared `SettingRows` and `CameraHost` (`rememberCameraHost()` + `CameraScreenFrame` for permission/header). Navigation is a simple `Screen` enum in `MainActivity`.
- `robot/`: `RobotProtocol` (frame `[0xAA][v f32 LE][w f32 LE][CRC-8/SMBUS of first 9 bytes]`, 115200 baud, v m/s, w rad/s positive = left; firmware stops after 250 ms without frames), `DriveController` (streams the current command at 20 Hz on its own thread, always, including zeros; 5 stop frames on close; optional `commandTimeoutMs` sends stops when commands go stale: Follow Mode uses 500 ms so a camera stall stops the robot), `RobotLink` + `FakeRobotLink` (Android-free), `UsbSerialLink` (usb-serial-for-android 3.12.0 from JitPack; asserts DTR/RTS like pyserial). Reference: the user's PC script `test_drive.py`.
- Unit tests (JVM, run on the PC): `.\gradlew.bat testDebugUnitTest`. `RobotProtocolTest` pins the frame encoding to the PC script's self-test vector.
- `control/FollowController`: tag -> (v, w). P-control on horizontal distance (tolerance band, reverse optional) and on bearing (deadband), forward speed fades to 0 beyond 30° off-centre, accel-limited, holds last command for `lostTimeoutMs` then stops. `selectTarget` picks nearest tag or a given ID. Android-free, unit-tested.
- `ui/RobotConnection.kt`: shared `rememberRobotConnection()` (USB discovery/permission/connect, disconnect on pause/dispose/unplug, keep screen on) + `RobotConnectionPanel` + `RobotSettings` (baud, manual speed limits, invertTurn which also applies to Follow Mode).
- `ui/FollowModeScreen.kt`: camera thread runs detection -> `selectTarget` -> `FollowController` -> `DriveController.setCommand` (zeros when not following). START/STOP, follow + tuning sliders (`FollowSettingsStore`), preview overlay shows what it would send.
- Person following (in progress): step 1 = `ui/PoseDetectionScreen` (test screen). `ml/NpuModel` (generic NHWC-in, float-out model on the NPU) runs YOLO11s-pose (TFLite, 640×384 input, output [1,56,5040] in input pixels, no NMS) via LiteRT 1.4.2 Interpreter + Qualcomm QNN delegate 2.52.0 (`com.qualcomm.qti:qnn-litert-delegate` + `qnn-runtime`), **HTP (NPU) only, FP16**, no GPU/CPU fallback. Needs `useLegacyPackaging` (skel libs loaded from nativeLibraryDir) and `<uses-native-library libcdsprpc.so>`. `ml/PosePipeline`: YUV -> `image_prep.c` (rotate + letterbox + RGB float in one pass) -> NPU -> `vision/PoseDecoder` (Android-free, unit-tested; NMS, letterbox undo). Step 2 (person IDs, minimal by request: no motion tracker): each person ≥80 px tall is cropped (`yuvCropToRgb`, stretched to 128×256, ImageNet-normalised) and run through OSNet x1.0 MSMT17 on the NPU (512 features); `vision/PersonGallery` (Android-free, unit-tested) gives lasting IDs by cosine match (threshold 0.65 default; different people ≈0.5) with a small same-place bonus, 5 frames before a new ID, up to 20 samples per ID. The screen has Select target (tap a person) / Clear / Reset IDs. OSNet asset: `tools/export_reid_model.py` (needs `boxmot` for the network definition and `gdown`; loads weights with weights_only=True). Model asset is git-ignored: regenerate with `tools/export_pose_model.py` (Python 3.12 env via uv with torch CPU, ultralytics, tensorflow-cpu, onnx2tf; Ultralytics' own TFLite export is Linux/macOS only, so it goes ONNX -> onnx2tf and checks the result against PyTorch on the same input).
- Planned: checkerboard calibration screen with OpenCV (writes `CalibrationStore`; skipped for now, factory values are good enough). Keep vision/control free of Android dependencies so they can be unit-tested on the PC.

## Conventions

- The app is locked to landscape (`screenOrientation="landscape"`, not sensorLandscape: a 180° flip would not update CameraX target rotation). Camera screens put the preview left and settings right.
- On the robot the phone can't be connected to a PC, so show diagnostics on screen rather than relying on logcat.
- Robot safety: send stop on disconnect, on app pause, and when commands stop arriving.
