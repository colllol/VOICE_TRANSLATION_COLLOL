"""Đo bổ sung cho Task 3: (a) cả câu qua VAD (nối mọi cụm) và (b) nguyên file WAV.

Mục đích: tách "model nghe kém" khỏi "VAD cắt mất phần câu". Trên ``vi_01`` cụm đầu
chỉ dài 1,00 s (câu thật 3,43 s), nên bảng chính (cụm đầu) không đủ để kết luận
model nào tốt hơn — cần cả câu.
"""

from __future__ import annotations

import json
import sys
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "engine"))

from livevoice_engine.pipeline.segmenter import Segmenter  # noqa: E402
from livevoice_engine.providers.silero import SileroVad  # noqa: E402
from livevoice_engine.providers.whisper import FasterWhisperAsr  # noqa: E402

sys.path.insert(0, str(Path(__file__).resolve().parent))
from asr_small_vs_base_measure import (  # noqa: E402
    BEAM,
    BY_FILE,
    MODELS,
    REF,
    edit_ops,
    first_word_ok,
    read_wav,
    wer,
)

WAV_DIR = ROOT / "test/fixtures/wav"


def all_utterances(pcm: bytes) -> tuple[bytes, list[tuple[int, int]]]:
    seg = Segmenter(vad=SileroVad(hangover_ms=0), hangover_ms=250, pre_roll_frames=10)
    spans: list[tuple[int, int]] = []
    parts: list[bytes] = []
    for i in range(0, len(pcm), 640):
        u = seg.feed(pcm[i : i + 640])
        if u is not None:
            spans.append((u.t_start_ms, u.t_end_ms))
            parts.append(u.pcm)
    tail = seg.flush()
    if tail is not None:
        spans.append((tail.t_start_ms, tail.t_end_ms))
        parts.append(tail.pcm)
    return b"".join(parts), spans


def main() -> None:
    rows = []
    for mid in MODELS:
        asr = FasterWhisperAsr(model=mid, compute_type="int8", beam_size=BEAM)
        for name, sid in BY_FILE.items():
            raw = read_wav(WAV_DIR / f"{name}.wav")
            joined, spans = all_utterances(raw)
            ref = REF[sid]
            for cond, pcm in (("all-utterances", joined), ("whole-file", raw)):
                r = asr.transcribe(pcm, 16000, "vi")
                s, d, ins, n = edit_ops(ref, r.text)
                rows.append(
                    {
                        "model": mid,
                        "clip": name,
                        "condition": cond,
                        "text": r.text,
                        "wer": round(wer(ref, r.text), 4),
                        "firstWordOk": first_word_ok(ref, r.text),
                        "sub": s,
                        "del": d,
                        "ins": ins,
                        "refWords": n,
                        "asrMs": r.elapsed_ms,
                        "audioMs": len(pcm) // 2 * 1000 // 16000,
                        "utterances": spans,
                    }
                )
                print(
                    f"{mid:30s} {name} {cond:15s} wer={rows[-1]['wer']:.4f} "
                    f"firstOk={rows[-1]['firstWordOk']} ins={ins} {r.elapsed_ms}ms | {r.text}",
                    flush=True,
                )

    out = ROOT / ".dsh-tmp/asr_measure_secondary.json"
    out.write_text(json.dumps({"rows": rows}, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"\n-> {out}")


if __name__ == "__main__":
    main()
