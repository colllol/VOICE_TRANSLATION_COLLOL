"""Provider giả, deterministic — dùng cho test và cho chế độ không có model.

Quy ước để test kiểm chứng được:
- VAD: frame toàn số 0 = im lặng; frame có biên độ > 200 = có tiếng nói.
- ASR: trả `"utt-<n>-<ms>"`, n = số sample khác 0 chia 1000 (đủ để phân biệt cụm).
- MT: trả `"<tgt>:<src_text>"`.
- TTS: sinh sine 440 Hz dài `min(2.0, 0.05 * len(text))` giây ở 24 kHz.
"""

from __future__ import annotations

import array
import math
import time

from .base import AsrResult, MtResult, ProviderUnavailable, TtsResult

TTS_SAMPLE_RATE = 24_000


class FakeVad:
    name = "fake-vad"
    amplitude_threshold = 200

    def is_speech(self, pcm: bytes) -> bool:
        if not pcm:
            return False
        samples = array.array("h")
        samples.frombytes(pcm[: len(pcm) - (len(pcm) % 2)])
        return any(abs(s) > self.amplitude_threshold for s in samples)

    def reset(self) -> None:
        return None


class FakeAsr:
    name = "fake-asr"

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        start = time.perf_counter()
        duration_ms = int(len(pcm) / 2 / sample_rate * 1000)
        nz = sum(1 for b in pcm if b != 0)
        text = f"utt-{nz // 1000}-{duration_ms}"
        elapsed = int((time.perf_counter() - start) * 1000)
        return AsrResult(text=text, lang=lang or "auto", confidence=0.5, elapsed_ms=elapsed)


class FakeMt:
    name = "fake-mt"

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        start = time.perf_counter()
        elapsed = int((time.perf_counter() - start) * 1000)
        return MtResult(text=f"{tgt_lang}:{text}", src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=elapsed)

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        return True


class FakeTts:
    name = "fake-tts"

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:
        start = time.perf_counter()
        seconds = min(2.0, max(0.1, 0.05 * len(text)))
        n = int(TTS_SAMPLE_RATE * seconds)
        buf = array.array("h", (int(6000 * math.sin(2 * math.pi * 440 * i / TTS_SAMPLE_RATE)) for i in range(n)))
        elapsed = int((time.perf_counter() - start) * 1000)
        return TtsResult(
            pcm=buf.tobytes(),
            sample_rate=TTS_SAMPLE_RATE,
            elapsed_ms=elapsed,
            voice_id=voice or "fake-440hz",
        )


class UnavailableProvider:
    """Đứng chỗ khi provider thật không nạp được — fail closed, không crash."""

    def __init__(self, kind: str, reason: str) -> None:
        self.name = f"{kind}:unavailable"
        self._reason = reason

    def _fail(self) -> None:
        raise ProviderUnavailable(self.name, self._reason)

    def is_speech(self, pcm: bytes) -> bool:  # Vad
        self._fail()
        return False

    def reset(self) -> None:  # Vad
        return None

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:  # Asr
        self._fail()
        raise AssertionError("unreachable")

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:  # Mt
        self._fail()
        raise AssertionError("unreachable")

    def supports(self, src_lang: str, tgt_lang: str) -> bool:  # Mt
        return False

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:  # Tts
        self._fail()
        raise AssertionError("unreachable")
