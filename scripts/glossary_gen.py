"""Sinh danh sách từ dán trước (glossary) từ **nửa held-in** của bộ tham chiếu.

Vì sao phải tách nửa: glossary là thứ người dùng biết trước (tên riêng, thuật ngữ), nên nó
phải được dựng từ nguồn **không phải** tập đang chấm. Nếu lấy chính lỗi ASR của 40 câu rồi
sửa lại đúng 40 câu đó thì con số đo được là vô nghĩa.

Hai chế độ:

``--mode rules``
    Ứng viên = âm tiết hiếm trong nửa dev (≤ ``--max-freq`` lần) — đúng loại từ người dùng
    sẽ khai trước (tên riêng, thuật ngữ chuyên ngành). Biến thể sinh bằng **quy tắc chính tả
    tiếng Việt**: hỏi/ngã, tr/ch, s/x, d/gi/r, âm cuối c/t, n/ng, i/y. Mỗi biến thể đổi
    **một** chỗ.
    **Chỉ giữ biến thể chưa từng xuất hiện trong nửa dev.** Bảng quy tắc là đối xứng nên
    không tự biết đâu là cách viết đúng: "khôn" (1 lần) sinh ra "không" (4 lần) và glossary
    sửa mọi "không" thành "khôn". Một biến thể đã xuất hiện trong văn bản tham chiếu là từ
    thật, sửa nó là phá câu — bản đầu thiếu chốt này và WER tăng 10,37 % -> 12,80 %.

``--mode dev-errors``
    Dựng từ chính lỗi của model trên nửa dev: so khớp từ giữa ref và hyp của v000–v019,
    lấy cặp (hyp -> ref). Đây là cận trên của cái một glossary do người dùng tuyển sẽ làm
    được, vì nó biết đúng những từ model hay nghe nhầm. Vẫn lọc: cụm sai phải **không**
    xuất hiện trong ref nửa dev, nếu không thì thay nó ở mọi chỗ sẽ phá các câu khác.

Dùng:
    python scripts/glossary_gen.py --refs <refs.jsonl> --holdin 0-19 --mode rules --out <f>
    python scripts/glossary_gen.py --refs <refs.jsonl> --holdin 0-19 --mode dev-errors \
        --hyp-json <bench.json> --out <f>
"""

import argparse
import difflib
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


def dev_vocab(rows):
    """Tần suất mọi âm tiết trong nửa dev — dùng để biết một biến thể có phải từ thật không."""
    vocab = {}
    for r in rows:
        for s in re.split(r"[.,!?;:…\"()\-]", r["ref"]):
            for tok in s.lower().split():
                if SYLLABLE.match(tok):
                    vocab[tok] = vocab.get(tok, 0) + 1
    return vocab


def edit_distance(a, b):
    """Levenshtein trên chuỗi ký tự — đủ để chặn cặp lệch xa."""
    if a == b:
        return 0
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def build_dev_errors(rows, hyp, vocab, args):
    """Cặp (cụm sai -> cụm đúng) từ lỗi model trên nửa dev."""
    pairs = {}
    for r in rows:
        key = r["file"].replace(".wav", "")
        if key not in hyp:
            continue
        ref = r["ref"].lower().split()
        h = (hyp[key].get("text") or "").lower().split()
        if not h:
            continue
        sm = difflib.SequenceMatcher(a=ref, b=h, autojunk=False)
        for tag, i1, i2, j1, j2 in sm.get_opcodes():
            if tag != "replace" or i2 - i1 > 3 or j2 - j1 > 3:
                continue
            right, wrong = " ".join(ref[i1:i2]), " ".join(h[j1:j2])
            if not right or not wrong or right == wrong:
                continue
            # Lỗi đồng âm thật: cùng số âm tiết và gần nhau về chữ. Cặp lệch xa là rác căn
            # chỉnh ("tuy nhiên" <-> "hiển nhiên"), đem vào glossary chỉ phá câu.
            if len(right.split()) != len(wrong.split()):
                continue
            if edit_distance(right, wrong) > 3:
                continue
            # cụm sai phải KHÔNG phải từ thật trong văn bản tham chiếu
            if any(t in vocab for t in wrong.split()):
                continue
            if not all(SYLLABLE.match(t) for t in (right + " " + wrong).split()):
                continue
            pairs[(wrong, right)] = pairs.get((wrong, right), 0) + 1

    items = sorted(pairs.items(), key=lambda kv: (-kv[1], -len(kv[0][0].split())))
    return [(right, [wrong]) for (wrong, right), _ in items[: args.max_entries]]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--refs", required=True)
    ap.add_argument("--holdin", default="0-19", help="khoảng index file dùng để dựng (vd 0-19)")
    ap.add_argument("--mode", default="rules", choices=["rules", "dev-errors"])
    ap.add_argument("--hyp-json", default="", help="bench json của nửa dev, cho --mode dev-errors")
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

    vocab = dev_vocab(rows)

    if args.mode == "dev-errors":
        if not args.hyp_json:
            print("--mode dev-errors cần --hyp-json", file=sys.stderr)
            return 2
        d = json.load(open(args.hyp_json, encoding="utf-8"))
        hyp = {}
        for run in d["runs"]:
            key = run["file"].replace(".wav", "")
            hyp[key] = run["utterances"][0] if run.get("utterances") else {}
        built = build_dev_errors(rows, hyp, vocab, args)
        header = [
            "# Sinh từ lỗi model trên nửa dev (v%03d–v%03d) — không phải tập đang chấm." % (lo, hi),
            "# Mỗi dòng: cụm đúng = cụm sai model đã nghe ra trên nửa dev.",
            "# Lọc: cụm sai không được là từ thật trong văn bản tham chiếu.",
        ]
    else:
        # Chỉ giữ biến thể chưa từng thấy trong nửa dev: biến thể đã thấy là từ thật, thay
        # nó ở mọi chỗ sẽ phá các câu đúng.
        built = []
        for gram in chosen:
            vs = [v for v in variants_for_term(gram.split(), args.max_variants * 6)
                  if not any(t in vocab for t in v.split())]
            if vs:
                built.append((gram, vs[: args.max_variants]))
            if len(built) >= args.max_entries:
                break
        header = [
            "# Sinh tự động từ nửa dev (v%03d–v%03d) của bộ tham chiếu." % (lo, hi),
            "# Biến thể gần âm do quy tắc chính tả (hỏi/ngã, tr/ch, s/x, d/gi/r, c/t, n/ng, i/y),",
            "# chỉ giữ biến thể chưa từng xuất hiện trong nửa dev (đã thấy = từ thật).",
        ]

    lines = list(header)
    entries = 0
    for right, wrongs in built:
        lines.append("%s = %s" % (right, ", ".join([right] + [w for w in wrongs if w != right])))
        entries += 1

    open(args.out, "w", encoding="utf-8", newline="\n").write("\n".join(lines) + "\n")
    print(f"{entries} mục từ -> {args.out} (mode {args.mode})")
    return 0


if __name__ == "__main__":
    sys.exit(main())