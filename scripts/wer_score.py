#!/usr/bin/env python3
"""Chấm WER cho mọi artifact bench bằng **một** thang chuẩn hoá duy nhất.

Vì sao cần: đã có lần hai con số WER của cùng một model bị công bố trên hai
thang khác nhau — `scripts/vivos_ab.py` giữ dấu (chỉ bỏ dấu câu), còn lượt
chấm tay thì bỏ toàn bộ dấu tiếng Việt. Cùng 40 file, cùng hypothesis, cho ra
9,96 % và 7,52 %; nhìn vào tưởng model khác nhau. Script này chốt một thang:

    strict  (mặc định, dùng để công bố) — NFC, lowercase, bỏ dấu câu, GIỮ dấu
            thanh. "má" và "ma" là hai âm tiết khác nhau.
    lenient (chỉ để tham khảo) — bỏ toàn bộ dấu, đ→d. Dùng khi cần so với các
            báo cáo quốc tế vốn bỏ dấu, KHÔNG dùng để công bố chất lượng.

Ba nguồn chấm được:
    --device-json  JSON của `scripts/asr_bench.sh` (khoá runs[].file / .text)
    --ab-json      JSON của `scripts/vivos_ab.py` (per_file[].ref/.hyp)
    --text         file "tên|transcript" mỗi dòng (A/B desktop tự do)
    --pipeline-json artifact LocalBenchActivity: frame → VAD → cắt câu → ASR trên máy

Dùng:
    python scripts/wer_score.py --refs D:/Android/models/vi-real/vivosb/refs.jsonl \
        --device-json test/quality/asr_route_auto_vivos.json
    python scripts/wer_score.py --refs .../refs.jsonl \
        --text /tmp/asr_ts_ab/with_ts.txt --text /tmp/asr_ts_ab/no_ts.txt
"""
import argparse
import json
import os
import re
import sys
import unicodedata


def norm_strict(s):
    """Thang công bố: giữ dấu thanh, bỏ dấu câu."""
    s = unicodedata.normalize("NFC", s or "").lower()
    s = re.sub(r"[^\w\s]", " ", s, flags=re.UNICODE)
    return re.sub(r"\s+", " ", s).strip().split()


def norm_lenient(s):
    """Thang tham khảo: bỏ toàn bộ dấu (đ→d, NFD rồi bỏ Mn)."""
    s = (s or "").lower().replace("đ", "d")
    s = unicodedata.normalize("NFD", s)
    s = "".join(c for c in s if unicodedata.category(c) != "Mn")
    return re.findall(r"[a-z0-9]+", s)


NORMS = {"strict": norm_strict, "lenient": norm_lenient}


def lev(a, b):
    """Levenshtein mức âm tiết; tiếng Việt tách âm tiết bằng dấu cách."""
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def load_refs(path):
    """refs.jsonl: {"file": "v000.wav", "ref": "...", "src_path": "..."}"""
    refs = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            o = json.loads(line)
            refs[os.path.splitext(os.path.basename(o["file"]))[0]] = o["ref"]
    return refs


def pairs_from_device_json(path, refs):
    """asr_bench.sh ghi runs[] = {file, text, ...}"""
    runs = json.load(open(path, encoding="utf-8"))["runs"]
    out = []
    for r in runs:
        key = os.path.splitext(os.path.basename(r["file"]))[0]
        out.append((refs[key], r.get("text") or ""))
    return out


def pairs_from_pipeline_json(path, refs):
    """Artifact của LocalBenchActivity: runs[] = {file, utterances[].text}.

    Đây là đường on-device **thật** (frame 640 B → VAD → cắt câu → ASR), khác
    `--device-json` vốn chỉ đo riêng ASR trên cả file. Một file có thể ra nhiều
    câu nên nối bằng dấu cách trước khi chấm, đúng như người dùng sẽ đọc.
    """
    runs = json.load(open(path, encoding="utf-8"))["runs"]
    out = []
    for r in runs:
        key = os.path.splitext(os.path.basename(r["file"]))[0]
        text = " ".join(u.get("text") or "" for u in r.get("utterances") or [])
        if key in refs:
            out.append((refs[key], text))
    return out


def pairs_from_ab_json(path):
    """vivos_ab.py ghi per_file[] = {model, files: [{ref, hyp}]}"""
    d = json.load(open(path, encoding="utf-8"))
    out = []
    for block in d["per_file"]:
        out.append((block["model"], [(f["ref"], f["hyp"]) for f in block["files"]]))
    return out


def pairs_from_text(path):
    """Mỗi dòng: tên|transcript (transcript có thể rỗng)."""
    out = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if "|" not in line:
                continue
            k, v = line.split("|", 1)
            out[k.strip()] = v
    return out


def score(pairs, norm):
    err = sum(lev(norm(r), norm(h)) for r, h in pairs)
    den = sum(len(norm(r)) for r, h in pairs)
    return err, den


def report(label, pairs):
    cells = []
    for name, norm in NORMS.items():
        err, den = score(pairs, norm)
        cells.append(f"{name} {100 * err / den:6.2f} % ({err}/{den})" if den else f"{name} n/a")
    print(f"{label:38s} " + "  ".join(cells))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--refs", required=True, help="refs.jsonl có khoá file/ref")
    ap.add_argument("--device-json", action="append", default=[])
    ap.add_argument("--ab-json", action="append", default=[])
    ap.add_argument("--text", action="append", default=[])
    ap.add_argument("--pipeline-json", action="append", default=[],
                    help="artifact LocalBenchActivity (cắt câu + ASR + MT trên máy)")
    ap.add_argument("--text-dir", default=".", help="thư mục chứa file --text")
    args = ap.parse_args()

    refs = load_refs(args.refs)
    print(f"tham chiếu: {len(refs)} câu, {sum(len(norm_strict(v)) for v in refs.values())} âm tiết")
    print(f"{'nguồn':38s} strict = công bố, lenient = tham khảo\n" + "-" * 92)

    for p in args.device_json:
        report(f"device {os.path.basename(p)}", pairs_from_device_json(p, refs))
    for p in args.pipeline_json:
        report(f"pipeline {os.path.basename(p)}", pairs_from_pipeline_json(p, refs))
    for p in args.ab_json:
        for tag, pairs in pairs_from_ab_json(p):
            report(f"desktop {tag}", pairs)
    for p in args.text:
        path = p if os.path.exists(p) else os.path.join(args.text_dir, p)
        d = pairs_from_text(path)
        pairs = [(refs[k], d.get(k, "")) for k in sorted(d) if k in refs]
        report(f"text {os.path.basename(path)} ({len(pairs)} câu)", pairs)
    return 0


if __name__ == "__main__":
    sys.exit(main())
