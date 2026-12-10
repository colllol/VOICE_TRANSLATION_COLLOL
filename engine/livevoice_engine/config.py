"""Cấu hình engine, đọc từ biến môi trường (tiền tố `LV_`)."""

from __future__ import annotations

import os
from dataclasses import dataclass, field


def _env(name: str, default: str) -> str:
    return os.environ.get(name, default)


def _env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    try:
        return int(raw)
    except ValueError:
        return default


def _env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


@dataclass(slots=True)
class Settings:
    """Tham số chạy engine. Mặc định an toàn cho máy không GPU."""

    host: str = field(default_factory=lambda: _env("LV_HOST", "0.0.0.0"))
    port: int = field(default_factory=lambda: _env_int("LV_PORT", 8765))

    # Tên provider: fake | silero | energy | faster-whisper | opus | nllb | google | edge | tone
    vad_provider: str = field(default_factory=lambda: _env("LV_VAD", "auto"))
    asr_provider: str = field(default_factory=lambda: _env("LV_ASR", "auto"))
    mt_provider: str = field(default_factory=lambda: _env("LV_MT", "auto"))
    tts_provider: str = field(default_factory=lambda: _env("LV_TTS", "auto"))
    # Provider riêng cho cặp vi<->en. ``envit5`` bọc provider MT hiện có và chỉ đổi hai
    # hướng Việt–Anh; mọi cặp khác vẫn đi đường cũ. Để trống = giữ nguyên hành vi.
    # Đo trên 3 câu fixture: chrF++ vi->en 0,5671 -> 0,6065; en->vi 0,3961 -> 0,6496.
    # EnViT5 là giấy phép openrail (có điều khoản hạn chế), nên là lựa chọn tùy chọn
    # chứ không bật mặc định như OPUS-MT (apache-2.0).
    mt_vi_en: str = field(default_factory=lambda: _env("LV_MT_VI_EN", "").strip().lower())

    # Optional one-request-per-utterance audio LLM (disabled unless all are set).
    hear_base: str = field(default_factory=lambda: _env("LV_HEAR_BASE", ""))
    hear_model: str = field(default_factory=lambda: _env("LV_HEAR_MODEL", ""))
    hear_key: str = field(default_factory=lambda: _env("LV_HEAR_KEY", ""))

    # Tinh chỉnh model
    asr_model: str = field(default_factory=lambda: _env("LV_ASR_MODEL", "small"))
    asr_compute_type: str = field(default_factory=lambda: _env("LV_ASR_COMPUTE", "int8"))
    # Model chuyên cho tiếng Việt, dùng khi ngôn ngữ nguồn là ``vi``. Để trống = dùng
    # chung ``asr_model`` như trước, nên mặc định không đổi hành vi.
    #
    # Vì sao cần: whisper đa ngữ nghe tiếng Việt kém hơn hẳn bản fine-tune cùng cỡ.
    # Trên 3 fixture ``vi_01..03`` (CTranslate2, cùng tham số giải mã) WER trung bình
    # ``small`` = 0,1303 còn ``PhoWhisper-small`` = 0,0000. Fixture là audio TTS nên con
    # số này chỉ để so hai model với nhau, không dùng để công bố chất lượng tuyệt đối.
    asr_model_vi: str = field(default_factory=lambda: _env("LV_ASR_MODEL_VI", ""))
    # Optional latency profile. Empty keeps the accuracy-first defaults above.
    speed_profile: str = field(default_factory=lambda: _env("LV_SPEED_PROFILE", "").strip().lower())

    def effective_asr_model(self) -> str:
        """Return the configured model, with an explicit opt-in fast profile."""
        if self.speed_profile == "fast" and os.environ.get("LV_ASR_MODEL", "").strip() == "":
            return "base"
        return self.asr_model

    def effective_asr_model_vi(self) -> str:
        """Model riêng cho tiếng Việt; rỗng nghĩa là không định tuyến."""
        return self.asr_model_vi.strip()

    def effective_mt_max_new_tokens(self) -> int:
        """Bound short fast-profile translations without changing normal defaults."""
        return 128 if self.speed_profile == "fast" else 256
    mt_model: str = field(
        default_factory=lambda: _env("LV_MT_MODEL", "facebook/nllb-200-distilled-600M")
    )
    tts_voice: str = field(default_factory=lambda: _env("LV_TTS_VOICE", ""))
    tts_voice_out: str = field(default_factory=lambda: _env("LV_TTS_VOICE_OUT", ""))

    # Ngân sách độ trễ (ms) — Adaptive Controller hạ tier khi vượt
    budget_ms: int = field(default_factory=lambda: _env_int("LV_BUDGET_MS", 900))

    # VAD
    vad_threshold: float = field(default_factory=lambda: float(_env("LV_VAD_THRESHOLD", "0.5")))
    vad_hangover_ms: int = field(default_factory=lambda: _env_int("LV_VAD_HANGOVER_MS", 240))
    vad_min_speech_ms: int = field(default_factory=lambda: _env_int("LV_VAD_MIN_SPEECH_MS", 200))
    vad_max_utterance_ms: int = field(
        default_factory=lambda: _env_int("LV_VAD_MAX_UTTERANCE_MS", 12000)
    )

    # Lưu trữ
    db_path: str = field(default_factory=lambda: _env("LV_DB_PATH", ""))

    # Cho phép chạy model thật (tải weights). Tắt để test nhanh.
    allow_heavy: bool = field(default_factory=lambda: _env_bool("LV_ALLOW_HEAVY", True))
    # Nạp sẵn model ngay khi engine khởi động. Lần nói đầu tiên hiện phải trả
    # giá nạp model (đo được ~3.4 s cho Marian), nên RTF của cụm đầu luôn xấu
    # hơn hẳn các cụm sau. Bật warmup đưa chi phí đó về lúc khởi động.
    warmup: bool = field(default_factory=lambda: _env_bool("LV_WARMUP", False))

    def hear_enabled(self) -> bool:
        """Audio-LLM path is on only when all three LV_HEAR_* are configured."""
        return bool(self.hear_base.strip() and self.hear_model.strip() and self.hear_key.strip())

    def describe(self) -> dict[str, str]:
        return {
            "vad": self.vad_provider,
            "asr": self.asr_provider,
            "mt": self.mt_provider,
            "tts": self.tts_provider,
            "budgetMs": str(self.budget_ms),
            "asrModel": self.effective_asr_model(),
            "asrModelVi": self.effective_asr_model_vi() or "off",
            "mtViEn": self.mt_vi_en or "off",
            "speedProfile": self.speed_profile or "off",
            # "on" only when LV_HEAR_BASE/LV_HEAR_MODEL/LV_HEAR_KEY are all set.
            "hear": "on" if self.hear_enabled() else "off",
            "warmup": "on" if self.warmup else "off",
        }


def load_settings() -> Settings:
    return Settings()
