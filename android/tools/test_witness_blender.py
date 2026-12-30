import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest

import witness_blender as exporter


HEADER = ("frame,t,m00,m10,m20,m30,m01,m11,m21,m31,m02,m12,m22,m32,m03,m13,m23,m33,"
          "fx,fy,cx,cy,exposure,exposure_offset,tracking,light_lumen,light_kelvin,iso\n")


def sample(index, t, x=1.2, tracking=2, fx=400, fy=402):
    # Pose and image dimensions from the Android ScanDataTest fixture.
    return (f"{index},{t},1,0,0,0,0,1,0,0,0,0,1,0,{x},2,-4,1,"
            f"{fx},{fy},316,243,0.008,0,{tracking},0,0,240\n")


class ConverterTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.bundle = Path(temporary.name) / "sample.witness"
        self.scan = self.bundle / "scan"
        self.scan.mkdir(parents=True)
        self.path = self.scan / "path.csv"
        self.path.write_text(HEADER + sample(0, 12.125) + sample(1, 12.175, x=3.2) +
                             sample(2, 13.125, x=9.2, fx=500, fy=502.5))
        (self.scan / "info.json").write_text(json.dumps({
            "source": "ARCore", "width": 640, "height": 480, "note": "untrusted sentinel"
        }))
        self.ply = self.scan / "point_cloud.ply"
        self.ply.write_bytes(
            b"ply\nformat binary_little_endian 1.0\ncomment untrusted sentinel\nelement vertex 1\n"
            b"property float x\nproperty float y\nproperty float z\nproperty float confidence\n"
            b"end_header\n" + struct.pack("<4f", 1, 2, -4, .75)
        )
        self.script = self.bundle.parent / "import.py"

    def test_column_major_orientation_and_position(self):
        # 90 degrees about Y, translation +1 X, +2 Y, -4 Z. Local -Z looks left.
        pose = exporter.blender_pose([0,0,-1,0, 0,1,0,0, 1,0,0,0, 1,2,-4,1])
        self.assertEqual(pose, [[0,0,1,1], [1,0,0,4], [0,1,0,2], [0,0,0,1]])
        self.assertEqual(exporter.read_points(self.ply), [[1, 4, 2, .75]])

    def test_timestamp_subframes_and_gaps(self):
        start, aspect, keys = exporter.read_track(self.path, 640, 480, 30)
        self.assertEqual(start, 12.125)
        self.assertEqual(aspect, 402/400)
        self.assertAlmostEqual(keys[1][0], 2.5)
        self.assertEqual(keys[-1][0], 31)
        self.assertEqual([key[-1] for key in keys], [0, 1, 0])
        self.assertEqual(keys[0][1], [[1,0,0,1.2], [0,0,-1,4], [0,1,0,2], [0,0,0,1]])
        self.assertEqual(keys[-1][2], 500 * 36 / 640)

    def test_delayed_tracking_is_aligned_with_video_instead_of_frame_one(self):
        take = self.bundle / "take"
        take.mkdir()
        frames = take / "frames_v2.csv"
        header = "camera,written_frame,seq,t_host,t_raw_pts,duration\n"
        frames.write_text(header + "back,0,0,12,0,0.033\n")
        start, _, keys = exporter.read_track(self.path, 640, 480, 24)
        self.assertEqual(start, 12)
        self.assertAlmostEqual(keys[0][0], 4)
        frames.write_text(header + "back,0,0,nan,0,0.033\n")
        with self.assertRaisesRegex(ValueError, "video start"):
            exporter.read_track(self.path, 640, 480, 24)

    def test_only_normal_tracking_is_animated(self):
        self.path.write_text(HEADER + sample(0, 1) + sample(1, 1.03, tracking=1) + sample(2, 1.06))
        _, _, keys = exporter.read_track(self.path, 640, 480, 24)
        self.assertEqual(len(keys), 2)
        self.assertEqual(keys[0][-1], 1)
        self.assertAlmostEqual(keys[1][0], 2.44)
        self.path.write_text(HEADER + sample(0, 1, tracking=0))
        with self.assertRaisesRegex(ValueError, "no normal tracking"):
            exporter.convert(self.bundle, self.script)

    def test_optics_preserve_horizontal_fov_and_principal_point(self):
        lens, sx, sy, ratio = exporter.optics(640, 480, 400, 402, 316, 243)
        self.assertEqual(lens, 22.5)
        self.assertAlmostEqual(sx, 4/640)
        self.assertAlmostEqual(sy, 3/640 * 400/402)
        self.assertEqual(ratio, 402/400)
        with self.assertRaises(ValueError):
            exporter.optics(640, 480, 0, 402, 316, 243)

    def test_script_is_self_contained_and_does_not_copy_strings(self):
        self.assertEqual(exporter.convert(self.bundle, self.script), (3, 1))
        code = self.script.read_text()
        compile(code, "import.py", "exec")
        self.assertNotIn("untrusted sentinel", code)
        self.assertNotIn(str(self.bundle), code)
        with self.assertRaises(FileExistsError):
            exporter.convert(self.path, self.script)
        self.assertEqual(self.script.read_text(), code)

    def test_invalid_input_cannot_generate_script(self):
        for rows in ("0,1,2\n", sample(0, 1, x="__import__('os')"), sample(0, "nan"),
                     sample(0, 1, x="1e400"), sample(0, 1) + sample(1, 1),
                     sample(0, 1).replace(",1,0,0,0,", ",-1,0,0,0,", 1)):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                self.path.write_text(HEADER + rows)
                exporter.convert(self.bundle, self.script)
            self.assertFalse(self.script.exists())

    def test_corrupt_cloud_can_be_omitted(self):
        self.ply.write_bytes(self.ply.read_bytes()[:-1])
        with self.assertRaisesRegex(ValueError, "data length"):
            exporter.convert(self.bundle, self.script)
        self.assertEqual(exporter.convert(self.path, self.script, include_points=False), (3, 0))

    def test_scan_dimensions_and_fps_must_be_valid(self):
        for fps in (0, float("nan"), 999):
            with self.assertRaises(ValueError):
                exporter.convert(self.bundle, self.script, fps=fps)
        (self.scan / "info.json").write_text('{"source":"ARCore","width":-10,"height":480}')
        with self.assertRaisesRegex(ValueError, "dimensions"):
            exporter.convert(self.bundle, self.script)

    def add_depth(self):
        room = self.scan / "room_depth.ply"
        room.write_bytes(
            b"ply\nformat binary_little_endian 1.0\ncomment ARCore, Y up, metres\nelement vertex 1\n"
            b"property float x\nproperty float y\nproperty float z\n"
            b"end_header\n" + struct.pack("<3f", .5, 1, -2)
        )
        return room

    def test_depth_points_use_world_coordinates_without_fake_confidence(self):
        room = self.add_depth()
        self.assertEqual(exporter.read_points(room, features=False), [[.5, 2, 1]])
        self.assertEqual(exporter.convert(self.bundle, self.script), (3, 2))

    @unittest.skipUnless(os.environ.get("WITNESS_BLENDER_TEST"), "opt in to local Blender")
    def test_blender_projection_motion_and_cloud(self):
        self.add_depth()
        exporter.convert(self.bundle, self.script)
        check = '''
import bpy
from bpy_extras.object_utils import world_to_camera_view
from mathutils import Vector
s = bpy.data.scenes["Witness"]
cam = s.camera
assert bpy.data.scenes.get("Scene") and s.frame_end == 31
assert (cam.location - Vector((1.2, 4, 2))).length < .0001
assert abs(cam.data.lens - 22.5) < .0001
uv = world_to_camera_view(s, cam, Vector((1.7, 6, 2.5)))
assert abs(uv.x * 640 - (316 + 400 * .25)) < .001, uv
assert abs((1-uv.y) * 480 - (243 - 402 * .25)) < .001, uv
cloud = s.objects["Witness Features"].data
assert tuple(cloud.vertices[0].co) == (1, 4, 2)
assert cloud.attributes["confidence"].data[0].value == .75
depth = s.objects["Witness Depth"].data
assert tuple(depth.vertices[0].co) == (.5, 2, 1)
assert "confidence" not in depth.attributes
for frame, fraction, xpos in ((1, .75, 2.2), (2, .5, 3.2), (20, 0., 3.2), (31, 0., 9.2)):
    s.frame_set(frame, subframe=fraction)
    assert abs(cam.location.x - xpos) < .0001, (frame, cam.location.x)
assert abs(cam.data.lens - 28.125) < .0001
'''
        subprocess.run(["blender", "--background", "--factory-startup", "--python-exit-code", "1",
                        "--python", str(self.script), "--python-expr", check], check=True, timeout=60)


if __name__ == "__main__":
    unittest.main()
