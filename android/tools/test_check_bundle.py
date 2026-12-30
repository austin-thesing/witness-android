import hashlib
import json
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest
import warnings
import zipfile

import check_bundle as checker


def json_bytes(value):
    return json.dumps(value).encode()


def manifest(files):
    items = [{"path": name, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
             for name, data in files.items()]
    return {"schema": 1, "total_bytes": sum(item["bytes"] for item in items), "files": items}


class BundleTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "sample.zip"
        self.directory = self.path.with_suffix(".witness")
        self.files = {"info.json": json_bytes({"format": "witness", "version": 2, "mode": "take",
                                               "health": "WARN", "health_issues": ["clock estimated"]})}
        cameras = {}
        legacy = "camera,frame,t," + "," * 10 + "\n"
        detail = "camera,written_frame,seq,t_host,t_raw_pts," + "," * 30 + "\n"
        for i in range(2):
            for role in ("back", "face"):
                self.files[f"take/{role}.mp4"] = b"movie"
                cameras[role] = {"written_frames": 2, "first_pts_host": 10, "last_pts_host": 11}
                legacy += f"{role},{i},{10 + i}," + "," * 10 + "\n"
                detail += f"{role},{i},{i},{10 + i},{i}," + "," * 30 + "\n"
        self.files.update({"take/info.json": json_bytes({"cameras": cameras}),
                           "take/frames.csv": legacy.encode(), "take/frames_v2.csv": detail.encode()})

    def save(self, records=None, prefix="sample.witness/"):
        data = dict(self.files, **{checker.MANIFEST: json_bytes(records or manifest(self.files))})
        with zipfile.ZipFile(self.path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, payload in data.items():
                archive.writestr(prefix + name, payload)
        return self.path

    def test_wrapper_and_flat_zip_read_only(self):
        for prefix in ("sample.witness/", ""):
            original = self.save(prefix=prefix).read_bytes()
            report = "\n".join(checker.check_bundle(self.path))
            for label in ("clock estimated", "back: 2 frames", "face: 2 frames", "Verified 6 files"):
                self.assertIn(label, report)
            self.assertEqual(self.path.read_bytes(), original)
            self.assertEqual(list(self.path.parent.iterdir()), [self.path])

    def test_directory_and_symlink(self):
        for name, data in {**self.files, checker.MANIFEST: json_bytes(manifest(self.files))}.items():
            dest = self.directory / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(data)
        self.assertIn("Verified", checker.check_bundle(self.directory)[-1])
        (self.directory / "link").symlink_to(self.directory / "info.json")
        with self.assertRaisesRegex(ValueError, "unsafe"):
            checker.check_bundle(self.directory)

    def test_manifest_and_file_integrity(self):
        for issue in ("SHA-256", "byte count", "total_bytes", "missing", "extra", "duplicate", "unsafe"):
            with self.subTest(issue=issue):
                records = manifest(self.files)
                first = records["files"][0]
                if issue == "SHA-256":
                    first["sha256"] = "0" * 64
                elif issue == "byte count":
                    first["bytes"] += 1
                elif issue == "total_bytes":
                    records["total_bytes"] += 1
                elif issue == "extra":
                    records["files"].pop()
                elif issue == "duplicate":
                    records["files"].append(first)
                else:
                    first["path"] = "../unsafe" if issue == "unsafe" else "absent"
                with self.assertRaisesRegex(ValueError, issue):
                    checker.check_bundle(self.save(records))

    def test_zip_paths_and_links(self):
        link = zipfile.ZipInfo("sample.witness/link")
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        for name in (link, "../outside", "/absolute", "C:/windows", "sample.witness/a\\b",
                     "sample.witness/./a", "sample.witness//file", "sample.witness/info.json"):
            with self.subTest(name=name), warnings.catch_warnings():
                warnings.simplefilter("ignore", UserWarning)
                with zipfile.ZipFile(self.save(), "a") as z:
                    z.writestr(name, b"test")
                with self.assertRaisesRegex(ValueError, "unsafe|duplicate"):
                    checker.check_bundle(self.path)

    def test_frame_checks_even_with_valid_hashes(self):
        name = "take/frames_v2.csv"
        original = self.files[name]
        for error, data in (
            ("counts", original.rsplit(b"\n", 2)[0] + b"\n"),
            ("timestamps", original.replace(b",11,1,", b",nan,1,")),
            ("timestamps", original.replace(b",11,1,", b",11,0,")),
            ("timestamps", original.replace(b",11,1,", b",12,1,")),
            ("frame number", original.replace(b"back,1,", b"back,2,")),
        ):
            self.files[name] = data
            with self.subTest(error=error), self.assertRaisesRegex(ValueError, error):
                checker.check_bundle(self.save())

    def test_take_info_agreement(self):
        for key, error in (("written_frames", "frame count"), ("first_pts_host", "timestamp"),
                           ("last_pts_host", "timestamp")):
            info = json.loads(self.files["take/info.json"])
            info["cameras"]["face"][key] = 16
            self.files["take/info.json"] = json_bytes(info)
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, error):
                checker.check_bundle(self.save())
            info["cameras"]["face"] = info["cameras"]["back"]
            self.files["take/info.json"] = json_bytes(info)

    def test_tracked_takes_check_host_times_and_counts(self):
        for mode, name, columns in [("face_mesh", "face/frames.csv", 20), ("depth", "scan/path.csv", 28)]:
            info = json.loads(self.files["info.json"])
            self.files["info.json"] = json_bytes(dict(info, take_tracking=mode))
            self.files[name.split("/")[0] + "/info.json"] = json_bytes({"frames": 2, "room_depth_frames": 0})
            tail = b"," * (columns - 2) + b"\n"
            self.files[name] = b"frame,t" + tail + b"0,10" + tail + b"1,10.5" + tail
            self.assertIn(name + ": 1/2 samples matched", "\n".join(checker.check_bundle(self.save())))
            self.files[name] = b"frame,t" + tail
            with self.assertRaisesRegex(ValueError, "expected 2 rows"):
                checker.check_bundle(self.save())

    def test_non_video_details(self):
        self.files = {
            "info.json": json_bytes({"format": "witness", "version": 2, "health": "CLEAN"}),
            "audio/info.json": json_bytes({"sample_rate": 48000, "bit_depth": 16, "channels": [{}]}),
            "scan/info.json": json_bytes({"frames": 65, "room_depth_frames": 10}),
            "plates/clean_plate_01.jpg": b"photo",
        }
        report = "\n".join(checker.check_bundle(self.save()))
        for label in ("48000 Hz", "65 poses", "10 depth frames", "Plates: 1"):
            self.assertIn(label, report)

    def test_cli_reports_invalid_zip_without_traceback(self):
        self.path.write_bytes(b"truncated")
        result = subprocess.run([sys.executable, checker.__file__, self.path], capture_output=True)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"Invalid bundle", result.stderr)
        self.assertNotIn(b"Traceback", result.stderr)


if __name__ == "__main__":
    unittest.main()
