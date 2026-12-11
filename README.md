# CV Follow Android

An Android app that turns a phone into the eyes and brain of a small robot. The phone rides on a
differential-drive base, works out where to go, and sends drive commands over USB serial. It can follow:

- **an AprilTag**, at a set distance
- **a person you pick**, with no tag, using pose detection and re-identification on the phone's NPU
- **a sound**, by turning to face the direction reported by a microphone array

The demo mode combines the last two: the microphones point the camera at you, the camera follows you, and
the microphones take over again if the camera loses you.

## How it fits together

```
 phone (this app)  --USB serial-->  RP2040 (mic array + USB-UART bridge)  --UART-->  ESP32 drive base
                   <--headings----
```

- **Drive base:** [DIFFERENTIAL_DRIVE_BASE](https://github.com/ionlywanttodownloadthesourcesodontask/DIFFERENTIAL_DRIVE_BASE),
  ESP32 with TMC2209 stepper drivers.
- **Audio locator:** [RP2040_Audio_Locator](https://github.com/ionlywanttodownloadthesourcesodontask/RP2040_Audio_Locator).
  The app needs firmware that forwards serial data to the base and sends the [heading packets](#serial-protocol) below.
- Without the microphone array, the phone can talk to the base through any common USB-serial adapter
  (CH34x, CP210x, FTDI, PL2303 or CDC-ACM). Everything except the sound features works that way.

## Screens

| Screen | What it does |
|---|---|
| Camera Setup | Choose the camera, lens and resolution; set zoom, focus and exposure |
| Camera Report | List every camera the phone exposes to apps, for troubleshooting |
| Tag Detection | Live AprilTag detection with distance and angle |
| Robot Control | Connect over USB and drive with a joystick |
| Follow Mode | Follow an AprilTag at a set distance |
| Pose Detection (test) | People, skeletons and IDs over the camera view |
| Person Follow Mode | Follow a selected person at a set distance |
| Audio Follow | Turn to face a sound, without driving |
| Demo: Camera + Microphone | Find a person by sound, follow them by camera, search by sound if they are lost |

Every screen that drives has a **fake connection**, so you can try the controls without a robot.

## Requirements

- **Android 9 or newer, 64-bit ARM.** This is enough for the AprilTag, manual driving and sound screens.
- **A Qualcomm Snapdragon phone whose NPU supports FP16** for the person screens. They run only on the NPU, with no
  GPU or CPU fallback. Developed on a Galaxy S23 Ultra (Snapdragon 8 Gen 2), where detection keeps up with the
  30 fps camera.
- **USB host (OTG)** support, and a cable or adapter to connect the robot.

## Building

1. Install [Android Studio](https://developer.android.com/studio) and open this folder. Gradle downloads the SDK
   platform, NDK and CMake versions it needs once their licences are accepted.
2. Export the two AI models (next section). You can skip this if you don't need the person screens; they will show
   an error, and everything else works.
3. Build and install from Android Studio, or from a terminal with `JAVA_HOME` set to Android Studio's `jbr` folder:

   ```
   .\gradlew.bat assembleDebug
   ```

   On macOS or Linux, use `./gradlew` instead. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Unit tests run on the computer, with no phone needed:

```
.\gradlew.bat testDebugUnitTest
```

### Exporting the AI models

The model files are not in this repository. Two scripts download the original weights, convert them to TFLite, check
the result against PyTorch, and copy them into the app.

Use Python 3.12, and run the scripts from an empty working folder, because they write temporary files there:

```
pip install torch torchvision --index-url https://download.pytorch.org/whl/cpu
pip install ultralytics "tensorflow-cpu>=2.17,<2.20" onnx onnx2tf onnxslim sng4onnx onnx_graphsurgeon tf_keras ai-edge-litert boxmot gdown

python <repo>/tools/export_pose_model.py --assets <repo>/app/src/main/assets
python <repo>/tools/export_reid_model.py --assets <repo>/app/src/main/assets
```

## Using it

**Follow a tag.** Print a tag from [`print/`](print) at 100% scale and measure its black square. Enter that size in
Tag Detection, then connect and start in Follow Mode. `tools/make_tag_pdf.py` makes other sizes and IDs.

**Follow a person.**

1. Open Person Follow Mode and connect to the robot.
2. Stand at the distance shown by "Distance when selecting", with your shoulders and hips in view.
3. Press **Select target** and tap yourself, then press **START FOLLOWING**.

**Run the demo.** Tune Person Follow Mode and Audio Follow first; the demo uses their settings. Then connect, press
**FACE SOUND**, select yourself once you are in view, and press **START FOLLOWING**. Carry the speaker, because the
robot searches for the sound.

### Safety

Test with the wheels off the ground first, and keep the speed limits low. The robot is sent stop commands when you
press STOP, leave the screen or the app, lose the target, or if camera frames stall for 500 ms. The base also stops
by itself after 250 ms without a valid command, for example if the cable is pulled. **There is no obstacle
detection.**

## How it works

- **AprilTags:** the [AprilTag 3](https://github.com/AprilRobotics/apriltag) C library runs on the camera's greyscale
  image and gives each tag's position, using the phone's own camera calibration.
- **People:** YOLO11s-pose finds people and 17 body points each. OSNet turns each person into an appearance
  fingerprint, so the same person keeps their ID after leaving the view. It mostly recognises clothing, so it lasts
  for a session, not across outfits.
- **Distance to a person:** their shoulder-to-hip length is measured once, at a known distance, when they are
  selected. After that, distance comes from how large it looks compared with then.
- **Driving:** proportional control on distance and angle, with dead zones, speed limits and smooth acceleration.

### Serial protocol

115200 baud, little-endian.

**Phone to base**, 20 times a second, including when stopped:

| Bytes | Field |
|---|---|
| 1 | `0xAA` |
| 4 | forward speed, float32, m/s |
| 4 | turn rate, float32, rad/s (positive = left) |
| 1 | CRC-8/SMBUS of the first 9 bytes |

**Audio locator to phone**, 10 times a second, on the same USB port as any bytes forwarded from the base:

| Bytes | Field |
|---|---|
| 2 | `0xA5 0x5A` |
| 1 | type, `0x01` |
| 1 | payload length, 13 |
| 2 | sequence number |
| 1 | flags: 1 = has fix, 2 = new reading, 4 = locked, 8 = microphone fault |
| 2 | smoothed heading, 0.01° (0 = robot front, clockwise) |
| 2 | latest raw heading, 0.01° |
| 1 | quality, 0–255 |
| 1 | signal-to-noise ratio, dB |
| 2 | age of the fix, ms (`0xFFFF` = none) |
| 2 | compute time, µs |
| 2 | CRC-16/CCITT-FALSE of type, length and payload |

## Code layout

Kotlin and Jetpack Compose, with C for AprilTag detection and image conversion. Under
`app/src/main/java/com/cvfollow/android/`:

| Folder | Contents |
|---|---|
| `camera/` | Camera selection, settings and frames (CameraX) |
| `calibration/` | Camera focal length and centre for each frame size |
| `vision/` | Tag and pose decoding, person IDs, distance |
| `ml/` | Running the models on the Qualcomm NPU |
| `control/` | Follow logic, and switching between camera and microphone |
| `robot/` | Serial protocol, 20 Hz drive loop, USB connection |
| `ui/` | One file per screen |

The C code is in `app/src/main/cpp/`.

## Third-party licences

- **AprilTag 3.4.5** is included, unmodified, under the [BSD 2-Clause licence](app/src/main/cpp/apriltag/LICENSE.md).
- **YOLO11s-pose** (Ultralytics) is AGPL-3.0. Its weights are not included here, but an APK built with them contains them.
- **OSNet** weights come from the torchreid model zoo. They were trained on MSMT17, a dataset for research use.
- The **Qualcomm AI Engine Direct** libraries and the other dependencies are downloaded by Gradle under their own licences.
