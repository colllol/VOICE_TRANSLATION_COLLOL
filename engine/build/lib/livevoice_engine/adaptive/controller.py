"""Adaptive Controller — giữ e2e trong ngân sách bằng cách chọn tier.

Đo RTF thực tế của từng cụm; nếu trung bình trượt vượt ngưỡng thì hạ tier,
nếu dư nhiều thì nâng lại. Tier ảnh hưởng tới model ASR được yêu cầu.
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass

TIERS = ("fast", "balanced", "accurate")
ASR_MODEL_BY_TIER = {
    "fast": "tiny",
    "balanced": "base",
    "accurate": "small",
}


@dataclass(slots=True)
class TierState:
    tier: str = "balanced"
    samples: int = 0
    mean_e2e_ms: float = 0.0
    mean_rtf: float = 0.0


class AdaptiveController:
    def __init__(self, budget_ms: int = 900, window: int = 8, downgrade_ratio: float = 1.15) -> None:
        self.budget_ms = budget_ms
        self.downgrade_ms = budget_ms * downgrade_ratio
        self.upgrade_ms = budget_ms * 0.5
        self.window: deque[tuple[int, float]] = deque(maxlen=window)
        self.tier = "balanced"

    def observe(self, e2e_ms: int, audio_ms: int) -> str:
        rtf = (e2e_ms / audio_ms) if audio_ms > 0 else 1.0
        self.window.append((e2e_ms, rtf))
        if len(self.window) < 3:
            return self.tier

        mean_e2e = sum(e for e, _ in self.window) / len(self.window)
        if mean_e2e > self.downgrade_ms:
            idx = TIERS.index(self.tier)
            if idx > 0:
                self.tier = TIERS[idx - 1]
                self.window.clear()
        elif mean_e2e < self.upgrade_ms and self.tier != "accurate":
            # Chỉ nâng khi ổn định thật sự, tránh dao động
            if len(self.window) >= (self.window.maxlen or 0):
                idx = TIERS.index(self.tier)
                if idx < len(TIERS) - 1:
                    self.tier = TIERS[idx + 1]
                    self.window.clear()
        return self.tier

    def asr_model(self) -> str:
        return ASR_MODEL_BY_TIER[self.tier]

    def state(self) -> TierState:
        if not self.window:
            return TierState(tier=self.tier)
        mean_e2e = sum(e for e, _ in self.window) / len(self.window)
        mean_rtf = sum(r for _, r in self.window) / len(self.window)
        return TierState(
            tier=self.tier,
            samples=len(self.window),
            mean_e2e_ms=round(mean_e2e, 1),
            mean_rtf=round(mean_rtf, 3),
        )
