"""Silero VAD thật: nạp model đóng gói sẵn, nhận frame 20 ms (320 sample), reset."""

from __future__ import annotations

import sys
import types

import numpy as np
import pytest

pytest.importorskip("numpy")

from livevoice_engine.providers.base import ProviderUnavailable  # noqa: E402
from livevoice_engine.providers.silero import SileroVad  # noqa: E402


def _make() -> SileroVad:
    try:
        return SileroVad(threshold=0.5, hangover_ms=240)
    except ProviderUnavailable as exc:  # model hỏng/không nạp được -> bỏ qua, không fail CI
        pytest.skip(f"silero vad unavailable: {exc}")


def test_frame_320_samples_accepted():
    """Segmenter đẩy frame 20 ms = 320 sample; model cần 512 nên phải tự đệm."""
    vad = _make()
    frame = b"\x00\x00" * 320  # 320 sample im lặng
    # 4 frame -> buffer đủ 512+ vài lần; không được ném "Input audio chunk is too short"
    for _ in range(4):
        assert isinstance(vad.is_speech(frame), bool)


def _vowel_like(seconds: float = 2.0, sr: int = 16_000) -> list[bytes]:
    """Tín hiệu giống tiếng nói (F0 có vibrato + harmonic + envelope âm tiết).

    Silero là bộ phát hiện *tiếng nói*, không phải bộ đo năng lượng: nhiễu trắng
    hay tone thuần đều cho prob thấp, nên phải dùng tín hiệu có cấu trúc hữu thanh.
    """
    t = np.arange(int(sr * seconds)) / sr
    f0 = 130.0 * (1 + 0.03 * np.sin(2 * np.pi * 5 * t))
    phase = 2 * np.pi * np.cumsum(f0) / sr
    glottal = np.zeros_like(t)
    for k in range(1, 9):
        glottal += np.sin(k * phase) / k**1.2
    glottal *= np.exp(-((t % (1.0 / 120.0)) * 40))
    env = 0.5 * (1 + np.sin(2 * np.pi * 0.7 * t - np.pi / 2)) ** 2
    rng = np.random.default_rng(7)
    sig = 0.25 * glottal * env + 0.02 * rng.standard_normal(len(t))
    pcm = (np.clip(sig, -1, 1) * 32767).astype(np.int16)
    return [pcm[i * 320 : (i + 1) * 320].tobytes() for i in range(len(pcm) // 320)]


def test_detects_speech_on_vowel_like_signal():
    vad = _make()
    frames = _vowel_like()
    hits = sum(vad.is_speech(f) for f in frames)
    assert hits > 0, "silero phải phát hiện ít nhất một frame hữu thanh"


def test_noise_is_not_detected_as_speech():
    """Nhiễu trắng không phải tiếng nói -> không được báo speech (chống dương tính giả)."""
    vad = _make()
    rng = np.random.default_rng(0)
    loud = [rng.integers(-12000, 12000, 320, dtype=np.int16).tobytes() for _ in range(20)]
    hits = sum(vad.is_speech(f) for f in loud)
    assert hits == 0


def test_silence_is_not_speech_after_reset():
    vad = _make()
    loud = [np.full(320, 8000, dtype=np.int16).tobytes() for _ in range(10)]
    for f in loud:
        vad.is_speech(f)
    vad.reset()
    silence = b"\x00\x00" * 320
    speech = False
    for _ in range(20):
        speech = vad.is_speech(silence)
    assert speech is False


def test_silero_vad_onnx_fallback(monkeypatch):
    """torch mới bỏ ``torch.jit.load`` thì phải nạp bản ONNX và vẫn nhận đúng giao diện.

    Giả lập môi trường ấy bằng cách cho lần gọi JIT đầu tiên nổ, thứ hai trả model
    giả có đúng chữ ký mà ``SileroVad`` dùng (gọi một lần, ``detach().item()``,
    ``reset_states()``), nên test không cần model thật hay torch thật.
    """
    import livevoice_engine.providers.silero as silero_mod

    calls = {"n": 0}

    class _Scalar:
        def detach(self):
            return self

        def item(self):
            return 0.03

    class FakeModel:
        reset = False

        def __call__(self, tensor, sample_rate):
            calls["n"] += 1
            assert sample_rate == 16_000
            return _Scalar()

        def reset_states(self):
            FakeModel.reset = True

    def fake_load(onnx=False):
        if not onnx:
            raise AttributeError("module 'torch' has no attribute 'jit'")
        return FakeModel()

    fake_torch = types.SimpleNamespace(from_numpy=lambda arr: arr)
    monkeypatch.setitem(sys.modules, "torch", fake_torch)
    monkeypatch.setitem(sys.modules, "silero_vad", types.SimpleNamespace(load_silero_vad=fake_load))
    monkeypatch.setattr(silero_mod, "load_silero_vad", fake_load, raising=False)

    vad = SileroVad(threshold=0.5, hangover_ms=0, allow_onnx=False)
    assert vad._onnx is False
    assert vad.is_speech(b"\x00\x00" * 512) is False
    assert calls["n"] == 1
    vad.reset()
    assert FakeModel.reset is True


def test_silero_vad_unavailable_when_both_paths_fail(monkeypatch):
    import livevoice_engine.providers.silero as silero_mod

    def fake_load(onnx=False):
        raise RuntimeError("không nạp được")

    monkeypatch.setitem(sys.modules, "torch", types.SimpleNamespace())
    monkeypatch.setitem(sys.modules, "silero_vad", types.SimpleNamespace(load_silero_vad=fake_load))
    monkeypatch.setattr(silero_mod, "load_silero_vad", fake_load, raising=False)

    with pytest.raises(ProviderUnavailable):
        SileroVad(allow_onnx=False)


def test_onnx_path_does_not_need_torch(monkeypatch):
    """Đường chính là ONNX trực tiếp: không import torch, nhận frame 20 ms."""
    import livevoice_engine.providers.silero as silero_mod

    monkeypatch.setitem(sys.modules, "torch", None)
    vad = silero_mod.SileroVad(threshold=0.5, hangover_ms=0)
    assert vad._onnx is True
    assert vad.is_speech(b"\x00\x00" * 320) is False
    # sys.modules['torch'] = None khiến mọi lần import torch ném ImportError;
    # vượt qua vòng khởi tạo nghĩa là đường ONNX không chạm tới torch.
    assert sys.modules.get("torch") is None


def test_rejects_non_16k_rate():
    with pytest.raises(ProviderUnavailable):
        SileroVad(sample_rate=8000)