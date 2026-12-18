"""Xuất tài nguyên tokenizer OPUS-MT sang dạng Kotlin đọc thẳng (không cần JSON).

Đầu vào (đã tải sẵn):  D:/Android/models/opus/<pair>/tokenizer_plain.json + config.json
Đầu ra:                 D:/Android/models/opus/<pair>/tok.txt

Vì sao không đọc tokenizer.json lúc chạy: file đó 1,9 MB JSON với `normalizer` rỗng và
53.739 mục vocab, và Android không có thư viện `tokenizers`. Dạng phẳng dưới đây chỉ
cần đọc từng dòng, dựng trie codepoint, chạy Viterbi — đúng bằng chi phí tối thiểu.

Định dạng tok.txt (UTF-8, LF):
    MT1 pair=vi-en start=53738 eos=0 unk=2 pad=53738 heads=8 headdim=64 layers=6 vocab=53739 maxlen=16
    <piece>\t<score>          # đúng vocab_size dòng, id = số thứ tự từ 0
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path


def export(pair: str, root: Path) -> Path:
    d = root / pair
    tj = json.loads((d / "tokenizer_plain.json").read_text(encoding="utf-8"))
    cfg = json.loads((d / "config.json").read_text(encoding="utf-8"))

    vocab = tj["model"]["vocab"]
    unk_id = int(tj["model"]["unk_id"])
    start_id = int(cfg["decoder_start_token_id"])
    eos_id = int(cfg["eos_token_id"])
    pad_id = int(cfg.get("pad_token_id", start_id))
    heads = int(cfg.get("decoder_attention_heads", 8))
    d_model = int(cfg.get("d_model", 512))
    if d_model % heads:
        raise SystemExit(f"{pair}: d_model {d_model} không chia hết cho heads {heads}")
    layers = int(cfg.get("decoder_layers", 6))

    # Bản phẳng chỉ an toàn khi piece không lẫn ký tự phân dòng / tab.
    for i, (piece, _) in enumerate(vocab):
        if any(c in piece for c in "\t\n\r"):
            raise SystemExit(f"{pair}: mảnh id {i} chứa tab/xuống dòng, cần đổi định dạng")
        if piece == "":
            raise SystemExit(f"{pair}: mảnh id {i} rỗng")

    maxlen = max(len(p) for p, _ in vocab)
    out = d / "tok.txt"
    with out.open("w", encoding="utf-8", newline="\n") as f:
        f.write(f"MT1 pair={pair} start={start_id} eos={eos_id} unk={unk_id} "
                f"pad={pad_id} heads={heads} headdim={d_model // heads} "
                f"layers={layers} vocab={len(vocab)} maxlen={maxlen}\n")
        for piece, score in vocab:
            # repr() giữ nguyên dấu cách đầu/cuối nếu có, Kotlin đọc bằng Split(2)
            f.write(f"{piece}\t{score!r}\n")
    print(f"{pair}: {out} ({out.stat().st_size // 1024} KB, vocab {len(vocab)}, "
          f"start {start_id}, eos {eos_id}, unk {unk_id})")
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="D:/Android/models/opus")
    ap.add_argument("--pair", action="append", default=None)
    args = ap.parse_args()
    root = Path(args.root)
    for pair in args.pair or ["vi-en", "en-vi"]:
        export(pair, root)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())