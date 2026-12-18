"""Đo PhoWhisper-base vs PhoWhisper-small vs whisper-small trên 3 fixture tiếng Việt.

Điều kiện giống hệt engine (Task 3 của plan P0/P1):
  - SileroVad(hangover_ms=0) — đúng như ``registry._vad`` (hangover chỉ áp ở Segmenter)
  - Segmenter(hangover_ms=250, pre_roll_frames=10) — 10 khung = LV_VAD_PRE_ROLL_MS=200
  - frame 640 byte (20 ms, 16 kHz mono)
  - beam 2 cho CẢ BA model để so sánh cùng tham số giải mã
  - int8, CPU, transcribe(pcm, 16000, "vi") ngay trong process (không HTTP, không cổng)

Ghi kết quả ra .dsh-tmp/asr_measure_raw.json; script thứ hai dựng file trong repo.
"""

from __future__ import annotations

import json
import re
import sys
import time
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "engine"))

from livevoice_engine.config import Settings  # noqa: E402
from livevoice_engine.pipeline.segmenter import Segmenter  # noqa: E402
from livevoice_engine.providers.registry import ProviderRegistry  # noqa: E402
from livevoice_engine.providers.silero import SileroVad  # noqa: E402
from livevoice_engine.providers.whisper import FasterWhisperAsr  # noqa: E402

WAV_DIR = ROOT / "test/fixtures/wav"
CASES = json.loads((ROOT / "test/quality/lang_cases.json").read_text(encoding="utf-8"))
REF = {s["id"]: s["vi"] for s in CASES["sentences"]}
# lang_cases.json dùng id ngữ nghĩa; fixture đánh số. Ánh xạ này là của harness cũ
# (.dsh-tmp/asr_vi_compare.py) — giữ nguyên để số cũ còn so được.
BY_FILE = {"vi_01": "greet", "vi_02": "meeting", "vi_03": "invoice"}

MODELS = [
    "diepho/PhoWhisper-base-ct2",
    "diepho/PhoWhisper-small-ct2",
    "small",
]
BEAM = 2


def norm(s: str) -> str:
    s = s.lower().replace("đ", "d").replace("Đ", "d")
    s = re.sub(r"[^\w\s]", " ", s)
    return " ".join(s.split())


def edit_ops(ref: str, hyp: str) -> tuple[int, int, int, int]:
    """Trả (sub, del, ins, len_ref) của alignment Levenshtein tối ưu."""
    r, h = norm(ref).split(), norm(hyp).split()
    n, m = len(r), len(h)
    # dp[i][j] = (cost, sub, dele, ins)
    dp = [[(0, 0, 0, 0)] * (m + 1) for _ in range(n + 1)]
    for i in range(1, n + 1):
        dp[i][0] = (i, 0, i, 0)
    for j in range(1, m + 1):
        dp[0][j] = (j, 0, 0, j)
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            if r[i - 1] == h[j - 1]:
                best = dp[i - 1][j - 1]
            else:
                c, s, d, ins = dp[i - 1][j - 1]
                best = (c + 1, s + 1, d, ins)
            c, s, d, ins = dp[i - 1][j]
            cand = (c + 1, s, d + 1, ins)
            if cand[0] < best[0]:
                best = cand
            c, s, d, ins = dp[i][j - 1]
            cand = (c + 1, s, d, ins + 1)
            if cand[0] < best[0]:
                best = cand
            dp[i][j] = best
    cost, s, d, ins = dp[n][m]
    return s, d, ins, n


def wer(ref: str, hyp: str) -> float:
    s, d, ins, n = edit_ops(ref, hyp)
    return 0.0 if n == 0 else (s + d + ins) / n


def first_word_ok(ref: str, hyp: str) -> bool:
    r, h = norm(ref).split(), norm(hyp).split()
    return bool(r) and bool(h) and r[0] in h


def collect(pcm: bytes) -> tuple[bytes, int, int]:
    """Chạy đúng chuỗi Segmenter+Silero của engine trên frame 640 byte."""
    seg = Segmenter(
        vad=SileroVad(hangover_ms=0),  # registry._vad truyền 0
        hangover_ms=250,
        pre_roll_frames=10,  # LV_VAD_PRE_ROLL_MS=200 // 20
    )
    out = b""
    frames = 0
    for i in range(0, len(pcm), 640):
        u = seg.feed(pcm[i : i + 640])
        frames += 1
        if u is not None:
            out = u.pcm
            break
    return out, frames, len(out) // 2


def read_wav(path: Path) -> bytes:
    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1, path
        return w.readframes(w.getnframes())


def main() -> None:
    # Kiểm chứng: đường registry thật dựng router tiếng Việt với beam 2 và đúng model.
    for mid in MODELS[:2]:
        cfg = Settings(asr_model="small", asr_model_vi=mid, speed_profile="fast")
        reg = ProviderRegistry(cfg)
        asr = reg.get().asr
        print(
            f"[registry] {mid} -> {type(asr).__name__} name={asr.name} "
            f"beam={getattr(asr, 'beam_size', None)} spec={getattr(asr, '_spec', None)}",
            flush=True,
        )

    clips = {}
    for name in BY_FILE:
        raw = read_wav(WAV_DIR / f"{name}.wav")
        pcm, frames, samples = collect(raw)
        clips[name] = pcm
        print(
            f"[vad] {name}: wav={len(raw)//2/16000:.2f}s frames={frames} "
            f"utterance={samples/16000:.2f}s",
            flush=True,
        )

    rows = []
    for mid in MODELS:
        print(f"\n=== {mid} (beam {BEAM}) ===", flush=True)
        asr = FasterWhisperAsr(model=mid, compute_type="int8", beam_size=BEAM)
        for name, sid in BY_FILE.items():
            pcm = clips[name]
            ref = REF[sid]
            for rep in (1, 2):
                t0 = time.perf_counter()
                r = asr.transcribe(pcm, 16000, "vi")
                wall = int((time.perf_counter() - t0) * 1000)
                s, d, ins, n = edit_ops(ref, r.text)
                row = {
                    "model": mid,
                    "clip": name,
                    "repeat": rep,
                    "text": r.text,
                    "wer": round(wer(ref, r.text), 4),
                    "firstWordOk": first_word_ok(ref, r.text),
                    "firstWord": norm(ref).split()[0],
                    "sub": s,
                    "del": d,
                    "ins": ins,
                    "refWords": n,
                    "asrMs": r.elapsed_ms,
                    "wallMs": wall,
                    "confidence": r.confidence,
                }
                rows.append(row)
                print(
                    f"  {name} run{rep} wer={row['wer']:.4f} firstOk={row['firstWordOk']} "
                    f"ins={ins} {r.elapsed_ms}ms conf={r.confidence:.3f} | {r.text}",
                    flush=True,
                )

    out = ROOT / ".dsh-tmp/asr_measure_raw.json"
    out.write_text(json.dumps({"rows": rows}, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"\n-> {out}", flush=True)


if __name__ == "__main__":
    main()
