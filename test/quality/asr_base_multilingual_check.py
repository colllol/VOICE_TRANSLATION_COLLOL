"""Kiểm chứng bổ sung: sau khi bỏ auto-route, profile `fast` dùng `base` đa ngữ cho tiếng Việt.

Câu hỏi: `effective_asr_model()` trả "base" khi speed_profile=fast, và `effective_asr_model_vi()`
giờ trả "" — nên nhánh tiếng Việt sẽ rơi về whisper-multilingual `base`, một model CHƯA được đo
trong test/quality/asr_phowhisper_small_vs_base.json. Đo nó bằng đúng harness của Task 3.
"""

from __future__ import annotations

import importlib.util
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "engine"))

spec = importlib.util.spec_from_file_location(
    "h", ROOT / "test/quality/asr_small_vs_base_measure.py"
)
h = importlib.util.module_from_spec(spec)
spec.loader.exec_module(h)  # chỉ nạp định nghĩa; main() không chạy vì __name__ != "__main__"

from livevoice_engine.providers.whisper import FasterWhisperAsr  # noqa: E402

clips = {}
for name in h.BY_FILE:
    raw = h.read_wav(h.WAV_DIR / f"{name}.wav")
    pcm, frames, samples = h.collect(raw)
    clips[name] = pcm
    print(f"[vad] {name}: utterance={samples/16000:.2f}s frames={frames}", flush=True)

rows = []
for mid in ("base", "diepho/PhoWhisper-base-ct2"):
    print(f"\n=== {mid} (beam {h.BEAM}) ===", flush=True)
    asr = FasterWhisperAsr(model=mid, compute_type="int8", beam_size=h.BEAM)
    for name, sid in h.BY_FILE.items():
        ref = h.REF[sid]
        r = asr.transcribe(clips[name], 16000, "vi")
        w = round(h.wer(ref, r.text), 4)
        ok = h.first_word_ok(ref, r.text)
        rows.append({"model": mid, "clip": name, "text": r.text, "wer": w,
                     "firstWordOk": ok, "asrMs": r.elapsed_ms})
        print(f"  {name} wer={w:.4f} firstOk={ok} {r.elapsed_ms}ms | {r.text}", flush=True)

out = ROOT / ".dsh-tmp/asr_base_multilingual_check.json"
out.write_text(json.dumps({"rows": rows}, ensure_ascii=False, indent=1), encoding="utf-8")
print(f"\n-> {out}", flush=True)
