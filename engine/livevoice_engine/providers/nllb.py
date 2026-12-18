"""Dịch máy NLLB-200 (distilled-600M) bằng transformers, chạy CPU.

NLLB dùng mã FLORES-200 (`eng_Latn`, `vie_Latn`, ...) chứ không phải ISO 639-1.
Lớp này map mã ISO 639-1 (hoặc BCP-47 như `vi-VN`) sang FLORES và ngược lại,
đồng thời chấp nhận mã FLORES truyền thẳng.

`generate()` và `tokenizer.src_lang` không thread-safe, nên mọi lần dịch được
khoá bằng một `threading.Lock` — pipeline chạy hai lane song song trên hai thread
executor khác nhau nhưng dùng chung một provider.
"""

from __future__ import annotations

import re
import threading
import time

from .base import MtResult, ProviderUnavailable
from ..langs import is_supported

# Ánh xạ ISO 639-1 / BCP-47 -> FLORES-200. Chỉ các cặp hay dùng; có thể mở rộng.
LANG_TO_NLLB: dict[str, str] = {
    "en": "eng_Latn",
    "vi": "vie_Latn",
    "zh": "zho_Hans",
    "zh-cn": "zho_Hans",
    "zh-tw": "zho_Hant",
    "ja": "jpn_Jpan",
    "ko": "kor_Hang",
    "fr": "fra_Latn",
    "de": "deu_Latn",
    "es": "spa_Latn",
    "it": "ita_Latn",
    "pt": "por_Latn",
    "ru": "rus_Cyrl",
    "th": "tha_Thai",
    "id": "ind_Latn",
    "ms": "zsm_Latn",
    "hi": "hin_Deva",
    "ar": "arb_Arab",
    "tr": "tur_Latn",
    "nl": "nld_Latn",
    "pl": "pol_Latn",
    "uk": "ukr_Cyrl",
    "tl": "tgl_Latn",
    "km": "khm_Khmr",
    "lo": "lao_Laoo",
    "my": "mya_Mymr",
}

# Tập mã FLORES hợp lệ mà model hỗ trợ — chỉ cần những mã ta map tới/đi qua.
NLLB_CODES: frozenset[str] = frozenset(LANG_TO_NLLB.values())


def to_nllb_code(lang: str | None) -> str | None:
    """Đổi mã ngôn ngữ sang FLORES-200; trả None nếu không biết."""
    if not lang:
        return None
    key = lang.strip().lower()
    if key in {"auto", ""}:
        return None
    # Đã là FLORES (có dấu gạch dưới, vd `eng_Latn`)
    if "_" in lang and lang in NLLB_CODES:
        return lang
    base = key.split("-")[0]
    return LANG_TO_NLLB.get(key) or LANG_TO_NLLB.get(base)


def _strip_lang_tag(text: str) -> str:
    """Bỏ tiền tố mã ngôn ngữ nếu model sinh ra (một số checkpoint làm vậy)."""
    return re.sub(r"^[a-z]{2,3}_[A-Z][a-z]{3}\s+", "", text).strip()


class NllbMt:
    def __init__(
        self,
        model: str = "facebook/nllb-200-distilled-600M",
        device: str = "cpu",
        max_new_tokens: int = 256,
        num_beams: int = 1,
    ) -> None:
        try:
            import torch
            from transformers import AutoModelForSeq2SeqLM, AutoTokenizer
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("nllb", f"thiếu transformers/torch: {exc}") from exc

        try:
            self._tokenizer = AutoTokenizer.from_pretrained(model)
            self._model = AutoModelForSeq2SeqLM.from_pretrained(model)
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("nllb", f"không nạp được model {model!r}: {exc}") from exc

        self._torch = torch
        self._model.eval()
        if device != "cpu":
            try:
                self._model.to(device)
            except Exception:  # noqa: BLE001 - CPU-only thì ở lại CPU
                pass
        self.name = f"nllb:{model.rsplit('/', 1)[-1]}"
        self.max_new_tokens = max_new_tokens
        self.num_beams = num_beams
        self._lock = threading.Lock()

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        # NLLB về kỹ thuật phủ 200 ngôn ngữ, nhưng sản phẩm chỉ cam kết bộ 6
        # (`langs.SUPPORTED_LANGS`). Nhận thêm ngôn ngữ ngoài danh mục sẽ làm
        # UI cho chọn một ngôn ngữ mà TTS/ASR không đảm bảo.
        if not is_supported(src_lang) or not is_supported(tgt_lang):
            return False
        return to_nllb_code(src_lang) is not None and to_nllb_code(tgt_lang) is not None

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        src = to_nllb_code(src_lang)
        tgt = to_nllb_code(tgt_lang)
        if src is None or tgt is None:
            raise ProviderUnavailable(self.name, f"cặp {src_lang}->{tgt_lang} không hỗ trợ")
        if not text.strip():
            return MtResult(text="", src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=0)
        if src == tgt:
            return MtResult(text=text, src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=0)

        start = time.perf_counter()
        with self._lock:
            self._tokenizer.src_lang = src
            encoded = self._tokenizer(text, return_tensors="pt")
            forced_bos = self._tokenizer.convert_tokens_to_ids(tgt)
            with self._torch.no_grad():
                generated = self._model.generate(
                    **encoded,
                    forced_bos_token_id=forced_bos,
                    max_new_tokens=self.max_new_tokens,
                    max_length=None,   # tránh cảnh báo xung đột max_length mặc định 200
                    num_beams=self.num_beams,
                )
            out = self._tokenizer.batch_decode(generated, skip_special_tokens=True)[0]
        elapsed = int((time.perf_counter() - start) * 1000)
        return MtResult(
            text=_strip_lang_tag(out),
            src_lang=src_lang,
            tgt_lang=tgt_lang,
            elapsed_ms=elapsed,
        )