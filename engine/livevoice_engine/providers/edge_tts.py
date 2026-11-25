"""TTS Microsoft Edge (gói ``edge-tts``) — miễn phí, cần mạng.

edge-tts chỉ trả MP3 (24 kHz mono), nên lớp này giải mã MP3 -> PCM s16le bằng
PyAV và resample về 24 kHz mono để khớp hợp đồng TTS. Gọi mạng là async; provider
chạy trong thread executor của pipeline nên dùng ``asyncio.run`` an toàn, còn nếu
bị gọi ngay trong một event loop đang chạy thì đẩy sang thread riêng.
"""

from __future__ import annotations

import asyncio
import concurrent.futures
import io
import time

import numpy as np

from .base import ProviderUnavailable, TtsResult

SAMPLE_RATE = 24_000

DEFAULT_VOICES: dict[str, str] = {
    "vi": "vi-VN-HoaiMyNeural",
    "en": "en-US-AriaNeural",
    "zh": "zh-CN-XiaoxiaoNeural",
    "ja": "ja-JP-NanamiNeural",
    "ko": "ko-KR-SunHiNeural",
    "fr": "fr-FR-DeniseNeural",
    "de": "de-DE-KatjaNeural",
    "es": "es-ES-ElviraNeural",
    "it": "it-IT-ElsaNeural",
    "pt": "pt-PT-RaquelNeural",
    "ru": "ru-RU-SvetlanaNeural",
    "th": "th-TH-PremwadeeNeural",
    "id": "id-ID-GadisNeural",
}


class EdgeTts:
    name = "edge-tts"

    def __init__(
        self,
        voice_map: dict[str, str] | None = None,
        default_voice: str = "en-US-AriaNeural",
        sample_rate: int = SAMPLE_RATE,
    ) -> None:
        try:
            import edge_tts
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("edge-tts", f"thiếu gói edge-tts: {exc}") from exc
        try:
            import av
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("edge-tts", f"thiếu PyAV để giải mã MP3: {exc}") from exc

        self._edge = edge_tts
        self._av = av
        self.voice_map = {**DEFAULT_VOICES, **(voice_map or {})}
        self.default_voice = default_voice
        self.sample_rate = sample_rate

    def _voice_for(self, lang: str | None, voice: str | None) -> str:
        if voice:
            return voice
        base = (lang or "").split("-")[0].lower()
        return self.voice_map.get(base, self.default_voice)

    async def _collect_mp3(self, text: str, voice: str) -> bytes:
        comm = self._edge.Communicate(text, voice=voice)
        buf = bytearray()
        async for chunk in comm.stream():
            if chunk.get("type") == "audio":
                buf.extend(chunk.get("data", b""))
        return bytes(buf)

    def _run_sync(self, coro):
        try:
            asyncio.get_running_loop()
        except RuntimeError:
            return asyncio.run(coro)
        # Đang trong event loop: chạy coro ở thread riêng có loop của nó.
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            return pool.submit(asyncio.run, coro).result()

    def _decode_mp3(self, mp3: bytes) -> bytes:
        container = self._av.open(io.BytesIO(mp3))
        try:
            stream = container.streams.audio[0]
            resampler = self._av.AudioResampler(
                format="s16", layout="mono", rate=self.sample_rate
            )
            frames: list[np.ndarray] = []
            for frame in container.decode(stream):
                for resampled in resampler.resample(frame):
                    frames.append(resampled.to_ndarray().reshape(-1))
        finally:
            container.close()
        if not frames:
            return b""
        return np.concatenate(frames).astype("<i2").tobytes()

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:
        start = time.perf_counter()
        chosen = self._voice_for(lang, voice)
        try:
            mp3 = self._run_sync(self._collect_mp3(text, chosen))
        except Exception as exc:  # noqa: BLE001 - mạng/lỗi dịch vụ
            raise ProviderUnavailable("edge-tts", f"gọi dịch vụ thất bại: {exc}") from exc
        pcm = self._decode_mp3(mp3)
        elapsed = int((time.perf_counter() - start) * 1000)
        return TtsResult(
            pcm=pcm,
            sample_rate=self.sample_rate,
            elapsed_ms=elapsed,
            voice_id=chosen,
            extra={"source": "edge-tts", "mp3_bytes": str(len(mp3))},
        )