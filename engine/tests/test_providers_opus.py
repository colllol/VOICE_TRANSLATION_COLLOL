"""Kiểm tra OpusMt: registry ưu tiên, supports(), và dịch thật nếu có model.

Test dịch thật chỉ chạy khi LV_TEST_HEAVY=1 (nạp model ~vài giây, cần mạng/ổ đĩa).
"""

from __future__ import annotations

import os

import pytest

from livevoice_engine.config import Settings
from livevoice_engine.providers.registry import ProviderRegistry


def test_registry_prefers_opus_when_heavy_allowed() -> None:
    pytest.importorskip("transformers", reason="cần extras NMT để dựng provider thật")
    s = Settings()
    s.mt_provider = "opus"
    s.allow_heavy = True
    reg = ProviderRegistry(s)
    mt = reg._mt()
    assert mt.name == "opus-mt", f"mong đợi opus-mt, nhận {mt.name!r}"


def test_registry_falls_back_when_transformers_missing(monkeypatch: pytest.MonkeyPatch) -> None:
    """Thiếu extras NMT thì phải hạ cấp lúc khởi động, không đợi câu nói đầu tiên."""
    import builtins

    from livevoice_engine.providers import opus_mt as opus_mod

    real_import = builtins.__import__

    def deny_transformers(name: str, *args: object, **kwargs: object):
        if name == "transformers" or name.startswith("transformers."):
            raise ModuleNotFoundError("No module named 'transformers'")
        return real_import(name, *args, **kwargs)

    monkeypatch.setattr(builtins, "__import__", deny_transformers)
    monkeypatch.setattr(opus_mod, "plan_route", opus_mod.plan_route)  # giữ nguyên

    s = Settings()
    s.mt_provider = "auto"
    s.allow_heavy = True
    reg = ProviderRegistry(s)
    mt = reg._mt()
    assert mt.name != "opus-mt"
    assert any("opus-mt" in line for line in reg.fallbacks), reg.fallbacks


def test_opus_supports_common_pairs_without_loading_model() -> None:
    from livevoice_engine.providers.opus_mt import OpusMt

    mt = OpusMt()
    assert mt.supports("en", "vi")
    assert mt.supports("vi-VN", "en-US")  # chuẩn hoá BCP-47 -> 2 ký tự
    # vi->de không có model trực tiếp nhưng có đủ hai chặng qua tiếng Anh, nên
    # vẫn nhận — đó là định tuyến pivot, không phải model trực tiếp.
    assert mt.supports("vi", "de")
    assert not mt.supports("vi", "fr")  # ngoài bộ 6 ngôn ngữ của dự án


def test_opus_empty_and_same_lang_short_circuit() -> None:
    from livevoice_engine.providers.opus_mt import OpusMt

    mt = OpusMt()
    assert mt.translate("", "en", "vi").text == ""
    same = mt.translate("xin chào", "vi", "vi-VN")
    assert same.text == "xin chào"
    assert same.elapsed_ms == 0


def test_opus_pivot_chains_two_hops_and_direct_uses_one() -> None:
    """Định tuyến phải đúng chặng — kiểm được mà không cần tải model nào.

    Thay `_translate_pair` bằng hàm giả: nếu lớp gọi sai chặng, chuỗi kết quả và
    danh sách lời gọi sẽ lộ ra ngay, không phải chờ tải model vài trăm MB.
    """
    import threading

    from livevoice_engine.providers.opus_mt import OpusMt

    def make() -> tuple[OpusMt, list[tuple[str, str]]]:
        mt = object.__new__(OpusMt)
        mt._lock = threading.Lock()  # type: ignore[attr-defined]
        calls: list[tuple[str, str]] = []

        def fake(text: str, src: str, tgt: str) -> str:
            calls.append((src, tgt))
            return f"{tgt}<{text}>"

        mt._translate_pair = fake  # type: ignore[method-assign]
        return mt, calls

    mt, calls = make()
    direct = mt.translate("hello", "en", "vi")
    assert calls == [("en", "vi")]
    assert direct.text == "vi<hello>"

    mt2, calls2 = make()
    pivoted = mt2.translate("xin chào", "vi", "de")
    assert calls2 == [("vi", "en"), ("en", "de")]
    assert pivoted.text == "de<en<xin chào>>"
    assert (pivoted.src_lang, pivoted.tgt_lang) == ("vi", "de")


@pytest.mark.skipif(os.environ.get("LV_TEST_HEAVY") != "1", reason="cần nạp model OPUS-MT thật")
def test_opus_translates_en_to_vi_real() -> None:
    from livevoice_engine.providers.opus_mt import OpusMt

    mt = OpusMt()
    out = mt.translate("Hello, can you hear me clearly now?", "en", "vi")
    assert out.text.strip()
    assert out.text != "Hello, can you hear me clearly now?"
    assert out.elapsed_ms >= 0
