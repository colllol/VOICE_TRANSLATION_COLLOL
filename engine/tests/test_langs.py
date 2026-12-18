from __future__ import annotations

import json
from pathlib import Path

from livevoice_engine.langs import (
    LANG_NAMES,
    SUPPORTED_LANGS,
    all_ordered_pairs,
    is_supported,
    normalize,
    plan_route,
    validate_session_langs,
)
from livevoice_engine.providers.opus_mt import _KNOWN_PAIRS

CORPUS = Path(__file__).resolve().parents[2] / "test" / "quality" / "lang_cases.json"


def test_registry_has_exact_six_languages() -> None:
    assert SUPPORTED_LANGS == ("vi", "en", "zh", "ja", "ko", "de")
    assert tuple(LANG_NAMES) == SUPPORTED_LANGS
    assert len(all_ordered_pairs()) == 30


def test_normalize_and_support() -> None:
    assert normalize(" vi-VN ") == "vi"
    assert normalize("ZH_cn") == "zh"
    assert normalize("auto") == ""
    assert normalize(None) == ""
    assert all(is_supported(code) for code in SUPPORTED_LANGS)
    assert not is_supported("fr")


def test_opus_direct_and_pivot_routes() -> None:
    assert plan_route("en", "de", _KNOWN_PAIRS) == ("direct", (("en", "de"),))
    assert plan_route("vi", "de", _KNOWN_PAIRS) == (
        "pivot",
        (("vi", "en"), ("en", "de")),
    )
    assert plan_route("ja-JP", "ko-KR", _KNOWN_PAIRS)[0] == "pivot"
    assert plan_route("fr", "de", _KNOWN_PAIRS) is None


def test_session_language_validation() -> None:
    assert validate_session_langs("vi-VN", "de-DE") is None
    assert validate_session_langs("auto", "de", "in") is None
    assert validate_session_langs("auto", "de", "both") is not None
    assert validate_session_langs("fr", "de") is not None
    assert validate_session_langs("vi", "fr") is not None


def test_every_supported_pair_is_translatable_without_a_gap() -> None:
    """Không cặp nào trong bộ 6 bị bỏ trống: hoặc direct, hoặc pivot, không None."""
    missing = [p for p in all_ordered_pairs() if plan_route(*p, _KNOWN_PAIRS) is None]
    assert not missing, f"cặp không dịch được: {missing}"


def test_quality_corpus_covers_exactly_the_supported_languages() -> None:
    """Corpus chấm chất lượng phải phủ đúng bộ 6 — đây là chỗ dễ lệch nhất."""
    corpus = json.loads(CORPUS.read_text(encoding="utf-8"))
    assert tuple(corpus["languages"]) == SUPPORTED_LANGS
    for sentence in corpus["sentences"]:
        for code in SUPPORTED_LANGS:
            value = sentence.get(code)
            assert isinstance(value, str) and value.strip(), f"{sentence.get('id')}/{code} rỗng"
