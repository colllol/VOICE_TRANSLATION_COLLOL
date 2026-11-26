"""Dịch máy OPUS-MT (Helsinki-NLP) — model Marian nhỏ, chạy CPU nhanh.

Khác NLLB (một model đa ngữ), OPUS-MT tách **một model cho mỗi cặp ngôn ngữ**
(`Helsinki-NLP/opus-mt-en-vi`, `.../opus-mt-vi-en`, ...). Vì vậy lớp này nạp
model **lười** (lazy) theo cặp và cache lại, để khởi động engine không phải
chờ nạp mọi cặp.

Vì sao dùng OPUS-MT thay NLLB: đo thật trên i5-9400H (xem BENCH.md) cho thấy
NLLB-600M mất ~2.7 s/câu (có lúc 7.8 s) trong khi OPUS-MT chỉ ~0.25–0.4 s/câu,
chất lượng tương đương cho en↔vi. Với ngân sách e2e < 1 s thì OPUS-MT là lựa
chọn thực tế; NLLB vẫn giữ làm phương án dự phòng cho cặp ngôn ngữ hiếm.

`generate()` không thread-safe nên mỗi model có khoá riêng; hai lane chạy song
song vẫn an toàn.
"""

from __future__ import annotations

import threading
import time

from .base import MtResult, ProviderUnavailable

# Các cặp có model OPUS-MT chính thức trên HuggingFace.
_KNOWN_PAIRS: frozenset[tuple[str, str]] = frozenset(
    {
        ("en", "vi"),
        ("vi", "en"),
        ("en", "zh"),
        ("zh", "en"),
        ("en", "ja"),
        ("ja", "en"),
        ("en", "ko"),
        ("ko", "en"),
        ("en", "fr"),
        ("fr", "en"),
        ("en", "de"),
        ("de", "en"),
        ("en", "es"),
        ("es", "en"),
        ("en", "th"),
        ("th", "en"),
        ("en", "id"),
        ("id", "en"),
    }
)


def _norm(lang: str) -> str:
    """Chuẩn hoá `vi-VN` -> `vi`; bỏ hoa."""
    return (lang or "").strip().lower().split("-")[0]


class OpusMt:
    def __init__(
        self,
        model_prefix: str = "Helsinki-NLP/opus-mt",
        max_new_tokens: int = 256,
        num_beams: int = 1,
    ) -> None:
        try:
            import torch  # noqa: F401
            from transformers import MarianMTModel, MarianTokenizer  # noqa: F401
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("opus-mt", f"thiếu transformers/torch: {exc}") from exc
        self._prefix = model_prefix
        self._max_new_tokens = max_new_tokens
        self._num_beams = num_beams
        self._cache: dict[tuple[str, str], tuple[object, object]] = {}
        self._lock = threading.Lock()
        self.name = "opus-mt"

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        pair = (_norm(src_lang), _norm(tgt_lang))
        return pair in _KNOWN_PAIRS

    def _load(self, src: str, tgt: str) -> tuple[object, object]:
        """Nạp model cho cặp (src, tgt), cache theo cặp. Gọi dưới khoá."""
        key = (src, tgt)
        hit = self._cache.get(key)
        if hit is not None:
            return hit
        from transformers import MarianMTModel, MarianTokenizer

        model_id = f"{self._prefix}-{src}-{tgt}"
        try:
            tok = MarianTokenizer.from_pretrained(model_id)
            mdl = MarianMTModel.from_pretrained(model_id)
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("opus-mt", f"không nạp được {model_id!r}: {exc}") from exc
        mdl.eval()
        self._cache[key] = (tok, mdl)
        return tok, mdl

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        src, tgt = _norm(src_lang), _norm(tgt_lang)
        if not text.strip():
            return MtResult(text="", src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=0)
        if src == tgt:
            return MtResult(text=text, src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=0)
        if (src, tgt) not in _KNOWN_PAIRS:
            raise ProviderUnavailable("opus-mt", f"cặp {src}->{tgt} không có model OPUS-MT")

        start = time.perf_counter()
        with self._lock:
            tok, mdl = self._load(src, tgt)
            import torch

            batch = tok([text], return_tensors="pt", padding=True)  # type: ignore[operator]
            with torch.no_grad():
                generated = mdl.generate(  # type: ignore[attr-defined]
                    **batch,
                    max_new_tokens=self._max_new_tokens,
                    max_length=None,   # tránh cảnh báo xung đột max_length mặc định 512
                    num_beams=self._num_beams,
                )
            out = tok.batch_decode(generated, skip_special_tokens=True)[0]  # type: ignore[attr-defined]
        elapsed = int((time.perf_counter() - start) * 1000)
        return MtResult(text=out.strip(), src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=elapsed)
