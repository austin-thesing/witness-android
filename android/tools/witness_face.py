#!/usr/bin/env python3
"""Convert a Witness front Face take to a Blender import script and PC2 mesh cache."""

import argparse
import json
from pathlib import Path
import shutil
import struct
import sys
import tempfile


def exact(path, size):
    with path.open("rb") as f:
        data = f.read(size + 1)
    if len(data) != size:
        raise ValueError(f"unexpected size for {path.name}")
    return data


def timeline(path, fps):
    with path.open(encoding="ascii") as f:
        if f.readline(4096).strip().split(",")[:4] != ["camera", "written_frame", "seq", "t_host"]:
            raise ValueError("expected take/frames_v2.csv")
        start = None
        last = -1
        for i, line in enumerate(iter(lambda: f.readline(4096), "")):
            fields = line.split(",")
            if len(line) >= 4096 or i >= 250000 or len(fields) < 4 or int(fields[1]) != i:
                raise ValueError("invalid video frame table or more than 250,000 frames")
            t = float(fields[3])
            if not (0 <= t < 1e12 and t > last):
                raise ValueError("invalid video timestamp")
            if start is None:
                start = t
            last = t
    if start is None or (last - start) * fps > 1048573:
        raise ValueError("missing or excessively long video")
    return start, 1 + round((last - start) * fps)


def read_mesh(folder, cache, start, fps):
    with (folder / "info.json").open("rb") as f:
        raw = f.read(65537)
    if len(raw) > 65536:
        raise ValueError("face/info.json is too large")
    info = json.loads(raw)
    if not isinstance(info, dict) or info.get("source") != "ARCore Augmented Faces":
        raise ValueError("expected an ARCore face recording")
    n, tris, frames = (info.get(k) for k in ("vertex_count", "triangle_count", "frames"))
    if (not all(type(v) is int for v in (n, tris, frames)) or not 3 <= n <= 4096
            or not 1 <= tris <= 8192 or not 1 <= frames <= 250000 or frames*n*12 > 2**31-32):
        raise ValueError("no face frames or unsupported mesh size")
    uv = list(struct.iter_unpack("<2f", exact(folder / "uv.bin", n * 8)))
    triangles = list(struct.iter_unpack("<3H", exact(folder / "triangles.bin", tris * 6)))
    if any(max(t) >= n or len(set(t)) != 3 for t in triangles) or any(
            not abs(v) < 10 for pair in uv for v in pair):
        raise ValueError("invalid topology or UVs")
    cache.write(struct.pack("<12siiffi", b"POINTCACHE2", 1, n, 0., 1., frames))
    keys, gaps = [], []
    prev_frame, prev_t = -1, -1
    with (folder / "vertices.bin").open("rb") as geo, (folder / "frames.csv").open(encoding="ascii") as f:
        if f.readline(2048).split(",")[:4] != ["frame", "t", "offset", "bytes"]:
            raise ValueError("invalid face frame header")
        for i in range(frames):
            row = f.readline(2048).strip().split(",")
            if len(row) != 20 or not all(abs(float(v)) < 1e12 for v in row[4:]):
                raise ValueError("invalid frame row")
            frame, t = int(row[0]), float(row[1])
            if (not prev_frame < frame < 2**31 or not prev_t < t < 1e12 or t < 0
                    or int(row[2]) != i*n*12 or int(row[3]) != n*12):
                raise ValueError("invalid frame time, index or offset")
            # The face center pose has already been applied by the phone.
            coords = geo.read(n*12)
            if len(coords) != n*12:
                raise ValueError("truncated vertices")
            points = [(x, -z, y) for x, y, z in struct.iter_unpack("<3f", coords)]
            if not all(abs(v) < 1000 for p in points for v in p):
                raise ValueError("invalid coordinates")
            if not keys:
                basis = points
            cache.write(struct.pack(f"<{3*n}f", *(v for p in points for v in p)))
            key = 1 + (t - start) * fps
            if not -1048574 <= key <= 1048574:
                raise ValueError("face timestamp exceeds Blender range")
            if keys and (frame > prev_frame + 1 or t - prev_t > .125):
                gaps.append(len(keys) - 1)
            keys.append(key)
            prev_frame, prev_t = frame, t
        if f.read(1) or geo.read(1):
            raise ValueError("unexpected trailing mesh data")
    return basis, triangles, uv, keys, gaps


def convert(source, output, fps=30.):
    if not 1 <= fps <= 240 or output.suffix != ".py":
        raise ValueError("choose a .py output and 1–240 fps")
    path = output.with_suffix(".pc2")
    if output.exists() or path.exists():
        raise FileExistsError("output script or PC2 already exists")
    start, end = timeline(source / "take/frames_v2.csv", fps)
    with tempfile.TemporaryFile() as tmp:
        mesh = read_mesh(source / "face", tmp, start, fps)
        if mesh[3][-1] < .5 or mesh[3][0] > end + .5:
            raise ValueError("face and video times do not overlap")
        tmp.seek(0)
        with path.open("xb") as cache:
            shutil.copyfileobj(tmp, cache)
        with output.open("x", encoding="ascii") as script:
            script.write("import bpy, math, json\nfrom pathlib import Path\n")
            script.write("CACHE = " + ascii(str(path.resolve())) + "\n")
            script.write("FPS, START, END = " + repr((float(fps), start, end)) + "\n")
            script.write("BASIS, TRIS, UV, TIMES, GAPS = json.loads('''")
            json.dump(mesh, script, separators=(",", ":"), allow_nan=False)
            script.write("''')\n" + BLENDER)
    return len(mesh[3])


BLENDER = """
scene = bpy.data.scenes.new("Witness Face")
scene.unit_settings.system = "METRIC"
scene.render.fps = math.ceil(FPS)
scene.render.fps_base = scene.render.fps / FPS
scene.frame_end = END
mesh = bpy.data.meshes.new("Witness Face")
mesh.from_pydata(BASIS, [], TRIS)
layer = mesh.uv_layers.new()
for loop in mesh.loops:
    layer.data[loop.index].uv = UV[loop.vertex_index]
mesh.update()
obj = bpy.data.objects.new("Witness Face", mesh)
obj["witness_start_host_s"] = START
scene.collection.objects.link(obj)
mod = obj.modifiers.new("Face capture", "MESH_CACHE")
mod.cache_format = "PC2"
local = Path(globals().get("__file__") or CACHE).with_suffix(".pc2")
mod.filepath = str(local if local.is_file() else CACHE)
mod.play_mode = "CUSTOM"
mod.time_mode = "FRAME"
mod.interpolation = "LINEAR"
action = bpy.data.actions.new("Witness Face")
obj.animation_data_create().action = action

def animate(path, pairs, hold):
    curve = action.fcurve_ensure_for_datablock(obj, path, index=0)
    keys = curve.keyframe_points
    keys.add(len(pairs))
    keys.foreach_set("co", [v for pair in pairs for v in pair])
    for i, p in enumerate(keys):
        p.interpolation = "CONSTANT" if hold is None or i in hold else "LINEAR"
    curve.update()

animate(mod.path_from_id("eval_frame"), list(zip(TIMES, range(len(TIMES)))), set(GAPS))
# Half-frame margins keep a slightly late camera sample visible on its
# nearest timeline frame, while the actual geometry retains subframe timing.
visibility = [(TIMES[0] - 1, 1), (TIMES[0] - .5, 0)]
for i in GAPS:
    if TIMES[i] + 1 < TIMES[i+1] - .001:
        visibility.extend([(TIMES[i] + .5, 1), (TIMES[i+1] - .5, 0)])
visibility.append((TIMES[-1] + .5, 1))
for prop in ("hide_viewport", "hide_render"):
    animate(prop, visibility, None)
if bpy.context.window:
    bpy.context.window.scene = scene
scene.frame_set(1)
"""


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("source", type=Path)
    p.add_argument("-o", "--output", required=True, type=Path)
    p.add_argument("--fps", type=float, default=30.)
    a = p.parse_args()
    try:
        print("Face samples:", convert(a.source, a.output, a.fps))
    except (OSError, ValueError, RecursionError) as exc:
        print(f"Witness: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
