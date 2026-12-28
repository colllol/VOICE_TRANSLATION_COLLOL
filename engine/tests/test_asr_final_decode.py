"""Bản cuối của faster-whisper tắt timestamp; chữ tạm vẫn giữ mốc thời gian.

Không nạp model thật: thay ``faster_whisper.WhisperModel`` bằng stub ghi lại tham
số truyền vào ``transcribe`` và trả một segment giả.
"""

from __future__ import annotations

import sys
import types

from livevoice_engine.providers.whisper import FasterWhisperAsr


class _Seg:
    def __init__(self, text: str) -> None:
        self.text = text
        self.avg_logprob = -0.1
        self.words = []


class _FakeModel:
    calls: list[dict] = []

    def __init__(self, *args, **kwargs) -> None:
        pass

    def transcribe(self, audio, **kwargs):
        _FakeModel.calls.append(kwargs)
        info = types.SimpleNamespace(language="vi")
        if kwargs.get("word_timestamps"):
            return iter([]), info
        return iter([_Seg(" xin chào")]), info


def _install(monkeypatch):
    _FakeModel.calls = []
    mod = types.ModuleType("faster_whisper")
    mod.WhisperModel = _FakeModel
    monkeypatch.setitem(sys.modules, "faster_whisper", mod)


def test_final_transcribe_disables_timestamps(monkeypatch):
    _install(monkeypatch)
    asr = FasterWhisperAsr(model="phowhisper-base", beam_size=2)

    out = asr.transcribe(b"\x00\x00" * 160, 16_000, "vi")

    assert out.text == "xin chào"
    call = _FakeModel.calls[-1]
    assert call["without_timestamps"] is True
    assert call["beam_size"] == 2
    assert call["language"] == "vi"


def test_transcribe_words_keeps_word_timestamps(monkeypatch):
    _install(monkeypatch)
    asr = FasterWhisperAsr(model="phowhisper-base", beam_size=2)

    asr.transcribe_words(b"\x00\x00" * 160, 16_000, "vi")

    call = _FakeModel.calls[-1]
    assert call["word_timestamps"] is True
    assert "without_timestamps" not in call
