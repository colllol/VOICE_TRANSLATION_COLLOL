"""Kiểm tra phần *chọn việc cần chấm* của harness chất lượng — không cần model.

Vì sao tách riêng: `eval_quality.py` cần faster-whisper + transformers + tải model
mới chạy được, nên toàn bộ harness trước đây không có test nào — sai ma trận cặp
ngôn ngữ hay sai tham chiếu sẽ chỉ lộ ra khi ai đó chạy tay và đọc bảng. Ở đây chỉ
khẳng định những bất biến rẻ mà hay bị vi phạm: bộ cặp phải phủ đúng 6 ngôn ngữ,
mỗi câu phải có tham chiếu ở **mọi** ngôn ngữ đích, và cặp pivot phải được đánh dấu.
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
EVAL = REPO / "test" / "quality" / "eval_quality.py"

sys.path.insert(0, str(REPO / "engine"))

from livevoice_engine.langs import SUPPORTED_LANGS, plan_route  # noqa: E402
from livevoice_engine.providers.opus_mt import _KNOWN_PAIRS  # noqa: E402


@pytest.fixture(scope="module")
def harness():
    spec = importlib.util.spec_from_file_location("lv_eval_quality", EVAL)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_harness_uses_the_same_six_languages(harness) -> None:
    assert tuple(harness.LANGS) == SUPPORTED_LANGS


def test_every_case_has_a_reference_in_every_language(harness) -> None:
    by_name = {name: lang for name, lang, _ in harness.CASES}
    assert len(harness.CASES) == len(harness._CORPUS["sentences"]) * len(SUPPORTED_LANGS)
    for lang in SUPPORTED_LANGS:
        count = sum(1 for code in by_name.values() if code == lang)
        assert count == len(harness._CORPUS["sentences"]), lang


def test_star_matrix_is_direct_only_and_all_covers_pivots(harness) -> None:
    star = harness.select_pairs("star")
    everything = harness.select_pairs("all")
    assert len(star) == 10
    assert len(everything) == 30
    assert all("en" in pair for pair in star)
    assert all(plan_route(*pair, _KNOWN_PAIRS) is not None for pair in star)

    star_routes = {plan_route(*pair, _KNOWN_PAIRS)[0] for pair in star}
    all_routes = {plan_route(*pair, _KNOWN_PAIRS)[0] for pair in everything}
    assert star_routes == {"direct"}
    assert all_routes == {"direct", "pivot"}


def test_wer_and_chrf_helpers_still_behave(harness) -> None:
    assert harness.wer_score("hello world", "hello world")["wer"] == 0.0
    assert harness.wer_score("hello there", "hello world")["sub"] == 1
    assert harness.chrf_plus_plus("xin chào", "xin chào") == 1.0
    assert harness.chrf_plus_plus("hoàn toàn khác", "xin chào") < 0.2
