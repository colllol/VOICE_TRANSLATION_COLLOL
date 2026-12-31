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

    def test_lock_has_30_unique_assets(self):
        import json
        data = json.loads(win.LOCK.read_text(encoding="utf-8"))
        core = {k: v for k, v in data.items() if v.get("group", "core") == "core"}
        self.assertEqual(len(core), 30)
        self.assertEqual(len(data), len(set(data)))
        for name, item in data.items():
            self.assertTrue(name.startswith("models/"), name)
            if not name.startswith("models/vad/"):
                self.assertIn("/resolve/", item["url"], name)
            self.assertEqual(len(item["sha256"]), 64, name)
        # VAD ONNX gọi trực tiếp qua onnxruntime: pin theo tag v6.3, không kéo torch.
        self.assertEqual(
            data["models/vad/silero_vad.onnx"]["url"],
            "https://raw.githubusercontent.com/snakers4/silero-vad/v6.3/src/silero_vad/data/silero_vad.onnx",
        )

    def test_engine_env_points_at_layout(self):
        src = Path(win.__file__).read_text(encoding="utf-8")
        for flag in ("LV_ASR_MODEL", "LV_ASR_MODEL_VI", "LV_ASR_MODEL_EN",
                     "LV_OPUS_CT2_DIR", "LV_PIPER_EN", "LV_PIPER_VI", "LV_VAD_ONNX"):
            self.assertIn(flag, src)

    def test_vad_onnx_asset_pinned(self):
        """VAD Silero chạy ONNX trực tiếp: installer tải asset từ lock, không kéo torch."""
        src = Path(win.__file__).read_text(encoding="utf-8")
        self.assertEqual(win.VAD_ONNX.name, "silero_vad.onnx")
        self.assertNotIn('"silero-vad>=5"', src)
        self.assertIn("onnxruntime", src)


if __name__ == "__main__":
    unittest.main()
