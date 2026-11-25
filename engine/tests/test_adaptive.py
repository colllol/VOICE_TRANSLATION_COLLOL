"""AdaptiveController: hạ/nâng tier, và nối vào LaneWorker (metrics có `tier`)."""

from __future__ import annotations

import asyncio
import time

from livevoice_engine.adaptive.controller import (
    ASR_MODEL_BY_TIER,
    TIERS,
    AdaptiveController,
)
from livevoice_engine.config import Settings
from livevoice_engine.pipeline.orchestrator import LaneWorker
from livevoice_engine.pipeline.segmenter import Utterance
from livevoice_engine.providers.base import AsrResult, ProviderSet
from livevoice_engine.providers.fake import FakeMt, FakeTts, FakeVad


def test_downgrades_when_over_budget():
    # budget 100 -> downgrade_ms 115
    ctl = AdaptiveController(budget_ms=100)
    assert ctl.tier == "balanced"
    tiers = [ctl.observe(200, 200) for _ in range(3)]
    assert tiers[:2] == ["balanced", "balanced"]  # cần >=3 mẫu mới quyết
    assert tiers[-1] == "fast"


def test_stays_at_fast_floor():
    ctl = AdaptiveController(budget_ms=100)
    for _ in range(3):
        ctl.observe(500, 200)
    assert ctl.tier == "fast"
    # tiếp tục chậm cũng không tụt dưới "fast"
    for _ in range(5):
        ctl.observe(900, 200)
    assert ctl.tier == "fast"


def test_upgrades_only_when_window_full():
    # budget 100 -> upgrade_ms 50; window mặc định 8
    ctl = AdaptiveController(budget_ms=100)
    results = [ctl.observe(10, 200) for _ in range(7)]
    assert all(t == "balanced" for t in results)  # chưa đầy window -> không nâng
    assert ctl.observe(10, 200) == "accurate"  # mẫu thứ 8 -> nâng


def test_asr_model_by_tier():
    ctl = AdaptiveController(budget_ms=900)
    assert ctl.asr_model() == ASR_MODEL_BY_TIER["balanced"]
    assert set(ASR_MODEL_BY_TIER.values()) == {"tiny", "base", "small"}
    assert TIERS == ("fast", "balanced", "accurate")


class _SlowAsr:
    name = "slow-asr"

    def __init__(self, delay_s: float = 0.15) -> None:
        self.delay_s = delay_s

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        time.sleep(self.delay_s)
        return AsrResult(text="hello world", lang="en", confidence=0.9, elapsed_ms=int(self.delay_s * 1000))


def _worker(asr, budget_ms: int):
    emitted: list[dict] = []
    metric_msgs: list[dict] = []
    providers = ProviderSet(vad=FakeVad(), asr=asr, mt=FakeMt(), tts=FakeTts())
    worker = LaneWorker(
        lane="in",
        session_id="s1",
        src_lang="en",
        tgt_lang="vi",
        providers=providers,
        settings=Settings(budget_ms=budget_ms),
        queue=asyncio.Queue(),
        emit=emitted.append,
        on_metric=metric_msgs.append,
        on_utterance_done=lambda: None,
    )
    return worker, emitted, metric_msgs


def _utt() -> Utterance:
    return Utterance(pcm=b"\x00\x00" * 320 * 10, t_start_ms=0, t_end_ms=200, frames=10)


def test_metrics_carries_tier():
    worker, emitted, metric_msgs = _worker(_SlowAsr(0.0), budget_ms=900)
    worker.process(_utt())
    assert len(metric_msgs) == 1
    msg = metric_msgs[0]
    assert msg["type"] == "metrics"
    assert msg["tier"] in TIERS
    # một mẫu duy nhất -> vẫn ở balanced
    assert msg["tier"] == "balanced"
    assert any(m["type"] == "metrics" for m in emitted)


def test_slow_asr_downgrades_tier_in_pipeline():
    # budget 100 -> downgrade_ms 115; ASR 150ms + audio 200ms >> ngưỡng
    worker, _emitted, metric_msgs = _worker(_SlowAsr(0.15), budget_ms=100)
    for _ in range(3):
        worker.process(_utt())
    assert [m["tier"] for m in metric_msgs] == ["balanced", "balanced", "fast"]
    assert worker.adaptive.tier == "fast"