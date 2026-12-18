from __future__ import annotations

from livevoice_engine.config import Settings


def test_default_speed_profile_preserves_accuracy_first_model(monkeypatch):
    monkeypatch.delenv("LV_SPEED_PROFILE", raising=False)
    monkeypatch.delenv("LV_ASR_MODEL", raising=False)
    s = Settings()
    assert s.speed_profile == ""
    assert s.effective_asr_model() == "small"
    assert s.effective_mt_max_new_tokens() == 256


def test_fast_profile_selects_base_only_when_model_not_explicit(monkeypatch):
    monkeypatch.setenv("LV_SPEED_PROFILE", "fast")
    monkeypatch.delenv("LV_ASR_MODEL", raising=False)
    s = Settings()
    assert s.effective_asr_model() == "base"
    assert s.effective_mt_max_new_tokens() == 128


def test_explicit_model_wins_over_fast_profile(monkeypatch):
    monkeypatch.setenv("LV_SPEED_PROFILE", "fast")
    monkeypatch.setenv("LV_ASR_MODEL", "tiny")
    s = Settings()
    assert s.effective_asr_model() == "tiny"
