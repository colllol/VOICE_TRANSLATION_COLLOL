"""Test GUI Windows (offscreen) — bản gui3 (kính, 2 chế độ, Cài đặt, Tóm tắt).

Chạy: .venv-windows/Scripts/python.exe -B -m unittest scripts.tests.test_gui_layout -v
Cần PySide6 trong interpreter đang chạy test (runtime đóng gói hoặc .venv-windows).
"""
import os
import sys
import unittest
import urllib.error
from pathlib import Path
from unittest import mock

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "engine"))
sys.path.insert(0, str(ROOT / "packaging" / "windows-inno"))

try:
    import livevoice_gui as gui
    from PySide6.QtCore import QPoint, QRect
    from PySide6.QtWidgets import QApplication

    HAVE_QT = True
except Exception:  # pragma: no cover - môi trường không có PySide6
    gui = None  # type: ignore[assignment]
    HAVE_QT = False


def dev(name, inp=0, out=0):
    return {"name": name, "max_input_channels": inp, "max_output_channels": out}


# Giả lập danh sách sounddevice.query_devices(): mapper đứng đầu như máy thật.
FAKE_DEVICES = [
    dev("Microsoft Sound Mapper - Input", inp=2),                    # 0 mapper thu
    dev("Microphone Array (Realtek(R) Audio)", inp=2),               # 1 mic vật lý
    dev("Microsoft Sound Mapper - Output", out=2),                   # 2 mapper phát
    dev("Speakers/Headphones (Realtek(R) Audio)", out=2),            # 3 tai nghe vật lý
    dev("CABLE Input (VB-Audio Cable A)", inp=1, out=1),             # 4 cáp ảo (bus thu app)
    dev("Headphones (USB Audio)", out=1),                            # 5 tai nghe USB
]

# Máy thật có Stereo Mix, Primary Sound, PC Speaker — tất cả phải bị loại.
EXTRA_BAD_DEVICES = FAKE_DEVICES + [
    dev("Primary Sound Capture Driver", inp=2),                      # 6
    dev("Primary Sound Driver", out=2),                              # 7
    dev("Stereo Mix (Realtek HD Audio Stereo input)", inp=2),        # 8
    dev("PC Speaker (Realtek HD Audio output)", out=2),              # 9
    dev("Voicemeeter Input", inp=2),                                 # 10 bus thu app
]

ONLY_BAD_DEVICES = [
    dev("Microsoft Sound Mapper - Input", inp=2),
    dev("Microsoft Sound Mapper - Output", out=2),
    dev("CABLE Input (VB-Audio Cable A)", inp=1),
    dev("Speakers (Realtek(R) Audio)", out=2),
]


def rect_in_content(root, widget):
    """Hình học trong toạ độ widget nội dung cuộn (bỏ qua vị trí cuộn)."""
    top_left = widget.mapTo(root, QPoint(0, 0))
    return QRect(top_left, widget.size())


@unittest.skipUnless(HAVE_QT, "Thiếu PySide6 trong interpreter chạy test")
class GuiLayoutTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = QApplication.instance() or QApplication([])

    def setUp(self):
        self._http_patch = mock.patch.object(
            gui, "http_json", side_effect=urllib.error.URLError("offline in test")
        )
        self._http_patch.start()
        # Mặc định test chạy như máy không có endpoint WASAPI loopback; test
        # riêng của loopback sẽ bật lại danh sách giả.
        self._loopback_patch = mock.patch.object(gui, "wasapi_render_endpoints", return_value=[])
        self._loopback_patch.start()
        self.win = gui.MainWindow(8767)
        self.win.show()
        self.app.processEvents()

    def tearDown(self):
        self.win.close()
        self.app.processEvents()
        self._http_patch.stop()
        self._loopback_patch.stop()

    # -- lọc thiết bị -------------------------------------------------------
    def test_default_devices_skip_sound_mapper(self):
        self.win.populate_devices(FAKE_DEVICES)
        mic_items = [self.win.cmb_mic.itemData(i) for i in range(self.win.cmb_mic.count())]
        out_items = [self.win.cmb_out.itemData(i) for i in range(self.win.cmb_out.count())]
        self.assertEqual(mic_items, [1])
        self.assertEqual(out_items, [3, 5])
        self.assertEqual(self.win.cmb_mic.currentData(), 1)
        self.assertEqual(self.win.cmb_out.currentData(), 3)
        self.assertTrue(self.win.btn_live.isEnabled())

    def test_app_mode_lists_virtual_bus_and_physical_output(self):
        self.win.populate_devices(EXTRA_BAD_DEVICES)
        app_in = [self.win.cmb_app_in.itemData(i) for i in range(self.win.cmb_app_in.count())]
        app_out = [self.win.cmb_app_out.itemData(i) for i in range(self.win.cmb_app_out.count())]
        # Chỉ bus ảo thu tiếng app; không mapper/mix
        self.assertEqual(app_in, [4, 10])
        # Cổng phát vật lý, không mapper/primary/PC Speaker
        self.assertEqual(app_out, [3, 5])
        # Chế độ Micro không được thấy bus ảo/mapper
        for i in range(self.win.cmb_mic.count()):
            self.assertFalse(
                gui._BANNED_DEVICE_RE.search(gui.normalized_device_name(self.win.cmb_mic.itemText(i)))
            )

    def test_app_mode_without_bus_reports_missing_instead_of_enabling(self):
        self.win.populate_devices(FAKE_DEVICES[:4])  # không có CABLE Input
        self.win._on_mode_changed(1)
        self.assertEqual(self.win._mode, "app")
        self.assertEqual(self.win.cmb_app_in.count(), 0)
        # Thiết bị App nằm trong Cài đặt (panel ẩn) nên chỉ kiểm tra property;
        # mở dialog thật phải thấy báo lỗi khi vào Cài đặt.
        self.assertFalse(self.win.lbl_app_in_error.isHidden())
        self.assertFalse(self.win.btn_app_start.isEnabled())

    def test_default_system_device_marked_when_preferred(self):
        fake = [dev("Microsoft Sound Mapper - Input", inp=2), dev("Microphone Array (Realtek(R) Audio)", inp=2),
                dev("Microsoft Sound Mapper - Output", out=2), dev("Speakers/Headphones (Realtek(R) Audio)", out=2)]
        self.win._prefer_system_default = True
        with mock.patch("sounddevice.default.device", [1, 3]):
            self.win.populate_devices(fake)
        self.assertIn("mặc định của máy", self.win.cmb_mic.currentText())
        self.assertIn("mặc định của máy", self.win.cmb_out.currentText())
        # Qua _use_system_default phải chọn lại đúng thiết bị mặc định đã hợp lệ
        with mock.patch("sounddevice.default.device", [1, 3]):
            self.win._use_system_default("in")
        self.assertEqual(self.win.cmb_mic.currentData(), 1)

    def test_refresh_button_logs_once_and_keeps_selection(self):
        # Làm mới (source="refresh") ghi đúng một dòng nhật ký, giữ lựa chọn.
        self.win.populate_devices(FAKE_DEVICES)
        before = self.win.log.toPlainText()
        self.win.populate_devices(FAKE_DEVICES, source="refresh")
        after = self.win.log.toPlainText()
        self.assertEqual(after.count("Làm mới thiết bị:"), 1)
        self.assertNotEqual(before, after)
        self.assertEqual(self.win.cmb_mic.currentData(), 1)
        self.assertEqual(self.win.cmb_out_mic.currentData(), 3)
        # Thu app/phát app từ FAKE_DEVICES: CABLE Input (4), tai nghe vật lý (3)
        self.assertEqual(self.win.cmb_app_in.currentData(), 4)
        self.assertEqual(self.win.cmb_app_out.currentData(), 3)
        # Không truyền source (khởi tạo/Lưu Cài đặt) -> không ghi thêm dòng.
        self.win.populate_devices(FAKE_DEVICES)
        self.assertEqual(self.win.log.toPlainText().count("Làm mới thiết bị:"), 1)

    def test_no_physical_mic_disables_start(self):
        self.win.populate_devices(ONLY_BAD_DEVICES)
        self.assertEqual(self.win.cmb_mic.count(), 0)
        self.assertIsNone(self.win.cmb_mic.currentData())
        self.assertTrue(self.win.lbl_mic_error.isVisible())
        self.assertIn("Chưa tìm thấy micro", self.win.lbl_mic_error.text())
        self.assertFalse(self.win.btn_live.isEnabled())

    def test_speak_off_does_not_require_headphones(self):
        devices = [d for d in FAKE_DEVICES if d["max_output_channels"] == 0]
        devices = devices[:2]  # mapper input + mic vật lý, không có tai nghe hợp lệ
        self.win.populate_devices(devices)
        self.assertEqual(self.win.cmb_out.count(), 0)
        self.win.chk_speak.setChecked(True)
        self.assertFalse(self.win.btn_live.isEnabled())
        self.assertTrue(self.win.lbl_out_error.isVisible())
        self.win.chk_speak.setChecked(False)
        self.assertTrue(self.win.btn_live.isEnabled())
        self.assertFalse(self.win.lbl_out_error.isVisible())

    def test_speakworker_without_output_device(self):
        worker = gui.AudioDeviceWorker(8767, 1, None, "vi", "en", speak=False)
        self.assertFalse(worker.speak)
        self.assertIsNone(worker.out_id)
        worker.deleteLater()

    # -- hai chế độ -----------------------------------------------------------
    def test_mode_switch_shows_only_matching_panel(self):
        self.win.populate_devices(FAKE_DEVICES)
        self.assertEqual(self.win._mode, "mic")
        self.win._on_mode_changed(1)
        self.assertEqual(self.win._mode, "app")
        self.assertFalse(self.win.grp_mic.isVisible())
        self.assertEqual(self.win.lbl_lang_hint.text(), "App nói → Tôi nghe")
        self.assertTrue(self.win.btn_app_start.isEnabled())
        self.win._on_mode_changed(0)
        self.assertEqual(self.win._mode, "mic")
        self.assertTrue(self.win.grp_mic.isVisible())
        self.assertEqual(self.win.lbl_lang_hint.text(), "Bạn nói → Người nghe")
        self.assertTrue(self.win.btn_mic_start.isEnabled())

    def test_app_worker_uses_direction_in(self):
        worker = gui.AudioDeviceWorker(8767, 4, 3, "en", "vi", speak=True, direction="in")
        self.assertEqual(worker.direction, "in")
        self.assertEqual(worker.in_id, 4)
        self.assertEqual(worker.out_id, 3)
        worker.deleteLater()

    # -- trạng thái trung thực ------------------------------------------------
    def test_initial_state_is_honest_not_completed(self):
        self.assertEqual(self.win.lbl_live_state.text(), "Chưa có bản dịch.")
        self.assertEqual(self.win.lbl_caption_state.text(), "Chưa có bản dịch.")
        self.assertNotIn("Hoàn tất", self.win.lbl_file_state.text())
        self.assertFalse(self.win.btn_run_file.isEnabled())

    def test_stop_without_translation_does_not_claim_completion(self):
        self.win._on_live_finished(True, "Đã dừng phiên âm thanh")
        self.assertEqual(
            self.win.lbl_live_state.text(), "Đã dừng phiên. Chưa có bản dịch nào."
        )
        self.assertNotIn("Hoàn tất phiên kiểm tra", self.win.lbl_live_state.text())

    def test_stop_with_translation_keeps_text(self):
        self.win._handle_live_translation("Xin chào, anh nghe rõ chưa?")
        self.win._on_live_finished(True, "Đã dừng phiên âm thanh")
        self.assertIn("Xin chào", self.win.lbl_mt_live.text())
        self.assertTrue(
            self.win.lbl_live_state.text().startswith("Đã dừng. Bản dịch gần nhất")
        )

    def test_file_finished_requires_translation(self):
        self.win._file_has_mt = False
        self.win._on_file_finished(True, "Hoàn tất phiên kiểm tra")
        self.assertIn("chưa nhận được bản dịch", self.win.lbl_file_state.text())
        self.win._file_has_mt = True
        self.win._on_file_finished(True, "Hoàn tất phiên kiểm tra")
        self.assertEqual(self.win.lbl_file_state.text(), "Hoàn tất phiên kiểm tra")

    # -- tóm tắt cuộc trò chuyện ---------------------------------------------
    def test_summary_built_from_real_turns_only(self):
        self.assertEqual(self.win.txt_summary.toPlainText(), "")
        self.assertFalse(self.win.btn_summary_make.isEnabled())
        self.win._handle_live_asr("Hello, can you hear me clearly now?")
        self.win._handle_live_translation("Xin chào, anh nghe rõ chưa?")
        self.win._handle_live_asr("Thank you very much")
        self.win._handle_live_translation("Cảm ơn bạn rất nhiều")
        self.assertEqual(len(self.win._turns), 2)
        self.assertEqual(self.win.tbl_turns.rowCount(), 2)
        self.win._make_summary()
        text = self.win.txt_summary.toPlainText()
        self.assertIn("Số lượt nói đã dịch: 2", text)
        self.assertIn("Xin chào, anh nghe rõ chưa?", text)
        self.assertIn("Cảm ơn bạn rất nhiều", text)
        # Từ khóa là từ thật trong lời nói, không phải từ dừng
        self.assertIn("hello", text)
        self.assertNotIn("the", text.lower().split("từ khóa chính:")[-1].split("\n")[0])

    def test_summary_auto_after_session_with_turns(self):
        self.win._handle_live_asr("Good morning")
        self.win._handle_live_translation("Chào buổi sáng")
        self.win._on_live_finished(True, "Đã dừng phiên âm thanh")
        self.assertIn("Số lượt nói đã dịch: 1", self.win.txt_summary.toPlainText())

    def test_summary_copy_requires_summary(self):
        self.win._copy_summary()
        self.assertEqual(self.win.log.toPlainText()[-80:].strip().split("]")[-1].strip(),
                         "Chưa có tóm tắt để sao chép — bấm Tạo tóm tắt trước.")

    # -- menu trên cùng / nút Cài đặt trên header (rev 9 mục 1) ----------------
    def test_no_top_menu_and_settings_button_on_header(self):
        self.assertFalse(hasattr(self.win, "btn_help"))
        self.assertFalse(hasattr(self.win, "_show_help"))
        self.assertEqual(self.win.menuBar().actions(), [])
        self.assertEqual(self.win.btn_settings.text(), "⚙ Cài đặt")
        dlg = gui.SettingsDialog(self.win)
        self.assertIsNotNone(dlg)
        dlg.close()
        dlg.deleteLater()

    # -- lăn chuột qua dropdown không đổi lựa chọn (rev 9 mục 2) ---------------
    def test_wheel_event_does_not_change_combo_selection(self):
        from PySide6.QtCore import QCoreApplication, QPoint, QPointF, Qt
        from PySide6.QtGui import QWheelEvent
        from PySide6.QtWidgets import QComboBox

        self.win.populate_devices(FAKE_DEVICES)
        deltas = (QPoint(0, 120), QPoint(0, -120))
        for combo in (
            self.win.cmb_src, self.win.cmb_tgt, self.win.cmb_dir,
            self.win.cmb_mic, self.win.cmb_out_mic,
            self.win.cmb_app_in, self.win.cmb_app_out,
        ):
            combo.setCurrentIndex(0)
            self.app.processEvents()
            before = combo.currentData()
            for d in deltas:
                ev = QWheelEvent(
                    QPointF(1, 1), QPointF(1, 1), QPoint(0, 0), d,
                    Qt.MouseButton.NoButton, Qt.KeyboardModifier.NoModifier,
                    Qt.ScrollPhase.NoScrollPhase, False,
                )
                self.assertTrue(self.win.eventFilter(combo, ev))
                QCoreApplication.sendEvent(combo, ev)
                self.assertEqual(combo.currentData(), before)
            # Chỉ eventFilter của MainWindow nuốt wheel; combo thường vẫn mặc định.
        # Bộ lọc của MainWindow nuốt wheel cho mọi QComboBox khi được hỏi trực
        # tiếp; combo thật ở trên không bị đổi vì filter đã được cài vào chúng.
        plain = QComboBox()
        plain.addItem("a", "a")
        plain.addItem("b", "b")
        ev2 = QWheelEvent(
            QPointF(1, 1), QPointF(1, 1), QPoint(0, 0), QPoint(0, 120),
            Qt.MouseButton.NoButton, Qt.KeyboardModifier.NoModifier,
            Qt.ScrollPhase.NoScrollPhase, False,
        )
        self.assertTrue(self.win.eventFilter(plain, ev2))

    # -- cài đặt ---------------------------------------------------------------
    def test_settings_dialog_persists_values(self):
        dlg = gui.SettingsDialog(self.win)
        dlg.spin_port.setValue(8799)
        dlg.chk_prefer_default.setChecked(False)
        dlg.chk_speak_default.setChecked(False)
        dlg.chk_reduce_motion.setChecked(True)
        dlg.chk_log_file.setChecked(False)
        dlg._save()
        self.assertEqual(self.win.port, 8799)
        self.assertFalse(self.win._prefer_system_default)
        self.assertTrue(self.win._reduce_motion)
        # Mở lại dialog phải đọc đúng giá trị đã lưu
        dlg2 = gui.SettingsDialog(self.win)
        self.assertEqual(dlg2.spin_port.value(), 8799)
        self.assertTrue(dlg2.chk_reduce_motion.isChecked())
        self.assertFalse(dlg2.chk_speak_default.isChecked())
        # Khôi phục mặc định cho các test sau
        self.win._settings.clear()
        self.win._settings.sync()
        self.win._apply_settings_live()

    # -- thiết bị App trong Cài đặt + chọn app (Mục 6+5 rev 9) ---------------
    def test_app_devices_live_in_settings_dialog_not_main_page(self):
        dlg = gui.SettingsDialog(self.win)
        self.assertIsNotNone(self.win._app_dev_panel.parent())
        self.assertIn(self.win.cmb_app_in, dlg.findChildren(gui.QComboBox))
        self.assertIn(self.win.cmb_app_out, dlg.findChildren(gui.QComboBox))
        self.assertIn(self.win._app_dev_panel, dlg.findChildren(gui.QWidget))
        dlg.close()
        self.win._app_dev_panel.setParent(self.win._app_dev_holder)
        self.win._app_dev_holder.setVisible(False)
        self.assertEqual(self.win._app_dev_panel.parent(), self.win._app_dev_holder)

    def test_app_targets_persist_and_routing_fail_soft(self):
        self.win._settings.setValue("app_targets", '["Zoom.exe", "Zalo.exe"]')
        self.win._load_app_targets_into_list()
        self.assertEqual(self.win._app_targets, ["Zoom.exe", "Zalo.exe"])
        self.assertEqual(self.win.lst_app_targets.count(), 2)
        self.win.lst_app_targets.setCurrentRow(1)
        self.win._remove_app_target()
        self.assertEqual(self.win._app_targets, ["Zoom.exe"])
        # Không có app đang chạy khớp tên → hướng dẫn, không đổi hệ thống
        with mock.patch.object(self.win, "_running_processes", return_value=[]):
            msg = self.win._apply_app_routing()
        self.assertIn("Volume mixer", msg)
        self.assertIsNone(self.win._routing_state)
        # COM lỗi → fail-soft, có hướng dẫn, không raise
        fake_mod = mock.Mock()
        fake_mod.RoutingUnavailable = gui.app_audio_routing.RoutingUnavailable
        fake_mod.FLOW_RENDER = 0
        fake_mod.FLOW_CAPTURE = 1
        fake_mod.find_endpoint.return_value = "{0.0.0.00000000}.{fake}"
        fake_mod.system_default_endpoints.side_effect = fake_mod.RoutingUnavailable("REGDB_E_CLASSNOTREG")
        with mock.patch.object(self.win, "_running_processes", return_value=[("Zoom.exe", 123)]), \
             mock.patch.object(self.win, "_routing_module", fake_mod):
            self.win._apply_app_routing()
        self.assertIn("Volume mixer", self.win.log.toPlainText())
        self.assertIsNone(self.win._routing_state)

    def test_routing_restore_and_clear_on_session_end(self):
        class FakeRouting:
            RoutingUnavailable = gui.app_audio_routing.RoutingUnavailable
            FLOW_RENDER = 0
            FLOW_CAPTURE = 1
            def __init__(self): self.forced = []; self.restored = []
            def find_endpoint(self, flow, *patterns): return f"EP-{flow}"
            def system_default_endpoints(self): return {(0, 0): "sys-out"}
            def snapshot(self, pid): return {(0, 0): "prev-out"}
            def force(self, pid, out_ep, in_ep): self.forced.append((pid, out_ep, in_ep))
            def restore(self, pid, snap, system_defaults=None): self.restored.append((pid, snap, system_defaults))

        fake = FakeRouting()
        with mock.patch.object(self.win, "_running_processes", return_value=[("Zoom.exe", 123)]):
            self.win._app_targets = ["Zoom.exe"]
            self.win.chk_app_auto.setChecked(True)
            with mock.patch.object(self.win, "_routing_module", fake):
                self.win._apply_app_routing()
                self.assertEqual(fake.forced, [(123, "EP-0", "EP-1")])
                self.win._on_mode_changed(1)
                self.win._on_live_finished(True, "xong")
        self.assertEqual(fake.restored, [(123, {(0, 0): "prev-out"}, {(0, 0): "sys-out"})])
        self.assertIsNone(self.win._routing_state)
        self.win._app_targets = []

    # -- giọng đọc (Mục 4 rev 9) ----------------------------------------------
    def test_settings_dialog_voice_choices_filter_and_persist(self):
        dlg = gui.SettingsDialog(self.win)
        self.assertEqual(dlg.cmb_tts_provider.currentData(), "")
        self.assertGreater(dlg.cmb_tts_voice.count(), 2)
        dlg.cmb_tts_provider.setCurrentIndex(dlg.cmb_tts_provider.findData("piper"))
        self.assertEqual(dlg.cmb_tts_voice.currentData(), "")
        dlg.cmb_tts_provider.setCurrentIndex(dlg.cmb_tts_provider.findData("edge"))
        values = [dlg.cmb_tts_voice.itemData(i) for i in range(dlg.cmb_tts_voice.count())]
        self.assertIn("vi-VN-HoaiMyNeural", values)
        self.assertNotIn("vi_VN-vais1000-medium", values)
        dlg.cmb_tts_voice.setCurrentIndex(dlg.cmb_tts_voice.findData("vi-VN-HoaiMyNeural"))
        dlg._save()
        self.assertEqual(self.win.tts_provider, "edge")
        self.assertEqual(self.win.tts_voice, "vi-VN-HoaiMyNeural")
        dlg2 = gui.SettingsDialog(self.win)
        self.assertEqual(dlg2.cmb_tts_provider.currentData(), "edge")
        self.assertEqual(dlg2.cmb_tts_voice.currentData(), "vi-VN-HoaiMyNeural")
        self.win._settings.remove("tts_provider")
        self.win._settings.remove("tts_voice")
        self.win._settings.sync()
        self.win._apply_settings_live()

    def test_voice_choices_follow_language_and_disk(self):
        prov, voice, out = gui.voice_value_for(" edge ", " vi-VN-HoaiMyNeural ")
        self.assertEqual((prov, voice, out), ("edge", "vi-VN-HoaiMyNeural", "vi-VN-HoaiMyNeural"))
        on_disk = gui.available_piper_voices()
        for stem in ("vi_VN-vais1000-medium", "vi_VN-vivos-x_low",
                     "en_US-ljspeech-medium", "en_US-ryan-medium"):
            self.assertIn(stem, on_disk)

    def test_live_and_file_workers_carry_voice_to_session_start(self):
        w = gui.AudioDeviceWorker(
            8767, 1, 3, "en", "vi", speak=True, direction="out",
            tts_provider="piper", tts_voice="vi_VN-vivos-x_low",
        )
        self.assertEqual((w.tts_provider, w.tts_voice), ("piper", "vi_VN-vivos-x_low"))
        f = gui.EngineWorker(
            8767, "en", "vi", "out", None,
            tts_provider="edge", tts_voice="vi-VN-HoaiMyNeural",
        )
        self.assertEqual((f.tts_provider, f.tts_voice), ("edge", "vi-VN-HoaiMyNeural"))

    def test_client_start_session_sends_voice_fields(self):
        import asyncio as _asyncio
        import json as _json

        from livevoice_engine.client import LiveVoiceClient

        c = LiveVoiceClient(host="127.0.0.1", port=8767)
        sent = []

        async def fake_send(payload):
            sent.append(payload)

        c._ws = object()
        c._send = fake_send  # type: ignore[method-assign]
        _asyncio.get_event_loop_policy().new_event_loop().run_until_complete(
            c.start_session(
                source_lang="en", target_lang="vi", direction="out", mode="loopback",
                tts_provider="edge", tts_voice="vi-VN-HoaiMyNeural",
                tts_voice_out="vi-VN-HoaiMyNeural",
            )
        )
        payload = _json.loads(_json.dumps(sent[0]))
        self.assertEqual(payload["ttsProvider"], "edge")
        self.assertEqual(payload["ttsVoice"], "vi-VN-HoaiMyNeural")
        self.assertEqual(payload["ttsVoiceOut"], "vi-VN-HoaiMyNeural")
        # Không truyền voice thì không có khoá (giữ hành vi cũ, engine dùng mặc định)
        c2 = LiveVoiceClient(host="127.0.0.1", port=8767)
        sent.clear()

        async def fake_send2(payload):
            sent.append(payload)

        c2._ws = object()
        c2._send = fake_send2  # type: ignore[method-assign]
        _asyncio.get_event_loop_policy().new_event_loop().run_until_complete(
            c2.start_session()
        )
        self.assertNotIn("ttsProvider", sent[0])
        self.assertNotIn("ttsVoice", sent[0])
        self.assertNotIn("ttsVoiceOut", sent[0])

    # -- ghi nhật ký lúc khởi động -------------------------------------------
    def test_log_file_opens_at_startup_when_enabled(self):
        # Hồi quy: _setup_log_file() chỉ được gọi trong _apply_settings_live(),
        # nên bật "Ghi nhật ký ra file" trong registry vẫn không có log cho tới
        # khi người dùng mở hộp Cài đặt và bấm Lưu.
        from PySide6.QtCore import QSettings

        s = QSettings("LiveVoice V3", "LiveVoice V3")
        prev = s.value("log_to_file", False, type=bool)
        win2 = None
        try:
            s.setValue("log_to_file", True)
            s.sync()
            win2 = gui.MainWindow(8767)
            self.assertIsNotNone(
                win2._log_file_handle,
                "MainWindow khởi tạo phải mở sẵn file log khi log_to_file=true",
            )
            log_file = Path.home() / "AppData" / "Local" / "LiveVoice V3" / "logs" / "livevoice_gui.log"
            self.assertTrue(log_file.exists(), f"Không tạo {log_file} khi khởi động GUI")
        finally:
            if win2 is not None:
                win2.close()
            s.setValue("log_to_file", prev)
            s.sync()

    # -- bố cục không chồng lấn ----------------------------------------------
    def test_audio_worker_has_run_entry(self):
        # Hồi quy: AudioDeviceWorker thiếu run() -> .start() không chạy phiên.
        from livevoice_gui import AudioDeviceWorker, EngineWorker

        for cls in (AudioDeviceWorker, EngineWorker):
            self.assertIn("run", vars(cls), f"{cls.__name__} thiếu run()")

    # -- gác vọng âm học -------------------------------------------------------
    def test_echo_guard_silences_mic_while_tts_plays(self):
        # Hồi quy: TTS phát ra loa bị mic thu lại -> engine dịch lại tiếng TTS,
        # sinh câu "tự bịa". Lane có gác vọng thay khung mic bằng im lặng cùng
        # độ dài trong lúc playback còn khung và đuôi vọng phía sau.
        from livevoice_gui import _EchoGuardedLane

        lane = _EchoGuardedLane()
        mic_frame = b"\x01\x02" * 320  # 640 byte như một khung 20 ms
        # Khi chưa phát: khung mic đi qua nguyên vẹn.
        lane.capture(mic_frame, 320, None, None)
        self.assertEqual(lane.captured.get_nowait(), mic_frame)
        self.assertEqual(lane.dropped_echo_frames, 0)
        # Chạy render một nhịp (playback rỗng -> im lặng) rồi nạp một khung TTS.
        out_buf = bytearray(640)
        lane.render(out_buf, 320, None, None)
        lane.playback.put_nowait(mic_frame)
        # Trong lúc playback còn khung: mic bị thay bằng im lặng cùng độ dài.
        lane.capture(mic_frame, 320, None, None)
        silenced = lane.captured.get_nowait()
        self.assertEqual(len(silenced), 640)
        self.assertEqual(silenced, bytes(640))
        self.assertEqual(lane.dropped_echo_frames, 1)
        # Render tiêu thụ khung playback -> đặt đuôi vọng; mic vẫn bị chặn.
        lane.render(out_buf, 320, None, None)
        lane.capture(mic_frame, 320, None, None)
        self.assertEqual(lane.captured.get_nowait(), bytes(640))
        self.assertEqual(lane.dropped_echo_frames, 2)
        # Hết đuôi vọng: mic đi qua lại bình thường.
        lane._echo_until = 0.0
        lane.capture(mic_frame, 320, None, None)
        self.assertEqual(lane.captured.get_nowait(), mic_frame)

    def test_echo_guard_only_for_mic_with_speech(self):
        # Chỉ chế độ Micro + có đọc TTS mới dùng lane có gác vọng; chế độ App
        # (bus ảo) và khi tắt đọc bản dịch giữ LaneAudio thuần.
        from livevoice_gui import AudioDeviceWorker, _EchoGuardedLane

        from livevoice_engine.pc_bridge import LaneAudio

        def lanes_of(direction, speak):
            worker = AudioDeviceWorker(8767, 1, 3, "vi", "en", speak=speak, direction=direction)
            return worker._make_lanes()

        mic_speak = lanes_of("out", True)
        self.assertIsInstance(mic_speak["out"], _EchoGuardedLane)
        self.assertIs(type(mic_speak["in"]), LaneAudio)
        self.assertIs(type(lanes_of("out", False)["out"]), LaneAudio)
        self.assertIs(type(lanes_of("in", True)["in"]), LaneAudio)

    def test_layout_no_overlap_at_default_and_minimum_sizes(self):
        self.win.populate_devices(FAKE_DEVICES)
        pairs = [
            (self.win.btn_live, self.win.cmb_mic),
            (self.win.btn_live, self.win.lbl_mic_error),
            (self.win.btn_live, self.win.cmb_out),
            (self.win.btn_live, self.win.grp_file),
            (self.win.btn_run_file, self.win.btn_wav),
            (self.win.btn_run_file, self.win.lbl_wav),
            (self.win.btn_mode_mic, self.win.btn_mode_app),
            (self.win.btn_summary_make, self.win.btn_summary_copy),
            (self.win.btn_summary_copy, self.win.btn_summary_save),
        ]
        for width, height in ((1080, 920), (900, 720)):
            self.win.resize(width, height)
            self.win.show()
            self.app.processEvents()
            self.assertTrue(self.win.btn_live.isVisible())
            self.assertGreater(self.win.btn_live.width(), 0)
            root = self.win.scroll.widget()
            for first, second in pairs:
                if not (first.isVisible() and second.isVisible()):
                    continue  # nhãn lỗi ẩn không chiếm chỗ, bỏ qua
                rect_a = rect_in_content(root, first)
                rect_b = rect_in_content(root, second)
                self.assertFalse(
                    rect_a.intersects(rect_b),
                    f"{first.objectName() or type(first).__name__} chồng lên "
                    f"{second.objectName() or type(second).__name__} ở {width}x{height}: "
                    f"{rect_a} vs {rect_b}",
                )


if __name__ == "__main__":
    unittest.main()


@unittest.skipUnless(HAVE_QT, "Thiếu PySide6 trong interpreter chạy test")
class WasapiLoopbackUnitTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = QApplication.instance() or QApplication([])

    def setUp(self):
        self._http_patch = mock.patch.object(
            gui, "http_json", side_effect=urllib.error.URLError("offline in test")
        )
        self._http_patch.start()
        self._loopback_patch = mock.patch.object(gui, "wasapi_render_endpoints", return_value=[])
        self._loopback_patch.start()
        self.win = gui.MainWindow(8767)
        self.win.show()
        self.app.processEvents()

    def tearDown(self):
        self.win.close()
        self.app.processEvents()
        self._http_patch.stop()
        self._loopback_patch.stop()

    def test_mixdown_pcm16_stereo_48k_to_mono_16k(self):
        import struct as _st

        import wasapi_loopback as w

        frames = [(1000, 3000), (-1000, -3000)] * 240
        raw = _st.pack("<" + "hh" * len(frames), *[v for pair in frames for v in pair])
        out = w.mixdown_int16(raw, channels=2, bits=16, fmt_tag=1, sample_rate=48000)
        vals = _st.unpack("<" + "h" * (len(out) // 2), out)
        self.assertEqual(len(vals), 160)
        self.assertEqual(vals[:2], (2000, -2000))

    def test_mixdown_float32_mono_16k(self):
        import struct as _st

        import wasapi_loopback as w

        raw = _st.pack("<ffff", 0.0, 0.5, -0.5, 1.0)
        out = w.mixdown_int16(raw, channels=1, bits=32, fmt_tag=3, sample_rate=16000)
        vals = _st.unpack("<hhhh", out)
        self.assertEqual(vals, (0, 16384, -16384, 32767))

    def test_virtual_mic_output_devices_finds_signed_cable(self):
        devices = [
            dev("CABLE Input (VB-Audio Virtual Cable)", inp=0, out=2),
            dev("Speakers/Headphones (Realtek(R) Audio)", inp=0, out=2),
            dev("CABLE Output (VB-Audio Virtual Cable)", inp=2, out=0),
        ]
        found = gui.virtual_mic_output_devices(devices)
        self.assertEqual(found, [(0, "CABLE Input (VB-Audio Virtual Cable)")])

    def test_loopback_endpoints_default_to_wasapi_when_available(self):
        endpoints = [
            {"id": "{0.0.0.00000000}.{aaa}", "name": "Speakers/Headphones (Realtek(R) Audio)"},
            {"id": "{0.0.0.00000000}.{bbb}", "name": "CABLE Input (VB-Audio Virtual Cable)"},
        ]
        with mock.patch.object(gui, "wasapi_render_endpoints", return_value=endpoints):
            dlg = gui.SettingsDialog(self.win)
            self.win._populate_loopback_endpoints()
            self.assertEqual(self.win.cmb_loopback.count(), 2)
            self.assertTrue(self.win.chk_app_loopback.isChecked())
            self.assertTrue(self.win.btn_app_start.isEnabled())
            dlg.close()
            dlg.deleteLater()

    def test_loopback_missing_endpoints_falls_back_to_bus(self):
        with mock.patch.object(gui, "wasapi_render_endpoints", return_value=[]):
            self.win._populate_loopback_endpoints()
            self.assertEqual(self.win.cmb_loopback.count(), 0)
            self.assertFalse(self.win.chk_app_loopback.isEnabled())
            self.assertIn("Không thấy thiết bị phát WASAPI", self.win.lbl_loopback_error.text())

    def test_loopback_small_packets_are_buffered_into_full_frames(self):
        from livevoice_engine.pc_bridge import LaneAudio

        worker = gui.AudioDeviceWorker(8767, None, None, "vi", "en", speak=False,
                                       direction="in", loopback_mode=True)
        lane = LaneAudio()
        # 10 packet x 320 B = 3200 B = 5 khung 640 B, không được mất byte nào.
        for _ in range(10):
            worker._on_loopback_pcm(lane, b"\x01\x00" * 160)
        frames = []
        while not lane.captured.empty():
            frames.append(lane.captured.get_nowait())
        self.assertEqual(len(frames), 5)
        self.assertEqual({len(f) for f in frames}, {gui.BYTES_PER_FRAME})
        self.assertFalse(lane.failed)
        self.assertEqual(len(worker._loopback_buf), 0)

    def test_loopback_frame_size_constant_is_640(self):
        self.assertEqual(gui.SAMPLES_PER_FRAME * 2, gui.BYTES_PER_FRAME)
        self.assertEqual(gui.BYTES_PER_FRAME, 640)


@unittest.skipUnless(HAVE_QT, "Thiếu PySide6 trong interpreter chạy test")
class LiquidGlassUiTest(unittest.TestCase):
    """Hồi quy yêu cầu Liquid Glass, clamp màn hình và Segmented Control màu nền."""

    @classmethod
    def setUpClass(cls):
        cls.app = QApplication.instance() or QApplication([])

    def setUp(self):
        self._http_patch = mock.patch.object(
            gui, "http_json", side_effect=urllib.error.URLError("offline in test")
        )
        self._http_patch.start()
        self._loopback_patch = mock.patch.object(gui, "wasapi_render_endpoints", return_value=[])
        self._loopback_patch.start()
        self.win = gui.MainWindow(8768)
        self.win.show()
        self.app.processEvents()

    def tearDown(self):
        self.win.close()
        self.app.processEvents()
        self._http_patch.stop()
        self._loopback_patch.stop()

    def test_windows_stay_smaller_than_screen(self):
        screen = self.win.screen() or self.app.primaryScreen()
        avail = screen.availableGeometry()
        dialog = gui.SettingsDialog(self.win)
        dialog.show()
        self.app.processEvents()
        for widget in (self.win, dialog):
            self.assertLess(widget.width(), avail.width())
            self.assertLess(widget.height(), avail.height())
            self.assertLessEqual(widget.maximumWidth(), avail.width())
            self.assertLessEqual(widget.maximumHeight(), avail.height())
        dialog.close()

    def test_segmented_palette_changes_backdrop_and_persists(self):
        dialog = gui.SettingsDialog(self.win)
        dialog.show()
        self.app.processEvents()
        seg = dialog.seg_palette
        self.assertEqual(seg.current(), self.win._bg.palette_id)
        seg.set_current("peach", animate=False)
        self.app.processEvents()
        self.assertEqual(self.win._bg.palette_id, "peach")
        dialog._save()
        self.assertEqual(self.win._settings.value("palette"), "peach")
        dialog.close()

    def test_shimmer_and_jelly_properties_exist(self):
        self.assertTrue(hasattr(self.win._bg, "set_phase"))
        self.assertTrue(self.win._shimmer_timer.isActive() or self.win._reduce_motion)
        self.assertTrue(hasattr(gui.JellyButton, "jellyValue"))
        self.assertTrue(hasattr(gui.SegmentedPalette, "jellyValue"))
        self.assertIsInstance(self.win.btn_start_engine, gui.JellyButton)
