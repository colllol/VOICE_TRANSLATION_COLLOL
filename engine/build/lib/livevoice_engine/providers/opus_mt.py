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

**Định tuyến qua pivot.** OPUS-MT chỉ phát hành model `X-en`/`en-X`, nên trong
bộ 6 ngôn ngữ (`vi, en, zh, ja, ko, de`) chỉ các cặp có tiếng Anh là dịch thẳng.
Cặp còn lại (`vi->de`, `zh->ja`, ...) đi hai chặng qua tiếng Anh do
`langs.plan_route()` quyết định. Hệ quả phải biết trước khi đọc số đo: pivot là
**hai lần dịch**, sai số nhân lên và độ trễ gấp đôi — xem `docs/LANGUAGES.md`.
"""

from __future__ import annotations

import threading
import time

from ..langs import PIVOT_LANG, SUPPORTED_LANGS, normalize, plan_route
from .base import MtResult, ProviderUnavailable

# OPUS-MT có model chính thức cho các chặng đi/đến tiếng Anh. Các cặp khác
# trong bộ 6 (ví dụ vi->de) được thực hiện qua pivot en, không giả vờ có model
# trực tiếp (và không mở rộng sang các ngôn ngữ ngoài danh mục sản phẩm).
_KNOWN_PAIRS: frozenset[tuple[str, str]] = frozenset(
    (a, b) for lang in SUPPORTED_LANGS if lang != PIVOT_LANG for a, b in ((lang, PIVOT_LANG), (PIVOT_LANG, lang))
)


def _norm(lang: str) -> str:
    """Chuẩn hoá BCP-47/ISO: `vi-VN` -> `vi`; bỏ hoa."""
    return normalize(lang)


class OpusMt:
    def __init__(
        self,
        model_prefix: str = "Helsinki-NLP/opus-mt",
        max_new_tokens: int = 256,
        num_beams: int = 1,
    ) -> None:
        # Lazy import: supports(), same-language short-circuit và /health phải
        # hoạt động ngay cả khi máy chưa cài extras NMT. Chỉ một câu cần model
        # mới chạm transformers/torch (và khi đó _load() báo ProviderUnavailable).
        self._prefix = model_prefix
        self._max_new_tokens = max_new_tokens
        self._num_beams = num_beams
        self._cache: dict[tuple[str, str], tuple[object, object]] = {}
        self._locks = {pair: threading.Lock() for pair in _KNOWN_PAIRS}
        self._load_lock = threading.Lock()
        self.name = "opus-mt"

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        """True nếu dịch được — trực tiếp hoặc qua pivot — trong bộ 6 ngôn ngữ."""
        return plan_route(src_lang, tgt_lang, _KNOWN_PAIRS) is not None

    def ensure_available(self) -> None:
        """Kiểm tra extras NMT đã cài chưa; ném `ProviderUnavailable` nếu thiếu.

        Registry gọi hàm này ngay sau khi tạo provider để còn hạ cấp sang NLLB/fake
        **lúc khởi động**, thay vì để câu nói đầu tiên của người dùng mới phát hiện
        thiếu model. Tách khỏi `__init__` để phần định tuyến (`supports()`) test
        được trên máy không có transformers.
        """
        try:
            import torch  # noqa: F401
            from transformers import MarianMTModel, MarianTokenizer  # noqa: F401
        except Exception as exc:
            raise ProviderUnavailable("opus-mt", f"thiếu transformers/torch: {exc}") from exc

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
        except Exception as exc:
            raise ProviderUnavailable("opus-mt", f"không nạp được {model_id!r}: {exc}") from exc
        mdl.eval()
        self._cache[key] = (tok, mdl)
        return tok, mdl

    def _translate_pair(self, text: str, src: str, tgt: str) -> str:
        """Dịch **một chặng** đã biết là có model trực tiếp. Gọi dưới khoá."""
        # Chỉ tuần tự hoá phần nạp model lười; không giữ khoá chung khi sinh từ.
        with self._load_lock:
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
        return tok.batch_decode(generated, skip_special_tokens=True)[0].strip()  # type: ignore[attr-defined]

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        src, tgt = _norm(src_lang), _norm(tgt_lang)
        if not text.strip():
            return MtResult(text="", src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=0)
        if src == tgt:
            return MtResult(text=text, src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=0)

        route = plan_route(src, tgt, _KNOWN_PAIRS)
        if route is None:
            raise ProviderUnavailable(
                "opus-mt",
                f"cặp {src_lang}->{tgt_lang} không hỗ trợ (bộ 6: {', '.join(SUPPORTED_LANGS)})",
            )
        _kind, hops = route

        start = time.perf_counter()
        out = text
        for hop_src, hop_tgt in hops:
            # Mỗi lần chỉ giữ một khoá, kể cả tuyến phải dịch qua tiếng Anh.
            with self._locks[hop_src, hop_tgt]:
                out = self._translate_pair(out, hop_src, hop_tgt)
        elapsed = int((time.perf_counter() - start) * 1000)
        return MtResult(text=out, src_lang=src_lang, tgt_lang=tgt_lang, elapsed_ms=elapsed)
