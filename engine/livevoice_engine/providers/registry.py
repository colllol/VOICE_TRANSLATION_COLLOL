"""Chọn provider theo cấu hình, hạ cấp an toàn khi thiếu model/key.

Thứ tự ưu tiên khi `auto`:
  VAD: silero -> energy -> fake
  ASR: faster-whisper -> fake
  MT : opus-mt -> fake
  TTS: google -> edge -> tone -> fake

`hear` (audio LLM một-request-mỗi-cụm) là **tùy chọn**: chỉ bật khi có đủ
`LV_HEAR_BASE`, `LV_HEAR_MODEL`, `LV_HEAR_KEY`. Thiếu bất kỳ biến nào thì
`ProviderSet.hear` là `None` và pipeline giữ nguyên ASR -> MT -> TTS.

Mọi lần hạ cấp được ghi lại trong `registry.fallbacks` để `/health` báo cáo trung thực.
"""

from __future__ import annotations

import logging
from dataclasses import replace
from typing import TYPE_CHECKING

from ..config import Settings
from .base import Asr, Mt, ProviderSet, Tts, Vad
from .fake import FakeAsr, FakeMt, FakeTts, FakeVad, UnavailableProvider

if TYPE_CHECKING:
    from .envit5 import EnViT5Mt
    from .whisper import LanguageRoutedAsr

log = logging.getLogger(__name__)

# Giá trị dự phòng khi bật LV_MT=nllb mà không đặt LV_MT_MODEL (mặc định rỗng).
NLLB_DEFAULT_MODEL = "facebook/nllb-200-distilled-600M"


class ProviderRegistry:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.tts_provider: str = settings.tts_provider
        self.tts_voice: str = settings.tts_voice
        self.tts_voice_out: str = settings.tts_voice_out
        self.fallbacks: list[str] = []
        self._set: ProviderSet | None = None
        # Được gán khi bật route model riêng cho tiếng Việt; lỗi nạp model này chỉ xảy ra
        # ở lần đầu gặp câu tiếng Việt, nên không thể ghi vào fallbacks lúc khởi tạo.
        self._asr_router: LanguageRoutedAsr | None = None
        # Được gán khi LV_MT_VI_EN=envit5; cùng lý do: lỗi nạp model chỉ lộ ra ở câu đầu.
        self._mt_router: EnViT5Mt | None = None

    # -- từng loại ---------------------------------------------------------
    def _vad(self) -> Vad:
        want = self.settings.vad_provider
        if want in {"auto", "silero"}:
            try:
                from .silero import SileroVad

                return SileroVad(
                    threshold=self.settings.vad_threshold,
                    hangover_ms=0,
                )
            except Exception as exc:  # noqa: BLE001
                self.fallbacks.append(f"silero-vad -> energy ({exc})")
                log.warning("silero vad unavailable: %s", exc)
                if want == "silero":
                    return UnavailableProvider("vad", str(exc))  # type: ignore[return-value]
        if want in {"auto", "silero", "energy"}:
            from .energy import EnergyVad

            return EnergyVad()
        return FakeVad()

    def _asr(self) -> Asr:
        want = self.settings.asr_provider
        if want in {"auto", "faster-whisper"}:
            if not self.settings.allow_heavy:
                self.fallbacks.append("faster-whisper -> fake (LV_ALLOW_HEAVY=0)")
                return FakeAsr()
            try:
                from .whisper import FasterWhisperAsr, LanguageRoutedAsr

                general_model = self.settings.effective_asr_model()
                general = FasterWhisperAsr(
                    model=general_model,
                    compute_type=self.settings.asr_compute_type,
                )
                vi_model = self.settings.effective_asr_model_vi()
                en_model = self.settings.effective_asr_model_en()
                vi_provider = None
                if self.settings.asr_vi_tinyasr:
                    try:
                        from .tinyasr_vi import TinyAsrVi

                        vi_provider = TinyAsrVi(
                            dll_path=self.settings.asr_vi_tinyasr_dll,
                            model_path=self.settings.asr_vi_tinyasr_model,
                        )
                    except Exception as exc:  # noqa: BLE001 - thiếu DLL/model thì giữ model cũ
                        self.fallbacks.append(f"tinyasr -> {vi_model or general_model} ({exc})")
                        log.warning("tinyasr unavailable, fallback to %s: %s", vi_model or general_model, exc)
                if vi_provider is None and not vi_model and not en_model:
                    return general
                if vi_provider is None and vi_model == general_model and en_model == general_model:
                    return general
                # Model riêng được nạp lười nên phiên không dùng ngôn ngữ đó không
                # phải trả giá. Tiếng Anh chỉ route khi cấu hình tường minh: mô hình
                # ``.en`` đánh đổi chất lượng lấy tốc độ, không tự bật theo profile.
                routed = LanguageRoutedAsr(
                    general=general,
                    vi_model=vi_model,
                    compute_type=self.settings.asr_compute_type,
                    beam_size=self.settings.asr_beam_size_vi,
                    en_model=en_model,
                    vi_provider=vi_provider,
                )
                self._asr_router = routed
                return routed
            except Exception as exc:  # noqa: BLE001
                self.fallbacks.append(f"faster-whisper -> fake ({exc})")
                log.warning("faster-whisper unavailable: %s", exc)
                if want == "faster-whisper":
                    return UnavailableProvider("asr", str(exc))  # type: ignore[return-value]
        return FakeAsr()

    def _mt(self) -> Mt:
        want = self.settings.mt_provider
        if want == 'opus-ct2':
            from .opus_ct2 import OpusCt2

            if not self.settings.allow_heavy or not self.settings.opus_ct2_dir:
                return UnavailableProvider('mt', 'Chưa bật model OPUS CT2')  # type: ignore[return-value]
            return OpusCt2(self.settings.opus_ct2_dir, self.settings.effective_mt_max_new_tokens(),
                           beam_size=self.settings.mt_beam_size,
                           extra_pairs=self.settings.opus_extra_pairs)
        # OPUS-MT đứng đầu: nhỏ, nhanh (~0.25–0.4 s/câu) và chất lượng en↔vi tốt
        # trên CPU không GPU.
        # NLLB đã ra khỏi chuỗi mặc định (2026-12-13): giấy phép cc-by-nc-4.0, tức
        # chỉ dùng phi thương mại, trái với ADR-007 vốn đã loại nó khỏi baseline.
        # Đường `auto`/`opus` hạ cấp thẳng về FakeMt thay vì NLLB.
        if want in {"auto", "opus", "opus-mt"}:
            if not self.settings.allow_heavy:
                self.fallbacks.append("opus-mt -> fake (LV_ALLOW_HEAVY=0)")
            else:
                try:
                    from .opus_mt import OpusMt

                    mt = OpusMt(max_new_tokens=self.settings.effective_mt_max_new_tokens())
                    # OpusMt cố ý không import transformers trong __init__ (để test
                    # định tuyến chạy được trên máy thiếu extras), nên kiểm tra khả
                    # dụng ở đây — vẫn hạ cấp lúc khởi động như trước.
                    mt.ensure_available()
                    if self.settings.mt_vi_en == "envit5":
                        # Chỉ đổi hai hướng Việt–Anh. Model nặng được nạp lười ở câu đầu
                        # tiên, nên khởi động không chờ tải weights; nếu thiếu model thì
                        # EnViT5Mt tự trả lại `mt` và báo qua runtime_fallbacks().
                        from .envit5 import EnViT5Mt

                        wrapped = EnViT5Mt(fallback=mt)
                        self._mt_router = wrapped
                        return wrapped
                    return mt
                except Exception as exc:  # noqa: BLE001
                    self.fallbacks.append(f"opus-mt -> fake ({exc})")
                    log.warning("opus-mt unavailable: %s", exc)
                    if want in {"opus", "opus-mt"}:
                        return UnavailableProvider("mt", str(exc))  # type: ignore[return-value]
        if want == "nllb":
            # Chỉ dựng NLLB khi được yêu cầu tường minh, và ghi nhãn giấy phép vào
            # /health ngay từ đây để báo cáo trung thực kể cả khi model không nạp được.
            self.fallbacks.append("nllb (cc-by-nc-4.0 — chỉ dùng phi thương mại)")
            log.warning(
                "NLLB được chọn tường minh (LV_MT=nllb): giấy phép cc-by-nc-4.0, "
                "chỉ dùng phi thương mại"
            )
            if not self.settings.allow_heavy:
                self.fallbacks.append("nllb -> fake (LV_ALLOW_HEAVY=0)")
                return FakeMt()
            try:
                from .nllb import NllbMt

                # `mt_model` mặc định rỗng (xem config.Settings.mt_model); người dùng
                # đặt LV_MT=nllb mà không đặt LV_MT_MODEL vẫn phải có model chạy được.
                return NllbMt(model=self.settings.mt_model or NLLB_DEFAULT_MODEL)
            except Exception as exc:  # noqa: BLE001
                self.fallbacks.append(f"nllb -> fake ({exc})")
                log.warning("nllb unavailable: %s", exc)
                return UnavailableProvider("mt", str(exc))  # type: ignore[return-value]
        return FakeMt()

    def _tts(self) -> Tts:
        want = self.tts_provider
        if want == "piper" or (self.settings.streaming and want == "auto"):
            from .piper_local import PiperLocal

            return PiperLocal(self.settings.piper_en, self.settings.piper_vi,
                              extra_voice_dir=self.settings.piper_voice_dir)
        if want in {"auto", "google"}:
            try:
                # Import cục bộ cũng bắt được lỗi "thiếu key/thiếu gói" của GoogleTts.
                from .gcloud_tts import GoogleTts

                return GoogleTts()
            except Exception as exc:  # noqa: BLE001
                self.fallbacks.append(f"google-tts -> edge ({exc})")
                log.warning("google tts unavailable: %s", exc)
                if want == "google":
                    return UnavailableProvider("tts", str(exc))  # type: ignore[return-value]
        if want in {"auto", "edge"}:
            try:
                from .edge_tts import EdgeTts

                return EdgeTts()
            except Exception as exc:  # noqa: BLE001
                self.fallbacks.append(f"edge-tts -> tone ({exc})")
                log.warning("edge tts unavailable: %s", exc)
                if want == "edge":
                    return UnavailableProvider("tts", str(exc))  # type: ignore[return-value]
        if want in {"auto", "tone"}:
            from .tone_tts import ToneTts

            return ToneTts()
        return FakeTts()

    # -- tuỳ chọn theo phiên (từ `session.start`) ---------------------------
    def apply_session(self, payload) -> None:
        """Áp provider/giọng TTS cho phiên hiện tại; field rỗng quay về mặc định."""
        prov = (getattr(payload, "ttsProvider", None) or "").strip() or self.settings.tts_provider
        voice = (getattr(payload, "ttsVoice", None) or "").strip() or self.settings.tts_voice
        voice_out = (getattr(payload, "ttsVoiceOut", None) or "").strip() or self.settings.tts_voice_out
        changed = (prov != self.tts_provider or voice != self.tts_voice
                   or voice_out != self.tts_voice_out)
        self.tts_provider, self.tts_voice, self.tts_voice_out = prov, voice, voice_out
        if changed:
            self.reset()

    def settings_for(self) -> Settings:
        """Settings áp cho phiên hiện tại (giữ nguyên object gốc nếu không đổi)."""
        if (self.tts_provider == self.settings.tts_provider
                and self.tts_voice == self.settings.tts_voice
                and self.tts_voice_out == self.settings.tts_voice_out):
            return self.settings
        return replace(
            self.settings,
            tts_provider=self.tts_provider,
            tts_voice=self.tts_voice,
            tts_voice_out=self.tts_voice_out,
        )

    # -- tập hợp -----------------------------------------------------------
    def _hear(self):
        if self.settings.streaming:
            return None  # Không gửi âm thanh của cấu hình V3 tới audio-LLM.
        if not self.settings.hear_enabled():
            return None
        try:
            from .hear import HearAudioLlm

            return HearAudioLlm(
                base_url=self.settings.hear_base,
                model=self.settings.hear_model,
                api_key=self.settings.hear_key,
            )
        except Exception as exc:  # noqa: BLE001
            self.fallbacks.append(f"hear-audio-llm -> asr/mt ({exc})")
            log.warning("audio LLM unavailable: %s", exc)
            return None

    def get(self) -> ProviderSet:
        if self._set is None:
            self._set = ProviderSet(
                vad=self._vad(),
                asr=self._asr(),
                mt=self._mt(),
                tts=self._tts(),
                hear=self._hear(),
                asr_partial=self._asr_partial(),
            )
        return self._set

    def _asr_partial(self):
        """Model ASR phụ cho chữ tạm; ``None`` khi tắt partial hoặc không nạp được.

        Không dùng chung model với ``asr``: partial phải giải mã xong trong khoảng
        ngắn hơn nhịp gửi (mặc định 450 ms). Nạp hỏng thì tắt partial — mất phần
        "hiện chữ sớm", không mất bản dịch cuối.
        """
        if not self.settings.partial_enabled:
            return None
        name = self.settings.partial_model.strip()
        if not name:
            # Dùng lại chính instance của bản cuối: không tốn thêm RAM và chữ tạm
            # khớp chất lượng với bản cuối. `transcribe_words()` đã bật word
            # timestamps nên dùng chung model vẫn có mốc thời gian.
            return self._asr()
        try:
            from .whisper import FasterWhisperAsr

            return FasterWhisperAsr(
                model=name,
                compute_type=self.settings.asr_compute_type,
                beam_size=1,
            )
        except Exception as exc:  # noqa: BLE001
            self.fallbacks.append(f"partial ASR tắt ({exc})")
            log.warning("không nạp được model partial %r: %s", name, exc)
            return None

    def runtime_fallbacks(self) -> list[str]:
        """Hạ cấp xảy ra SAU khi khởi tạo, ví dụ model tiếng Việt nạp hỏng ở câu đầu.

        Gộp vào ``/health`` để một lần hỏng lúc chạy không biến mất khỏi báo cáo.
        """
        extra: list[str] = []
        if self._asr_router is not None and self._asr_router.fallback_reason:
            extra.append(self._asr_router.fallback_reason)
        if self._mt_router is not None and self._mt_router.fallback_reason:
            extra.append(self._mt_router.fallback_reason)
        return extra

    def warmup(self) -> None:
        """Nạp sẵn ASR + MT để cụm nói đầu tiên không phải trả phí tải model.

        ``FasterWhisperAsr`` đã nạp model ngay trong ``__init__``, nên chỉ cần
        buộc ``OpusMt`` nạp model qua một câu dịch ngắn. Lỗi bỏ qua và ghi log
        vì đây chỉ là tối ưu khởi động, không phải lỗi nghiêm trọng.
        """
        if not self.settings.warmup or not self.settings.allow_heavy:
            return
        providers = self.get()
        mt = providers.mt
        # Cả hai chiều, vì OPUS-MT là hai model riêng (en->vi và vi->en). Bản cũ chỉ
        # làm nóng en->vi nên câu vi->en đầu tiên vẫn phải nạp model và độ trễ đo được
        # là ~3,9 s thay vì ~0,35 s — trong cuộc gọi, câu đầu tiên là câu quan trọng nhất.
        for src, tgt, sample in (("en", "vi", "Hello."), ("vi", "en", "Xin chào.")):
            if self.settings.tts_provider == "piper":
                try:
                    providers.tts.synthesize(sample, src)
                except Exception as exc:  # noqa: BLE001 - nạp trước không cản các cặp còn lại
                    self.fallbacks.append(f"piper {src} chưa sẵn sàng: {exc}")
            if not mt.supports(src, tgt):
                continue
            try:
                mt.translate(sample, src, tgt)
            except Exception as exc:  # noqa: BLE001
                log.warning("warmup mt %s->%s bỏ qua: %s", src, tgt, exc)
        # Model ASR riêng cho tiếng Việt (nếu cấu hình) cũng nạp lười ở lần dùng đầu.
        try:
            if self.settings.effective_asr_model_vi():
                import numpy as np

                silence = np.zeros(8_000, dtype=np.int16).tobytes()
                providers.asr.transcribe(silence, 16_000, "vi")
        except Exception as exc:  # noqa: BLE001
            log.warning("warmup asr vi bỏ qua: %s", exc)

    def reset(self) -> None:
        self._set = None
        self.fallbacks.clear()


def build_registry(settings: Settings) -> ProviderRegistry:
    return ProviderRegistry(settings)
