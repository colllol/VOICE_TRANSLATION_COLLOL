"""Đo Moonshine trên toàn WAV, không VAD ngoài, không chờ theo nhịp phát.

Đặt PYTHONPATH tới thư mục cài moonshine-voice và LV_MOONSHINE_VI/EN tới
thư mục model tương ứng. Từ gốc repo chạy:
    py -3.14 -B -X utf8 test/quality/moonshine_bench.py --lang both --details

In JSON ra stdout. Mốc chữ tạm tính theo lượng âm thanh đã nạp, không phải
độ trễ đầu cuối. RTF chỉ gồm thời gian gọi feed và finish, tách riêng mở model.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
import wave
from datetime import datetime
from importlib.metadata import version
from pathlib import Path
from statistics import median
from time import perf_counter

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent.parent / "engine"))
sys.path.insert(0, str(HERE))

from eval_quality import CASES, FIX, WER_PASS, normalize_words, wer_score
from livevoice_engine.providers.moonshine_asr import MoonshineAsr

VIVOS = Path("D:/Android/models/vi-real/vivosb")
FRAME_BYTES = 640  # 20 ms PCM16 mono, 16 kHz


def cases(lang: str, vivos: Path) -> list[tuple[Path, str]]:
    if lang == "en":
        return [(FIX / f"{name}.wav", ref) for name, code, ref in CASES if code == lang]
    lines = (vivos / "refs.jsonl").read_text(encoding="utf-8-sig").splitlines()
    refs = [json.loads(line) for line in lines if line.strip()]
    return [(vivos / row["file"], row["ref"]) for row in refs]


def read_pcm(path: Path) -> bytes:
    with wave.open(str(path), "rb") as wav:
        if wav.getparams()[:3] != (1, 2, 16000) or wav.getcomptype() != "NONE":
            raise ValueError(f"{path}: cần WAV PCM16 mono 16 kHz")
        pcm = wav.readframes(wav.getnframes())
        if not pcm or len(pcm) != 2 * wav.getnframes():
            raise ValueError(f"{path}: WAV rỗng hoặc thiếu dữ liệu")
        return pcm


def measure(
    provider: MoonshineAsr, lang: str, pcm: bytes, ref: str, feeds: list[float]
) -> dict:
    start = perf_counter()
    stream = provider.open_stream(lang)
    open_ms = (perf_counter() - start) * 1000
    first = None
    feed_ms = 0.0
    try:
        for pos in range(0, len(pcm), FRAME_BYTES):
            frame = pcm[pos : pos + FRAME_BYTES]
            start = perf_counter()
            partial = stream.feed(frame)
            elapsed = (perf_counter() - start) * 1000
            feeds.append(elapsed)
            feed_ms += elapsed
            if partial and first is None:
                first = (pos + len(frame)) / 32
        start = perf_counter()
        hyp = stream.finish().text
        finish_ms = (perf_counter() - start) * 1000
    finally:
        stream.close()
    score = wer_score(hyp, ref)
    if not score["ref_len"]:
        raise ValueError("Tham chiếu không có từ để chấm WER")
    return {
        "ref": ref,
        "hyp": hyp,
        **score,
        "first_word_ok": normalize_words(hyp)[:1] == normalize_words(ref)[:1],
        "first_partial_audio_ms": first,
        "audio_ms": len(pcm) / 32,
        "open_ms": open_ms,
        "feed_ms": feed_ms,
        "finish_ms": finish_ms,
    }


def timings(values: list[float]) -> dict:
    # Phân vị theo thứ hạng gần trên; p95 của ba mẫu chỉ là giá trị lớn nhất.
    if not values:
        return {}
    return {
        "p50": round(median(values), 3),
        "p95": round(sorted(values)[math.ceil(0.95 * len(values)) - 1], 3),
    }


def summarize(rows: list[dict], feeds: list[float]) -> dict:
    if not rows:
        raise ValueError("Tập đánh giá trống")
    words = sum(row["ref_len"] for row in rows)
    errors = sum(row["sub"] + row["del"] + row["ins"] for row in rows)
    audio_ms = sum(row["audio_ms"] for row in rows)
    first = [
        row["first_partial_audio_ms"]
        for row in rows
        if row["first_partial_audio_ms"] is not None
    ]
    return {
        "clips": len(rows),
        "ref_words": words,
        "errors": errors,
        "wer": round(errors / words, 6),
        "passed": sum(row["wer"] <= WER_PASS for row in rows),
        "wer_limit": WER_PASS,
        "first_word_ok": sum(row["first_word_ok"] for row in rows),
        "with_partial": len(first),
        "first_partial_audio_ms": timings(first),
        "audio_s": round(audio_ms / 1000, 3),
        "first_open_ms": round(rows[0]["open_ms"], 3),
        "feed_ms": timings(feeds),
        "finish_ms": timings([row["finish_ms"] for row in rows]),
        "rtf": round(
            sum(row["feed_ms"] + row["finish_ms"] for row in rows) / audio_ms, 4
        ),
    }


def benchmark(lang: str, vivos: Path, details: bool) -> dict:
    provider = MoonshineAsr()
    feeds: list[float] = []
    rows = []
    try:
        for wav, ref in cases(lang, vivos):
            row = measure(provider, lang, read_pcm(wav), ref, feeds)
            rows.append({"file": wav.name, **row})
    finally:
        provider.close()
    result = summarize(rows, feeds)
    result["model"] = os.environ[f"LV_MOONSHINE_{lang.upper()}"]
    result["corpus"] = str(vivos) if lang == "vi" else str(FIX)
    if details:
        result["files"] = rows
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lang", choices=("vi", "en", "both"), default="vi")
    parser.add_argument(
        "--vivos", type=Path, default=VIVOS, help="Thư mục chứa WAV và refs.jsonl"
    )
    parser.add_argument(
        "--details", action="store_true", help="In cả ref/hyp và số đo từng WAV"
    )
    args = parser.parse_args()
    langs = ("vi", "en") if args.lang == "both" else (args.lang,)
    report = {
        "date": datetime.now().astimezone().isoformat(timespec="seconds"),
        "frame_ms": 20,
    }
    for lang in langs:
        report[lang] = benchmark(lang, args.vivos, args.details)
    report["moonshine-voice"] = version("moonshine-voice")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
