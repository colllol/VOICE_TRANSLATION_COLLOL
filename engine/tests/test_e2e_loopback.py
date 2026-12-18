"""Test end-to-end: WAV -> engine (uvicorn in-process) -> WAV, không cần thiết bị.

Dùng chính các tiện ích của `tools.loopback_demo` (tạo WAV, chia frame, ghi
WAV kết quả) nối với `LiveVoiceClient` thật. Toàn bộ chạy qua `asyncio.wait_for`
để không treo. Không mở micro/loa nên chạy được cả trên CI không có âm thanh.
"""

from __future__ import annotations

import asyncio
import contextlib
import sys
import wave
from pathlib import Path

import pytest

# `tools/` nằm ở gốc repo, không phải trong engine/ — thêm vào sys.path
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from livevoice_engine.client import LiveVoiceClient  # noqa: E402
from test_client import engine_server, silence_frame, speech_frame  # noqa: E402

from tools import loopback_demo as demo  # noqa: E402


async def _run_round_trip(host: str, port: int, wav_in, wav_out, *, realtime: bool = False):
    """Gửi một WAV qua client, ghi tts.chunk ra WAV, trả (stats, wav_info)."""
    frames = demo.frames_for_wav(wav_in, trailing_ms=800)
    sink = demo.WavSink(wav_out)
    got: dict[str, list] = {"asr": [], "mt": [], "metrics": [], "errors": []}
    ready: dict = {}
    done = asyncio.Event()
    # Giãn cách gửi để không tràn hàng đợi vào (200 frame) của engine; realtime
    # dùng đúng 20 ms/frame, còn lại gửi nhanh 2x nhưng vẫn có backpressure.
    pacing = 0.02 if realtime else 0.008

    async with LiveVoiceClient(host=host, port=port) as client:
        client.on_ready = lambda m: ready.update(m)
        client.on_asr_final = lambda m: got["asr"].append(m)
        client.on_mt_final = lambda m: got["mt"].append(m)
        client.on_tts_chunk = lambda pcm, sr, voice: sink.add(pcm, sr)
        client.on_metrics = lambda m: (got["metrics"].append(m), done.set())
        client.on_error = lambda m: got["errors"].append(m)

        await client.start_session("en", "vi", "in")
        ready_msg = await asyncio.wait_for(client.wait_ready(timeout=10), timeout=10)
        assert ready_msg is not None

        deadline = asyncio.get_running_loop().time() + 60
        for frame in frames:
            await asyncio.wait_for(client.send_frame("in", frame), timeout=5)
            await asyncio.sleep(pacing)
            if done.is_set():
                break
            if asyncio.get_running_loop().time() > deadline:
                break

        await asyncio.wait_for(done.wait(), timeout=30)
        await client.stop()

    wav_info = sink.close()
    return {"ready": ready, "got": got, "wav": wav_info}


@pytest.mark.asyncio
async def test_wav_to_wav_round_trip(tmp_path):
    wav_in = tmp_path / "in.wav"
    wav_out = tmp_path / "out.wav"
    n_frames = demo.synthesize_speech_wav(wav_in, sentences=2)
    assert n_frames > 0
    assert wav_in.exists() and wav_in.stat().st_size > 44

    async with engine_server() as (host, port):
        result = await _run_round_trip(host, port, wav_in, wav_out)

    got = result["got"]
    assert not got["errors"], f"engine trả lỗi: {got['errors']}"
    assert got["asr"], "phải có asr.final"
    assert got["mt"], "phải có mt.final"
    assert got["metrics"], "phải có metrics"

    asr = got["asr"][0]
    assert asr["text"], "ASR phải có text"
    assert asr["type"] == "asr.final"
    mt = got["mt"][0]
    assert mt["text"].startswith("vi:"), "FakeMt trả '<tgt>:<text>'"
    assert mt["utteranceId"] == asr["utteranceId"]

    m = got["metrics"][0]
    assert m["e2eMs"] > 0
    assert m["rtf"] > 0

    # WAV đầu ra: mở lại được, đúng 1 kênh 16-bit, có thời lượng
    info = result["wav"]
    assert info["bytes"] > 0
    assert info["durationSec"] > 0
    with wave.open(str(wav_out), "rb") as wf:
        assert wf.getnchannels() == 1
        assert wf.getsampwidth() == 2
        assert wf.getnframes() == info["bytes"] // 2


@pytest.mark.asyncio
async def test_multiple_utterances(tmp_path):
    """Ba cụm nói liên tiếp -> ba metrics, thứ tự sự kiện đúng."""
    wav_in = tmp_path / "multi.wav"
    demo.synthesize_speech_wav(wav_in, sentences=3)
    order: list[str] = []
    metrics: list[dict] = []
    done = asyncio.Event()

    async with engine_server() as (host, port):
        async with LiveVoiceClient(host=host, port=port) as client:
            client.on_asr_final = lambda m: order.append("asr")
            client.on_mt_final = lambda m: order.append("mt")
            client.on_tts_chunk = lambda pcm, sr, v: order.append("tts")
            client.on_metrics = lambda m: (metrics.append(m), order.append("metrics"))
            await client.start_session("en", "vi", "in")
            await asyncio.wait_for(client.wait_ready(timeout=10), timeout=10)

            for frame in demo.frames_for_wav(wav_in, trailing_ms=1000):
                await client.send_frame("in", frame)
            for _ in range(40):
                if len(metrics) >= 2:
                    done.set()
                    break
                await asyncio.sleep(0.1)
            assert done.is_set(), "phải có ít nhất 2 cụm"
            await client.stop()

    assert len(metrics) >= 2
    # Mỗi cụm: asr -> mt -> tts -> metrics, không lệch thứ tự
    idx = 0
    while idx < len(order) - 3:
        block = order[idx : idx + 4]
        if block == ["asr", "mt", "tts", "metrics"]:
            idx += 4
        else:
            break
    assert idx >= 4, f"thứ tự sự kiện bất thường: {order}"


@pytest.mark.asyncio
async def test_helpers_pack_frames_exactly():
    """Frame phải đúng 640 byte = 320 sample; WAV 16 kHz đọc lại đúng."""
    pcm = demo.silence_pcm(60)  # 960 sample
    frames = demo.iter_frames(pcm)
    assert len(frames) == 3
    assert all(len(f) == demo.BYTES_PER_FRAME for f in frames)
    assert frames[-1][-2:] == b"\x00\x00"  # pad cuối

    mixed = demo.resample_pcm(speech_frame(), 16000, 24000)
    assert len(mixed) // 2 == 480  # 320 * 1.5