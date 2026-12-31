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
    opus_ct2_dir: str = field(default_factory=lambda: _env('LV_OPUS_CT2_DIR', ''))
    # beam cho OpusCt2. Đo 6 fixture (vòng 4): beam 1 nhanh nhất; beam 2 sửa
    # vi_02 ("scheduled" -> "has been moved") và vi_03 ("Send me..." -> "Please send me..."),
    # chậm hơn ~10–20 ms/câu. Có thể đặt 1 để lấy tốc độ tối đa.
    mt_beam_size: int = field(default_factory=lambda: _env_int('LV_MT_BEAM', 2))
    tts_provider: str = field(default_factory=lambda: _env("LV_TTS", "auto"))
    # V3 là cấu hình A/B riêng; không tự đổi đường ASR đã đo trên VIVOS.
    streaming: bool = field(default_factory=lambda: _env_bool("LV_STREAMING", False))
    piper_en: str = field(default_factory=lambda: _env("LV_PIPER_EN", ""))
    piper_vi: str = field(default_factory=lambda: _env("LV_PIPER_VI", ""))
    # Thư mục giọng Piper bổ sung (vd ko/de) tải ở bước chọn model của
    # installer hoặc mục Cài đặt. Để trống = chỉ vi/en như trước.
    piper_voice_dir: str = field(default_factory=lambda: _env("LV_PIPER_VOICE_DIR", ""))
    glossary_path: str = field(default_factory=lambda: _env("LV_GLOSSARY", ""))
    guard_voice: bool = field(default_factory=lambda: _env_bool("LV_GUARD_VOICE", True))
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
    # Model chuyên cho tiếng Anh, dùng khi ngôn ngữ nguồn là ``en``. Để trống = dùng
    # chung ``asr_model`` như trước, nên mặc định không đổi hành vi.
    #
    # Vì sao cần: bản ``<size>.en`` chỉ giải mã tiếng Anh nên nhỏ và nhanh hơn bản đa
    # ngữ cùng cỡ. Đo trực tiếp trên 3 fixture ``en_01..03`` (int8, beam 1, CPU 8 lõi,
    # lặp 3): ``tiny.en`` median 545–615 ms so với ``base`` 952–1018 ms, văn bản đều
    # khớp kỳ vọng (en_02 chỉ lệch ``3 o'clock`` thay vì ``three o'clock``). Fixture là
    # audio TTS giọng sạch nên chỉ dùng để so model với nhau, không khẳng định chất
    # lượng trên giọng người thật. Script cài đặt Windows đặt biến này; người dùng
    # tắt bằng cách để trống (khởi động lại không kèm biến).
    asr_model_en: str = field(default_factory=lambda: _env("LV_ASR_MODEL_EN", ""))
    # Beam search riêng cho nhánh tiếng Việt. Đo trên ``vi_02``/``vi_03`` (PhoWhisper-base,
    # int8, CPU 8 lõi): beam=1 giải mã 858/1011 ms nhưng **nuốt mất từ đầu câu**
    # ("cuộc họp" -> "học"); beam=2 tốn thêm ~150/54 ms và trả lại đúng từ đầu. Beam=5
    # không tốt hơn beam=2 mà chậm hơn, nên 2 là mức đủ.
    asr_beam_size_vi: int = field(default_factory=lambda: _env_int("LV_ASR_BEAM_VI", 2))
    # tinyasr (Rust, INT4, Apache-2.0) làm provider ASR riêng cho tiếng Việt.
    # Đo trên 10 câu mic thật (2026-12-30): CER 0,1389 / median 590 ms so với
    # 0,2680 / 570 ms của asr-pho-tiny (giảm 48,2% CER). Mặc định TẮT — cần bật
    # tường minh và chỉ dùng khi đã có DLL + model vi.tzf trên máy, nên bản đã
    # phát hành không đổi hành vi nếu thiếu asset.
    asr_vi_tinyasr: bool = field(default_factory=lambda: _env_bool("LV_ASR_VI_TINYASR", False))
    asr_vi_tinyasr_dll: str = field(default_factory=lambda: _env("LV_ASR_VI_TINYASR_DLL", ""))
    asr_vi_tinyasr_model: str = field(default_factory=lambda: _env("LV_ASR_VI_TINYASR_MODEL", ""))
    # Optional latency profile. Empty keeps the accuracy-first defaults above.
    speed_profile: str = field(default_factory=lambda: _env("LV_SPEED_PROFILE", "").strip().lower())

    def effective_asr_model(self) -> str:
        """Return the configured model, with an explicit opt-in fast profile."""
        if self.speed_profile == "fast" and os.environ.get("LV_ASR_MODEL", "").strip() == "":
            return "base"
        return self.asr_model

    def effective_asr_model_vi(self) -> str:
        """Model riêng cho tiếng Việt; rỗng nghĩa là không định tuyến.

        Giữ auto-route của profile ``fast`` tới ``diepho/PhoWhisper-base-ct2`` khi
        ``LV_ASR_MODEL_VI`` rỗng. Đo lại 2026-12-13 dưới đúng điều kiện engine (Silero +
        Segmenter hangover 250 ms, pre-roll 200 ms, beam 2, int8 — xem
        ``test/quality/asr_phowhisper_small_vs_base.json``) thấy bản ``base`` thua ở
        ``vi_01`` (WER 0,8889 so với 0,7778 của bản small) và bịa ``và hẹn gặp lại``,
        nhưng **đường thay thế không phải là bản small mà là whisper ``base`` đa ngữ**:
        đo bổ sung (.dsh-tmp/asr_base_multilingual_check.json) bản đó ra WER 0,7000 ở
        ``vi_02`` (``dựa sáng 3 giờ chụy máy``) so với 0,1000 của PhoWhisper-base. Bỏ
        auto-route làm chất lượng tiếng Việt tệ hơn đáng kể với cùng độ trễ (~0,9 s).

        PhoWhisper-small đúng hơn nhưng giải mã ~2,7–3,1 s (gấp ~3 lần) nên không dùng
        được cho mục tiêu ≤1 s. ``vi_01`` sai do VAD cắt cụm đầu còn 1,00 s, không phải
        do chọn model — đó là việc của ngưỡng hangover/min-speech.
        """
        explicit = self.asr_model_vi.strip()
        if explicit:
            return explicit
        if (
            self.speed_profile == "fast"
            and os.environ.get("LV_ASR_MODEL", "").strip() == ""
        ):
            return "diepho/PhoWhisper-base-ct2"
        return ""

    def effective_asr_model_en(self) -> str:
        """Model riêng cho tiếng Anh; rỗng nghĩa là không định tuyến.

        Chỉ tôn trọng ``LV_ASR_MODEL_EN`` tường minh — không tự route theo
        ``speed_profile`` như tiếng Việt, vì ``tiny.en`` là lựa chọn đánh đổi
        tốc độ lấy chất lượng mà người vận hành phải chọn có ý thức (xem ghi
        chú ở ``asr_model_en``).
        """
        return self.asr_model_en.strip()

    def effective_mt_max_new_tokens(self) -> int:
        """Bound short fast-profile translations without changing normal defaults."""
        return 128 if self.speed_profile == "fast" else 256
    # `LV_MT_MODEL` chỉ có nghĩa với nhánh LV_MT=nllb. Mặc định để trống: NLLB là
    # cc-by-nc-4.0 (phi thương mại) nên không được nằm trong chuỗi dự phòng — xem
    # ADR-007 §2 và THIRD-PARTY-NOTICES.md.
    mt_model: str = field(default_factory=lambda: _env("LV_MT_MODEL", ""))
    # Cặp dịch bổ sung qua OPUS CT2 (vd ``en-zh,zh-en,ja-en,...``) — mỗi cặp cần
    # thư mục ``opus_ct2_dir/<pair>`` đủ 5 tệp. Để trống = chỉ vi<->en.
    opus_extra_pairs: str = field(default_factory=lambda: _env("LV_OPUS_EXTRA_PAIRS", ""))
    tts_voice: str = field(default_factory=lambda: _env("LV_TTS_VOICE", ""))
    tts_voice_out: str = field(default_factory=lambda: _env("LV_TTS_VOICE_OUT", ""))

    # Ngân sách độ trễ (ms) — Adaptive Controller hạ tier khi vượt
    budget_ms: int = field(default_factory=lambda: _env_int("LV_BUDGET_MS", 900))

    # VAD
    vad_threshold: float = field(default_factory=lambda: float(_env("LV_VAD_THRESHOLD", "0.5")))
    vad_hangover_ms: int = field(default_factory=lambda: _env_int("LV_VAD_HANGOVER_MS", 400))
    # Ngưỡng im lặng riêng cho cụm **chưa nói đủ** `vad_short_window_ms`: người nói hay
    # ngừng lấy hơi giữa câu ngắn, nếu giữ 400 ms thì cụm đầu bị cắt rời và whisper bịa
    # đuôi — đo trên `vi_01`: cắt 1,00 s ra `tranh chào và hẹn gặp lại.`.
    #
    # Mặc định TẮT vì giá phải trả đo được là quá đắt: với 600 ms, ba câu của WAV demo
    # (mỗi câu ~1,2 s, ngừng giữa câu ~400-500 ms) gộp thành **một** cụm — bản dịch tới
    # muộn hơn hẳn và `test_e2e_loopback::test_multiple_utterances` không còn đủ 2 cụm.
    # Đường đúng là giữ hangover 400 ms (đủ để `vi_01` thành một cụm) rồi bật knob này
    # khi biết chắc người nói ngắt hơi dài giữa câu.
    vad_short_boost_ms: int = field(
        default_factory=lambda: _env_int("LV_VAD_SHORT_BOOST_MS", 0)
    )
    vad_short_window_ms: int = field(
        default_factory=lambda: _env_int("LV_VAD_SHORT_WINDOW_MS", 1200)
    )
    vad_min_speech_ms: int = field(default_factory=lambda: _env_int("LV_VAD_MIN_SPEECH_MS", 200))
    vad_max_utterance_ms: int = field(
        default_factory=lambda: _env_int("LV_VAD_MAX_UTTERANCE_MS", 12000)
    )

    # Chữ tạm (streaming partial): giải mã phần đã nói trong lúc người kia vẫn nói.
    # Không có nó, bản dịch chỉ có thể tới sau khi câu kết thúc nên sàn độ trễ là
    # hangover + RTF × độ dài câu (đo được 1,5 s trên PC, 2,5 s với model `base`).
    #
    # Mặc định TẮT: đo trên PC cho thấy mỗi lượt giải mã 0,9 s audio tốn ~1,0 s CPU
    # (RTF ≈ 1,1 với `base` int8), nên lượt giải mã chỉ xong sau khi câu đã kết thúc
    # và bị huỷ — chữ tạm đầu tiên hiện ở ~1,8 s tính từ lúc bắt đầu nói, đồng thời
    # làm bản cuối chậm đi ~260 ms vì tranh CPU. Chỉ bật khi ASR là streaming thật
    # (sherpa-onnx/zipformer) hoặc chạy trên GPU.
    # Số mili-giây audio im lặng giữ lại **trước** khung được VAD coi là bắt đầu nói.
    # 40 ms (2 khung) là quá ngắn: Silero chỉ báo nói sau 1-3 khung nên phần đầu bị cắt
    # mất phụ âm đầu và ASR mất luôn tiếng đầu câu — đo trên ``vi_02``: mất "cuộc họp"
    # thành "học". 200 ms lấy lại được từ đầu mà không làm tăng độ trễ (audio đó đã có
    # trong buffer, chỉ là trước đây bị vứt đi).
    vad_pre_roll_ms: int = field(default_factory=lambda: _env_int("LV_VAD_PRE_ROLL_MS", 200))

    partial_enabled: bool = field(default_factory=lambda: _env_bool("LV_PARTIAL", False))
    # Rỗng = dùng lại chính model của bản cuối. Model riêng (ví dụ `tiny`) chạy
    # nhanh hơn nhưng trên tiếng Việt chữ tạm sai nhiều tới mức không dùng được.
    partial_model: str = field(default_factory=lambda: _env("LV_PARTIAL_MODEL", ""))
    # Nhịp gửi một lượt giải mã. Ngắn hơn thời gian giải mã thì các lượt sau bị bỏ
    # (không xếp hàng) — hằng số này chỉ là nhịp tối thiểu.
    partial_interval_ms: int = field(default_factory=lambda: _env_int("LV_PARTIAL_INTERVAL_MS", 400))
    partial_min_ms: int = field(default_factory=lambda: _env_int("LV_PARTIAL_MIN_MS", 900))
    # Ngữ cảnh bên phải bắt buộc trước khi một từ được chốt. Đây là tham số đánh
    # đổi duy nhất giữa "hiện sớm" và "chữ không bị đổi": 600 ms là mức nhỏ nhất
    # còn giữ được chuỗi từ chốt đơn điệu trên fixtures.
    partial_lag_ms: int = field(default_factory=lambda: _env_int("LV_PARTIAL_LAG_MS", 600))
    partial_max_window_ms: int = field(
        default_factory=lambda: _env_int("LV_PARTIAL_MAX_WINDOW_MS", 6000)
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

    def describe_asr_vi(self) -> str:
        """Nhãn cấu hình nhánh ASR tiếng Việt cho `/health`."""
        if self.asr_vi_tinyasr:
            return "tinyasr:vi"
        return self.effective_asr_model_vi() or "off"

    def describe(self) -> dict[str, str]:
        return {
            "vad": self.vad_provider,
            "asr": self.asr_provider,
            "mt": self.mt_provider,
            "tts": self.tts_provider,
            "budgetMs": str(self.budget_ms),
            "asrModel": self.effective_asr_model(),
            "asrModelVi": self.describe_asr_vi(),
            "asrModelEn": self.effective_asr_model_en() or "off",
            "mtViEn": self.mt_vi_en or "off",
            "speedProfile": self.speed_profile or "off",
            # "on" only when LV_HEAR_BASE/LV_HEAR_MODEL/LV_HEAR_KEY are all set.
            "hear": "on" if not self.streaming and self.hear_enabled() else "off",
            "streaming": "on" if self.streaming else "off",
            "warmup": "on" if self.warmup else "off",
        }


def load_settings() -> Settings:
    return Settings()
