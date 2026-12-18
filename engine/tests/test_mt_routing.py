"""Định tuyến MT: cặp vi<->en đi EnViT5, các cặp khác giữ provider cũ.

Không nạp model thật: thay ``_translate_pair`` bằng hàm giả để kiểm đúng nhánh chọn
provider, nhánh chuyển tiếp và nhánh hạ cấp khi model EnViT5 hỏng.
"""

from __future__ import annotations

from livevoice_engine.config import Settings
from livevoice_engine.providers.base import MtResult
from livevoice_engine.providers.envit5 import EnViT5Mt
from livevoice_engine.providers.fake import FakeMt
from livevoice_engine.providers.registry import ProviderRegistry


class StubMt:
    name = "stub-mt"

    def __init__(self) -> None:
        self.calls: list[tuple[str, str, str]] = []

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        return True

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        self.calls.append((text, src_lang, tgt_lang))
        return MtResult(text=f"fb:{text}", src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=1)


def _router(monkeypatch, fail: bool = False) -> tuple[EnViT5Mt, StubMt]:
    fallback = StubMt()
    router = EnViT5Mt(fallback=fallback)  # type: ignore[arg-type]

    def fake_pair(text: str, src: str, tgt: str) -> str:
        if fail:
            raise RuntimeError("không nạp được model")
        return f"ev:{src}->{tgt}:{text}"

    monkeypatch.setattr(router, "_translate_pair", fake_pair)
    return router, fallback


def test_vietnamese_to_english_uses_envit5(monkeypatch):
    router, fallback = _router(monkeypatch)

    out = router.translate("Xin chào", "vi", "en")

    assert out.text == "ev:vi->en:Xin chào"
    assert fallback.calls == []


def test_english_to_vietnamese_uses_envit5(monkeypatch):
    router, fallback = _router(monkeypatch)

    out = router.translate("Hello", "en-US", "vi-VN")

    assert out.text == "ev:en->vi:Hello"
    assert fallback.calls == []


def test_other_pairs_delegate_to_fallback(monkeypatch):
    router, fallback = _router(monkeypatch)

    for src, tgt in (("vi", "de"), ("zh", "ja"), ("en", "ko")):
        assert router.translate("câu", src, tgt).text == "fb:câu"

    assert len(fallback.calls) == 3


def test_empty_and_same_language_delegate_without_loading(monkeypatch):
    router, fallback = _router(monkeypatch)

    assert router.translate("   ", "vi", "en").text == "fb:   "
    assert router.translate("same", "vi", "vi").text == "fb:same"
    assert router._mdl is None


def test_envit5_failure_falls_back_and_is_reported_once(monkeypatch):
    router, fallback = _router(monkeypatch, fail=True)

    first = router.translate("Xin chào", "vi", "en")
    second = router.translate("Tạm biệt", "vi", "en")

    assert first.text == "fb:Xin chào"
    assert second.text == "fb:Tạm biệt"
    assert "envit5 -> stub-mt" in router.fallback_reason
    assert router.fallback_reason.count("envit5 -> stub-mt") == 1


def test_supports_covers_vietnamese_english_even_if_fallback_does_not():
    class NarrowMt(StubMt):
        def supports(self, src_lang: str, tgt_lang: str) -> bool:
            return False

    router = EnViT5Mt(fallback=NarrowMt())  # type: ignore[arg-type]

    assert router.supports("vi", "en") is True
    assert router.supports("en", "vi") is True
    assert router.supports("vi", "de") is False


def test_default_settings_do_not_enable_envit5(monkeypatch):
    monkeypatch.delenv("LV_MT_VI_EN", raising=False)
    assert Settings().mt_vi_en == ""


def test_envit5_env_is_read_and_normalized(monkeypatch):
    monkeypatch.setenv("LV_MT_VI_EN", " EnViT5 ")
    assert Settings().mt_vi_en == "envit5"


# -- NLLB ra khỏi chuỗi mặc định (2026-12-13) --------------------------------
# NLLB-200 distilled-600M là cc-by-nc-4.0 (xác minh qua HF API), trái với ADR-007
# vốn đã loại nó khỏi baseline. Từ nay nó chỉ còn khi người dùng đặt LV_MT=nllb.


def test_auto_chain_never_offers_nllb():
    reg = ProviderRegistry(Settings(mt_provider="auto", allow_heavy=False))

    mt = reg._mt()

    assert not any("nllb" in f for f in reg.fallbacks), reg.fallbacks
    assert isinstance(mt, FakeMt), mt.name


def test_explicit_nllb_is_labelled_noncommercial(monkeypatch):
    """Không nạp model thật (600M, tải từ HF): chỉ kiểm nhãn giấy phép ở /health."""
    from livevoice_engine.providers import nllb as nllb_mod

    class StubNllb:
        name = "nllb:stub"

        def __init__(self, model: str = "", **_kw: object) -> None:
            self.model = model

        def supports(self, src_lang: str, tgt_lang: str) -> bool:
            return True

    monkeypatch.setattr(nllb_mod, "NllbMt", StubNllb)
    reg = ProviderRegistry(Settings(mt_provider="nllb", allow_heavy=True))

    mt = reg._mt()

    assert mt.name == "nllb:stub"
    labels = [f for f in reg.fallbacks if "cc-by-nc-4.0" in f]
    assert len(labels) == 1, reg.fallbacks


def test_mt_model_default_is_empty(monkeypatch):
    monkeypatch.delenv("LV_MT_MODEL", raising=False)
    assert Settings().mt_model == ""