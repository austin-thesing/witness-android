# Take + Face in Blender

1. Export a front-camera Take + Face ZIP and extract its `.witness` folder.
2. Run `python3 tools/witness_face.py "/path/to/shot.witness" -o import_face.py --fps 30`. Set the rate to your Blender timeline rate. The default is 30.
3. Keep **import_face.py** and **import_face.pc2** together. In Blender 5, open the generated script in the Scripting workspace and select **Run Script**. The script adds a separate **Witness Face** scene. Keep the PC2 cache accessible after saving the project.

Frame 1 corresponds to the first saved video's host timestamp in `take/frames_v2.csv`. If tracking starts later, scrub ahead to the first visible face. The importer hides the mesh across tracking gaps and uses a Mesh Cache modifier for the animated vertices. The UVs describe ARCore's face atlas. The video itself is separate.

The phone estimates facial shape and motion relative to the selfie camera. Blender coordinates are in metres, with the camera at the origin looking along +Y, +Z up. This export contains neither surrounding geometry nor a world-space camera track. The PC2 file contains facial geometry. Treat it as private when sharing projects.

The converter accepts up to 250,000 samples and a cache under 2 GiB. It requires new output filenames and only uses the Python standard library. Tests with a synthetic animated triangle can be run with `WITNESS_BLENDER_TEST=1 python3 -B -m unittest discover -s tools -p test_witness_face.py` with Blender on PATH.
