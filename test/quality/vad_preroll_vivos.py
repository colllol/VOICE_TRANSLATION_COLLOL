"""Đo ảnh hưởng của `vad_pre_roll_ms` trên 40 câu VIVOS (giọng người thật).

`vi_01` (TTS) cho thấy pre-roll đổi chữ đầu: 100–140 ms ra `xin chào`, 200 ms ra
`thinh chào` — và MT dịch `thinh chào` thành `Shut up.`. Nhưng 3 file TTS không đủ
để đổi mặc định, nên đo lại trên bộ VIVOS có đáp án.

Cách đo: mỗi file → Segmenter (hangover 400, boost tắt, pre_roll đang xét) → ASR từng
cụm → nối bằng dấu cách → WER so với ref. Ghi thêm số **cụm bị tách** (một file thành
nhiều cụm) và số câu sai ngay từ đầu, vì đó là hai kiểu hỏng khác nhau.

    cd engine && py -3.14 ../test/quality/vad_preroll_vivos.py
    cd engine && py -3.14 ../test/quality/vad_preroll_vivos.py --pre-roll 100 140 200 --limit 12
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "engine"))

from livevoice_engine.config import Settings  # noqa: E402
from livevoice_engine.pipeline.segmenter import Segmenter  # noqa: E402
from livevoice_engine.providers.registry import build_registry  # noqa: E402

FRAME_BYTES = 640
VIVOS = Path("D:/Android/models/vi-real/vivosb")
PUNCT = re.compile(r"[^\w\s]", re.UNICODE)


def norm(text: str) -> list[str]:
    return PUNCT.sub(" ", (text or "").lower()).split()


def wer(ref: str, hyp: str) -> tuple[int, int]:
    r, h = norm(ref), norm(hyp)
    prev = list(range(len(h) + 1))
    for i, rw in enumerate(r, 1):
        cur = [i]
        for j, hw in enumerate(h, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (rw != hw)))
        prev = cur
    return prev[-1], len(r)


def read_frames(path: Path) -> list[bytes]:
    with wave.open(str(path), "rb") as w:
        assert w.getnchannels() == 1 and w.getframerate() == 16000 and w.getsampwidth() == 2
        data = w.readframes(w.getnframes())
    return [data[i:i + FRAME_BYTES] for i in range(0, len(data), FRAME_BYTES)]


def run_file(asr, frames: list[bytes], vad_factory, pre_roll_ms: int,
             hangover_ms: int = 400) -> list[str]:
    seg = Segmenter(vad=vad_factory(), hangover_ms=hangover_ms, min_speech_ms=200,
                    pre_roll_frames=pre_roll_ms // 20, short_boost_ms=0)
    texts: list[str] = []
    for fr in frames:
        utt = seg.feed(fr)
        if utt is not None:
            texts.append((asr.transcribe(utt.pcm, 16000, "vi").text or "").strip())
    tail = seg.flush()
    if tail is not None:
        texts.append((asr.transcribe(tail.pcm, 16000, "vi").text or "").strip())
    return texts


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--pre-roll", type=int, nargs="+", default=[100, 140, 200, 300])
    ap.add_argument("--hangover", type=int, default=400)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--dir", default=str(VIVOS))
    args = ap.parse_args()

    root = Path(args.dir)
    refs = {}
    for line in (root / "refs.jsonl").read_text(encoding="utf-8").splitlines():
        if line.strip():
            row = json.loads(line)
            refs[row["file"]] = row["ref"]
    files = sorted(refs)[: args.limit] if args.limit else sorted(refs)
    print(f"bộ đo: {root} — {len(files)} câu\n")

    settings = Settings()
    settings.allow_heavy = True
    registry = build_registry(settings)
    providers = registry.get()
    asr = providers.asr
    vad_factory = lambda: registry.get().vad  # noqa: E731 — VAD có trạng thái, phải mới

    for pre_roll in args.pre_roll:
        err = 0
        total = 0
        splits = 0
        extra_words = 0
        for name in files:
            frames = read_frames(root / name)
            texts = run_file(asr, frames, vad_factory, pre_roll, args.hangover)
            if len(texts) > 1:
                splits += 1
            hyp = " ".join(t for t in texts if t)
            e, n = wer(refs[name], hyp)
            err += e
            total += n
            extra_words += len(norm(hyp)) - n
        print(f"pre_roll={pre_roll:3d} ms → WER {err / total:.4f} "
              f"({err}/{total} từ), cụm bị tách {splits}/{len(files)}, "
              f"từ phát sinh {extra_words:+d}")


if __name__ == "__main__":
    main()