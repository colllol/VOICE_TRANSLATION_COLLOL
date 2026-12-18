"""Đo thật ASR + MT trên fixture WAV; in số đo trung thực, ghi JSON.

Dùng để tái lập BENCH.md. Mặc định chỉ đo OPUS-MT (MT mặc định của engine);
truyền ``--with-nllb`` để đo thêm NLLB-600M (tốn ~2.4 GB RAM + ~10 s nạp).

Chạy từ gốc repo::

    python test/quality/bench_real.py [--with-nllb]
"""

from __future__ import annotations

import argparse
import glob
import json
import sys
import time
import wave
from pathlib import Path

_REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(_REPO_ROOT / "engine"))

from livevoice_engine.providers.opus_mt import OpusMt  # noqa: E402
from livevoice_engine.providers.whisper import FasterWhisperAsr  # noqa: E402

FIX = _REPO_ROOT / "test" / "fixtures" / "wav"


def read_wav(path: str) -> bytes:
    with wave.open(path, "rb") as fh:
        return fh.readframes(fh.getnframes())


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--with-nllb", action="store_true", help="đo thêm NLLB-600M (chậm, tốn RAM)")
    args = ap.parse_args()

    files = sorted(glob.glob(str(FIX / "*.wav")))
    if not files:
        print("BLOCKED: không có file wav trong", FIX)
        return 1

    print("== Nạp ASR (faster-whisper base, int8) ==")
    t0 = time.perf_counter()
    asr = FasterWhisperAsr(model="base", compute_type="int8")
    load_ms = (time.perf_counter() - t0) * 1000
    print(f"load: {load_ms:.0f} ms")

    rows = []
    for path in files:
        pcm = read_wav(path)
        audio_ms = len(pcm) / 2 / 16_000 * 1000
        lang = "en" if Path(path).stem.startswith("en") else "vi"
        t0 = time.perf_counter()
        res = asr.transcribe(pcm, 16_000, lang)
        wall_ms = (time.perf_counter() - t0) * 1000
        rtf = wall_ms / audio_ms if audio_ms else 0.0
        rows.append(
            {
                "file": Path(path).name,
                "audio_ms": round(audio_ms),
                "asr_ms": round(wall_ms),
                "rtf": round(rtf, 3),
                "text": res.text,
                "conf": round(res.confidence, 3),
            }
        )
        print(f"{Path(path).name:12s} audio={audio_ms:6.0f}ms asr={wall_ms:7.0f}ms rtf={rtf:.2f}  {res.text!r}")

    mts: dict[str, object] = {"opus-mt": OpusMt()}
    if args.with_nllb:
        from livevoice_engine.providers.nllb import NllbMt

        print("\n== Nạp NMT (NLLB-200 distilled-600M) ==")
        t0 = time.perf_counter()
        mts["nllb"] = NllbMt(model="facebook/nllb-200-distilled-600M")
        print(f"load: {(time.perf_counter() - t0) * 1000:.0f} ms")

    for mt_name, mt in mts.items():
        print(f"\n== Dịch từng câu — {mt_name} ==")
        for row in rows:
            src = "en" if row["file"].startswith("en") else "vi"
            tgt = "vi" if src == "en" else "en"
            if not mt.supports(src, tgt):  # type: ignore[attr-defined]
                print(f"{src}->{tgt}  SKIP (không có model cho cặp này)")
                continue
            t0 = time.perf_counter()
            out = mt.translate(row["text"], src, tgt)  # type: ignore[attr-defined]
            ms = (time.perf_counter() - t0) * 1000
            row[f"{mt_name}_ms"] = round(ms)
            row[f"{mt_name}_text"] = out.text
            print(f"{src}->{tgt} {ms:6.0f}ms  {row['text']!r} -> {out.text!r}")

    out_path = _REPO_ROOT / "test" / "quality" / "bench_real.json"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(rows, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\nĐã ghi {out_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
