import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import install_windows as win


class InstallWindowsTest(unittest.TestCase):
    def test_lock_matches_installer_layout(self):
        lock = win.LOCK.read_text(encoding="utf-8")
        self.assertIn("models/asr-pho-tiny/model.bin", lock)
        self.assertIn("models/asr-tiny.en/model.bin", lock)
        self.assertIn("models/opus-ct2/en-vi/model.bin", lock)
        self.assertIn("models/piper/vi_VN-vais1000-medium.onnx", lock)

    def test_lock_has_25_unique_assets(self):
        import json
        data = json.loads(win.LOCK.read_text(encoding="utf-8"))
        self.assertEqual(len(data), 25)
        self.assertEqual(len(data), len(set(data)))
        for name, item in data.items():
            self.assertTrue(name.startswith("models/"), name)
            self.assertIn("/resolve/", item["url"], name)
            self.assertEqual(len(item["sha256"]), 64, name)

    def test_engine_env_points_at_layout(self):
        src = Path(win.__file__).read_text(encoding="utf-8")
        for flag in ("LV_ASR_MODEL", "LV_ASR_MODEL_VI", "LV_ASR_MODEL_EN",
                     "LV_OPUS_CT2_DIR", "LV_PIPER_EN", "LV_PIPER_VI"):
            self.assertIn(flag, src)


if __name__ == "__main__":
    unittest.main()
