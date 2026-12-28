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


def _router(general: StubAsr, vi: StubAsr, en: StubAsr | None = None) -> LanguageRoutedAsr:
    router = LanguageRoutedAsr(
        general=general,  # type: ignore[arg-type]
        vi_model="vi-model",
        compute_type="int8",
        en_model="en-model" if en is not None else "",
    )
    router._vi = vi  # type: ignore[assignment]
    if en is not None:
        router._en = en  # type: ignore[assignment]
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

    for code in ("zh", None, "auto", "en"):
        assert router.transcribe(b"\x00\x00", 16_000, code).text == "general"

    assert vi.calls == []
    # Không cấu hình ``LV_ASR_MODEL_EN`` thì tiếng Anh vẫn đi model chung.
    assert general.calls == ["zh", None, "auto", "en"]


def test_english_source_uses_dedicated_model_words_and_region():
    general = StubAsr("general")
    vi = StubAsr("vi")
    en = StubAsr("en")
    router = _router(general, vi, en)

    assert router.transcribe(b"\x00\x00", 16_000, "en").text == "en"
    assert router.transcribe(b"\x00\x00", 16_000, "en-US").text == "en"
    assert en.calls == ["en", "en-US"]
    assert general.calls == [] and vi.calls == []
    assert router.name.endswith("|en:en-model")


def test_en_model_failure_falls_back_and_is_reported_once():
    general = StubAsr("general")
    en = StubAsr("en", fail=True)
    router = _router(general, StubAsr("vi"), en)

    assert router.transcribe(b"\x00\x00", 16_000, "en").text == "general"
    assert router.transcribe(b"\x00\x00", 16_000, "en").text == "general"
    assert "en model -> general" in router.fallback_reason
    assert router.fallback_reason.count("en model -> general") == 1


def test_en_transcribe_words_uses_dedicated_model():
    class WordStub(StubAsr):
        def transcribe_words(self, pcm, sample_rate, lang):
            self.calls.append(lang)
            return [(0.0, self.label)], self.label

    general = WordStub("general")
    en = WordStub("en")
    router = _router(general, StubAsr("vi"), en)
    words, text = router.transcribe_words(b"\x00\x00", 16_000, "en")
    assert (words, text) == ([(0.0, "en")], "en")
    assert general.calls == []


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
    monkeypatch.delenv("LV_ASR_MODEL_EN", raising=False)
    assert Settings().effective_asr_model_vi() == ""
    assert Settings().effective_asr_model_en() == ""


def test_en_model_env_is_read(monkeypatch):
    monkeypatch.setenv("LV_ASR_MODEL_EN", " Systran/faster-whisper-tiny.en ")
    assert Settings().effective_asr_model_en() == "Systran/faster-whisper-tiny.en"


def test_english_route_is_never_auto_enabled(monkeypatch):
    """``tiny.en`` là lựa chọn đánh đổi tốc độ/chất lượng: profile ``fast`` tự
    bật route tiếng Việt, nhưng không tự bật route tiếng Anh."""
    monkeypatch.delenv("LV_ASR_MODEL_EN", raising=False)
    assert Settings(speed_profile="fast").effective_asr_model_en() == ""


def test_vi_model_env_is_read(monkeypatch):
    monkeypatch.setenv("LV_ASR_MODEL_VI", " PhoWhisper-small-ct2 ")
    assert Settings().effective_asr_model_vi() == "PhoWhisper-small-ct2"


def test_fast_profile_auto_routes_vietnamese(monkeypatch):
    """Chốt quyết định đo ngày 2026-12-13.

    Profile ``fast`` tự dùng ``diepho/PhoWhisper-base-ct2`` cho nhánh ``vi``. Đo dưới
    đúng điều kiện engine (``test/quality/asr_phowhisper_small_vs_base.json``) bản ``base``
    thua ``vi_01`` và bịa thêm câu, nhưng bỏ auto-route thì nhánh ``vi`` rơi về whisper
    ``base`` đa ngữ — đo bổ sung (.dsh-tmp/asr_base_multilingual_check.json) ra WER 0,7000
    ở ``vi_02`` so với 0,1000 của PhoWhisper-base, cùng độ trễ ~0,9 s. Giữ auto-route.
    """
    monkeypatch.delenv("LV_ASR_MODEL_VI", raising=False)
    monkeypatch.delenv("LV_ASR_MODEL", raising=False)

    cfg = Settings(speed_profile="fast")

    assert cfg.effective_asr_model() == "base"
    assert cfg.effective_asr_model_vi() == "diepho/PhoWhisper-base-ct2"


def test_fast_profile_honours_explicit_vi_model(monkeypatch):
    monkeypatch.setenv("LV_ASR_MODEL_VI", "diepho/PhoWhisper-small-ct2")
    assert Settings(speed_profile="fast").effective_asr_model_vi() == "diepho/PhoWhisper-small-ct2"


def test_non_fast_profile_does_not_route_vietnamese(monkeypatch):
    monkeypatch.delenv("LV_ASR_MODEL_VI", raising=False)
    assert Settings().effective_asr_model_vi() == ""

