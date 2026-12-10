"""Định tuyến model ASR theo ngôn ngữ nguồn.

Không nạp model thật: ``LanguageRoutedAsr`` chỉ phụ thuộc giao diện ``transcribe``
nên thay bằng stub để kiểm đúng nhánh chọn model và nhánh hạ cấp.
"""

from __future__ import annotations

from livevoice_engine.config import Settings
from livevoice_engine.providers.base import AsrResult
from livevoice_engine.providers.whisper import LanguageRoutedAsr


class StubAsr:
    name = "stub"

    def __init__(self, label: str, fail: bool = False) -> None:
        self.label = label
        self.fail = fail
        self.calls: list[str | None] = []

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        self.calls.append(lang)
        if self.fail:
            raise RuntimeError("model riêng hỏng")
        return AsrResult(text=self.label, lang=lang or "auto", confidence=1.0, elapsed_ms=0)


def _router(general: StubAsr, vi: StubAsr) -> LanguageRoutedAsr:
    router = LanguageRoutedAsr(
        general=general,  # type: ignore[arg-type]
        vi_model="vi-model",
        compute_type="int8",
    )
    router._vi = vi  # type: ignore[assignment]
    return router


def test_vietnamese_source_uses_dedicated_model():
    general = StubAsr("general")
    vi = StubAsr("vi")
    router = _router(general, vi)

    out = router.transcribe(b"\x00\x00", 16_000, "vi")

    assert out.text == "vi"
    assert vi.calls == ["vi"]
    assert general.calls == []


def test_other_languages_keep_general_model():
    general = StubAsr("general")
    vi = StubAsr("vi")
    router = _router(general, vi)

    for code in ("en", "zh", None, "auto"):
        assert router.transcribe(b"\x00\x00", 16_000, code).text == "general"

    assert vi.calls == []
    assert general.calls == ["en", "zh", None, "auto"]


def test_region_code_still_routes_to_vietnamese():
    general = StubAsr("general")
    vi = StubAsr("vi")
    router = _router(general, vi)

    assert router.transcribe(b"\x00\x00", 16_000, "vi-VN").text == "vi"


def test_vi_model_failure_falls_back_and_is_reported_once():
    general = StubAsr("general")
    vi = StubAsr("vi", fail=True)
    router = _router(general, vi)

    first = router.transcribe(b"\x00\x00", 16_000, "vi")
    second = router.transcribe(b"\x00\x00", 16_000, "vi")

    assert first.text == "general"
    assert second.text == "general"
    assert "vi model -> general" in router.fallback_reason
    # Chỉ ghi một lần để /health không phình theo số câu.
    assert router.fallback_reason.count("vi model -> general") == 1


def test_default_settings_do_not_route(monkeypatch):
    monkeypatch.delenv("LV_ASR_MODEL_VI", raising=False)
    assert Settings().effective_asr_model_vi() == ""


def test_vi_model_env_is_read(monkeypatch):
    monkeypatch.setenv("LV_ASR_MODEL_VI", " PhoWhisper-small-ct2 ")
    assert Settings().effective_asr_model_vi() == "PhoWhisper-small-ct2"
