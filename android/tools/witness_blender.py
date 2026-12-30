#!/usr/bin/env python3
"""Convert an extracted Witness Android ARCore scan to a standalone Blender script."""

import argparse
import json
import math
from pathlib import Path
from statistics import median
import struct
import sys


HEADER = (
    "frame,t,m00,m10,m20,m30,m01,m11,m21,m31,m02,m12,m22,m32,"
    "m03,m13,m23,m33,fx,fy,cx,cy,exposure,exposure_offset,tracking,light_lumen,light_kelvin,iso"
)


def dimensions(path):
    with path.open("rb") as file:
        raw = file.read(65537)
    if len(raw) > 65536:
        raise ValueError("scan/info.json is too large")
    info = json.loads(raw)
    if not isinstance(info, dict) or info.get("source") != "ARCore":
        raise ValueError("expected an Android ARCore scan/info.json")
    size = info.get("width"), info.get("height")
    if not all(type(n) is int and 4 <= n <= 65536 for n in size):
        raise ValueError("missing or invalid scan image dimensions")
    return size


def blender_pose(values):
    # ARCore stores a camera-to-world matrix by column. Change the world basis
    # only. Both cameras already look down local -Z with +Y up.
    x, y, z, w = (values[i::4] for i in range(4))
    if w != [0, 0, 0, 1]:
        raise ValueError("invalid affine transform")
    cross = [x[1]*y[2] - x[2]*y[1], x[2]*y[0] - x[0]*y[2], x[0]*y[1] - x[1]*y[0]]
    if (any(abs(sum(v*v for v in row[:3]) - 1) > 1e-3 for row in (x, y, z))
            or any(abs(a-b) > 1e-3 for a, b in zip(cross, z))):
        raise ValueError("expected a right-handed rigid pose")
    return [x, [-v for v in z], y, w]


def optics(width, height, fx, fy, cx, cy):
    """36 mm horizontal sensor fit, principal point measured from the top left."""
    if not (fx > 0 and fy > 0 and 0 <= cx <= width and 0 <= cy <= height):
        raise ValueError("invalid camera intrinsics")
    aspect = fy / fx
    lens = fx * 36 / width
    if lens < 1 or not 1 / 200 <= aspect <= 200:
        raise ValueError("intrinsics outside Blender camera range")
    return lens, (width / 2 - cx) / width, (cy - height / 2) / (width * aspect), aspect


def video_origin(path):
    """Use MP4 time zero even if AR tracking began after the shutter."""
    frames = path.parent.parent / "take" / "frames_v2.csv"
    if path.parent.name != "scan" or not frames.exists():
        return None
    with frames.open("r", encoding="ascii") as file:
        if not file.readline(2048).startswith("camera,written_frame,seq,t_host,t_raw_pts,"):
            raise ValueError("expected Witness video timestamps")
        first = file.readline(2048).split(",")
        if len(first) < 5 or first[:2] != ["back", "0"]:
            raise ValueError("expected first rear camera frame")
        host, pts = map(float, first[3:5])
        if not (0 <= pts <= host <= 1e12):
            raise ValueError("invalid video start time")
        return host - pts


def read_track(path, width, height, fps):
    if not 1 <= fps <= 240:
        raise ValueError("fps must be between 1 and 240")
    keys, aspects = [], []
    previous_index = previous_time = -1
    start = video_origin(path)
    lost = False
    with path.open("r", encoding="ascii") as file:
        if file.readline(1024).rstrip("\n") != HEADER:
            raise ValueError("expected Witness scan/path.csv header")
        for number in range(2, 250003):
            line = file.readline(2048)
            if not line:
                break
            if len(line) >= 2048 or number > 250001:
                raise ValueError("path exceeds 250,000 rows or 2,047 characters per row")
            try:
                values = [float(field) for field in line.split(",")]
                if len(values) != 28 or not all(abs(v) < 1e12 for v in values):
                    raise ValueError("expected 28 finite numeric fields in range")
                index, t = values[:2]
                if not index.is_integer() or index <= previous_index or t < 0 or t <= previous_time:
                    raise ValueError("frame indices and timestamps must increase")
                previous_index, previous_time = index, t
                if values[24] != 2:
                    lost = True
                    continue
                pose = blender_pose(values[2:18])
                lens, sx, sy, aspect = optics(width, height, *values[18:22])
                if start is None:
                    start = t
                frame = 1 + (t - start) * fps
                if abs(frame) > 1048574:
                    raise ValueError("track exceeds Blender's frame range")
                if keys and (lost or t - last_tracked > .125):
                    keys[-1][-1] = 1  # Hold through gaps instead of inventing a move.
                keys.append([frame, pose, lens, sx, sy, 0])
                aspects.append(aspect)
                lost, last_tracked = False, t
            except ValueError as exc:
                raise ValueError(f"path.csv line {number}: {exc}") from exc
    if not keys:
        raise ValueError("no normal tracking samples in scan/path.csv")
    # Render pixel aspect is not animatable. Preserve the per-frame principal
    # point using one representative aspect even if fx/fy changes slightly.
    ratio = median(aspects)
    for key, aspect in zip(keys, aspects):
        key[4] *= aspect / ratio
    return start, ratio, keys


def read_points(path, features=True):
    """Only the two binary point layouts written by ScanWriter."""
    vertex = struct.Struct("<4f" if features else "<3f")
    fields = b"x y z confidence" if features else b"x y z"
    properties = [b"property float " + field for field in fields.split()]
    with path.open("rb") as file:
        header = []
        for _ in range(32):
            line = file.readline(256).strip()
            if line == b"end_header":
                break
            if not line.startswith(b"comment "):
                header.append(line)
        else:
            raise ValueError("missing PLY end_header")
        if (len(header) != 3 + len(properties) or header[:2] != [b"ply", b"format binary_little_endian 1.0"]
                or not header[2].startswith(b"element vertex ")
                or header[3:] != properties):
            raise ValueError(f"unexpected Android PLY layout in {path.name}")
        count = int(header[2][len(b"element vertex "):])
        if not 0 <= count <= (100000 if features else 120000):
            raise ValueError("invalid PLY point count")
        data = file.read(count * vertex.size + 1)
        if len(data) != count * vertex.size:
            raise ValueError("PLY data length does not match vertex count")
    points = []
    for x, y, z, *confidence in vertex.iter_unpack(data):
        if not all(abs(v) < 1e12 for v in (x, y, z)) or (features and not 0 <= confidence[0] <= 1):
            raise ValueError("invalid PLY coordinates or confidence")
        points.append([x, -z, y, *confidence])
    return points


def convert(source, output, fps=30.0, include_points=True):
    path = source if source.is_file() else source / "scan" / "path.csv"
    width, height = dimensions(path.with_name("info.json"))
    start, ratio, keys = read_track(path, width, height, fps)
    ply = path.with_name("point_cloud.ply")
    points = read_points(ply) if include_points and ply.exists() else []
    room = path.with_name("room_depth.ply")
    depth = read_points(room, features=False) if include_points and room.exists() else []
    # Embed numeric arrays as JSON. No file names, comments or raw fields from
    # the bundle become Python source, even if the input is from another user.
    with output.open("x", encoding="ascii", newline="\n") as file:
        file.write('"""Witness Android scan. Run in Blender with the Scripting workspace."""\n')
        file.write("import json\nimport math\nimport bpy\nfrom mathutils import Matrix\n\n")
        config = [width, height, fps, start, ratio]
        file.write("WIDTH, HEIGHT, FPS, START, ASPECT = " + json.dumps(config, allow_nan=False) + "\n")
        for name, rows in (("KEYS", keys), ("POINTS", points), ("DEPTH", depth)):
            file.write(name + " = json.loads('''[\n")
            for index, row in enumerate(rows):
                if index:
                    file.write(",\n")
                file.write(json.dumps(row, allow_nan=False, separators=(",", ":")))
            file.write("\n]''')\n")
        file.write(BLENDER)
    return len(keys), len(points) + len(depth)


BLENDER = '''

def animate(owner, channels):
    action = bpy.data.actions.new(owner.name + " Track")
    owner.animation_data_create().action = action
    for path, index, values in channels:
        if hasattr(action, "fcurve_ensure_for_datablock"):
            curve = action.fcurve_ensure_for_datablock(owner, path, index=index)
        else:
            curve = action.fcurves.new(path, index=index)
        points = curve.keyframe_points
        points.add(len(KEYS))
        coords = [v for key, value in zip(KEYS, values) for v in (key[0], value)]
        points.foreach_set("co", coords)
        for point, key in zip(points, KEYS):
            point.interpolation = "CONSTANT" if key[5] else "LINEAR"
        curve.update()


scene = bpy.data.scenes.new("Witness")
scene.unit_settings.system = "METRIC"
scene.render.resolution_x = WIDTH
scene.render.resolution_y = HEIGHT
scene.render.resolution_percentage = 100
scene.render.fps = math.ceil(FPS)
scene.render.fps_base = scene.render.fps / FPS
scene.render.pixel_aspect_x = max(1.0, ASPECT)
scene.render.pixel_aspect_y = max(1.0, 1.0 / ASPECT)
scene.frame_start = 1
scene.frame_end = max(1, math.ceil(KEYS[-1][0] - 1e-5))

data = bpy.data.cameras.new("Witness Lens")
data.sensor_fit = "HORIZONTAL"
data.sensor_width = 36.0
data.clip_start = .01
camera = bpy.data.objects.new("Witness Camera", data)
camera.rotation_mode = "QUATERNION"
camera["witness_start_host_s"] = START
scene.collection.objects.link(camera)
scene.camera = camera

locations, rotations = [], []
for key in KEYS:
    location, rotation, _ = Matrix(key[1]).decompose()
    if rotations and rotation.dot(rotations[-1]) < 0:
        rotation.negate()
    locations.append(location)
    rotations.append(rotation)
animate(camera, [("location", i, [p[i] for p in locations]) for i in range(3)] +
               [("rotation_quaternion", i, [q[i] for q in rotations]) for i in range(4)])
animate(data, [(name, 0, [key[i] for key in KEYS])
               for i, name in enumerate(("lens", "shift_x", "shift_y"), 2)])

for name, cloud in (("Witness Features", POINTS), ("Witness Depth", DEPTH)):
    if not cloud:
        continue
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata([p[:3] for p in cloud], [], [])
    if cloud is POINTS:
        confidence = mesh.attributes.new("confidence", "FLOAT", "POINT")
        confidence.data.foreach_set("value", [p[3] for p in cloud])
    mesh.update()
    obj = bpy.data.objects.new(name, mesh)
    obj.hide_render = True
    scene.collection.objects.link(obj)

if bpy.context.window:
    bpy.context.window.scene = scene
scene.frame_set(1)
print("Witness:", len(KEYS), "poses,", len(POINTS), "feature points,", len(DEPTH), "depth points")
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="extracted .witness directory or its scan/path.csv")
    parser.add_argument("-o", "--output", type=Path, required=True, help="new .py file")
    parser.add_argument("--fps", type=float, default=30, help="Blender timeline FPS (default 30)")
    parser.add_argument("--no-points", action="store_true", help="omit feature and depth point clouds")
    args = parser.parse_args()
    try:
        poses, points = convert(args.source, args.output, args.fps, not args.no_points)
    except (OSError, ValueError, RecursionError) as exc:
        print(f"Witness: {exc}", file=sys.stderr)
        return 1
    print(f"Wrote {args.output} with {poses} tracked poses and {points} points")
    return 0


if __name__ == "__main__":
    sys.exit(main())
