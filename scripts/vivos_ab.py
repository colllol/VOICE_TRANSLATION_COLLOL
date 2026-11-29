#!/usr/bin/env python3
"""A/B hai model ggml trên giọng người thật có tham chiếu (VIVOS test).

Vì sao cần: fixture trong test/fixtures là audio tổng hợp (TTS), và model
fine-tune trên giọng người thật bị đánh giá sai trên đó. Script này lấy
thẳng VIVOS test (giọng đọc thật, có transcript) làm thang đo chuẩn.

Dùng:
    export WHISPER_CLI=/path/to/whisper-cli
    python scripts/vivos_ab.py --n 40 \
        --model-a ggml-base-q5_1.bin --model-b ggml-PhoWhisper-base-q5_1.bin \
        --out test/quality/asr_vivos_ab.json

Model path được tra trong --model-dir (mặc định: thư mục chứa model-a nếu
truyền đường dẫn tuyệt đối).
"""
import argparse
import json
import os
import re
import subprocess
import sys
import unicodedata
import urllib.request

ROWS_API = ("https://datasets-server.huggingface.co/rows?"
            "dataset=htdung167%2Fvivos-preprocessed-v2&config=default&split=test")


def fetch(n, cache_dir):
    os.makedirs(cache_dir, exist_ok=True)
    refs_path = os.path.join(cache_dir, "refs.jsonl")
    if os.path.exists(refs_path) and len(open(refs_path, encoding="utf-8").readlines()) >= n:
        return [json.loads(l) for l in open(refs_path, encoding="utf-8")][:n]

    rows = []
    for off in range(0, n, 10):
        url = f"{ROWS_API}&offset={off}&length={min(10, n - off)}"
        with urllib.request.urlopen(url, timeout=60) as r:
            rows.extend(item["row"] for item in json.load(r)["rows"])

    manifest = []
    for i, row in enumerate(rows):
        name = f"v{i:03d}.wav"
        path = os.path.join(cache_dir, name)
        if not os.path.exists(path) or os.path.getsize(path) < 1000:
            urllib.request.urlretrieve(row["audio"][0]["src"], path)
        manifest.append({
            "file": name,
            "ref": row.get("preprocessed_sentence") or row.get("original_sentence"),
            "src_path": row.get("path"),
        })

    with open(refs_path, "w", encoding="utf-8") as f:
        for m in manifest:
            f.write(json.dumps(m, ensure_ascii=False) + "\n")
    return manifest


def norm(s):
    """Thang chấm chuẩn (strict): NFC, lowercase, bỏ dấu câu, GIỮ dấu thanh.

    Đây là thang dùng để công bố. `scripts/wer_score.py` giữ bản sao của hàm
    này; nếu sửa, sửa cả hai để số trong tài liệu và số trong test khớp nhau.
    Bỏ dấu (đ→d) sẽ hạ WER ~2,3 điểm trên cùng dữ liệu — đừng trộn.
    """
    s = unicodedata.normalize("NFC", s or "").lower()
    s = re.sub(r"[^\w\s]", " ", s, flags=re.UNICODE)
    return re.sub(r"\s+", " ", s).strip().split()


def wer(ref, hyp):
    """Levenshtein mức từ; tiếng Việt tách âm tiết bằng dấu cách nên
    khoảng cách này trùng với WER âm tiết chuẩn của VIVOS."""
    r, h = norm(ref), norm(hyp)
    if not r:
        return 0.0, 0, 0
    prev = list(range(len(h) + 1))
    for i in range(1, len(r) + 1):
        cur = [i] + [0] * len(h)
        for j in range(1, len(h) + 1):
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1,
                         prev[j - 1] + (r[i - 1] != h[j - 1]))
        prev = cur
    return prev[len(h)] / len(r), prev[len(h)], len(r)


def transcribe(cli, model, wav, timeout=180):
    p = subprocess.run([cli, "-m", model, "-f", wav, "-l", "vi", "-nt", "-np"],
                       capture_output=True, timeout=timeout)
    return p.stdout.decode("utf-8", "replace").replace("\r", "").strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--n", type=int, default=40)
    ap.add_argument("--model-a", required=True)
    ap.add_argument("--model-b", required=True)
    ap.add_argument("--tag-a", default=None)
    ap.add_argument("--tag-b", default=None)
    ap.add_argument("--cache-dir", default="test/quality/vivos")
    ap.add_argument("--out", default="test/quality/asr_vivos_ab.json")
    ap.add_argument("--cli", default=os.environ.get("WHISPER_CLI", "whisper-cli"))
    args = ap.parse_args()

    refs = fetch(args.n, args.cache_dir)
    models = [
        (args.tag_a or os.path.basename(args.model_a), args.model_a),
        (args.tag_b or os.path.basename(args.model_b), args.model_b),
    ]

    out = {"cli": args.cli, "utterances": len(refs), "models": {}, "per_file": []}
    for tag, model in models:
        errs = words = 0
        per = []
        for i, item in enumerate(refs):
            hyp = transcribe(args.cli, model, os.path.join(args.cache_dir, item["file"]))
            w, e, n = wer(item["ref"], hyp)
            errs += e
            words += n
            per.append({"file": item["file"], "ref": item["ref"], "hyp": hyp, "wer": round(w, 4)})
            print(f"[{tag}] {i + 1}/{len(refs)} {item['file']} wer={w:.3f}", flush=True)
        out["models"][tag] = {
            "model": os.path.basename(model),
            "model_bytes": os.path.getsize(model),
            "errors": errs,
            "ref_words": words,
            "wer_corpus": round(errs / words, 4) if words else None,
        }
        out["per_file"].append({"model": tag, "files": per})

    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)

    print("\n=== SUMMARY")
    for tag, v in out["models"].items():
        print(f"{tag}: WER {v['wer_corpus']:.4f} ({v['errors']}/{v['ref_words']}) "
              f"{v['model_bytes'] / 1e6:.1f} MB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
