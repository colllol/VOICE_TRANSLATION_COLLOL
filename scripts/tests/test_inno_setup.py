import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import build_setup_inno as bsi


class InnoSetupBuildTest(unittest.TestCase):
    def setUp(self):
        self.lock = json.loads(bsi.LOCK.read_text(encoding="utf-8"))
        self.iss = (bsi.PACKAGING / "LiveVoiceSetup.iss").read_text(encoding="utf-8")

    def test_inno_script_downloads_and_verifies_models(self):
        self.assertIn("CreateDownloadPage", self.iss)
        self.assertIn("for Attempt := 1 to 5", self.iss)
        self.assertIn("GetSHA256OfFile", self.iss)
        self.assertIn("StringChangeEx(Result, '/', '_', False)", self.iss)
        self.assertIn("(Models[I].Size = 0) or (Sz = Models[I].Size)", self.iss)
        self.assertIn("abortedbyuser", self.iss.lower())
        self.assertIn("CreateDownloadPage(SetupMessage(msgWizardPreparing), SetupMessage(msgPreparingDesc), @OnDownloadProgress)", self.iss)
        self.assertIn("DownloadPage.ProgressBar.Position := Integer(Round(Done * 1000.0 / TotalBytes))", self.iss)
        self.assertIn("DownloadPage.Msg1Label.Caption := Format('Đang tải model %d/%d", self.iss)
        self.assertIn("if not WasSkipped then", self.iss)
        self.assertIn('Source: "..\\..\\build-setup\\app\\*"', self.iss)

    def test_includes_cover_all_30_assets(self):
        code, files = bsi.gen_includes(None)
        core = {k: v for k, v in self.lock.items() if v.get("group", "core") == "core"}
        self.assertEqual(len(core), 30)
        self.assertEqual(len(code), len(self.lock))
        self.assertEqual(len(files), len(self.lock))
        self.assertGreater(len(self.lock), 30)
        blob = "\n".join(code)
        for item in self.lock.values():
            self.assertIn(item["sha256"], blob)
            self.assertIn(item["url"], blob)
        for line in files:
            self.assertIn("{code:GetCacheRoot}\\", line)
            self.assertIn('DestDir: "{app}\\models\\', line)

    def test_launcher_sets_all_engine_env(self):
        src = (bsi.HERE / "windows_setup_launcher.py").read_text(encoding="utf-8")
        for flag in ("LV_ASR_MODEL", "LV_ASR_MODEL_VI", "LV_ASR_MODEL_EN",
                     "LV_OPUS_CT2_DIR", "LV_PIPER_EN", "LV_PIPER_VI", "LV_VAD_ONNX"):
            self.assertIn(flag, src)
        self.assertIn("--check-only", src)

    def test_default_launch_opens_gui_not_engine_terminal(self):
        launcher = (bsi.HERE / "windows_setup_launcher.py").read_text(encoding="utf-8")
        gui_src = (bsi.PACKAGING / "livevoice_gui.py").read_text(encoding="utf-8")
        # Không tham số -> GUI; engine chỉ chạy khi có --engine rõ ràng.
        self.assertIn('ap.add_argument("--engine"', launcher)
        self.assertIn("if not args.engine:", launcher)
        self.assertIn('Parameters: "--engine"', self.iss)
        self.assertIn('"--engine", "--hidden", "--port"', gui_src)
        self.assertIn("CREATE_NO_WINDOW", gui_src)
        self.assertIn("ENGINE_PYTHON = PYTHONW", launcher)

    def test_gui_included_in_setup(self):
        launcher = (bsi.HERE / "windows_setup_launcher.py").read_text(encoding="utf-8")
        gui = (bsi.PACKAGING / "livevoice_gui.py").read_text(encoding="utf-8")
        self.assertIn('ap.add_argument("--gui"', launcher)
        self.assertIn("livevoice_gui.py", launcher)
        self.assertIn("PySide6", gui)
        self.assertIn('LiveVoice V3 (Giao diện)', self.iss)
        self.assertIn('Parameters: "--gui"', self.iss)
        self.assertIn("import PySide6", (bsi.HERE / "build_setup_inno.py").read_text(encoding="utf-8"))

    def test_setup_metadata(self):
        self.assertIn("#define MyAppName \"LiveVoice V3\"", self.iss)
        self.assertIn("AppName={#MyAppName}", self.iss)
        self.assertRegex(self.iss, r"OutputBaseFilename=LiveVoiceSetup-v3\.0\.0-win4-b1")
        self.assertIn("PrivilegesRequired=lowest", self.iss)
        self.assertIn("ArchitecturesAllowed=x64compatible", self.iss)
        self.assertIn("UninstallDelete", self.iss)


    def test_runtime_prunes_dev_packages_and_unused_dicts(self):
        src = (bsi.HERE / "build_setup_inno.py").read_text(encoding="utf-8")
        self.assertIn('"pip", "_pytest", "pytest", "pygments"', src)
        self.assertIn("_prune_runtime_packages", src)
        self.assertIn('"vi_dict"', src)
        self.assertIn("windows-models.json", src)
        iss = self.iss
        self.assertIn("Compression=lzma2", iss)
        self.assertNotIn("ultra64", iss)


if __name__ == "__main__":
    unittest.main()
