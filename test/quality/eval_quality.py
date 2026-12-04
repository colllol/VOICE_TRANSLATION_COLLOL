"""Chấm chất lượng ASR (WER) và MT (chrF++) trên bộ 6 fixture song ngữ.

Bộ fixture là cặp song ngữ: ``en_01``↔``vi_01`` là cùng một câu, tương tự
``en_02``↔``vi_02``, ``en_03``↔``vi_03``.  Nhờ vậy ta có:

- **WER (ASR)**: chạy Faster-Whisper trên mỗi WAV, so giả thuyết với văn bản gốc.
  WER = (thay thế + xoá + chèn) / số từ tham chiếu.  Đạt khi ≤ 0,20 (≥ 80 %).
- **chrF++ (MT)**: dịch văn bản gốc qua OPUS-MT, so đầu ra với văn bản đích
  bằng chrF++ (character n-gram F + word n-gram F, beta=2).  chrF++ là thước
  đo **bề mặt** — phạt cả bản dịch đúng nghĩa nhưng khác từ.
- **Adequacy (round-trip)**: dịch ngược về ngôn ngữ nguồn rồi so với câu gốc
  bằng chrF++.  Đo mức **bảo toàn ý nghĩa** — không phạt paraphrase hợp lệ.
  Cả hai đạt khi ≥ 0,45.

chrF++ được tính trực tiếp bằng Python thuần (không cần ``sacrebleu``) theo
tham số mặc định sacrebleu ``CHRF(char_order=6, word_order=2, beta=2)``; đã
đối chiếu khớp sacrebleu 2.6.0 tuyệt đối trên bộ câu thử.

Chạy từ gốc repo::

    python test/quality/eval_quality.py [--with-nllb]

Ghi kết quả vào ``test/quality/eval_quality.json``.
"""

from __future__ import annotations

import argparse
import gc
import json
import re
import sys
import time
import wave
from pathlib import Path

_REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(_REPO_ROOT / "engine"))

from livevoice_engine.langs import plan_route
from livevoice_engine.providers.opus_mt import _KNOWN_PAIRS
from livevoice_engine.providers.opus_mt import OpusMt  # noqa: E402
from livevoice_engine.providers.whisper import FasterWhisperAsr  # noqa: E402

FIX = _REPO_ROOT / "test" / "fixtures" / "wav"
CORPUS_PATH = _REPO_ROOT / "test" / "quality" / "lang_cases.json"


def load_corpus() -> dict:
    """Đọc bộ câu 6 ngôn ngữ dùng chung với `make_fixtures.py`.

    Một nguồn duy nhất cho cả audio fixture lẫn tham chiếu chấm điểm: nếu hai
    bên đọc hai danh sách khác nhau thì WER sẽ chấm một câu mà máy đọc câu khác.
    """
    return json.loads(CORPUS_PATH.read_text(encoding="utf-8"))


_CORPUS = load_corpus()
LANGS: tuple[str, ...] = tuple(_CORPUS["languages"])

# (tên fixture, ngôn ngữ, văn bản gốc). Tên giữ đúng quy ước cũ (`en_01`,
# `vi_01`, ...) để WAV đã sinh trước đây vẫn dùng lại được.
CASES: list[tuple[str, str, str]] = [
    (f"{lang}_{idx:02d}", lang, sentence[lang])
    for idx, sentence in enumerate(_CORPUS["sentences"], start=1)
    for lang in LANGS
]

# Ngưỡng đạt theo DoD D4: WER ≤ 0,20; chrF++ ≥ 0,45 (≈ adequacy 3/5).
WER_PASS = 0.20
CHRF_PASS = 0.45


def select_pairs(mode: str, langs: tuple[str, ...] = LANGS) -> list[tuple[str, str]]:
    """Chọn ma trận cặp ngôn ngữ cần chấm.

    ``star`` chỉ các cặp đi/đến tiếng Anh (10 cặp, ~350 ms/câu trên CPU) vì đó là
    đường trực tiếp có model OPUS-MT. ``all`` gồm cả 20 cặp pivot — chậm gấp đôi
    vì mỗi câu phải qua hai model, nên phải chọn có chủ ý, không mặc định.
    """
    if mode == "all":
        return [(a, b) for a in langs for b in langs if a != b]
    return [(lang, "en") for lang in langs if lang != "en"] + [
        ("en", lang) for lang in langs if lang != "en"
    ]


# ────────────────────────── WER (word-level) ─────────────────────────────

def normalize_words(text: str) -> list[str]:
    """Chuẩn hoá chuẩn WER: bỏ dấu câu, lowercase, tách từ.

    Giữ nguyên chữ có dấu tiếng Việt: ``\\w`` của Python là Unicode-aware nên
    "hoá" và "đơn" không bị cắt.  Dấu câu đổi thành khoảng trắng để
    "now?" và "now" được coi là cùng một từ.
    """
    return re.sub(r"[^\w\s]", " ", text).lower().split()


def _wer(hyp_words: list[str], ref_words: list[str]) -> tuple[int, int, int, int]:
    """Trả về (sub, del, ins, ref_len) theo Levenshtein mức từ.

    Quy ước chuẩn: ``sub`` = thay thế, ``del`` = từ tham chiếu bị mất trong
    giả thuyết, ``ins`` = giả thuyết có thêm từ.  Chi phí mỗi phép = 1.
    """
    H, R = len(hyp_words), len(ref_words)
    dp = [[0] * (R + 1) for _ in range(H + 1)]
    for j in range(R + 1):
        dp[0][j] = j
    for i in range(1, H + 1):
        dp[i][0] = i
        for j in range(1, R + 1):
            cost = 0 if hyp_words[i - 1] == ref_words[j - 1] else 1
            dp[i][j] = min(dp[i - 1][j - 1] + cost, dp[i - 1][j] + 1, dp[i][j - 1] + 1)

    i, j = H, R
    sub = dele = ins = 0
    while i > 0 or j > 0:
        if i > 0 and j > 0 and hyp_words[i - 1] == ref_words[j - 1] and dp[i][j] == dp[i - 1][j - 1]:
            i -= 1
            j -= 1
        elif i > 0 and j > 0 and dp[i][j] == dp[i - 1][j - 1] + 1:
            sub += 1          # thay thế
            i -= 1
            j -= 1
        elif i > 0 and dp[i][j] == dp[i - 1][j] + 1:
            ins += 1          # giả thuyết dư từ
            i -= 1
        else:
            dele += 1         # tham chiếu có từ mà giả thuyết thiếu
            j -= 1
    return sub, dele, ins, R


def wer_score(hyp: str, ref: str) -> dict:
    """Tính WER và các thành phần sai sót (đã chuẩn hoá dấu câu + lowercase)."""
    hw = normalize_words(hyp)
    rw = normalize_words(ref)
    if not rw:
        return {"wer": 0.0, "sub": 0, "del": 0, "ins": 0, "ref_len": 0}
    sub, dele, ins, rl = _wer(hw, rw)
    return {"wer": round((sub + dele + ins) / rl, 4), "sub": sub, "del": dele, "ins": ins, "ref_len": rl}


# ──────────────────────── chrF++ (char + word n-gram F) ──────────────────

def _ngrams(tokens: list[str], n: int) -> dict[str, int]:
    counts: dict[str, int] = {}
    for i in range(len(tokens) - n + 1):
        g = "".join(tokens[i : i + n])
        counts[g] = counts.get(g, 0) + 1
    return counts


# Dấu câu dùng để tách đầu/cuối từ cho phần word n-gram của chrF++
# (theo _PUNCTS của sacrebleu.chrf, lấy từ string.punctuation).
_PUNCTS = set("!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~")


def _split_punct(text: str) -> list[str]:
    """Tách dấu câu khỏi đầu/cuối mỗi từ cho word n-gram của chrF++.

    Ví dụ: ``(hi)`` → ``['(hi', ')']`` — hành vi của sacrebleu (issue #124).
    Đây là "primitive tokenization" mà Popović 2017 mô tả, KHÔNG phải
    chuẩn hoá WER.
    """
    out: list[str] = []
    for w in text.split():
        if len(w) == 1:
            out.append(w)
        elif w[-1] in _PUNCTS:
            out += [w[:-1], w[-1]]
        elif w[0] in _PUNCTS:
            out += [w[0], w[1:]]
        else:
            out.append(w)
    return out


def chrf_plus_plus(hyp: str, ref: str, char_order: int = 6, word_order: int = 2,
                   beta: float = 2.0) -> float:
    """chrF++ theo đúng định nghĩa sacrebleu ``CHRF(char_order=6, word_order=2, beta=2)``:
    lấy trung bình **precision** và trung bình **recall** trên các bậc hiệu dụng
    (bậc mà cả hyp lẫn ref đều có n-gram), rồi tính F_beta một lần duy nhất —
    KHÔNG phải trung bình F từng bậc.  Đã đối chiếu khớp sacrebleu 2.6.0 tới
    4 chữ số thập phân trên bộ câu thử (kể cả câu tiếng Việt có dấu).
    """
    f2 = beta ** 2
    precs: list[float] = []
    recs: list[float] = []

    def collect(hyp_t: list[str], ref_t: list[str], orders: int) -> None:
        for n in range(1, orders + 1):
            hg = _ngrams(hyp_t, n)
            rg = _ngrams(ref_t, n)
            if not rg:
                continue  # bậc không hiệu dụng
            overlap = sum(min(hg[k], rg[k]) for k in hg if k in rg)
            h_total = sum(hg.values())
            r_total = sum(rg.values())
            if h_total == 0:
                continue
            precs.append(overlap / h_total)
            recs.append(overlap / r_total)

    collect(list("".join(hyp.split())), list("".join(ref.split())), char_order)
    collect(_split_punct(hyp), _split_punct(ref), word_order)

    if not precs:
        return 0.0
    avg_p = sum(precs) / len(precs)
    avg_r = sum(recs) / len(recs)
    if avg_p + avg_r == 0:
        return 0.0
    return round((1 + f2) * avg_p * avg_r / (f2 * avg_p + avg_r), 4)


# ────────────────────────────── main ──────────────────────────────────────

def read_wav(path: str) -> bytes:
    with wave.open(path, "rb") as fh:
        return fh.readframes(fh.getnframes())


def main() -> int:
    ap = argparse.ArgumentParser(description="Chấm chất lượng ASR (WER) + MT (chrF++)")
    ap.add_argument("--with-nllb", action="store_true", help="chấm thêm NLLB-600M (chậm, tốn RAM)")
    ap.add_argument("--asr-model", default="small", help="tier faster-whisper: tiny|base|small|medium (mặc định small = cấu hình engine)")
    ap.add_argument("--asr-beam", type=int, default=1, help="beam_size của ASR (mặc định 1 = tham lam, nhanh nhất)")
    ap.add_argument("--mt-beams", type=int, default=1, help="num_beams của OPUS-MT (mặc định 1; >1 chậm hơn nhưng chất lượng cao hơn)")
    ap.add_argument("--mt", default="opus", choices=["opus", "nllb", "both"],
                    help="provider MT cần chấm (mặc định opus = cấu hình engine; 'both' nạp lần lượt)")
    ap.add_argument("--pairs", default="star", choices=["star", "all"],
                    help="'star' = mọi ngôn ngữ <-> tiếng Anh (10 cặp, nhanh); "
                         "'all' = cả 30 cặp có thứ tự trong bộ 6 (gồm các cặp pivot)")
    ap.add_argument("--out", default="test/quality/eval_quality.json", help="đường dẫn JSON kết quả")
    args = ap.parse_args()

    pairs = select_pairs(args.pairs)

    known_pairs = _KNOWN_PAIRS

    print(f"== Nạp ASR (faster-whisper {args.asr_model}, int8, beam={args.asr_beam}) ==")
    t0 = time.perf_counter()
    asr = FasterWhisperAsr(model=args.asr_model, compute_type="int8", beam_size=args.asr_beam)
    print(f"  load: {(time.perf_counter() - t0) * 1000:.0f} ms")

    results: list[dict] = []

    # ── Phase 1: WER (ASR) ──
    print("\n== ASR — WER (so với văn bản gốc) ==")
    for name, lang, ref_text in CASES:
        wav = FIX / f"{name}.wav"
        if not wav.exists():
            print(f"  {name}: SKIP (thiếu {wav})")
            continue
        pcm = read_wav(str(wav))
        t0 = time.perf_counter()
        res = asr.transcribe(pcm, 16_000, lang)
        asr_ms = (time.perf_counter() - t0) * 1000
        w = wer_score(res.text, ref_text)
        passed = "✅" if w["wer"] <= WER_PASS else "❌"
        results.append({"case": name, "lang": lang, "ref": ref_text, "hyp": res.text,
                        "asr_ms": round(asr_ms), **w})
        print(f"  {name:6s} WER={w['wer']:.2f} ({w['sub']}S {w['del']}D {w['ins']}I/{w['ref_len']}) {passed}")
        print(f"         ref: {ref_text!r}")
        print(f"         hyp: {res.text!r}")

    # ── Phase 2: chrF++ + adequacy round-trip (MT) ──
    # Nạp lần lượt từng provider rồi giải phóng: NLLB-600M ≈ 2,4 GB fp32, nạp
    # cùng OPUS sẽ OOM trên máy 8 GB.
    if args.mt == "both":
        mt_names = ["opus-mt", "nllb"]
    elif args.mt == "nllb":
        mt_names = ["nllb"]
    else:
        mt_names = ["opus-mt"]

    for mt_name in mt_names:
        if mt_name == "opus-mt":
            mt: object = OpusMt(num_beams=args.mt_beams)
        else:
            from livevoice_engine.providers.nllb import NllbMt
            print("\n== Nạp NLLB-200 distilled-600M ==")
            t0 = time.perf_counter()
            mt = NllbMt(model="facebook/nllb-200-distilled-600M", num_beams=args.mt_beams)
            print(f"  load: {(time.perf_counter() - t0) * 1000:.0f} ms")

        print(f"\n== MT — chrF++ (tham chiếu) + adequacy (round-trip) — {mt_name} ==")
        for src_lang, tgt_lang in pairs:
            route = plan_route(src_lang, tgt_lang, known_pairs)
            for idx, sentence in enumerate(_CORPUS["sentences"], start=1):
                src_text = sentence[src_lang]
                ref_text = sentence[tgt_lang]
                if route is None or not mt.supports(src_lang, tgt_lang):  # type: ignore[attr-defined]
                    print(f"  {idx:02d} {src_lang}->{tgt_lang}: SKIP (không có model)")
                    continue
                t0 = time.perf_counter()
                out = mt.translate(src_text, src_lang, tgt_lang)  # type: ignore[attr-defined]
                mt_ms = (time.perf_counter() - t0) * 1000
                score = chrf_plus_plus(out.text, ref_text)

                # Adequacy: dịch ngược về ngôn ngữ nguồn rồi so với câu gốc.  Đo mức
                # bảo toàn ý nghĩa, không phạt các bản dịch đúng nghĩa nhưng khác từ
                # (khác với chrF++ một chiều so với bản dịch tham chiếu).
                back = mt.translate(out.text, tgt_lang, src_lang)  # type: ignore[attr-defined]
                adequacy = chrf_plus_plus(back.text, src_text)

                passed = "✅" if score >= CHRF_PASS else "❌"
                adq_pass = "✅" if adequacy >= CHRF_PASS else "❌"
                results.append({"case": f"{src_lang}_{idx:02d}_{tgt_lang}_{mt_name}", "mt": mt_name,
                                "src_lang": src_lang, "tgt_lang": tgt_lang, "route": route[0],
                                "src": src_text, "hyp": out.text, "ref": ref_text,
                                "chrf_pp": score, "adequacy_rt": adequacy, "back": back.text,
                                "mt_ms": round(mt_ms)})
                print(f"  {idx:02d} {src_lang}->{tgt_lang} [{route[0]:6s}] chrF++={score:.3f} {passed} | "
                      f"adequacy={adequacy:.3f} {adq_pass} ({mt_ms:.0f}ms)")
                print(f"         src: {src_text!r}")
                print(f"         mt:  {out.text!r}")
                print(f"         ref: {ref_text!r}")
                print(f"         back:{back.text!r}")

        # Giải phóng model trước khi nạp provider kế tiếp (NLLB rất tốn RAM).
        del mt
        gc.collect()

    # ── Tóm tắt ──
    asr_rows = [r for r in results if "wer" in r]
    mt_rows = [r for r in results if "chrf_pp" in r]
    if asr_rows:
        avg_wer = sum(r["wer"] for r in asr_rows) / len(asr_rows)
        wer_pass_count = sum(1 for r in asr_rows if r["wer"] <= WER_PASS)
        print(f"\n== Tóm tắt ASR ==")
        print(f"  WER trung bình: {avg_wer:.3f}  (ngưỡng ≤ {WER_PASS})")
        print(f"  Đạt: {wer_pass_count}/{len(asr_rows)}  ({wer_pass_count/len(asr_rows)*100:.0f}%)")
    for mt_name in mt_names:
        mr = [r for r in mt_rows if r.get("mt") == mt_name]
        if mr:
            avg_chrf = sum(r["chrf_pp"] for r in mr) / len(mr)
            chrf_pass_count = sum(1 for r in mr if r["chrf_pp"] >= CHRF_PASS)
            print(f"\n== Tóm tắt MT ({mt_name}) ==")
            print(f"  chrF++ (tham chiếu) trung bình: {avg_chrf:.3f}  (ngưỡng ≥ {CHRF_PASS})")
            print(f"  Đạt: {chrf_pass_count}/{len(mr)}  ({chrf_pass_count/len(mr)*100:.0f}%)")
            adq = [r for r in mr if "adequacy_rt" in r]
            if adq:
                avg_adq = sum(r["adequacy_rt"] for r in adq) / len(adq)
                adq_pass_count = sum(1 for r in adq if r["adequacy_rt"] >= CHRF_PASS)
                print(f"  Adequacy (round-trip) trung bình: {avg_adq:.3f}  (ngưỡng ≥ {CHRF_PASS})")
                print(f"  Đạt: {adq_pass_count}/{len(adq)}  ({adq_pass_count/len(adq)*100:.0f}%)")

    out_path = _REPO_ROOT / args.out
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\nĐã ghi {out_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
