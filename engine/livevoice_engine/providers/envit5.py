"""Dịch vi<->en bằng VietAI EnViT5 — chất lượng cao hơn OPUS-MT trên cặp Việt–Anh.

Vì sao cần thêm provider này: đo trên cùng 3 câu fixture (`test/quality/lang_cases.json`),
chrF++ trung bình so với câu tham chiếu:

| Hướng    | OPUS-MT | EnViT5 |
|----------|---------|--------|
| vi -> en | 0.5671  | 0.6065 |
| en -> vi | 0.3961  | 0.6496 |

Khác biệt lớn nhất không nằm ở điểm số mà ở nghĩa: OPUS-MT dịch "Cuộc họp đã được dời
sang ba giờ chiều mai" thành "The meeting is scheduled for three o'clock tomorrow
afternoon" (mất "được dời"), còn EnViT5 giữ đúng "has been rescheduled". Chiều ngược lại
OPUS-MT bỏ mất "tomorrow" ("3 giờ trưa"), EnViT5 giữ "3 giờ chiều mai".

Phạm vi: **chỉ** cặp vi<->en. Mọi cặp khác (kể cả cặp phải pivot qua tiếng Anh) vẫn do
provider bọc ngoài xử lý, nên bộ 6 ngôn ngữ không đổi hành vi.

Giấy phép: model `VietAI/envit5-translation` là **openrail**, không phải MIT/Apache như
OPUS-MT — có điều khoản hạn chế mục đích sử dụng, nên đây là lựa chọn **tùy chọn**
(`LV_MT_VI_EN=envit5`), không phải mặc định.

Tokenizer: `T5Tokenizer` của transformers 5.x lỗi ``'dict' object is not an instance of
'Sequence'`` khi đọc `spiece.model` (gặp trên Python 3.14 + sentencepiece 0.2.3), nên lớp
này đọc thẳng `tokenizer.json` bằng thư viện `tokenizers`. Cùng một file, không phụ thuộc
đường dẫn T5 của transformers.
"""

from __future__ import annotations

import logging
import re
import threading
import time

from .base import Mt, MtResult, ProviderUnavailable
from ..langs import normalize

log = logging.getLogger(__name__)

_PAIRS: frozenset[tuple[str, str]] = frozenset({("vi", "en"), ("en", "vi")})
_LANG_PREFIX = re.compile(r"^\s*(vi|en)\s*:\s*", re.IGNORECASE)
_SPECIALS = re.compile(r"</?s>|<pad>|<unk>")


class EnViT5Mt:
    """
    Bọc một provider MT khác: cặp vi<->en đi EnViT5, phần còn lại giao lại cho ``fallback``.

    Model được nạp lười ở câu đầu tiên cần dịch Việt–Anh; lỗi nạp (thiếu model, hết dung
    lượng, mạng) được ghi vào ``fallback_reason`` rồi dùng ``fallback``, nên cấu hình sai
    không làm chết phiên.
    """

    def __init__(
        self,
        fallback: Mt,
        model: str = "VietAI/envit5-translation",
        max_new_tokens: int = 256,
        num_beams: int = 1,
    ) -> None:
        self._fallback = fallback
        self._model_id = model
        self._max_new_tokens = max_new_tokens
        self._num_beams = num_beams
        self._tok: object | None = None
        self._mdl: object | None = None
        self._lock = threading.Lock()
        self.fallback_reason = ""
        self.name = f"{fallback.name}|vi<->en:{model}"

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        pair = (normalize(src_lang), normalize(tgt_lang))
        if pair in _PAIRS:
            return True
        return self._fallback.supports(src_lang, tgt_lang)

    def ensure_available(self) -> None:
        """Chỉ kiểm tra thư viện; weights nạp sau để khởi động engine không chờ 15 s."""
        for mod in ("torch", "transformers", "tokenizers", "huggingface_hub"):
            try:
                __import__(mod)
            except Exception as exc:  # noqa: BLE001
                raise ProviderUnavailable("envit5", f"thiếu {mod}: {exc}") from exc

    def _load(self) -> tuple[object, object]:
        """Nạp tokenizer + model một lần. Gọi dưới khoá."""
        if self._mdl is not None and self._tok is not None:
            return self._tok, self._mdl
        from huggingface_hub import hf_hub_download
        from tokenizers import Tokenizer
        from transformers import AutoModelForSeq2SeqLM

        try:
            tok_path = hf_hub_download(self._model_id, "tokenizer.json")
            tok = Tokenizer.from_file(tok_path)
            mdl = AutoModelForSeq2SeqLM.from_pretrained(self._model_id)
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("envit5", f"không nạp được {self._model_id!r}: {exc}") from exc
        mdl.eval()  # type: ignore[attr-defined]
        self._tok, self._mdl = tok, mdl
        return tok, mdl

    def _translate_pair(self, text: str, src: str, tgt: str) -> str:
        """Dịch một câu vi<->en. Gọi dưới khoá."""
        import torch

        tok, mdl = self._load()
        prompt = f"{src}: {text}"
        ids = torch.tensor([tok.encode(prompt).ids], dtype=torch.long)  # type: ignore[attr-defined]
        with torch.no_grad():
            out = mdl.generate(  # type: ignore[attr-defined]
                ids,
                max_new_tokens=self._max_new_tokens,
                num_beams=self._num_beams,
            )
        decoded = tok.decode(out[0].tolist(), skip_special_tokens=True)  # type: ignore[attr-defined]
        cleaned = _SPECIALS.sub("", decoded).strip()
        return _LANG_PREFIX.sub("", cleaned).strip()

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        src, tgt = normalize(src_lang), normalize(tgt_lang)
        if not text.strip() or src == tgt or (src, tgt) not in _PAIRS:
            return self._fallback.translate(text, src_lang, tgt_lang)

        start = time.perf_counter()
        try:
            with self._lock:
                out = self._translate_pair(text.strip(), src, tgt)
        except Exception as exc:  # noqa: BLE001 - EnViT5 hỏng thì vẫn còn provider cũ
            if not self.fallback_reason:
                self.fallback_reason = f"envit5 -> {self._fallback.name} ({exc})"
                log.warning("EnViT5 unavailable: %s", exc)
            return self._fallback.translate(text, src_lang, tgt_lang)
        elapsed = int((time.perf_counter() - start) * 1000)
        return MtResult(text=out, src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=elapsed)