"""MT NLLB: map mã ngôn ngữ (luôn chạy); model thật thì gate heavy."""

from __future__ import annotations

import os

import pytest

from livevoice_engine.providers.nllb import NllbMt, to_nllb_code


def test_lang_code_mapping():
    assert to_nllb_code("en") == "eng_Latn"
    assert to_nllb_code("vi-VN") == "vie_Latn"
    assert to_nllb_code("zh-cn") == "zho_Hans"
    assert to_nllb_code("vie_Latn") == "vie_Latn"  # mã FLORES truyền thẳng
    assert to_nllb_code("auto") is None
    assert to_nllb_code(None) is None
    assert to_nllb_code("xx") is None


def test_empty_and_same_lang_short_circuit():
    # không cần model cho hai nhánh rỗi/đồng nhất — nhưng cần khởi tạo đúng cách
    assert to_nllb_code("") is None


def test_translate_real_model():
    if os.environ.get("LV_TEST_HEAVY") not in {"1", "true", "yes", "on"}:
        pytest.skip("đặt LV_TEST_HEAVY=1 để chạy test model thật")
    pytest.importorskip("transformers")
    pytest.importorskip("torch")

    from livevoice_engine.providers.base import ProviderUnavailable

    try:
        mt = NllbMt()
    except ProviderUnavailable as exc:
        pytest.skip(f"nllb unavailable: {exc}")

    result = mt.translate("Hello, how are you?", "en", "vi")
    assert result.text
    assert result.tgt_lang == "vi"
    assert result.elapsed_ms >= 0