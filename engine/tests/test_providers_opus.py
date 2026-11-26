"""Kiểm tra OpusMt: registry ưu tiên, supports(), và dịch thật nếu có model.

Test dịch thật chỉ chạy khi LV_TEST_HEAVY=1 (nạp model ~vài giây, cần mạng/ổ đĩa).
"""

from __future__ import annotations

import os

import pytest

from livevoice_engine.config import Settings
from livevoice_engine.providers.registry import ProviderRegistry


def test_registry_prefers_opus_when_heavy_allowed() -> None:
    s = Settings()
    s.mt_provider = "opus"
    s.allow_heavy = True
    reg = ProviderRegistry(s)
    mt = reg._mt()
    assert mt.name == "opus-mt", f"mong đợi opus-mt, nhận {mt.name!r}"


def test_opus_supports_common_pairs_without_loading_model() -> None:
    from livevoice_engine.providers.opus_mt import OpusMt

    mt = OpusMt()
    assert mt.supports("en", "vi")
    assert mt.supports("vi-VN", "en-US")  # chuẩn hoá BCP-47 -> 2 ký tự
    assert not mt.supports("vi", "de")  # không có model OPUS-MT cho cặp này


def test_opus_empty_and_same_lang_short_circuit() -> None:
    from livevoice_engine.providers.opus_mt import OpusMt

    mt = OpusMt()
    assert mt.translate("", "en", "vi").text == ""
    same = mt.translate("xin chào", "vi", "vi-VN")
    assert same.text == "xin chào"
    assert same.elapsed_ms == 0


@pytest.mark.skipif(os.environ.get("LV_TEST_HEAVY") != "1", reason="cần nạp model OPUS-MT thật")
def test_opus_translates_en_to_vi_real() -> None:
    from livevoice_engine.providers.opus_mt import OpusMt

    mt = OpusMt()
    out = mt.translate("Hello, can you hear me clearly now?", "en", "vi")
    assert out.text.strip()
    assert out.text != "Hello, can you hear me clearly now?"
    assert out.elapsed_ms >= 0
