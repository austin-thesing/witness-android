# Witness for Android

An unofficial native Android port of [Anomaly's Witness](https://github.com/anomalyco/witness/tree/ab76c3436538b56e98d982384be0096904ee0b95), built for on-set VFX reference. The app uses Kotlin, Jetpack Compose, Camera2, SensorManager, AudioRecord and optional Google ARCore. The original MIT license and app icon are included.

## First take on a Pixel 10 Pro

1. Install the signed debug APK on the phone or run the app from Android Studio. The application ID is `dev.witness.android`. The build targets API 36 and requires Android 8.0 or later.
2. Allow camera access. Tap the slate at the top to set scene, shot, take and notes. The take number advances after a video is saved.
3. Choose **Take**. **Standard** offers selectable resolution, frame rate and codec. **+ Depth** and **+ Face** pair H.264 video with tracking from the same ARCore session. The microphone button switches between sound and silent capture. After allowing microphone access for the first time, press record again when ready.
4. Press record, add a flag for each marker, then press stop. Keep the app in the foreground. Switching apps ends capture. Wait for saving to finish.
5. Tap the folder, select the take, check its health and choose **Export ZIP** (or tap the Wi-Fi button in the library bar to transfer over local Wi-Fi). Save to a location you control. The `.zip` contains one `.witness` folder.

Each capture creates a separate bundle. Recordings are kept in app-private storage until exported. Uninstalling the app or clearing its storage removes local recordings. Export anything needed before doing either.

## Capture modes

| Mode | What it saves |
| --- | --- |
| Take → Standard | Rear or front H.264 or HEVC MP4, optional AAC microphone audio, per-frame camera metadata, detected gaps, markers and available motion sensors. |
| Take → + Depth | Rear H.264 MP4, optional microphone, camera metadata, motion, markers, a synchronized 3D camera path and available depth maps. |
| Take → + Face | Front H.264 MP4, optional microphone, camera metadata, motion, markers and the tracked mesh of one face. No room depth or camera path. |
| Scan | Tracked camera poses, sparse features, depth and a depth-derived PLY when available. ARCore also attempts to save a reference MP4 dataset with its own camera stream. |
| Plate | A high-quality JPEG of the clean set, up to 16 MP, plus sensor timestamp, resolution, orientation and zoom. |
| Audio | Room tone, wild track or clap as mono 48 kHz 16-bit PCM WAV, plus level and timing metadata. Let the clap decay before stopping. |

Pixel zoom options come from Camera2's logical zoom range. Android decides which physical lens to use. Zoom buttons do not force a particular physical lens. Exposure compensation, auto-exposure lock, manual focus and torch controls depend on hardware. Manual focus uses a relative scale if distance calibration is unavailable. The grid, framing guides, 95% zebras and luma histogram are preview aids. Scopes sample the displayed preview and are unsuitable for color-critical measurement.

### Getting depth on a Pixel 10 Pro

Use **Take → + Depth → Start preview** to film someone and the surrounding room in one clip. Use the rear camera. Move the phone sideways in good light while keeping your subject in view. Wait for **Depth ready**, then record. Watch the number of depth maps rise. If tracking drops, video continues. Only tracked frames get a pose. Depth on moving subjects is an estimate and can have holes or artifacts. Each frame is checked for a new map, so allow extra storage.

For a selfie choose **Take → + Face → Start preview**. Wait for **Face tracked** and keep one face centered. The selfie preview is mirrored. The saved movie and mesh are unmirrored. The mesh estimates the face surface in camera space. It does not measure room geometry or reconstruct hair and the back of the head. See Google's [front-camera behavior](https://developers.google.com/ar/reference/java/com/google/ar/core/CameraConfig.FacingDirection) and [Augmented Faces](https://developers.google.com/ar/reference/java/com/google/ar/core/AugmentedFace).

Tracked takes use the available ARCore texture size and frame rate shown on the preview. The Pixel 10 Pro rear preview reported 1080p at 30 fps. Standard mode uses Camera2 and saves rotation and acceleration without a solved 3D position. A separate scan cannot automatically recover the camera path of a standard take.

### Scanning a set separately

1. Select **Scan → Start preview**. Scan needs [Google Play Services for AR](https://developers.google.com/ar/develop/java/enable-arcore). Google [lists the Pixel 10 Pro](https://developers.google.com/ar/devices) with Depth API support.
2. Point at something bright with distinct features. Move the phone sideways while aiming at the same object. A blank wall, reflection or dark scene can prevent tracking.
3. When tracking is ready, press record. **Depth ready** means a depth image is available in preview. The depth map counter confirms actual data during recording. Keep moving until the count increases. If it stays at zero, try more light and more sideways movement.
4. Stop and open **Library**. The details show the number of camera poses and depth maps, plus whether a reference video was saved. A scan can have a useful camera path with zero depth maps. For a path alone, turn off **Capture depth when available** in Scan settings.
5. Export the ZIP. Standalone Scan samples depth at up to about 3 Hz. The PLY is a downsampled point cloud. Every scan has an independent world origin.

### Checking warnings and synchronization

Tap **Details** on a save warning or open the recording in **Library**. A clip can have playable video with missing poses, depth or face data. An older recording showing zero depth maps contains no saved depth to restore. A camera timing mismatch means depth images arrived but could not be paired with a pose.

For both rear modes the app first checks for an exact ARCore or Camera2 timestamp. A non-exact match requires a unique AR frame within 12 milliseconds, capped at 40% of the shortest observed frame interval. The writer uses the matched pose's host time. It discards duplicates, out-of-order maps and ambiguous matches. Check `depth_adjusted`, `depth_max_adjustment_ns`, `depth_unavailable` and `depth_unmatched` in `scan/info.json`.

For tracked takes, match `take/frames_v2.csv` field `t_host` to `t` in `scan/path.csv`, `scan/room_depth.csv` or `face/frames.csv`. The movie presentation time is `t_raw_pts` in seconds. Gaps can make row numbers differ. Video is encoded from the full unrotated texture, with orientation recorded in the MP4. The renderer never burns in controls or guidance.

If the camera fails to start, the guide offers a retry. Path-only mode still requires AR tracking and light. The reference MP4 is ARCore's own camera stream, with a different quality and timing contract from Take. For a VFX shot, slate the scene, scan the set, record the performance in Take and shoot a Plate from the locked-off camera after the actors leave. Record Audio separately for clean ambience.

## Files and compatibility

This implementation follows the [Witness 2.1 format](https://github.com/anomalyco/witness/blob/ab76c3436538b56e98d982384be0096904ee0b95/docs/FORMAT.md) with Android-specific differences.

- Read `info.json` and follow `main_video` to `take/back.mp4` or `take/face.mp4`. Some iOS tools assume MOV filenames. ARCore reference footage, when present, is separately identified as `arcore_dataset` at `scan/session.mp4`.
- The host clock is Android elapsed realtime in seconds. Use `clock_sync.json` to map it to Unix time. Camera2 REALTIME devices share this sensor clock. Other devices use an estimated offset and report a warning. Check `take/info.json` and `sensors/info.json` for timing, rate and coverage details.
- `take/frames.csv` and `take/frames_v2.csv` follow MP4 presentation order. Standard takes anchor the first media sample to the first camera result and match callbacks within half a nominal frame. Tracked takes use the capture time supplied to the encoder and match its timestamps within one microsecond. Some devices discard initial frames, so verify timing with a visible sync reference before a critical shoot. Unavailable fields can be empty. Intrinsics and rolling shutter are estimates. `take/android_camera.csv` includes sensor timestamps, zoom, focal length and physical ID when available.
- Scan poses follow Witness's column-major, Y-up camera-to-world convention in metres. `scan/room_depth.bin` contains independently decodable uncompressed LZFSE blocks of float32 depth in metres. Files can grow rapidly. Depth-derived geometry and ARCore tracking depend on the scene. See [the Blender workflow](tools/README.md).
- A finalized bundle includes `manifest.sha256.json`. An interrupted bundle is labeled **INCOMPLETE**. It may still be exportable, but an unfinalized MP4 may not play. A **WARN** or **DROPS** label has details in the library. Export checksums indicate file integrity, independently of capture quality.

### Desktop tools

Validate the ZIP or an extracted directory with Python 3. The checker reads the manifest and metadata without decoding video.

```sh
python3 tools/check_bundle.py "/path/to/recording.zip"
python3 tools/witness_blender.py "/path/to/scan.witness" -o import_witness.py
python3 tools/witness_face.py "/path/to/selfie.witness" -o import_face.py
```

The [camera converter](tools/README.md) reads an extracted Scan or Take + Depth. The [face converter](tools/FACE.md) reads Take + Face. Keep its generated PC2 file alongside the script. Open the generated Python file in Blender's Scripting workspace and run it to create a separate scene.

## Build and test

Open this directory in Android Studio, or set `ANDROID_HOME` to an SDK with platform 36.1 and `JAVA_HOME` to a compatible JDK. The build was verified with Android Studio's bundled JDK 25 and the included Gradle 9.7.1 wrapper. Gradle downloads dependencies on the first build.

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug
python3 -B -m unittest discover -s tools
# Optional integration test with blender on PATH
WITNESS_BLENDER_TEST=1 python3 -B -m unittest discover -s tools
```

The APK is generated at `app/build/outputs/apk/debug/app-debug.apk`. For a USB install, enable [USB debugging](https://developer.android.com/studio/debug/dev-options), approve your own computer on the unlocked phone and run `adb -d install -r app/build/outputs/apk/debug/app-debug.apk`. This is a development build. Distribution requires your own release signing setup.

## Scope and privacy

This port omits dual-camera recording, Apple Log, ProRes, LiDAR and TrueDepth workflows, solid room meshes, facial blendshapes, stitched HDRI, spatial sound, teleprompter and the full suite of app export packs. Full interoperability with iOS readers has not been verified.

Witness requests camera and microphone access. There is no account, analytics SDK or location request in this build. Network permissions are used only when you start the local Wi-Fi transfer server in Library (nothing listens on the network until you tap Start server, and closing the transfer sheet stops it). Scan and tracked takes use Google Play Services for AR, which is governed by the [Google Privacy Policy](https://policies.google.com/privacy). The Android file picker can save your export to a cloud provider if you choose one. Check recordings for sensitive footage, audio, motion, room and face geometry before sharing.

See [LICENSE](LICENSE) for attribution and terms.
