#!/usr/bin/env python3
"""Check a Witness Android directory or ZIP in place, without extracting media."""

import argparse
from contextlib import contextmanager
import hashlib
from itertools import zip_longest
import json
import math
from pathlib import Path
import stat
import sys
import zipfile
import zlib

MANIFEST = "manifest.sha256.json"
JSON_LIMIT = 16 * 1024 * 1024


def safe_name(name):
    if (not isinstance(name, str) or "\\" in name or ":" in name or not name.isprintable()
            or any(part in ("", ".", "..") for part in name.split("/"))):
        raise ValueError(f"unsafe path {name!r}")
    return name


@contextmanager
def entries(path):
    """Map validated relative names to binary stream openers. Never follow links."""
    if path.is_symlink():
        raise ValueError("symlink input")
    files = {}
    if path.is_dir():
        pending = [path]
        while pending:
            for item in pending.pop().iterdir():
                name = safe_name(item.relative_to(path).as_posix())
                if item.is_symlink() or not (item.is_dir() or item.is_file()):
                    raise ValueError(f"unsafe file {name!r}")
                if item.is_dir():
                    pending.append(item)
                else:
                    files[name] = lambda item=item: item.open("rb")
        yield files
        return

    with zipfile.ZipFile(path) as archive:
        names = set()
        for item in archive.infolist():
            name = safe_name(item.orig_filename[:-1] if item.is_dir() else item.orig_filename)
            if name in names:
                raise ValueError(f"duplicate ZIP path {name!r}")
            names.add(name)
            kind = stat.S_IFMT(item.external_attr >> 16)
            if kind not in (0, stat.S_IFDIR if item.is_dir() else stat.S_IFREG):
                raise ValueError(f"unsafe ZIP entry {name!r}")
            if not item.is_dir():
                files[name] = lambda item=item: archive.open(item)
        for name in names:
            if any(name[:i] in files for i, c in enumerate(name) if c == "/"):
                raise ValueError(f"unsafe ZIP file/directory conflict at {name!r}")
        # Android wraps one .witness directory. Also accept a ZIP of its contents.
        if MANIFEST not in files:
            roots = [n.split("/")[0] for n in files if n.count("/") == 1 and n.endswith("/" + MANIFEST)]
            if len(roots) != 1 or any(n != roots[0] and not n.startswith(roots[0] + "/") for n in names):
                raise ValueError("expected one bundle root containing " + MANIFEST)
            files = {n[len(roots[0]) + 1:]: opener for n, opener in files.items()}
        yield files


def metadata(files, name):
    if name not in files:
        raise ValueError(f"missing {name}")
    with files[name]() as stream:
        raw = stream.read(JSON_LIMIT + 1)
    if len(raw) > JSON_LIMIT:
        raise ValueError(f"{name} exceeds 16 MiB")
    value = json.loads(raw)
    if not isinstance(value, dict):
        raise ValueError(f"expected an object in {name}")
    return value


def check_manifest(files):
    manifest = metadata(files, MANIFEST)
    if manifest.get("schema") != 1 or not isinstance(manifest.get("files"), list):
        raise ValueError("expected schema 1 and a files array in " + MANIFEST)
    unchecked = set(files) - {MANIFEST}
    total = 0
    for entry in manifest["files"]:
        name = safe_name(entry.get("path") if isinstance(entry, dict) else None)
        if name not in files:
            raise ValueError(f"missing file {name!r}")
        if name not in unchecked:
            raise ValueError(f"duplicate or self-referencing manifest path {name!r}")
        unchecked.remove(name)
        digest, size = hashlib.sha256(), 0
        with files[name]() as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(block)
                size += len(block)
        if type(entry.get("bytes")) is not int or entry["bytes"] != size:
            raise ValueError(f"{name}: wrong byte count, found {size}")
        if digest.hexdigest() != entry.get("sha256"):
            raise ValueError(f"{name}: SHA-256 mismatch")
        total += size
    if unchecked:
        raise ValueError(f"extra file absent from manifest: {min(unchecked)!r}")
    if type(manifest.get("total_bytes")) is not int or total != manifest["total_bytes"]:
        raise ValueError(f"wrong manifest total_bytes, found {total}")
    return f"Verified {len(files) - 1} files, {total:,} bytes"


def rows(stream, name, prefix, width):
    header = stream.readline(4096)
    if not header.startswith(prefix) or not header.endswith(b"\n") or header.count(b",") != width - 1:
        raise ValueError(f"{name}: unexpected header")
    for i, line in enumerate(iter(lambda: stream.readline(16384), b""), 2):
        cells = line.rstrip(b"\r\n").split(b",")
        if not line.endswith(b"\n") or len(cells) != width:
            raise ValueError(f"{name}:{i}: malformed row")
        yield cells


def check_take(files):
    info = metadata(files, "take/info.json")
    cameras = info.get("cameras")
    if not isinstance(cameras, dict) or not cameras:
        raise ValueError("missing camera data in take/info.json")
    counts = dict.fromkeys(cameras, 0)
    first, last, pts = {}, {}, {}
    with files["take/frames.csv"]() as a, files["take/frames_v2.csv"]() as b:
        old = rows(a, "frames.csv", b"camera,frame,t,", 14)
        new = rows(b, "frames_v2.csv", b"camera,written_frame,seq,t_host,t_raw_pts,", 36)
        for index, (v1, v2) in enumerate(zip_longest(old, new), 2):
            if v1 is None or v2 is None:
                raise ValueError("frames.csv and frames_v2.csv row counts differ")
            role = v1[0].decode("ascii")
            if role not in cameras or v1[:2] != v2[:2] or int(v1[1]) != counts[role]:
                raise ValueError(f"frame row {index}: camera or frame number mismatch")
            t, host, raw = float(v1[2]), float(v2[3]), float(v2[4])
            if (not all(map(math.isfinite, (t, host, raw))) or host < 0 or t < 0 or abs(t - host) > 1e-6
                    or t <= last.get(role, -1) or raw <= pts.get(role, -math.inf)):
                raise ValueError(f"frame row {index}: invalid or inconsistent timestamps")
            first.setdefault(role, t)
            last[role], pts[role] = t, raw
            counts[role] += 1
    for role, count in counts.items():
        camera = cameras[role]
        if (not isinstance(camera, dict) or not count or camera.get("written_frames") != count
                or info.get(role + "_frames", count) != count):
            raise ValueError(f"{role}: {count} rows disagree with take/info.json frame count")
        for key, value in (("first_pts_host", first[role]), ("last_pts_host", last[role])):
            if not math.isclose(value, camera[key], abs_tol=1e-6, rel_tol=0):
                raise ValueError(f"{role}: {key} timestamp disagrees with take/info.json")
        if f"take/{role}.mp4" not in files:
            raise ValueError(f"missing movie for {role}")
        yield f"{role}: {count} frames, {camera.get('dropped_frames', 0)} reported drops"


def check_tracking(files, name, count, columns):
    """Merge sorted host timestamps without loading the video or geometry."""
    if not count and name not in files:
        return f"{name}: 0 samples"
    with files["take/frames_v2.csv"]() as video, files[name]() as data:
        samples = rows(video, "frames_v2.csv", b"camera,written_frame,seq,t_host,t_raw_pts,", 36)
        host = (float(r[3]) for r in samples)
        current = next(host, math.inf)
        total = matched = 0
        previous = -1
        for row in rows(data, name, b"frame,t,", columns):
            t = float(row[1])
            if not math.isfinite(t) or t <= previous:
                raise ValueError(f"{name}: invalid tracking timestamps")
            previous = t
            while current < t - 1e-6:
                current = next(host, math.inf)
            if abs(current - t) <= 1e-6:
                matched += 1
                current = next(host, math.inf)
            total += 1
        if count != total:
            raise ValueError(f"{name}: expected {count!r} rows, found {total}")
        return f"{name}: {matched}/{total} samples matched to video timestamps"


def display(value):
    return value if isinstance(value, str) and value.isprintable() else repr(value)


def check_bundle(path):
    with entries(Path(path)) as files:
        verified = check_manifest(files)
        info = metadata(files, "info.json")
        if info.get("format") != "witness" or info.get("version") != 2:
            raise ValueError("expected Witness format version 2")
        report = [f"Capture health: {display(info.get('health', 'unknown'))}"]
        report.extend(f"  {display(issue)}" for issue in info.get("health_issues", []))
        if info.get("main_video") and safe_name(info["main_video"]) not in files:
            raise ValueError("missing main_video")
        if info.get("mode") == "take" or any(name.startswith("take/") for name in files):
            report.extend(check_take(files))
        if "scan/info.json" in files:
            scan = metadata(files, "scan/info.json")
            report.append(f"Scan: {scan.get('frames')!r} poses, {scan.get('room_depth_frames', 0)!r} depth frames")
            if info.get("take_tracking") == "depth":
                report.append(check_tracking(files, "scan/path.csv", scan["frames"], 28))
                report.append(check_tracking(files, "scan/room_depth.csv", scan["room_depth_frames"], 7))
        if info.get("take_tracking") == "face_mesh":
            face = metadata(files, "face/info.json")
            report.append(check_tracking(files, "face/frames.csv", face["frames"], 20))
        if "audio/info.json" in files:
            sound = metadata(files, "audio/info.json")
            channels = len(sound.get("channels", []))
            report.append(f"Audio: {sound.get('sample_rate')!r} Hz, {sound.get('bit_depth')!r}-bit, "
                          f"{channels} channel{'s' if channels != 1 else ''}")
        plates = sum(p.startswith("plates/") and p.lower().endswith((".jpg", ".jpeg", ".png")) for p in files)
        if plates:
            report.append(f"Plates: {plates}")
        return report + [verified]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path, help=".witness directory or exported ZIP")
    try:
        print(*check_bundle(parser.parse_args().bundle), sep="\n")
    except (OSError, ValueError, TypeError, RuntimeError, KeyError, OverflowError, zipfile.BadZipFile, zlib.error) as error:
        print(f"Invalid bundle: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
