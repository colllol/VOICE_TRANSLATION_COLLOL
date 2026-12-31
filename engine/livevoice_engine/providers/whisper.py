"""ASR faster-whisper (CTranslate2) chạy CPU.

Nhận nguyên một cụm nói dạng PCM s16le 16 kHz mono, trả text + ngôn ngữ phát
hiện + ``elapsed_ms`` đo thật bằng ``time.perf_counter``. ``lang=None`` (hoặc
``"auto"``) để model tự nhận ngôn ngữ.
"""

from __future__ import annotations

import logging
import math
import time

import numpy as np

from .base import Asr, AsrResult, ProviderUnavailable

log = logging.getLogger(__name__)

TARGET_RATE = 16_000


def pcm_to_float(pcm: bytes, sample_rate: int) -> np.ndarray:
    """PCM s16le mono -> float32 [-1, 1], resample tuyến tính về 16 kHz nếu cần."""
    audio = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
    if sample_rate and sample_rate != TARGET_RATE and audio.size:
        # Nội suy tuyến tính — đủ tốt cho đầu vào ASR, không thêm phụ thuộc.
        duration = audio.size / float(sample_rate)
        n_out = max(1, int(round(duration * TARGET_RATE)))
        x_old = np.linspace(0.0, duration, audio.size, endpoint=False)
        x_new = np.linspace(0.0, duration, n_out, endpoint=False)
        audio = np.interp(x_new, x_old, audio).astype(np.float32)
    return audio


class FasterWhisperAsr:
    def __init__(
        self,
        model: str = "small",
        compute_type: str = "int8",
        device: str = "cpu",
        download_root: str | None = None,
        beam_size: int = 1,
    ) -> None:
        try:
            from faster_whisper import WhisperModel
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("faster-whisper", f"thiếu gói faster-whisper: {exc}") from exc

        try:
            self._model = WhisperModel(
                model,
                device=device,
                compute_type=compute_type,
                download_root=download_root,
            )
        except Exception as exc:  # noqa: BLE001 - tải/nạp model thất bại
            raise ProviderUnavailable(
                "faster-whisper", f"không nạp được model {model!r}: {exc}"
            ) from exc

        self.name = f"faster-whisper:{model}"
        self.model_id = model
        self.beam_size = beam_size

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        audio = pcm_to_float(pcm, sample_rate)
        if audio.size == 0:
            return AsrResult(text="", lang=lang or "auto", confidence=0.0, elapsed_ms=0)

        language = None if lang in (None, "", "auto") else lang
        start = time.perf_counter()
        # Bản cuối không cần mốc thời gian từng token: tắt timestamp (mặc định bắt
        # token <|notimestamps|> ở đầu prompt). Trên fixture ``vi_01`` (TTS) tùy chọn
        # này đổi decode từ "thân trào ..." thành "xin chào ..." với các fixture còn lại
        # không đổi và thời gian không tăng (đo trực tiếp 2026-12-28: ``vi_01``
        # 1033 ms so với 1061 ms; năm câu còn lại ±3%). ``transcribe_words`` giữ nguyên
        # để vẫn có mốc thời gian cho chữ tạm.
        segments, info = self._model.transcribe(
            audio,
            language=language,
            beam_size=self.beam_size,
            vad_filter=False,
            condition_on_previous_text=False,
            without_timestamps=True,
        )
        segs = list(segments)
        elapsed_ms = int((time.perf_counter() - start) * 1000)

        text = "".join(seg.text for seg in segs).strip()
        confidence = 0.0
        if segs:
            # avg_logprob là log-prob trung bình mỗi token; exp() đưa về [0, 1].
            confidence = sum(math.exp(min(0.0, seg.avg_logprob)) for seg in segs) / len(segs)
        detected = info.language or (lang or "auto")
        return AsrResult(
            text=text,
            lang=detected,
            confidence=round(float(min(1.0, max(0.0, confidence))), 3),
            elapsed_ms=elapsed_ms,
        )


    def transcribe_words(
        self, pcm: bytes, sample_rate: int, lang: str | None
    ) -> tuple[list[tuple[float, str]], str]:
        """Giải mã kèm mốc thời gian từng từ: ``[(end_seconds, word), ...], lang``.

        Dùng cho chữ tạm. Có ``word_timestamps`` thì mới biết từ nào đã nằm đủ xa
        mép phải của cửa sổ audio để coi là đã ổn định; nếu không có mốc thời gian
        thì mọi từ đều có thể bị giải mã lại thành chữ khác ở lượt sau.
        """
        audio = pcm_to_float(pcm, sample_rate)
        if audio.size == 0:
            return [], lang or "auto"
        language = None if lang in (None, "", "auto") else lang
        segments, info = self._model.transcribe(
            audio,
            language=language,
            beam_size=self.beam_size,
            vad_filter=False,
            condition_on_previous_text=False,
            word_timestamps=True,
        )
        words: list[tuple[float, str]] = []
        for seg in segments:
            for w in seg.words or []:
                words.append((float(w.end), w.word))
        return words, info.language or (lang or "auto")


class LanguageRoutedAsr:
    """
    Chọn model ASR theo ngôn ngữ nguồn đã biết trước khi giải mã.

    Vì sao không tự nhận diện rồi đổi model: model chạy trước khi có kết quả language,
    nên muốn dùng model riêng cho tiếng Việt thì phải đọc ngôn ngữ từ ``session.start``.
    Khi để ``auto``, không có nhãn để route → dùng model chung như trước.

    Model riêng được nạp lười (lần đầu gặp tiếng Việt) để không tải thêm weights khi
    người dùng chỉ nói ngôn ngữ khác. Lỗi nạp model riêng được ghi vào ``fallback_reason``
    rồi dùng model chung, nên cấu hình sai không làm chết cả phiên.
    """

    def __init__(
        self,
        general: FasterWhisperAsr,
        vi_model: str,
        compute_type: str,
        device: str = "cpu",
        download_root: str | None = None,
        beam_size: int = 1,
        en_model: str = "",
        en_beam_size: int = 1,
        vi_provider: Asr | None = None,
    ) -> None:
        self._general = general
        self._spec = (vi_model, compute_type, device, download_root, beam_size)
        self._en_spec = (en_model.strip(), compute_type, device, download_root, en_beam_size)
        # Provider vi ngoài faster-whisper (ví dụ tinyasr): dùng sẵn thay vì nạp
        # PhoenixWhisper; ``_vi`` giữ None để nạp lười như trước khi không có.
        self._vi: Asr | None = vi_provider
        self._en: FasterWhisperAsr | None = None
        self.fallback_reason = ""
        vi_label = vi_provider.name if vi_provider is not None else vi_model
        name = f"{general.name}|vi:{vi_label}" if vi_label else general.name
        if self._en_spec[0]:
            name += f"|en:{self._en_spec[0]}"
        self.name = name

    def _vi_asr(self) -> Asr:
        if self._vi is None:
            vi_model, compute_type, device, download_root, beam_size = self._spec
            self._vi = FasterWhisperAsr(
                model=vi_model,
                compute_type=compute_type,
                device=device,
                download_root=download_root,
                beam_size=beam_size,
            )
        return self._vi

    def _en_asr(self) -> FasterWhisperAsr | None:
        """Model riêng cho tiếng Anh; ``None`` khi không cấu hình."""
        en_model, compute_type, device, download_root, beam_size = self._en_spec
        if not en_model:
            return None
        if self._en is None:
            self._en = FasterWhisperAsr(
                model=en_model,
                compute_type=compute_type,
                device=device,
                download_root=download_root,
                beam_size=beam_size,
            )
        return self._en

    def _pick(self, lang: str | None) -> Asr:
        """Chọn model theo mã ngôn ngữ nguồn; lỗi model riêng thì về model chung."""
        code = (lang or "").strip().lower().split("-", 1)[0]
        if code == "vi" and (self._spec[0] or self._vi is not None):
            try:
                return self._vi_asr()
            except Exception as exc:  # noqa: BLE001 - model riêng hỏng thì vẫn dùng model chung
                self._note_fallback("vi", exc)
                return self._general
        if code == "en" and self._en_spec[0]:
            try:
                target = self._en_asr()
            except Exception as exc:  # noqa: BLE001 - model hỏng lúc nạp thì về model chung
                self._note_fallback("en", exc)
                return self._general
            if target is not None:
                return target
        return self._general

    def _note_fallback(self, code: str, exc: Exception) -> None:
        key = f"{code} model -> general"
        if key in self.fallback_reason:
            return
        reason = f"faster-whisper {key} ({exc})"
        self.fallback_reason = f"{self.fallback_reason}; {reason}" if self.fallback_reason else reason
        log.warning("%s ASR model unavailable: %s", code, exc)

    def transcribe_words(
        self, pcm: bytes, sample_rate: int, lang: str | None
    ) -> tuple[list[tuple[float, str]], str]:
        target = self._pick(lang)
        # Provider ngoài (tinyasr) không có transcribe_words: chữ tạm dùng model chung.
        words_fn = getattr(target, "transcribe_words", None)
        if words_fn is None:
            return self._general.transcribe_words(pcm, sample_rate, lang)
        try:
            return words_fn(pcm, sample_rate, lang)
        except Exception as exc:  # noqa: BLE001 - model riêng hỏng lúc chạy thì về model chung
            if target is self._general:
                raise
            code = (lang or "").strip().lower().split("-", 1)[0]
            self._note_fallback(code or "auto", exc)
            return self._general.transcribe_words(pcm, sample_rate, lang)

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        target = self._pick(lang)
        try:
            return target.transcribe(pcm, sample_rate, lang)
        except Exception as exc:  # noqa: BLE001 - model riêng hỏng lúc chạy thì về model chung
            if target is self._general:
                raise
            code = (lang or "").strip().lower().split("-", 1)[0]
            self._note_fallback(code or "auto", exc)
            return self._general.transcribe(pcm, sample_rate, lang)
