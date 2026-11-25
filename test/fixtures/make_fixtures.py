"""Sinh file WAV mẫu 16 kHz mono từ edge-tts để nghiệm thu ASR/MT.

Chạy: python test/fixtures/make_fixtures.py
Cần mạng (edge-tts gọi dịch vụ Microsoft) và gói `av` (đi kèm faster-whisper).

File WAV sinh ra bị `.gitignore` chặn (không commit audio); chỉ commit script này.
"""

from __future__ import annotations

import asyncio
import io
import sys
from pathlib import Path

import av
import edge_tts

HERE = Path(__file__).resolve().parent
OUT = HERE / "wav"
TARGET_RATE = 16_000

CASES: list[tuple[str, str, str]] = [
    ("en_01", "en-US-AriaNeural", "Hello, can you hear me clearly now?"),
    ("en_02", "en-US-AriaNeural", "The meeting has been moved to three o'clock tomorrow afternoon."),
    ("en_03", "en-US-AriaNeural", "Please send me the invoice before the end of this week."),
    ("vi_01", "vi-VN-HoaiMyNeural", "Xin chào, bạn có nghe rõ tôi nói không?"),
    ("vi_02", "vi-VN-HoaiMyNeural", "Cuộc họp đã được dời sang ba giờ chiều mai."),
    ("vi_03", "vi-VN-HoaiMyNeural", "Vui lòng gửi cho tôi hoá đơn trước cuối tuần này."),
]


def to_pcm16_mono_16k(mp3: bytes) -> bytes:
    """Giải mã MP3 và resample về s16le mono 16 kHz bằng PyAV."""
    with av.open(io.BytesIO(mp3)) as container:
        stream = container.streams.audio[0]
        resampler = av.AudioResampler(format="s16", layout="mono", rate=TARGET_RATE)
        chunks: list[bytes] = []
        for frame in container.decode(stream):
            for out in resampler.resample(frame):
                chunks.append(bytes(out.planes[0])[: out.samples * 2])
        for out in resampler.resample(None):
            chunks.append(bytes(out.planes[0])[: out.samples * 2])
    return b"".join(chunks)


async def synth(text: str, voice: str) -> bytes:
    buf = bytearray()
    communicate = edge_tts.Communicate(text, voice)
    async for chunk in communicate.stream():
        if chunk["type"] == "audio":
            buf.extend(chunk.get("data", b""))
    return bytes(buf)


def write_wav(path: Path, pcm: bytes) -> None:
    import wave

    with wave.open(str(path), "wb") as fh:
        fh.setnchannels(1)
        fh.setsampwidth(2)
        fh.setframerate(TARGET_RATE)
        fh.writeframes(pcm)


async def main() -> int:
    OUT.mkdir(parents=True, exist_ok=True)
    for name, voice, text in CASES:
        mp3 = await synth(text, voice)
        pcm = to_pcm16_mono_16k(mp3)
        path = OUT / f"{name}.wav"
        write_wav(path, pcm)
        print(f"{path.name}\t{len(pcm) // 2 / TARGET_RATE:.2f}s\t{text}")
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
