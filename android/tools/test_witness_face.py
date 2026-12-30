import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest

import witness_face


class FaceTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.bundle = Path(tmp.name) / "test.witness"
        self.folder = self.bundle / "face"
        self.folder.mkdir(parents=True)
        take = self.bundle / "take"
        take.mkdir()
        (take / "frames_v2.csv").write_text("camera,written_frame,seq,t_host\n"
            + "".join(f"face,{i},{i},{10+i/10}\n" for i in range(6)))
        (self.folder / "info.json").write_text(json.dumps(dict(source="ARCore Augmented Faces",
            vertex_count=3, triangle_count=1, frames=3)))
        (self.folder / "frames.csv").write_text("frame,t,offset,bytes,m00\n" +
            "".join(f"{j},{10+j/10},{i*36},36" + ",0"*16 + "\n" for i, j in enumerate((1, 2, 4))))
        (self.folder / "uv.bin").write_bytes(struct.pack("<6f", 0, 0, 1, 0, 0, 1))
        (self.folder / "triangles.bin").write_bytes(struct.pack("<3H", 0, 1, 2))
        self.geo = self.folder / "vertices.bin"
        self.geo.write_bytes(b"".join(struct.pack("<9f", x, 2, -3, 0, 1, -1, 0, 0, -1)
                                      for x in (1, 2, 4)))
        self.script = self.bundle.parent / "import.py"

    def test_cache(self):
        self.assertEqual(witness_face.convert(self.bundle, self.script, 10), 3)
        data = self.script.with_suffix(".pc2").read_bytes()
        self.assertEqual(len(data), 32 + 108)
        self.assertEqual(struct.unpack_from("<3f", data, 32), (1, 3, 2))
        compile(self.script.read_text(), "import.py", "exec")
        with self.assertRaises(FileExistsError):
            witness_face.convert(self.bundle, self.script)

    def test_reject_incomplete_or_invalid_inputs(self):
        geo = self.geo.read_bytes()
        for malformed in (geo[:-1], geo+b"!", struct.pack("<f", float("nan"))+geo[4:]):
            self.geo.write_bytes(malformed)
            with self.assertRaises(ValueError):
                witness_face.convert(self.bundle, self.script)
        self.geo.write_bytes(geo)
        (self.folder / "triangles.bin").write_bytes(struct.pack("<3H", 1, 2, 3))
        with self.assertRaises(ValueError):
            witness_face.convert(self.bundle, self.script)
        self.assertFalse(self.script.exists())
        self.assertFalse(self.script.with_suffix(".pc2").exists())

    @unittest.skipUnless(os.environ.get("WITNESS_BLENDER_TEST"), "opt in to local Blender")
    def test_blender(self):
        witness_face.convert(self.bundle, self.script, 10)
        check = """
import bpy
s = bpy.data.scenes["Witness Face"]
o = s.objects["Witness Face"]
assert s.frame_end == 6
assert tuple(o.data.uv_layers.active.data[1].uv)==(1,0)
for i in range(1,7):
    s.frame_set(i)
    assert o.hide_render == (i in (1,4,6)), (i,o.hide_render)
    if not o.hide_render:
        ev = o.evaluated_get(bpy.context.evaluated_depsgraph_get())
        xyz = ev.data.vertices[0].co
        assert (xyz-__import__('mathutils').Vector((i-1,3,2))).length < .001, (i, xyz)
"""
        subprocess.run(["blender", "--background", "--factory-startup", "--python-exit-code", "1",
                        "--python", str(self.script), "--python-expr", check], check=True, timeout=60)


if __name__ == "__main__":
    unittest.main()
