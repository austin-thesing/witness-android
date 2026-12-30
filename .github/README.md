# Witness for Android and iOS

This fork adds a native Android camera for VFX work to [Anomaly's Witness](https://github.com/anomalyco/witness). Both apps export recordings as `.witness` bundles.

| Platform | Start here |
| --- | --- |
| Android | Open [android/](../android/) in Android Studio. The [Android guide](../android/README.md) covers recording, export and format differences. |
| iOS | Follow the [original iOS guide](../README.md) and open [Witness.xcodeproj](../Witness.xcodeproj) in Xcode. |

## Android 0.2.0

**Take + Depth** pairs rear-camera video with a tracked camera path and available depth maps. **Take + Face** pairs selfie video with a 3D face mesh. Standard video, standalone scans, clean plates and audio are also available. See the Blender instructions for [camera paths and depth points](../android/tools/README.md) and [animated faces](../android/tools/FACE.md).

To build from a terminal with the Android SDK and JDK configured, run

```sh
git clone https://github.com/austin-thesing/witness-android.git
cd witness-android/android
./gradlew assembleDebug testDebugUnitTest
python3 -B -m unittest discover -s tools
```

## Bringing in iOS updates

On the fork's GitHub page, select **Sync fork → Update branch**. Then run `git pull --ff-only` on a clean local `main`. See [GitHub's fork sync guide](https://docs.github.com/en/pull-requests/how-tos/work-with-forks/syncing-a-fork) for conflict handling.

To merge locally instead, add the upstream remote once in a fresh clone with `git remote add upstream https://github.com/anomalyco/witness.git`. With your work committed, run

```sh
git switch main
git pull --ff-only origin main
git fetch upstream main
git merge upstream/main
git push origin main
```

The Android project lives entirely under `android/`. Upstream merges bring in iOS code and [bundle format changes](../docs/FORMAT.md). Review those changes when updating the Kotlin app and its desktop tools.
