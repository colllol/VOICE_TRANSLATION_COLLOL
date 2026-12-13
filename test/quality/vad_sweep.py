"""Quét ngưỡng cắt cụm (hangover / min_speech) trên 3 fixture tiếng Việt.

Mục đích: tìm cấu hình mà câu không bị chặt giữa chỗ ngừng tự nhiên — lỗi `vi_01`
(`tranh chào và hẹn gặp lại.`) là do cụm đầu bị cắt còn 1,00 s, không phải model.

Chạy offline (không theo nhịp thời gian thực) nên chỉ số đọc được ở đây là **biên cụm**
và **chữ nhận được**, không phải độ trễ:

    cd engine && py -3.14 ../test/quality/vad_sweep.py
    cd engine && py -3.14 ../test/quality/vad_sweep.py --hangover 250 400 600 --min-speech 200
"""

from __future__ import annotations

import argparse
import sys
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "engine"))

from livevoice_engine.config import Settings  # noqa: E402
from livevoice_engine.pipeline.segmenter import Segmenter  # noqa: E402
from livevoice_engine.providers.registry import build_registry  # noqa: E402

FRAME_BYTES = 640
WAV_DIR = ROOT / "test" / "fixtures" / "wav"


def read_wav(path: Path) -> list[bytes]:
    with wave.open(str(path), "rb") as w:
        assert w.getnchannels() == 1 and w.getframerate() == 16000 and w.getsampwidth() == 2
        data = w.readframes(w.getnframes())
    return [data[i:i + FRAME_BYTES] for i in range(0, len(data), FRAME_BYTES)]


def run_one(asr, frames: list[bytes], vad, hangover_ms: int, min_speech_ms: int,
            short_boost_ms: int = 0, pre_roll_ms: int = 200) -> list[dict]:
    seg = Segmenter(vad=vad, hangover_ms=hangover_ms, min_speech_ms=min_speech_ms,
                    pre_roll_frames=pre_roll_ms // 20, short_boost_ms=short_boost_ms)
    out: list[dict] = []
    for fr in frames:
        utt = seg.feed(fr)
        if utt is None:
            continue
        res = asr.transcribe(utt.pcm, 16000, "vi")
        out.append({"start": utt.t_start_ms, "end": utt.t_end_ms,
                    "dur": utt.duration_ms, "text": (res.text or "").strip()})
    tail = seg.flush()
    if tail is not None:
        res = asr.transcribe(tail.pcm, 16000, "vi")
        out.append({"start": tail.t_start_ms, "end": tail.t_end_ms,
                    "dur": tail.duration_ms, "text": (res.text or "").strip(), "flushed": True})
    return out


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--hangover", type=int, nargs="+", default=[250, 400, 600, 800])
    ap.add_argument("--min-speech", type=int, nargs="+", default=[200])
    ap.add_argument("--short-boost", type=int, nargs="+", default=[0],
                    help="ngưỡng im lặng cho cụm ngắn (0 = tắt, mặc định của engine)")
    ap.add_argument("--pre-roll", type=int, nargs="+", default=[200],
                    help="ms audio giữ lại trước khung VAD đầu tiên")
    ap.add_argument("--files", nargs="+", default=["vi_01", "vi_02", "vi_03"])
    args = ap.parse_args()

    settings = Settings()
    providers = build_registry(settings).get()
    asr = providers.asr
    print(f"asr: {getattr(asr, 'name', type(asr).__name__)}")

    for name in args.files:
        frames = read_wav(WAV_DIR / f"{name}.wav")
        print(f"\n=== {name}.wav  {len(frames) * 20} ms ===")
        for hangover in args.hangover:
            for min_speech in args.min_speech:
                for boost in args.short_boost:
                    for pre_roll in args.pre_roll:
                        # Silero giữ trạng thái giữa các frame nên phải dựng lại mỗi lần quét.
                        vad = build_registry(settings).get().vad
                        utts = run_one(asr, frames, vad, hangover, min_speech, boost, pre_roll)
                        label = (f"hangover={hangover:4d} min={min_speech:3d} "
                                 f"boost={boost:4d} pre={pre_roll:3d}")
                        if not utts:
                            print(f"{label}: (không có cụm nào)")
                            continue
                        parts = " | ".join(
                            f"[{u['start']},{u['end']}] {u['dur']}ms «{u['text']}»"
                            for u in utts
                        )
                        print(f"{label}: {len(utts)} cụm → {parts}")


if __name__ == "__main__":
    main()