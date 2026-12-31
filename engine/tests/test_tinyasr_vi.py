"""Provider ASR tiếng Việt tinyasr (C API qua ctypes) + cổng định tuyến tùy chọn."""

from __future__ import annotations

import ctypes

import pytest

from livevoice_engine.providers import tinyasr_vi
from livevoice_engine.providers.base import ProviderUnavailable


def test_extract_texts_reads_tinyasr_file_json():
    assert tinyasr_vi._extract_texts('[{"text":"Xin","start":0.1},{"text":"chào","start":0.2}]') == ["Xin", "chào"]
    assert tinyasr_vi._extract_texts("not json") == []
    assert tinyasr_vi._extract_texts("{}") == []


def test_missing_dll_raises_unavailable(monkeypatch):
    monkeypatch.setattr(tinyasr_vi, "_resolve_dll", lambda _: None)
    with pytest.raises(ProviderUnavailable):
        tinyasr_vi.TinyAsrVi()


def test_missing_model_raises_unavailable(monkeypatch, tmp_path):
    monkeypatch.setattr(tinyasr_vi, "_resolve_dll", lambda _: "tinyasr.dll")
    monkeypatch.setattr(tinyasr_vi, "_resolve_model", lambda _: None)
    with pytest.raises(ProviderUnavailable):
        tinyasr_vi.TinyAsrVi()


class FakeLib:
    """Mô phỏng C API tinyasr để kiểm luồng gọi không cần Rust DLL."""

    def __init__(self):
        self.pushes = 0
        self.finished = False
        self.freed = False
        self.next_calls = 0
        self.emitted_tail = False
        self.first_sample = None

    def tinyasr_load_file(self, asr, vad, err, err_len):
        assert asr.endswith(b"vi.tzf")
        return 1234

    def tinyasr_set_threads(self, models, threads):
        assert models == 1234 and threads == 4

    def tinyasr_file_new(self, models, lang, beam, err, err_len):
        assert models == 1234 and lang == b"vi" and beam == 0
        return 5678

    def tinyasr_file_push(self, f, pcm, n):
        assert f == 5678 and n > 0
        # Đọc mẫu đầu qua con trỏ: bắt lỗi truyền địa chỉ biến con trỏ thay vì
        # địa chỉ dữ liệu (trước đây gây kết quả rỗng / silence).
        if self.first_sample is None:
            self.first_sample = float(pcm[0])
        self.pushes += 1

    def tinyasr_file_next(self, f):
        assert f == 5678
        self.next_calls += 1
        if not self.finished:
            # Kết quả từng phần chỉ có ở lần poll thứ hai trong lúc đẩy audio.
            if self.next_calls == 2:
                return '[{"text":"Xin chào","start":0.1,"end":0.4}]'.encode("utf-8")
            return None
        # Sau finish: trả đúng một mảng rồi hết (lần sau trả None).
        if not self.emitted_tail:
            self.emitted_tail = True
            return '[{"text":"thế giới","start":0.4,"end":0.8}]'.encode("utf-8")
        return None

    def tinyasr_file_finish(self, f):
        assert f == 5678
        self.finished = True

    def tinyasr_file_free(self, f):
        assert f == 5678

    def tinyasr_free(self, models):
        assert models == 1234
        self.freed = True


def test_transcribe_joins_chunks_and_frees_handle(monkeypatch, tmp_path):
    fake = FakeLib()
    vad = tmp_path / "silero_vad.onnx"
    vad.write_bytes(b"x")
    monkeypatch.setattr(tinyasr_vi, "_resolve_dll", lambda _: "tinyasr.dll")
    monkeypatch.setattr(tinyasr_vi, "_resolve_model", lambda _: "vi.tzf")
    monkeypatch.setattr(ctypes, "CDLL", lambda _: fake)
    monkeypatch.setattr(tinyasr_vi, "_bind", lambda _: None)

    p = tinyasr_vi.TinyAsrVi(vad_path=str(vad))
    pcm = b"\x00\x40" + b"\x00\x00" * 3999  # mẫu đầu 0x4000 = 16384 -> 0.5
    result = p.transcribe(pcm, 16_000, "vi")
    assert result.lang == "vi"
    assert result.text == "Xin chào thế giới"
    assert result.elapsed_ms >= 0
    # Bắt hồi quy con trỏ: mẫu đầu khối đầu tiên phải đọc được 0.5 từ dữ liệu,
    # không phải None/rác (vòng lặp push 3 khối: 1600 + 1600 + 800 mẫu).
    assert fake.first_sample == 0.5
    assert fake.pushes == 3 and fake.finished
    p.close()
    assert fake.freed


def _stub_general(monkeypatch):
    """Thay FasterWhisperAsr bằng lớp giả để test router không cần model thật."""
    from livevoice_engine.providers import whisper as w

    class _StubAsr:
        name = "faster-whisper:base"

        def transcribe(self, pcm, sample_rate, lang):
            from livevoice_engine.providers.base import AsrResult

            return AsrResult(text="hello", lang=lang or "en", confidence=1.0, elapsed_ms=1)

        def transcribe_words(self, pcm, sample_rate, lang):
            return [(0.0, "hello")], lang or "en"

    monkeypatch.setattr(w, "FasterWhisperAsr", lambda **_kw: _StubAsr())


def test_registry_uses_tinyasr_when_configured(monkeypatch, tmp_path):
    from livevoice_engine.config import Settings
    from livevoice_engine.providers.registry import ProviderRegistry

    fake = FakeLib()
    vad = tmp_path / "silero_vad.onnx"
    vad.write_bytes(b"x")
    monkeypatch.setenv("LV_VAD_ONNX", str(vad))
    _stub_general(monkeypatch)
    monkeypatch.setenv("LV_ASR_VI_TINYASR", "1")
    monkeypatch.setattr(tinyasr_vi, "_resolve_dll", lambda _: "tinyasr.dll")
    monkeypatch.setattr(tinyasr_vi, "_resolve_model", lambda _: "vi.tzf")
    monkeypatch.setattr(ctypes, "CDLL", lambda _: fake)
    monkeypatch.setattr(tinyasr_vi, "_bind", lambda _: None)

    reg = ProviderRegistry(Settings(asr_model="base", allow_heavy=True, asr_model_vi="base"))
    asr = reg._asr()
    assert asr.name == "faster-whisper:base|vi:tinyasr:vi"
    # nhánh vi dùng tinyasr, nhánh en rơi về general (stub).
    assert asr.transcribe(b"\x00\x00" * 4000, 16_000, "vi").text == "Xin chào thế giới"
    assert fake.pushes == 3
    assert asr.transcribe(b"\x00\x00" * 4000, 16_000, "en").text == "hello"


def test_registry_falls_back_when_tinyasr_missing(monkeypatch):
    from livevoice_engine.config import Settings
    from livevoice_engine.providers.registry import ProviderRegistry

    _stub_general(monkeypatch)
    monkeypatch.setenv("LV_ASR_VI_TINYASR", "1")
    monkeypatch.setattr(tinyasr_vi, "_resolve_dll", lambda _: None)

    reg = ProviderRegistry(Settings(asr_model="base", allow_heavy=True, asr_model_vi="base"))
    asr = reg._asr()
    assert "tinyasr ->" in " ".join(reg.fallbacks)
    assert asr.transcribe(b"\x00\x00" * 4000, 16_000, "vi").text == "hello"


def test_pc_bridge_accepts_tinyasr_label():
    import inspect

    from livevoice_engine import pc_bridge

    src = inspect.getsource(pc_bridge.check_ready)
    assert "tinyasr:vi" in src
