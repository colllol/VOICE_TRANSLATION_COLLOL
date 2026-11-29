"""Sinh danh sách từ dán trước (glossary) từ **nửa held-in** của bộ tham chiếu.

Vì sao phải tách nửa: glossary là thứ người dùng biết trước (tên riêng, thuật ngữ), nên nó
phải được dựng từ nguồn **không phải** tập đang chấm. Nếu lấy chính lỗi ASR của 40 câu rồi
sửa lại đúng 40 câu đó thì con số đo được là vô nghĩa.

Cách dựng:
1. Lấy refs của các file trong nửa held-in.
2. Ứng viên = cụm 1–3 âm tiết xuất hiện **ít** trong nửa đó (≤ 2 lần) — tức là từ hiếm,
   đúng loại người dùng sẽ khai trước (tên riêng, thuật ngữ chuyên ngành). Từ phổ thông
   ("của", "là", "những") bị loại vì xuất hiện nhiều.
3. Biến thể gần âm sinh bằng **quy tắc chính tả tiếng Việt**, không lấy từ lỗi của model:
   hỏi/ngã, tr/ch, s/x, d/gi/r, âm cuối c/t, n/ng, i/y. Mỗi biến thể đổi **một** chỗ — đổi
   nhiều chỗ cùng lúc tạo ra chuỗi vô nghĩa mà model cũng không nói ra.
4. Khử trùng, giới hạn số biến thể mỗi mục.

Dùng: python scripts/glossary_gen.py --refs <refs.jsonl> --holdin 0-19 --out <glossary.txt>
"""

import argparse
import itertools
import json
import re
import sys

# Bảng quy tắc: mỗi cặp là (ký tự/ký tự cuối đúng, biến thể hay bị nghe nhầm). Không phân biệt
# hoa thường — glossary so khớp ignoreCase.
TONE_PAIRS = [
    ("ả", "ã"), ("ã", "ả"), ("ẻ", "ẽ"), ("ẽ", "ẻ"), ("ỉ", "ĩ"), ("ĩ", "ỉ"),
    ("ỏ", "õ"), ("õ", "ỏ"), ("ủ", "ũ"), ("ũ", "ủ"), ("ỷ", "ỹ"), ("ỹ", "ỷ"),
    ("ả", "ạ"), ("ạ", "ả"),
]

ONSET_PAIRS = [
    ("tr", "ch"), ("ch", "tr"),
    ("s", "x"), ("x", "s"),
    ("d", "gi"), ("gi", "d"), ("d", "r"), ("r", "d"),
]

CODA_PAIRS = [
    ("c", "t"), ("t", "c"),
    ("n", "ng"), ("ng", "n"),
    ("i", "y"), ("y", "i"),
]

# Âm tiết tiếng Việt: phụ âm đầu + vần. Tách thô bằng regex trên chuỗi đã lowercase.
SYLLABLE = re.compile(r"^([a-zàáâãèéêìíòóôõùúýăđĩũơưạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ]*)$")

STOPWORDS = set("""
của và là có không những các một cho với thì mà này đó người được trong ra lên đến từ về
khi như để sẽ đã đang rồi cũng vẫn chỉ còn nữa rất quá lắm hơn nhất nhiều ít ai gì sao nào
tôi bạn anh chị em ông bà họ mình chúng ta hắn nó đây kia ấy thế vậy nên nhưng vì do nếu
""".split())


def variants_for_syllable(syl):
    """Các biến thể của **một** âm tiết, mỗi biến thể đổi đúng một chỗ."""
    out = set()
    s = syl.lower()

    # đổi dấu thanh
    for i, ch in enumerate(s):
        for a, b in TONE_PAIRS:
            if ch == a:
                out.add(s[:i] + b + s[i + 1:])

    # đổi phụ âm đầu
    for a, b in ONSET_PAIRS:
        if s.startswith(a):
            out.add(b + s[len(a):])

    # đổi âm cuối
    for a, b in CODA_PAIRS:
        if s.endswith(a) and len(s) > len(a):
            out.add(s[: len(s) - len(a)] + b)

    out.discard(s)
    return out


def variants_for_term(syllables, cap):
    """Biến thể của cả cụm: mỗi lần chỉ đổi một âm tiết trong cụm."""
    out = []
    for idx, syl in enumerate(syllables):
        for v in variants_for_syllable(syl):
            term = list(syllables)
            term[idx] = v
            out.append(" ".join(term))
    # khử trùng, ưu tiên biến thể ngắn gọn (một âm tiết bị đổi)
    seen = []
    for t in out:
        if t not in seen:
            seen.append(t)
    return seen[:cap]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--refs", required=True)
    ap.add_argument("--holdin", default="0-19", help="khoảng index file dùng để dựng (vd 0-19)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--max-freq", type=int, default=2, help="cụm xuất hiện ≤ n lần được coi là từ hiếm")
    ap.add_argument("--max-variants", type=int, default=10)
    ap.add_argument("--max-entries", type=int, default=150)
    args = ap.parse_args()

    lo, hi = (int(x) for x in args.holdin.split("-"))
    rows = [json.loads(l) for l in open(args.refs, encoding="utf-8")]
    def idx(row):
        m = re.search(r"(\d+)", row["file"])
        return int(m.group(1)) if m else -1

    rows = [r for r in rows if lo <= idx(r) <= hi]

    # đếm tần suất cụm 1..3 âm tiết
    freq = {}
    for r in rows:
        sents = [s for s in re.split(r"[.,!?;:…\"()\-]", r["ref"]) if s.strip()]
        for s in sents:
            toks = s.lower().split()
            # Chỉ 1 âm tiết: n-gram trượt qua ranh giới từ sinh ra cụm rác ("ảnh quảng",
            # "xác khôn") và chính chúng gây sửa sai câu đúng — đã thấy khi chạy thử 2-gram.
            for n in (1,):
                for i in range(len(toks) - n + 1):
                    gram = " ".join(toks[i:i + n])
                    if all(SYLLABLE.match(t) for t in toks[i:i + n]):
                        freq[gram] = freq.get(gram, 0) + 1

    # cụm hiếm, không chứa từ dừng, ưu tiên cụm dài (thuật ngữ) rồi tới âm tiết đơn
    cands = []
    for gram, c in freq.items():
        toks = gram.split()
        if c > args.max_freq:
            continue
        if any(t in STOPWORDS for t in toks):
            continue
        if all(len(t) < 2 for t in toks):
            continue
        cands.append((len(toks), -c, gram))
    cands.sort(reverse=True)

    # bỏ mục mà cụm này là chuỗi con của một mục dài hơn đã nhận (glossary ưu tiên cụm dài,
    # giữ cả hai chỉ làm file dài vô ích)
    chosen, seen_terms = [], set()
    for _, _, gram in cands:
        if any(gram in t.split() for t in seen_terms):
            pass
        chosen.append(gram)
        seen_terms.add(gram)
        if len(chosen) >= args.max_entries:
            break

    lines = [
        "# Sinh tự động từ nửa held-in (v%03d–v%03d) của bộ tham chiếu." % (lo, hi),
        "# Biến thể gần âm do quy tắc chính tả (hỏi/ngã, tr/ch, s/x, d/gi/r, c/t, n/ng, i/y),",
        "# KHÔNG lấy từ lỗi của model trên tập đang chấm.",
    ]
    entries = 0
    for gram in chosen:
        syls = gram.split()
        vs = variants_for_term(syls, args.max_variants)
        if not vs:
            continue
        lines.append("%s = %s" % (gram, ", ".join([gram] + vs)))
        entries += 1

    open(args.out, "w", encoding="utf-8", newline="\n").write("\n".join(lines) + "\n")
    print(f"{entries} mục từ -> {args.out} ({sum(len(l.split(',')) for l in lines[3:])} biến thể)")
    return 0


if __name__ == "__main__":
    sys.exit(main())