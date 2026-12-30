# Witness Android scans in Blender

Convert an Android ARCore scan into a self-contained Blender Python script. The converter uses Python 3.9+ and its standard library. The generated script was tested in Blender 5.3.1.

1. Export a **Scan** or **Take + Depth** and extract the ZIP. Find the `.witness` directory containing `scan/path.csv` and `scan/info.json`. For **Take + Face**, use [the face converter](FACE.md).
2. From the project root, run the command below. Choose a new output filename each time. The converter leaves existing files untouched.

   ```sh
   python3 tools/witness_blender.py "/path/to/shot.witness" -o import_witness.py
   ```

3. In Blender, open **Scripting → Open**, select the generated file, and click **Run Script**. Or run `blender --python import_witness.py` from the terminal. Only run scripts you generated or trust.
4. Switch to **Layout** and use **View → Cameras → Active Camera**. Scrub the timeline. Save your project as a `.blend` when ready.

The script creates a separate **Witness** scene. Existing scenes remain intact. The script embeds all required data, so the original bundle can stay on your capture drive.

For a different timeline rate or a camera-only import, pass the CSV directly and add options.

```sh
python3 tools/witness_blender.py "/path/to/shot.witness/scan/path.csv" \
  --fps 23.976 --no-points -o camera_only.py
```

## What comes across

- **Camera motion.** Frame 1 is video time zero for tracked takes or the first tracked pose for standalone scans. Each key uses the elapsed host time at the selected frame rate, including subframes. The default is 30 fps. The camera holds across reported tracking losses and gaps over 125 ms. Other adjacent keys use linear interpolation. The camera's `witness_start_host_s` property preserves the original time origin.
- **Lens.** The unrotated ARCore image dimensions define the render size. Focal length and principal-point shifts animate on a 36 mm horizontal sensor. Blender has a single pixel aspect for the scene, so the converter uses the median `fy/fx` ratio. Changes in that ratio can introduce small vertical field-of-view errors.
- **Scene references.** Camera poses and points use metres with Android's Y-up coordinates converted to Blender's Z-up coordinates via `(x, -z, y)`. When available, `scan/point_cloud.ply` becomes **Witness Features** with a `confidence` attribute and `scan/room_depth.ply` becomes **Witness Depth**. Select either object and enter Edit Mode to inspect its vertices. Both are unconnected points hidden from renders.

This tool requires genuine tracked scan poses. It cannot recover camera translation from an IMU-only recording. It skips video, audio, distortion correction, and the per-frame depth stream. The reader accepts up to 250,000 pose rows and the Android writer's current point limits.

## Tests

Run the Python tests from the project root. The second command also runs a headless import and checks scene geometry, pixel projection and animation when `blender` is on your PATH.

```sh
python3 -B -m unittest discover -s tools
WITNESS_BLENDER_TEST=1 python3 -B -m unittest discover -s tools
```
