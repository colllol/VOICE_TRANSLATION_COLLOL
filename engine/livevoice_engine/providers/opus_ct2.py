"""OPUS-MT Việt ↔ Anh đã chuyển sang CTranslate2 int8, chỉ nạp từ ổ đĩa."""
from __future__ import annotations

import threading
import time
from pathlib import Path

from ..langs import normalize
from .base import MtResult, ProviderUnavailable


class OpusCt2:
    name = 'opus-ct2-int8'
    pairs = (('vi', 'en'), ('en', 'vi'))

    def __init__(self, root: str | Path, max_new_tokens: int = 96, beam_size: int = 2,
                 extra_pairs: str = ""):
        self.root = Path(root)
        self.limit = max_new_tokens
        extra = []
        for tok in (extra_pairs or "").replace(";", ",").split(","):
            tok = tok.strip().lower()
            if tok and "-" in tok:
                a, b = tok.split("-", 1)
                if (a, b) not in self.pairs:
                    extra.append((a.strip(), b.strip()))
        self.pairs = self.pairs + tuple(extra)
        # beam 2 so với greedy: vi_02 "scheduled" -> "has been moved", vi_03
        # "Send me a bill..." -> "Please send me a bill..." (đo trên 6 fixture,
        # chậm hơn ~10–20 ms/câu; xem docs/WINDOWS-V3.md mục vòng 4).
        self.beam_size = max(1, int(beam_size))
        self._locks = {pair: threading.Lock() for pair in self.pairs}
        self._models = {}
        for pair in self.pairs:
            folder = self.root / '-'.join(pair)
            for filename in ('source.spm', 'target.spm', 'config.json', 'model.bin', 'shared_vocabulary.json'):
                if not (folder / filename).is_file():
                    raise ProviderUnavailable(self.name, f'Thiếu {folder.name}/{filename}')

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        return (normalize(src_lang), normalize(tgt_lang)) in self.pairs

    def _load(self, pair):
        if pair not in self._models:
            import ctranslate2
            import sentencepiece as sp

            folder = self.root / '-'.join(pair)
            source = sp.SentencePieceProcessor(model_file=str(folder / 'source.spm'))
            target = sp.SentencePieceProcessor(model_file=str(folder / 'target.spm'))
            model = ctranslate2.Translator(str(folder), device='cpu', compute_type='int8', intra_threads=2)
            self._models[pair] = source, target, model
        return self._models[pair]

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        pair = normalize(src_lang), normalize(tgt_lang)
        if pair not in self.pairs:
            raise ProviderUnavailable(self.name, f'Chưa có cặp dịch {pair[0]}-{pair[1]}')
        if not text.strip():
            return MtResult('', src_lang, tgt_lang, 0)
        start = time.perf_counter()
        with self._locks[pair]:
            try:
                source, target, model = self._load(pair)
                tokens = source.encode(text, out_type=str) + ['</s>']
                if len(tokens) > 512:
                    raise ProviderUnavailable(self.name, 'Câu vượt giới hạn đầu vào')
                item = model.translate_batch([tokens], beam_size=self.beam_size, max_decoding_length=self.limit)[0]
                pieces = item.hypotheses[0]
                if not pieces or len(pieces) >= self.limit:
                    raise ProviderUnavailable(self.name, 'Bản dịch trống hoặc chưa hoàn chỉnh')
                out = target.decode(pieces).strip()
            except (ImportError, RuntimeError, OSError, ValueError) as exc:
                if isinstance(exc, ProviderUnavailable):
                    raise
                raise ProviderUnavailable(self.name, f'Lỗi dịch cục bộ: {type(exc).__name__}') from exc
        return MtResult(out, src_lang, tgt_lang, int(1000 * (time.perf_counter() - start)))
