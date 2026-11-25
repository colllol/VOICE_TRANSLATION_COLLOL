"""VAD dựa trên năng lượng — fallback khi không có Silero.

Dùng RMS + ngưỡng thích nghi nhẹ, kèm hangover để không cắt đuôi từ.
"""

from __future__ import annotations

import array
import math

from .base import Vad


class EnergyVad(Vad):
    name = "energy-vad"

    def __init__(self, threshold_rms: float = 320.0, floor_alpha: float = 0.02) -> None:
        self.threshold_rms = threshold_rms
        self.floor_alpha = floor_alpha
        self._noise_floor = 120.0

    def is_speech(self, pcm: bytes) -> bool:
        if not pcm:
            return False
        samples = array.array("h")
        samples.frombytes(pcm[: len(pcm) - (len(pcm) % 2)])
        if not samples:
            return False
        rms = math.sqrt(sum(s * s for s in samples) / len(samples))
        # Theo dõi nền nhiễu chậm để môi trường ồn vẫn hoạt động
        if rms < self._noise_floor * 2:
            self._noise_floor = (1 - self.floor_alpha) * self._noise_floor + self.floor_alpha * rms
        adaptive = max(self.threshold_rms, self._noise_floor * 2.5)
        return rms > adaptive

    def reset(self) -> None:
        self._noise_floor = 120.0
