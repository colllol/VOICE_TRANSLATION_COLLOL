"""ASR faster-whisper: chuyển PCM + resample (luôn chạy); model thật thì gate heavy."""

from __future__ import annotations

import os

import numpy as np
import pytest

from livevoice_engine.providers.whisper import TARGET_RATE, pcm_to_float


def test_pcm_to_float_range_and_scale():
    pcm = np.array([0, 16384, -32768], dtype=np.int16).tobytes()
    audio = pcm_to_float(pcm, 16_000)
    assert audio.dtype == np.float32
    assert audio.shape == (3,)
    assert abs(float(audio[0])) < 1e-6
    assert abs(float(audio[1]) - 0.5) < 1e-3
    assert abs(float(audio[2]) + 1.0) < 1e-6


def test_pcm_to_float_resamples_24k_to_16k():
    pcm = np.zeros(24_000, dtype=np.int16).tobytes()  # 1 s @ 24 kHz
    audio = pcm_to_float(pcm, 24_000)
    assert abs(len(audio) - TARGET_RATE) <= 1


def test_pcm_to_float_passthrough_16k():
    pcm = np.ones(320, dtype=np.int16).tobytes()
    audio = pcm_to_float(pcm, 16_000)
    assert len(audio) == 320


def test_transcribe_real_model_roundtrip():
    """Tổng hợp câu tiếng Anh bằng edge-tts rồi nhận lại bằng faster-whisper.

    Gate sau LV_TEST_HEAVY=1 để CI nhẹ không tải model; nếu thiếu model/key thì skip.
    """
    if os.environ.get("LV_TEST_HEAVY") not in {"1", "true", "yes", "on"}:
        pytest.skip("đặt LV_TEST_HEAVY=1 để chạy test model thật")
    pytest.importorskip("faster_whisper")
    pytest.importorskip("edge_tts")
    pytest.importorskip("av")

    from livevoice_engine.providers.base import ProviderUnavailable
    from livevoice_engine.providers.edge_tts import EdgeTts
    from livevoice_engine.providers.whisper import FasterWhisperAsr

    try:
        tts = EdgeTts()
        spoken = tts.synthesize("Hello, how are you today?", "en")
    except ProviderUnavailable as exc:
        pytest.skip(f"edge-tts unavailable: {exc}")
    try:
        asr = FasterWhisperAsr(model="tiny", compute_type="int8")
    except ProviderUnavailable as exc:
        pytest.skip(f"faster-whisper unavailable: {exc}")

    result = asr.transcribe(spoken.pcm, spoken.sample_rate, "en")
    assert result.text
    assert result.elapsed_ms >= 0
    assert "hello" in result.text.lower()