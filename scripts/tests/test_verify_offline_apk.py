import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import warnings
import zipfile

SCRIPT = Path(__file__).resolve().parents[1] / "verify_offline_apk.py"
spec = importlib.util.spec_from_file_location("verify_offline_apk", SCRIPT)
assert spec is not None and spec.loader is not None, SCRIPT
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)


class VerifyApkTest(unittest.TestCase):
    def make_apk(self, folder, *, corrupt=False, extra=False, duplicate=False, omit_pho=False):
        path = Path(folder) / "fixture.apk"
        assets = {"asr/ggml-PhoWhisper-base-q5_1.bin": b"pho fixture",
                  "asr/ggml-base-q5_1.bin": b"whisper fixture"}
        lock = {name: {"sha256": hashlib.sha256(data).hexdigest()} for name, data in assets.items()}
        assets["terms/offline-models.json"] = json.dumps(lock).encode()
        manifest = "".join(f"{hashlib.sha256(data).hexdigest()}\t{len(data)}\t{name}\n"
                           for name, data in sorted(assets.items()))
        provenance = {"source_commit": "test-fixture", "source_sha256": "a" * 64,
                      "dirty": True, "schema": 1}
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("assets/build-provenance.json", json.dumps(provenance))
            archive.writestr("assets/offline/manifest.tsv", manifest)
            for name, data in assets.items():
                if omit_pho and "PhoWhisper" in name:
                    continue
                archive.writestr("assets/offline/" + name, b"bad fixture" if corrupt and "PhoWhisper" in name else data)
            if extra:
                archive.writestr("assets/offline/stray.txt", b"stray fixture")
            if duplicate:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    archive.writestr("assets/offline/manifest.tsv", manifest)
        return path, provenance

    def test_valid_archive_reports_hash_and_source(self):
        with tempfile.TemporaryDirectory() as folder:
            apk, source = self.make_apk(folder)
            result = verify.verify_apk(apk, expected_source=source)
            self.assertEqual(3, result["offline_files"])
            self.assertEqual(source, result["provenance"])
            self.assertEqual(hashlib.sha256(apk.read_bytes()).hexdigest(), result["sha256"])

    def test_corruption_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            apk, _ = self.make_apk(folder, corrupt=True)
            with self.assertRaisesRegex(ValueError, "SHA-256|size"):
                verify.verify_apk(apk)

    def test_unexpected_file_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            apk, _ = self.make_apk(folder, extra=True)
            with self.assertRaisesRegex(ValueError, "file set"):
                verify.verify_apk(apk)

    def test_duplicate_zip_entry_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            apk, _ = self.make_apk(folder, duplicate=True)
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                verify.verify_apk(apk)

    def test_missing_phowhisper_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            apk, _ = self.make_apk(folder, omit_pho=True)
            with self.assertRaisesRegex(ValueError, "file set"):
                verify.verify_apk(apk)

    def test_source_mismatch_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            apk, source = self.make_apk(folder)
            source["source_sha256"] = "b" * 64
            with self.assertRaisesRegex(ValueError, "source"):
                verify.verify_apk(apk, expected_source=source)


if __name__ == "__main__":
    unittest.main()
