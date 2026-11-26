"""Kiểm chứng decode loop OPUS-MT int8 trên desktop trước khi port sang Kotlin.

Mục đích: chốt *thuật toán* (SentencePiece + greedy decode + KV cache) trong một môi
trường chạy được ngay, để bản ORT Mobile sau đó chỉ là chuyển ngữ nghĩa.

Đối chiếu: `test/quality/bench_real.json` là output của engine Python cũ (pipeline có
sẵn). Nếu decode tay ra cùng chuỗi thì loop đúng.

    python tools/mt_desktop_check.py --dir D:/Android/models/opus/vi-en --text "Xin chào"
    python tools/mt_desktop_check.py --dir ... --compare test/quality/bench_real.json
"""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

N_HEADS = 8
HEAD_DIM = 64


class MtPair:
    """Một chiều dịch: encoder + decoder + SentencePiece nguồn/đích."""

    def __init__(self, dirpath: Path, use_split_decoder: bool = False):
        self.dir = dirpath
        d = str(dirpath)
        self.enc = ort.InferenceSession(f"{d}/encoder_model_quantized.onnx",
                                        providers=["CPUExecutionProvider"])
        self.split = use_split_decoder
        if use_split_decoder:
            self.dec_first = ort.InferenceSession(f"{d}/decoder_model_quantized.onnx",
                                                  providers=["CPUExecutionProvider"])
            self.dec_past = ort.InferenceSession(
                f"{d}/decoder_with_past_model_quantized.onnx",
                providers=["CPUExecutionProvider"])
        else:
            self.dec = ort.InferenceSession(f"{d}/decoder_model_merged_quantized.onnx",
                                            providers=["CPUExecutionProvider"])

        cfg = json.loads((dirpath / "config.json").read_text(encoding="utf-8"))
        self.start_id = cfg["decoder_start_token_id"]
        self.eos_id = cfg["eos_token_id"]

        # KHÔNG dùng source.spm/target.spm: hai file đó có 32.000 mảnh và không khớp
        # embedding 53.739 của model đã convert (sinh ra câu rác kiểu "lot movie Satan").
        # tokenizer.json là Unigram 53.739 mảnh, đúng vocab của model.
        # tokenizer_plain.json = bản copy đã bỏ `normalizer` (charsmap null làm
        # thư viện Rust panic). Android sẽ tự đọc vocab/score, không cần charsmap.
        self.tk = Tokenizer.from_file(f"{d}/tokenizer_plain.json")

    def translate(self, text: str, max_new: int = 128) -> dict:
        # `encode()` đã chèn eos qua post-processor (ids cuối = eos_token_id). Cộng thêm
        # một eos nữa là SAI: encoder nhận hai eos liền nhau, decoder lệch phân phối và
        # câu dịch đổi hẳn (vd "Trạm xe lửa ở đâu?" -> "Ga tàu đâu?"). Đối chiếu
        # `test/quality/bench_real.json` (engine cũ, một eos): 3/6 khớp với một eos,
        # 1/6 với hai eos.
        ids = self.tk.encode(text).ids
        src = np.array([ids], dtype=np.int64)
        mask = np.ones_like(src)

        t0 = time.perf_counter()
        hidden = self.enc.run(None, {"input_ids": src, "attention_mask": mask})[0]
        enc_ms = (time.perf_counter() - t0) * 1000

        out_ids: list[int] = []
        step_times: list[float] = []

        if self.split:
            t0 = time.perf_counter()
            outs = self.dec_first.run(None, {
                "input_ids": np.array([[self.start_id]], dtype=np.int64),
                "encoder_attention_mask": mask,
                "encoder_hidden_states": hidden,
            })
            step_times.append((time.perf_counter() - t0) * 1000)
            names = [o.name for o in self.dec_first.get_outputs()]
            nxt = int(np.argmax(outs[names.index("logits")][0, -1]))
            past = {n.replace("present", "past_key_values", 1): v
                    for n, v in zip(names, outs) if n.startswith("present")}
            if nxt != self.eos_id:
                out_ids.append(nxt)
            while len(out_ids) < max_new:
                t0 = time.perf_counter()
                # decoder_with_past KHÔNG nhận encoder_hidden_states: cross-attention
                # đã nằm sẵn trong past_key_values.*.encoder.* do bước đầu trả về.
                outs = self.dec_past.run(None, {
                    "input_ids": np.array([[out_ids[-1]]], dtype=np.int64),
                    "encoder_attention_mask": mask,
                    **past,
                })
                step_times.append((time.perf_counter() - t0) * 1000)
                names = [o.name for o in self.dec_past.get_outputs()]
                nxt = int(np.argmax(outs[names.index("logits")][0, -1]))
                if nxt == self.eos_id:
                    break
                out_ids.append(nxt)
                # Bản with_past chỉ trả KV của self-attention; cross-attention giữ
                # nguyên từ bước đầu nên phải update tại chỗ, không thay cả dict.
                for n, v in zip(names, outs):
                    if n.startswith("present"):
                        past[n.replace("present", "past_key_values", 1)] = v
        else:
            kv = [i.name for i in self.dec.get_inputs()
                  if i.name.startswith("past_key_values")]
            past = {n: np.zeros((1, N_HEADS, 0, HEAD_DIM), dtype=np.float32) for n in kv}
            cur = np.array([[self.start_id]], dtype=np.int64)
            for step in range(max_new):
                feed = {
                    "input_ids": cur,
                    "encoder_attention_mask": mask,
                    "encoder_hidden_states": hidden,
                    # Nhánh If của bản export: False = chưa có cache, True = đã có.
                    "use_cache_branch": np.array([step > 0]),
                }
                feed.update(past)
                t0 = time.perf_counter()
                outs = self.dec.run(None, feed)
                step_times.append((time.perf_counter() - t0) * 1000)

                names = [o.name for o in self.dec.get_outputs()]
                nxt = int(np.argmax(outs[names.index("logits")][0, -1]))
                if nxt == self.eos_id:
                    break
                out_ids.append(nxt)
                # Cross-attention KV chỉ đúng ở lần chạy đầu; nhánh có cache trả về
                # tensor rỗng (0, 8, 1, 64) nên ghi đè sẽ làm hỏng bước sau.
                for n, v in zip(names, outs):
                    if not n.startswith("present"):
                        continue
                    key = n.replace("present", "past_key_values", 1)
                    if ".decoder." in key or step == 0:
                        past[key] = v
                cur = np.array([[nxt]], dtype=np.int64)

        dec_ms = sum(step_times)
        return {
            "text": self.tk.decode(out_ids, skip_special_tokens=True),
            "src_tokens": len(ids),
            "out_tokens": len(out_ids),
            "enc_ms": round(enc_ms, 1),
            "dec_ms": round(dec_ms, 1),
            "dec_per_token_ms": round(dec_ms / max(len(step_times), 1), 1),
            "total_ms": round(enc_ms + dec_ms, 1),
        }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--text", action="append", default=None)
    ap.add_argument("--repeat", type=int, default=1)
    ap.add_argument("--split-decoder", action="store_true")
    ap.add_argument("--compare", default=None,
                    help="dịch lại câu nguồn trong file này (mỗi dòng có 'text' và 'vi2en'/'en2vi')")
    args = ap.parse_args()

    mt = MtPair(Path(args.dir), use_split_decoder=args.split_decoder)
    direction = "vi-en" if "vi-en" in args.dir else "en-vi"

    if args.compare:
        rows = json.loads(Path(args.compare).read_text(encoding="utf-8"))
        same = diff = 0
        for row in rows:
            src = row.get("text") or row.get("src")
            if not src:
                continue
            ref = row.get("vi2en" if direction == "vi-en" else "en2vi")
            r = mt.translate(src)
            ok = ref is not None and r["text"].strip() == str(ref).strip()
            same += ok
            diff += not ok
            print(json.dumps({"src": src, "got": r["text"], "ref": ref, "match": ok},
                             ensure_ascii=False))
        print(f"\nkhớp {same} / lệch {diff}")
        return 0 if diff == 0 else 1

    for t in args.text or []:
        for i in range(args.repeat):
            r = mt.translate(t)
            print(json.dumps({"src": t, "run": i, **r}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())