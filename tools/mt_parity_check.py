"""Nghiệm thu OD-3: chrF++ bản dịch on-device (int8, đường Kotlin) vs provider `opus-mt`
của engine cũ trên cùng câu, + p50/p95 độ trễ decode. Chạy trên desktop làm mốc;
số trên máy thật do MtBenchActivity đo.

    python tools/mt_parity_check.py
"""
import json
import statistics
import sys
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
import sacrebleu
from tokenizers import Tokenizer

ROOT = Path('D:/Android/models/opus')
N_HEADS, HEAD_DIM = 8, 64


class Mt:
    def __init__(self, pair):
        d = ROOT / pair
        self.enc = ort.InferenceSession(str(d / 'encoder_model_quantized.onnx'),
                                        providers=['CPUExecutionProvider'])
        self.dec = ort.InferenceSession(str(d / 'decoder_model_merged_quantized.onnx'),
                                        providers=['CPUExecutionProvider'])
        cfg = json.loads((d / 'config.json').read_text(encoding='utf-8'))
        self.start = cfg['decoder_start_token_id']
        self.eos = cfg['eos_token_id']
        self.tk = Tokenizer.from_file(str(d / 'tokenizer_plain.json'))
        self.names = [i.name for i in self.dec.get_inputs()]
        self.outs = [o.name for o in self.dec.get_outputs()]

    def translate(self, text):
        ids = self.tk.encode(text).ids
        src = np.array([ids], dtype=np.int64)
        mask = np.ones_like(src)
        hidden = self.enc.run(None, {'input_ids': src, 'attention_mask': mask})[0]
        past = {n: np.zeros((1, N_HEADS, 0, HEAD_DIM), dtype=np.float32)
                for n in self.names if n.startswith('past_key_values.')}
        cur = np.array([[self.start]], dtype=np.int64)
        first, out = None, []
        t0 = time.perf_counter()
        for step in range(128):
            feed = {'input_ids': cur, 'encoder_attention_mask': mask,
                    'encoder_hidden_states': hidden,
                    'use_cache_branch': np.array([step > 0])}
            feed.update(past)
            named = dict(zip(self.outs, self.dec.run(None, feed)))
            nxt = int(np.argmax(named['logits'][0, -1]))
            if first is None:
                first = named
            past = {o.replace('present', 'past_key_values'):
                    (named[o] if '.decoder.' in o else first[o])
                    for o in self.outs if o.startswith('present')}
            if nxt == self.eos:
                break
            out.append(nxt)
            cur = np.array([[nxt]], dtype=np.int64)
        return self.tk.decode(out), (time.perf_counter() - t0) * 1000, len(out)


def main() -> int:
    bench = json.loads(Path('test/quality/bench_real.json').read_text(encoding='utf-8'))
    pairs = {'en': Mt('en-vi'), 'vi': Mt('vi-en')}
    rows = []
    for row in bench:
        mt = pairs[row['file'][:2]]
        mt.translate(row['text'])  # warm-up
        samples = [mt.translate(row['text']) for _ in range(3)]
        text, ms, nout = samples[-1]
        rows.append({
            'src': row['text'], 'ref': row['opus-mt_text'], 'hyp': text,
            'ms': ms, 'ms_per_token': ms / max(nout, 1), 'out_tokens': nout,
            'samples': [round(s[1], 1) for s in samples],
        })

    hyps = [r['hyp'] for r in rows]
    refs = [r['ref'] for r in rows]
    chrf = sacrebleu.corpus_chrf(hyps, [refs], word_order=2)
    lat = sorted(r['ms'] for r in rows)
    per_tok = sorted(r['ms_per_token'] for r in rows)

    def pct(xs, p):
        return xs[min(len(xs) - 1, max(0, round((len(xs) - 1) * p)))]

    out = {
        'n': len(rows),
        'chrfpp_corpus': round(chrf.score, 2),
        'chrfpp_per_sentence': [
            round(sacrebleu.sentence_chrf(h, [r], word_order=2).score, 1)
            for h, r in zip(hyps, refs)
        ],
        'exact_match': sum(h == r for h, r in zip(hyps, refs)),
        'decode_ms_p50': round(pct(lat, 0.5), 1),
        'decode_ms_p95': round(pct(lat, 0.95), 1),
        'ms_per_token_p50': round(pct(per_tok, 0.5), 1),
        'rows': rows,
    }
    print(json.dumps(out, ensure_ascii=False, indent=2))
    Path('test/quality/mt_parity.json').write_text(
        json.dumps(out, ensure_ascii=False, indent=2), encoding='utf-8')
    return 0


if __name__ == '__main__':
    sys.exit(main())