"""Đọc từng cụm bằng Piper trên PC. Không tải giọng hoặc chuyển sang dịch vụ mạng."""
from __future__ import annotations

import re
import threading
import time
from collections.abc import Iterator
from pathlib import Path

from .base import ProviderUnavailable, TtsResult


class PiperLocal:
    name = 'piper-local'

    def __init__(self, en: str, vi: str):
        self.paths = {'en': en, 'vi': vi}
        self.voices = {}
        # Bộ phonemize eSpeak dùng chung trạng thái giữa các giọng.
        self._lock = threading.Lock()

    def _voice(self, lang: str):
        if lang not in self.voices:
            path = self.paths.get(lang)
            if not path or not Path(path).is_file() or not Path(path + '.json').is_file():
                raise ProviderUnavailable(self.name, f'thiếu giọng {lang} (.onnx và .onnx.json)')
            try:
                from piper_tts import PiperVoice
                self.voices[lang] = PiperVoice.load(path)
            except Exception as exc:
                raise ProviderUnavailable(self.name, f'không nạp được giọng {lang}: {type(exc).__name__}') from exc
        return self.voices[lang]

    def stream(self, text: str, lang: str) -> Iterator[TtsResult]:
        start = time.perf_counter()
        # Không cắt ở dấu cách giữa các từ, dấu thập phân, viết tắt hay giờ phút.
        # `synthesize` bản thân nó là iterator theo câu, không phải theo phoneme.
        for phrase in re.split(r'(?<=[;!?…])\s+|(?<=,)\s+(?=\D)', text.strip()):
            if not phrase:
                continue
            with self._lock:
                voice = self._voice(lang)
                audio = iter(voice.synthesize(phrase))
            while True:
                with self._lock:
                    part = next(audio, None)
                if part is None:
                    break
                if part.audio_int16_bytes:
                    yield TtsResult(part.audio_int16_bytes, part.sample_rate,
                                    int((time.perf_counter() - start) * 1000),
                                    'piper:' + Path(self.paths[lang]).stem)

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:
        parts = list(self.stream(text, lang))
        if not parts:
            raise ProviderUnavailable(self.name, 'không có âm thanh')
        end = parts[-1]
        return TtsResult(b''.join(p.pcm for p in parts), end.sample_rate, end.elapsed_ms, end.voice_id)
