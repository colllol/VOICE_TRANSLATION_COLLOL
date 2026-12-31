"""TTS sinh tone — bản dự phòng luôn chạy được, không cần key/model.

Mục đích: demo loopback vẫn có âm thanh ra loa khi chưa cấu hình Google TTS.
Không phải giọng nói: mỗi ký tự = một "tiếng bíp" có cao độ theo nguyên âm,
độ dài theo dấu câu. UI phải báo `voiceId="tone-fallback"` để người dùng biết.
"""

from __future__ import annotations

import array
import math
import time

from .base import TtsResult

SAMPLE_RATE = 24_000
# Cao độ khác nhau cho từng nhóm nguyên âm để nghe ra nhịp nói
VOWEL_PITCH = {
    "a": 220.0,
    "ă": 233.0,
    "â": 247.0,
    "e": 262.0,
    "ê": 277.0,
    "i": 294.0,
    "o": 311.0,
    "ô": 330.0,
    "ơ": 349.0,
    "u": 370.0,
    "ư": 392.0,
    "y": 415.0,
}
DEFAULT_PITCH = 300.0


class ToneTts:
    name = "tone-tts"

    def __init__(self, sample_rate: int = SAMPLE_RATE) -> None:
        self.sample_rate = sample_rate

    def _syllable(self, pitch: float, ms: int) -> bytes:
        n = int(self.sample_rate * ms / 1000)
        buf = array.array("h")
        attack = max(1, n // 8)
        release = max(1, n // 4)
        for i in range(n):
            env = 1.0
            if i < attack:
                env = i / attack
            elif i > n - release:
                env = max(0.0, (n - i) / release)
            value = int(5000 * env * math.sin(2 * math.pi * pitch * i / self.sample_rate))
            buf.append(value)
        return buf.tobytes()

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:
        start = time.perf_counter()
        chunks: list[bytes] = []
        for ch in text.lower():
            if ch.isalpha():
                pitch = VOWEL_PITCH.get(ch, DEFAULT_PITCH)
                chunks.append(self._syllable(pitch, 90))
            elif ch in ",;:":
                chunks.append(self._syllable(160.0, 120))
            elif ch in ".!?":
                chunks.append(self._syllable(150.0, 180))
        if not chunks:
            chunks.append(self._syllable(DEFAULT_PITCH, 150))
        elapsed = int((time.perf_counter() - start) * 1000)
        return TtsResult(
            pcm=b"".join(chunks),
            sample_rate=self.sample_rate,
            elapsed_ms=elapsed,
            voice_id=voice or "tone-fallback",
        )
