"""Kiểm tra provider TTS: Google (cần key -> raise) và Edge (mạng -> skip)."""

from __future__ import annotations

import os

import pytest

from livevoice_engine.providers.base import ProviderUnavailable, TtsResult


def test_google_requires_credentials(monkeypatch: pytest.MonkeyPatch) -> None:
    """Không có GOOGLE_APPLICATION_CREDENTIALS -> GoogleTts phải raise."""
    monkeypatch.delenv("GOOGLE_APPLICATION_CREDENTIALS", raising=False)
    from livevoice_engine.providers.gcloud_tts import GoogleTts

    with pytest.raises(ProviderUnavailable):
        GoogleTts()


def test_edge_tts_returns_pcm_24k() -> None:
    """TTS edge trả PCM s16le 24 kHz; bỏ qua khi mạng/dịch vụ không sẵn sàng."""
    pytest.importorskip("edge_tts")
    pytest.importorskip("av")
    if not os.environ.get("LV_TEST_NET"):
        pytest.skip("đặt LV_TEST_NET=1 để chạy kiểm tra gọi mạng edge-tts")

    from livevoice_engine.providers.edge_tts import EdgeTts

    try:
        tts = EdgeTts()
    except ProviderUnavailable as exc:
        pytest.skip(str(exc))
    try:
        result = tts.synthesize("Hello there.", "en")
    except ProviderUnavailable as exc:
        pytest.skip(f"edge-tts không khả dụng: {exc}")

    assert isinstance(result, TtsResult)
    assert result.sample_rate == 24000
    assert len(result.pcm) > 0
    assert len(result.pcm) % 2 == 0
    assert result.voice_id


def test_registry_tts_chain_prefers_edge_without_google(monkeypatch: pytest.MonkeyPatch) -> None:
    """`auto` không có key Google -> hạ xuống edge-tts, ghi fallback."""
    monkeypatch.delenv("GOOGLE_APPLICATION_CREDENTIALS", raising=False)
    pytest.importorskip("edge_tts")
    pytest.importorskip("av")

    from livevoice_engine.config import Settings
    from livevoice_engine.providers.edge_tts import EdgeTts
    from livevoice_engine.providers.registry import ProviderRegistry

    reg = ProviderRegistry(Settings(tts_provider="auto"))
    tts = reg._tts()
    assert isinstance(tts, EdgeTts)
    assert any("google-tts -> edge" in f for f in reg.fallbacks)


def test_registry_tts_explicit_google_unavailable(monkeypatch: pytest.MonkeyPatch) -> None:
    """Ép `google` mà thiếu key -> phải trả UnavailableProvider (fail-closed)."""
    monkeypatch.delenv("GOOGLE_APPLICATION_CREDENTIALS", raising=False)

    from livevoice_engine.config import Settings
    from livevoice_engine.providers.fake import UnavailableProvider
    from livevoice_engine.providers.registry import ProviderRegistry

    reg = ProviderRegistry(Settings(tts_provider="google"))
    tts = reg._tts()
    assert isinstance(tts, UnavailableProvider)