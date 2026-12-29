"""Giao diện cửa sổ Windows cho LiveVoice V3 (PySide6 / Qt6, LGPL).

Cửa sổ này **điều khiển** engine FastAPI có sẵn tại 127.0.0.1:<port>:
- `/health` để đọc trạng thái engine, provider, ngôn ngữ hỗ trợ;
- `/ws/session` qua `livevoice_engine.client.LiveVoiceClient` để mở phiên thật,
  nhận `asr.final`, `mt.final`, `metrics`, `error` và hiển thị phụ đề / độ trễ.

GUI không tự tải model và không tự thay đổi engine. Ngoài phiên phát lại WAV,
GUI có nút "Thử âm thanh" mở một phiên thu/phát thật theo đúng quy tắc an toàn
của `pc_bridge` (mic thật → engine → tai nghe; bus ảo chỉ dùng cho
ứng dụng khác theo `docs/PC-BRIDGE.md`).
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import json
import os
import queue
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import wave
from pathlib import Path

from PySide6.QtCore import QObject, QThread, QTimer, Signal, Slot
from PySide6.QtGui import QAction, QFont, QIcon, QPalette, QColor
from PySide6.QtWidgets import (
    QComboBox,
    QFileDialog,
    QFormLayout,
    QFrame,
    QGridLayout,
    QGroupBox,
    QHBoxLayout,
    QLabel,
    QMainWindow,
    QMessageBox,
    QPlainTextEdit,
    QPushButton,
    QScrollArea,
    QSizePolicy,
    QSpinBox,
    QStatusBar,
    QVBoxLayout,
    QWidget,
)

from livevoice_engine.client import LiveVoiceClient
from livevoice_engine.pc_bridge import (
    BANNED_MIC_EARS,
    FORMAT,
    LaneAudio,
    SAMPLES_PER_FRAME,
)

HERE = Path(__file__).resolve().parent
APP_VERSION = "3.0.0-win4-gui1"

# Minimalism & Swiss — bảng màu đã chọn từ ui-ux-pro-max
C_PRIMARY = "#2563EB"
C_PRIMARY_HOVER = "#1D4ED8"
C_ON_PRIMARY = "#FFFFFF"
C_BG = "#F8FAFC"
C_FG = "#1E293B"
C_CARD = "#FFFFFF"
C_MUTED = "#475569"
C_BORDER = "#E2E8F0"
C_DANGER = "#DC2626"
C_SUCCESS = "#15803D"

QSS = f"""
QMainWindow, QWidget#root {{ background: {C_BG}; color: {C_FG}; }}
QFrame#card {{ background: {C_CARD}; border: 1px solid {C_BORDER}; border-radius: 10px; }}
QLabel#title {{ font-size: 20px; font-weight: 700; color: {C_FG}; }}
QLabel#subtitle {{ font-size: 12px; color: {C_MUTED}; }}
QLabel#section {{ font-size: 13px; font-weight: 700; color: {C_FG}; }}
QLabel#statusOk {{ color: {C_SUCCESS}; font-weight: 600; }}
QLabel#statusBad {{ color: {C_DANGER}; font-weight: 600; }}
QLabel#subtitleText {{ font-size: 14px; color: {C_FG}; }}
QLabel#translatedText {{ font-size: 16px; font-weight: 600; color: {C_PRIMARY}; }}
QGroupBox {{ font-weight: 600; border: 1px solid {C_BORDER}; border-radius: 8px; margin-top: 12px; }}
QGroupBox::title {{ subcontrol-origin: margin; left: 12px; padding: 0 6px; }}
QComboBox, QSpinBox, QPlainTextEdit {{
    background: {C_CARD}; color: {C_FG}; border: 1px solid {C_BORDER};
    border-radius: 6px; padding: 6px 8px; font-size: 13px;
}}
QComboBox {{ min-height: 30px; }}
QSpinBox {{ min-height: 30px; }}
QComboBox:focus, QSpinBox:focus, QPlainTextEdit:focus {{ border: 1px solid {C_PRIMARY}; }}
QPushButton {{
    background: {C_CARD}; color: {C_FG}; border: 1px solid {C_BORDER};
    border-radius: 6px; padding: 8px 14px; font-size: 13px; font-weight: 600; min-height: 34px;
}}
QPushButton:hover {{ border-color: {C_PRIMARY}; }}
QPushButton:focus {{ border: 2px solid {C_PRIMARY}; }}
QPushButton:disabled {{ color: #94A3B8; }}
QPushButton#primary {{ background: {C_PRIMARY}; color: {C_ON_PRIMARY}; border: 1px solid {C_PRIMARY}; }}
QPushButton#primary:hover {{ background: {C_PRIMARY_HOVER}; }}
QPushButton#danger {{ color: {C_DANGER}; border-color: {C_DANGER}; }}
QStatusBar {{ color: {C_MUTED}; font-size: 12px; }}
"""


def http_json(url: str, timeout: float = 3.0) -> dict:
    with urllib.request.urlopen(url, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def read_wav_pcm(path: Path) -> tuple[bytes, int, float]:
    """Đọc WAV 16-bit mono về s16le 16 kHz; trả (pcm, sample_rate, duration_s)."""
    with wave.open(str(path), "rb") as wav:
        if wav.getsampwidth() != 2 or wav.getnchannels() != 1:
            raise ValueError("Chỉ hỗ trợ WAV PCM 16-bit mono")
        sr = wav.getframerate()
        raw = wav.readframes(wav.getnframes())
    return raw, sr, len(raw) / 2 / sr


def resample_16k(raw: bytes, sr: int) -> bytes:
    """Resample WAV về 16 kHz mono s16le bằng cùng bộ chuyển của pc_bridge (libav/av)."""
    if sr == 16000:
        return raw
    return LaneAudio()._convert(raw, sr, last=True)


class EngineSignals(QObject):
    log = Signal(str)
    state = Signal(str)
    asr = Signal(str)
    translation = Signal(str)
    metric = Signal(str)
    error = Signal(str)
    finished = Signal(bool, str)


class EngineWorker(QThread):
    """Chạy một phiên WebSocket thật trên luồng riêng, không làm đứng UI."""

    def __init__(
        self,
        port: int,
        source_lang: str,
        target_lang: str,
        direction: str,
        wav_path: Path | None,
        parent: QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        self.signals = EngineSignals()
        self.port = port
        self.source_lang = source_lang
        self.target_lang = target_lang
        self.direction = direction
        self.wav_path = wav_path

    def run(self) -> None:
        ok, msg = asyncio.run(self._session())
        self.signals.finished.emit(ok, msg)

    async def _session(self) -> tuple[bool, str]:
        client = LiveVoiceClient(host="127.0.0.1", port=self.port)
        asr_text: dict[str, str] = {}
        metric_count = 0

        def on_ready(m: dict) -> None:
            eng = m.get("engine", {})
            self.signals.state.emit("Phiên đã sẵn sàng")
            self.signals.log.emit(
                "session.ready: ASR={} | MT={} | TTS={} | VAD={}".format(
                    eng.get("asr", "?"), eng.get("nmt", "?"),
                    eng.get("tts", "?"), eng.get("vad", "?")
                )
            )

        def on_asr_final(m: dict) -> None:
            lane = m.get("lane", "in")
            text = str(m.get("text", ""))
            asr_text[lane] = text
            self.signals.asr.emit(text)
            self.signals.log.emit(f"asr.final [{lane}] {m.get('lang', '')}: {text}")

        def on_mt_final(m: dict) -> None:
            text = str(m.get("text", ""))
            self.signals.translation.emit(text)
            self.signals.log.emit(
                "mt.final [{}] {}→{} ({} ms): {}".format(
                    m.get("lane", "in"), m.get("srcLang", "?"),
                    m.get("tgtLang", "?"), m.get("mtMs", "?"), text
                )
            )

        def on_metrics(m: dict) -> None:
            nonlocal metric_count
            metric_count += 1
            self.signals.metric.emit(
                "ASR {} ms · MT {} ms · TTS {} ms · tổng {} ms · RTF {}".format(
                    m.get("asrMs", "?"), m.get("mtMs", "?"), m.get("ttsMs", "?"),
                    m.get("e2eMs", "?"), m.get("rtf", "?")
                )
            )

        def on_error(m: dict) -> None:
            self.signals.error.emit(f"{m.get('code', 'ERROR')}: {m.get('message', '')}")

        client.on_ready = on_ready
        client.on_asr_final = on_asr_final
        client.on_mt_final = on_mt_final
        client.on_metrics = on_metrics
        client.on_error = on_error
        client.on_tts_chunk = lambda pcm, sr, vid: self.signals.log.emit(
            f"tts.chunk: {len(pcm)} byte @ {sr} Hz ({vid})"
        )

        try:
            self.signals.state.emit("Đang kết nối engine…")
            await client.connect()
            await client.start_session(
                source_lang=self.source_lang,
                target_lang=self.target_lang,
                direction=self.direction,
                mode="loopback",
                client_version="livevoice-gui-v3",
            )
            try:
                ready = await client.wait_ready(timeout=30)
            except asyncio.TimeoutError:
                return False, "Engine không trả session.ready trong 30 giây"
            if ready is None:
                return False, "Engine không trả session.ready"
            if any(e.get("code") == "UNSUPPORTED_LANG" for e in client.errors):
                return False, "Cặp ngôn ngữ không được engine hỗ trợ (xem nhật ký)"

            if self.wav_path is not None:
                raw, sr, dur = read_wav_pcm(self.wav_path)
                pcm = resample_16k(raw, sr)
                self.signals.state.emit(f"Đang gửi {self.wav_path.name} ({dur:.1f} s)…")
                step = 640  # 20 ms @ 16 kHz s16le
                for i in range(0, len(pcm), step):
                    if self.isInterruptionRequested():
                        return False, "Đã dừng phiên theo yêu cầu"
                    await client.send_frame("in", pcm[i : i + step])
                    await asyncio.sleep(0.02)
                # Đệm im lặng để VAD chốt câu cuối (giống e2e_ws_opt4.py)
                for _ in range(50):
                    if self.isInterruptionRequested():
                        return False, "Đã dừng phiên theo yêu cầu"
                    await client.send_frame("in", b"\x00" * step)
                    await asyncio.sleep(0.02)
                deadline = time.perf_counter() + 25
                while time.perf_counter() < deadline:
                    if self.isInterruptionRequested():
                        return False, "Đã dừng phiên theo yêu cầu"
                    if metric_count > 0:
                        await asyncio.sleep(0.6)
                        break
                    await asyncio.sleep(0.15)
            else:
                # Chế độ không có WAV: chỉ mở/đóng phiên để kiểm kết nối + provider
                await asyncio.sleep(0.4)

            if client.errors:
                first = client.errors[0]
                return False, f"Engine báo lỗi: {first.get('code')} — {first.get('message')}"
            return True, "Hoàn tất phiên kiểm tra"
        except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
            return False, f"{type(exc).__name__}: {exc}"
        finally:
            await client.stop()


class AudioDeviceWorker(QThread):
    """Phiên WS thật: thu từ mic vật lý (lane out), phát tts.chunk ra tai nghe (lane in).

    Dùng đúng `LaneAudio`, `FORMAT` và regex cấm của `pc_bridge` khi mở thiết bị qua
    sounddevice RawInputStream/RawOutputStream; callback PortAudio chỉ đẩy PCM
    vào queue, không làm I/O mạng hay resample.
    """

    def __init__(self, port: int, mic_id: int, out_id: int, src_lang: str, tgt_lang: str,
                 parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.signals = EngineSignals()
        self.port = port
        self.mic_id = mic_id
        self.out_id = out_id
        self.src_lang = src_lang       # ngôn ngữ người dùng nói (A)
        self.tgt_lang = tgt_lang       # ngôn ngữ người dùng nghe (B)

    def run(self) -> None:
        ok, msg = asyncio.run(self._session())
        self.signals.finished.emit(ok, msg)

    def _open_streams(self, lanes: dict[str, LaneAudio]):
        import sounddevice as sd

        devices = sd.query_devices()
        mic_name = devices[self.mic_id]["name"]
        ears_name = devices[self.out_id]["name"]
        # Dùng chung quy tắc cấm của pc_bridge (không cáp/loopback/mixer/loa).
        # Ngoại lệ: card Realtek đặt tên cổng ra là "Speakers/Headphones (...)" —
        # đó vẫn là cổng tai nghe vật lý, không phải loa rời; bỏ token "speaker"
        # khi tên thiết bị có "headphone" để không chặn nhầm.
        names = (mic_name + " " + ears_name).casefold()
        if "headphone" in names:
            names = names.replace("speakers/headphones", "headphones")
        if (self.mic_id == self.out_id
                or not re.search(r"\b(mic|microphone|headset)\b", mic_name.casefold())
                or not re.search(r"\b(headphones?|headset|earphones?|tai nghe)\b", ears_name.casefold())
                or re.search(BANNED_MIC_EARS, names)):
            raise RuntimeError(
                "Cần mic vật lý và tai nghe vật lý khác nhau; "
                "không nhận loa, cáp, mix, loopback hay mapper."
            )
        # Ở chế độ thử âm thanh chỉ có mic + tai nghe thật (không có 2 bus ảo như
        # pc_bridge.validate yêu cầu đủ 4 luồng). Chỉ giữ lại kiểm định dạng và
        # regex cấm; mic được đẩy lane 'out', TTS từ engine đẩy vào lanes['out'].render.
        for idx, kind in ((self.mic_id, "input"), (self.out_id, "output")):
            getattr(sd, "check_" + kind + "_settings")(device=idx, **FORMAT)
        return [
            sd.RawOutputStream(device=self.out_id, callback=lanes["out"].render,
                               blocksize=SAMPLES_PER_FRAME, **FORMAT),
            sd.RawInputStream(device=self.mic_id, callback=lanes["out"].capture,
                              blocksize=SAMPLES_PER_FRAME, **FORMAT),
        ]

    async def _session(self) -> tuple[bool, str]:
        import sounddevice as sd

        lanes = {"in": LaneAudio(), "out": LaneAudio()}
        try:
            streams = self._open_streams(lanes)
        except Exception as exc:  # noqa: BLE001
            return False, f"Không mở được thiết bị âm thanh: {type(exc).__name__}: {exc}"

        client = LiveVoiceClient(host="127.0.0.1", port=self.port)
        client.on_ready = lambda m: self.signals.state.emit("Phiên âm thanh đã sẵn sàng")
        client.on_asr_final = lambda m: (
            self.signals.asr.emit(str(m.get("text", ""))),
            self.signals.log.emit(f"asr.final [{m.get('lane','in')}]: {m.get('text','')}"),
        )
        client.on_mt_final = lambda m: (
            self.signals.log.emit(f"mt.final [{m.get('lane','in')}]: {m.get('text','')}"),
        )
        client.on_metrics = lambda m: self.signals.metric.emit(
            "ASR {} ms · MT {} ms · TTS {} ms · tổng {} ms".format(
                m.get("asrMs", "?"), m.get("mtMs", "?"), m.get("ttsMs", "?"), m.get("e2eMs", "?")))
        client.on_error = lambda m: self.signals.error.emit(
            f"{m.get('code','ERROR')}: {m.get('message','')}")

        # Engine trả tts.chunk cho lane 'out' (A→B) khi mic nói tiếng A; chuyển thẳng
        # vào hàng đợi phát tai nghe qua LaneAudio.accept (đúng thứ tự seq/isLast).
        # LƯU Ý: LaneAudio.render của lane 'out' phục vụ tai nghe (cùng đối tượng
        # vừa thu mic vừa phát TTS), vì LaneAudio tách captured/playback riêng.
        def on_tts(pcm: bytes, sr: int, vid: str) -> None:
            msg = getattr(client, "_last_tts_msg", None)
            if not msg or msg.get("lane") != "out":
                return
            try:
                lanes["out"].accept(msg)
            except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
                self.signals.error.emit(f"TTS phát tai nghe: {type(exc).__name__}: {exc}")
            self.signals.log.emit(f"tts.chunk [{msg.get('lane')}]: {len(pcm)} byte @ {sr} Hz")

        client.on_tts_chunk = on_tts

        # LiveVoiceClient chỉ truyền (pcm, sr, voiceId) tới callback nên chặn ở
        # dispatch để giữ nguyên gói raw seq/isLast/utteranceId/lane cho LaneAudio.
        orig_dispatch = client._dispatch

        async def dispatch_with_tts(raw) -> None:
            try:
                import json as _json
                parsed = _json.loads(raw) if isinstance(raw, (str, bytes, bytearray)) else raw
            except Exception:
                parsed = None
            if isinstance(parsed, dict) and parsed.get("type") == "tts.chunk":
                client._last_tts_msg = parsed
            await orig_dispatch(raw)

        client._dispatch = dispatch_with_tts  # type: ignore[method-assign]

        for s in streams:
            s.start()
        try:
            await client.connect()
            await client.start_session(
                source_lang=self.src_lang, target_lang=self.tgt_lang,
                direction="out", mode="loopback", client_version="livevoice-gui-audio",
            )
            try:
                await client.wait_ready(timeout=30)
            except asyncio.TimeoutError:
                return False, "Engine không trả session.ready trong 30 giây"

            while not self.isInterruptionRequested():
                if any(a.failed for a in lanes.values()) or not all(s.active for s in streams):
                    raise RuntimeError("Mất luồng âm thanh hoặc bộ đệm đầy")
                # Mic vật lý là lane 'out' (A→B) theo pc_bridge; TTS trả về lane
                # 'out' và được phát ra tai nghe (lanes['out'].playback).
                # send_frame tự tăng seq/tMs toàn cục (FRAME_MS); không truyền seq riêng.
                mic = lanes["out"]
                for _ in range(20):  # tối đa 20 khung (400 ms) mỗi nhịp
                    try:
                        pcm = mic.captured.get_nowait()
                    except queue.Empty:
                        break
                    await client.send_frame("out", pcm, vad=False)
                await asyncio.sleep(0.005)
            return True, "Đã dừng phiên âm thanh"
        except Exception as exc:  # noqa: BLE001
            return False, f"{type(exc).__name__}: {exc}"
        finally:
            await client.stop()
            for s in streams:
                try:
                    s.abort()
                    s.close()
                except Exception:
                    pass


class AudioTestDialog(QWidget):
    """Hộp thoại chọn mic/tai nghe và chạy phiên thu/phát thật — không ghi file."""

    def __init__(self, port: int, src_lang: str = "vi", tgt_lang: str = "en",
                 parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.src_lang = src_lang
        self.tgt_lang = tgt_lang
        self.setWindowTitle("Thử âm thanh thật (mic → engine → tai nghe)")
        self.resize(520, 260)
        self.port = port
        self.worker: AudioDeviceWorker | None = None
        lay = QVBoxLayout(self)
        note = QLabel(
            "Chọn mic và tai nghe vật lý (không nhận loa, cáp, mix, loopback). "
            "GUI mở /ws/session, gửi PCM mic và phát bản dịch ra tai nghe; "
            "không ghi âm ra đĩa. Bấm Dừng để đóng cả hai luồng."
        )
        note.setWordWrap(True)
        lay.addWidget(note)
        form = QFormLayout()
        self.cmb_mic = QComboBox()
        self.cmb_out = QComboBox()
        for c in (self.cmb_mic, self.cmb_out):
            c.setMinimumHeight(34)
        form.addRow("Mic (thu)", self.cmb_mic)
        form.addRow("Tai nghe (phát)", self.cmb_out)
        lay.addLayout(form)
        row = QHBoxLayout()
        self.btn_start = QPushButton("Bắt đầu nghe thử")
        self.btn_start.setMinimumHeight(34)
        self.btn_start.clicked.connect(self._start)
        self.btn_stop = QPushButton("Dừng")
        self.btn_stop.setMinimumHeight(34)
        self.btn_stop.setEnabled(False)
        self.btn_stop.clicked.connect(self._stop)
        row.addWidget(self.btn_start)
        row.addWidget(self.btn_stop)
        lay.addLayout(row)
        self.lbl = QLabel("Chưa mở thiết bị.")
        self.lbl.setWordWrap(True)
        lay.addWidget(self.lbl)
        self._load_devices()

    def _load_devices(self) -> None:
        import sounddevice as sd

        self._devices = sd.query_devices()
        in_ids, out_ids = 0, 0
        default_in = sd.default.device[0] if isinstance(sd.default.device, (list, tuple)) else None
        default_out = sd.default.device[1] if isinstance(sd.default.device, (list, tuple)) else None
        for i, d in enumerate(self._devices):
            if d["max_input_channels"] > 0:
                self.cmb_mic.addItem(f"{i} — {d['name']}", i)
                if i == default_in:
                    self.cmb_mic.setCurrentIndex(self.cmb_mic.count() - 1)
                in_ids += 1
            if d["max_output_channels"] > 0:
                self.cmb_out.addItem(f"{i} — {d['name']}", i)
                if i == default_out:
                    self.cmb_out.setCurrentIndex(self.cmb_out.count() - 1)
                out_ids += 1
        self.lbl.setText(f"{in_ids} thiết bị thu, {out_ids} thiết bị phát")

    def _start(self) -> None:
        if self.worker is not None and self.worker.isRunning():
            return
        mic = self.cmb_mic.currentData()
        out = self.cmb_out.currentData()
        if mic is None or out is None:
            return
        self.worker = AudioDeviceWorker(self.port, int(mic), int(out),
                                        self.src_lang, self.tgt_lang, parent=self)
        self.worker.signals.state.connect(self.lbl.setText)
        self.worker.signals.error.connect(self.lbl.setText)
        self.worker.signals.asr.connect(self.lbl.setText)
        self.worker.signals.log.connect(self._on_log)
        self.worker.signals.metric.connect(self._on_log)
        self.worker.signals.finished.connect(self._on_done)
        self.btn_start.setEnabled(False)
        self.btn_stop.setEnabled(True)
        self.worker.start()

    def _stop(self) -> None:
        if self.worker is not None:
            self.worker.requestInterruption()

    def _on_log(self, text: str) -> None:
        self.lbl.setText(text)

    def _on_done(self, ok: bool, msg: str) -> None:
        self.lbl.setText(msg)
        self.btn_start.setEnabled(True)
        self.btn_stop.setEnabled(False)
        self.worker = None


class MainWindow(QMainWindow):
    def __init__(self, port: int, host: str = "127.0.0.1") -> None:
        super().__init__()
        self.port = port
        self.host = host
        self.worker: EngineWorker | None = None
        self.engine_proc: subprocess.Popen | None = None
        self.all_langs: list[dict] = []
        self.setWindowTitle("LiveVoice V3 — Bảng điều khiển")
        self.setWindowIcon(QIcon(str(HERE / "LiveVoice.ico")))
        self.resize(940, 840)
        self.setMinimumSize(780, 720)
        self.setStyleSheet(QSS)
        self._build()
        self._refresh_health()

        self.timer = QTimer(self)
        self.timer.timeout.connect(self._refresh_health)
        self.timer.start(5000)

    def _build(self) -> None:
        root = QWidget()
        root.setObjectName("root")
        outer = QVBoxLayout(root)
        outer.setContentsMargins(20, 16, 20, 14)
        outer.setSpacing(12)

        head = QFrame()
        head.setObjectName("card")
        hl = QHBoxLayout(head)
        hl.setContentsMargins(18, 14, 18, 14)
        left = QVBoxLayout()
        title = QLabel("LiveVoice V3")
        title.setObjectName("title")
        sub = QLabel("Dịch giọng nói thời gian thực · Engine Windows")
        sub.setObjectName("subtitle")
        left.addWidget(title)
        left.addWidget(sub)
        hl.addLayout(left)
        hl.addStretch(1)
        self.lbl_engine = QLabel("Đang kiểm tra engine…")
        self.lbl_engine.setObjectName("statusBad")
        hl.addWidget(self.lbl_engine)
        outer.addWidget(head)

        # Hàng điều khiển cổng + engine
        row = QHBoxLayout()
        row.addWidget(QLabel("Cổng engine"))
        self.spin_port = QSpinBox()
        self.spin_port.setMinimumHeight(34)
        self.spin_port.setRange(1024, 65535)
        self.spin_port.setValue(self.port)
        self.spin_port.setFixedWidth(90)
        row.addWidget(self.spin_port)
        self.btn_apply_port = QPushButton("Áp dụng")
        self.btn_apply_port.setMinimumHeight(34)
        self.btn_apply_port.clicked.connect(self._apply_port)
        row.addWidget(self.btn_apply_port)
        self.btn_refresh = QPushButton("Kiểm tra lại")
        self.btn_refresh.setMinimumHeight(34)
        self.btn_refresh.clicked.connect(self._refresh_health)
        row.addWidget(self.btn_refresh)
        self.btn_start_engine = QPushButton("Khởi chạy Engine")
        self.btn_start_engine.setMinimumHeight(34)
        self.btn_start_engine.setObjectName("primary")
        self.btn_start_engine.clicked.connect(self._start_engine)
        row.addWidget(self.btn_start_engine)
        row.addStretch(1)
        outer.addLayout(row)

        # Nhóm phiên thử — VBox + QGridLayout để mọi control có chiều cao rõ ràng
        box = QGroupBox("Phiên kiểm tra qua WebSocket (/ws/session)")
        box.setMinimumHeight(324)
        box.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Fixed)
        form = QGridLayout(box)
        form.setHorizontalSpacing(14)
        form.setVerticalSpacing(8)
        form.setContentsMargins(16, 18, 16, 16)
        self.cmb_src = QComboBox()
        self.cmb_tgt = QComboBox()
        self.cmb_dir = QComboBox()
        for combo in (self.cmb_src, self.cmb_tgt, self.cmb_dir):
            combo.setFixedHeight(34)
        for _label, _code in (("both", "both"), ("in", "in"), ("out", "out")):
            self.cmb_dir.addItem(_label, _code)
        self.cmb_dir.setCurrentIndex(self.cmb_dir.findData("in"))
        form.addWidget(QLabel("Ngôn ngữ nguồn"), 0, 0)
        form.addWidget(self.cmb_src, 0, 1)
        form.addWidget(QLabel("Ngôn ngữ đích"), 1, 0)
        form.addWidget(self.cmb_tgt, 1, 1)
        form.addWidget(QLabel("Chiều"), 2, 0)
        form.addWidget(self.cmb_dir, 2, 1)

        self.lbl_wav = QLabel("Chưa chọn file WAV (để trống = chỉ kiểm kết nối)")
        self.lbl_wav.setObjectName("subtitle")
        self.btn_wav = QPushButton("Chọn WAV…")
        self.btn_wav.setMinimumHeight(34)
        self.btn_wav.clicked.connect(self._choose_wav)
        form.addWidget(QLabel("Âm thanh đầu vào"), 3, 0)
        form.addWidget(self.lbl_wav, 3, 1)
        form.addWidget(self.btn_wav, 3, 2)

        self.btn_run = QPushButton("Chạy phiên thử")
        self.btn_run.setMinimumHeight(34)
        self.btn_run.setObjectName("primary")
        self.btn_run.clicked.connect(self._run_session)
        self.btn_stop = QPushButton("Dừng")
        self.btn_stop.setMinimumHeight(34)
        self.btn_stop.setObjectName("danger")
        self.btn_stop.setEnabled(False)
        self.btn_stop.clicked.connect(self._stop_session)
        form.addWidget(self.btn_run, 4, 1)
        form.addWidget(self.btn_stop, 4, 2)
        form.setRowMinimumHeight(4, 38)
        self.btn_audio = QPushButton("Thử âm thanh (mic → tai nghe)")
        self.btn_audio.setMinimumHeight(34)
        self.btn_audio.clicked.connect(self._open_audio_dialog)
        form.addWidget(QLabel("Âm thanh thật"), 5, 0)
        form.addWidget(self.btn_audio, 5, 1)
        form.setRowMinimumHeight(5, 38)
        outer.addWidget(box)

        # Kết quả
        result = QGroupBox("Kết quả phiên")
        result.setMinimumHeight(136)
        result.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Fixed)
        rl = QVBoxLayout(result)
        rl.setSpacing(6)
        rl.setContentsMargins(14, 12, 14, 12)
        self.lbl_state = QLabel("Chưa có phiên — bấm 'Khởi chạy Engine' rồi 'Chạy phiên thử'")
        self.lbl_state.setObjectName("subtitle")
        self.lbl_asr = QLabel("Nhận dạng: —")
        self.lbl_asr.setObjectName("subtitleText")
        self.lbl_mt = QLabel("Bản dịch: —")
        self.lbl_mt.setObjectName("translatedText")
        self.lbl_metric = QLabel("Độ trễ: —")
        self.lbl_metric.setObjectName("subtitle")
        for w in (self.lbl_state, self.lbl_asr, self.lbl_mt, self.lbl_metric):
            w.setWordWrap(True)
            rl.addWidget(w)
        outer.addWidget(result)

        log_box = QGroupBox("Nhật ký engine")
        ll = QVBoxLayout(log_box)
        self.log = QPlainTextEdit()
        self.log.setReadOnly(True)
        self.log.setMaximumBlockCount(500)
        self.log.setMinimumHeight(100)
        ll.addWidget(self.log)
        outer.addWidget(log_box, 1)

        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.NoFrame)
        scroll.setStyleSheet("QScrollArea { background: transparent; }")
        scroll.setWidget(root)
        self.setCentralWidget(scroll)
        self.statusBar().showMessage(f"LiveVoice {APP_VERSION} · {self.host}:{self.port}")

        about = QAction("Hướng dẫn", self)
        about.triggered.connect(self._show_help)
        self.menuBar().addAction(about)

    def _append(self, text: str) -> None:
        self.log.appendPlainText(f"[{time.strftime('%H:%M:%S')}] {text}")

    def _apply_port(self) -> None:
        self.port = self.spin_port.value()
        self.statusBar().showMessage(f"LiveVoice {APP_VERSION} · {self.host}:{self.port}")
        self._refresh_health()

    def _refresh_health(self) -> None:
        try:
            data = http_json(f"http://{self.host}:{self.port}/health", timeout=2.0)
        except (urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError):
            self.lbl_engine.setText("Engine chưa chạy")
            self.lbl_engine.setObjectName("statusBad")
            self.lbl_engine.style().unpolish(self.lbl_engine)
            self.lbl_engine.style().polish(self.lbl_engine)
            return
        providers = data.get("providers", {})
        fallbacks = data.get("fallbacks", [])
        self.lbl_engine.setText("Engine sẵn sàng" if not fallbacks else f"Engine chạy · fallback: {len(fallbacks)}")
        self.lbl_engine.setObjectName("statusOk")
        self.lbl_engine.style().unpolish(self.lbl_engine)
        self.lbl_engine.style().polish(self.lbl_engine)
        self._append(
            "health ok · ASR={} · MT={} · TTS={} · VAD={} · fallbacks={}".format(
                providers.get("asr", "?"), providers.get("nmt", "?"),
                providers.get("tts", "?"), providers.get("vad", "?"), fallbacks
            )
        )
        langs = data.get("languages", [])
        if langs:
            self.all_langs = langs
            names = {item["code"]: item["name"] for item in langs}
            old_src = self.cmb_src.currentData() or "en"
            old_tgt = self.cmb_tgt.currentData() or "vi"
            self.cmb_src.blockSignals(True)
            self.cmb_tgt.blockSignals(True)
            self.cmb_src.clear()
            self.cmb_tgt.clear()
            for item in langs:
                code = item["code"]
                label = f"{code} — {names.get(code, code)}"
                self.cmb_src.addItem(label, code)
                self.cmb_tgt.addItem(label, code)
            for combo, old, default in (
                (self.cmb_src, old_src, "en"),
                (self.cmb_tgt, old_tgt, "vi"),
            ):
                idx = combo.findData(old)
                if idx < 0:
                    idx = combo.findData(default)
                if idx >= 0:
                    combo.setCurrentIndex(idx)
            self.cmb_src.blockSignals(False)
            self.cmb_tgt.blockSignals(False)

    def _start_engine(self) -> None:
        launcher = HERE / "LiveVoiceStart.bat"
        if not launcher.is_file():
            self._append("Không tìm thấy LiveVoiceStart.bat trong thư mục cài đặt")
            return
        if self.engine_proc is not None and self.engine_proc.poll() is None:
            self._append("Engine đã đang chạy")
            return
        try:
            self.engine_proc = subprocess.Popen(
                ["cmd.exe", "/c", str(launcher), "--port", str(self.port)],
                cwd=str(HERE),
                creationflags=getattr(subprocess, "CREATE_NEW_CONSOLE", 0),
            )
            self._append(f"Đã khởi chạy LiveVoiceStart.bat --port {self.port}")
            QTimer.singleShot(4000, self._refresh_health)
        except OSError as exc:
            self._append(f"Không thể khởi chạy engine: {exc}")

    def _choose_wav(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Chọn file WAV", str(HERE), "WAV (*.wav)")
        if path:
            self.wav_path = Path(path)
            self.lbl_wav.setText(self.wav_path.name)

    def _run_session(self) -> None:
        if self.worker is not None and self.worker.isRunning():
            return
        src = self.cmb_src.currentData() or "en"
        tgt = self.cmb_tgt.currentData() or "vi"
        wav = getattr(self, "wav_path", None)
        if wav is not None and not wav.is_file():
            QMessageBox.warning(self, "Thiếu file", f"Không tìm thấy {wav}")
            return
        self.lbl_asr.setText("Nhận dạng: —")
        self.lbl_mt.setText("Bản dịch: —")
        self.lbl_metric.setText("Độ trễ: —")
        self.btn_run.setEnabled(False)
        self.btn_stop.setEnabled(True)
        direction = self.cmb_dir.currentData() or "in"
        self._append(f"Bắt đầu phiên {src} → {tgt} (chiều {direction})…")
        self.worker = EngineWorker(self.port, src, tgt, direction, wav, parent=self)
        s = self.worker.signals
        s.log.connect(self._append)
        s.state.connect(lambda t: (self.lbl_state.setText(t), self.statusBar().showMessage(t)))
        s.asr.connect(lambda t: self.lbl_asr.setText(f"Nhận dạng: {t}"))
        s.translation.connect(lambda t: self.lbl_mt.setText(f"Bản dịch: {t}"))
        s.metric.connect(lambda t: self.lbl_metric.setText(f"Độ trễ: {t}"))
        s.error.connect(lambda t: (self._append(t), self.lbl_state.setText(t)))
        s.finished.connect(self._on_finished)
        self.worker.start()

    def _open_audio_dialog(self) -> None:
        dlg = AudioTestDialog(
            self.port,
            self.cmb_src.currentData() or "en",
            self.cmb_tgt.currentData() or "vi",
            parent=self,
        )
        dlg.show()

    def _stop_session(self) -> None:
        if self.worker is not None and self.worker.isRunning():
            self.worker.requestInterruption()
            self.lbl_state.setText("Đang dừng phiên…")
            self._append("Đã yêu cầu dừng phiên…")

    def _on_finished(self, ok: bool, msg: str) -> None:
        self.btn_run.setEnabled(True)
        self.btn_stop.setEnabled(False)
        self.lbl_state.setText(msg)
        self.lbl_state.setObjectName("statusOk" if ok else "statusBad")
        self.lbl_state.style().unpolish(self.lbl_state)
        self.lbl_state.style().polish(self.lbl_state)
        self._append(("OK: " if ok else "LỖI: ") + msg)
        self.worker = None

    def _show_help(self) -> None:
        QMessageBox.information(
            self,
            "Hướng dẫn",
            "1. Bấm 'Khởi chạy Engine' nếu đèn trạng thái báo chưa chạy.\n"
            "2. Chọn ngôn ngữ nguồn/đích và (tuỳ chọn) file WAV 16-bit mono.\n"
            "3. Bấm 'Chạy phiên thử' để gửi audio qua /ws/session và xem kết quả.\n\n"
            "Để dịch cuộc gọi hai chiều có thu/phát mic & loa, dùng pc_bridge.py "
            "hoặc app Android theo docs/PC-BRIDGE.md.",
        )


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Giao diện Windows cho LiveVoice V3")
    ap.add_argument("--port", type=int, default=8767)
    ap.add_argument("--host", default="127.0.0.1")
    args = ap.parse_args(argv)
    from PySide6.QtWidgets import QApplication

    app = QApplication(argv or sys.argv)
    app.setFont(QFont("Segoe UI", 10))
    win = MainWindow(args.port, args.host)
    win.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
