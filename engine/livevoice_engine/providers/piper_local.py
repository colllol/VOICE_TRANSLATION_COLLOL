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

    def __init__(self, en: str, vi: str, extra_voice_dir: str = ""):
        self.paths = {'en': en, 'vi': vi}
        self.extra_voice_dir = extra_voice_dir or ""
        self.voices = {}
        # Bộ phonemize eSpeak dùng chung trạng thái giữa các giọng.
        self._lock = threading.Lock()

    def _dirs(self, lang: str) -> list[Path]:
        """Thư mục có thể chứa giọng Piper (cạnh đường dẫn mặc định của lang)."""
        out: list[Path] = []
        for base in (self.paths.get(lang), self.paths.get('en'), self.paths.get('vi')):
            if base:
                parent = Path(base).parent
                if parent not in out:
                    out.append(parent)
        models = Path(__file__).resolve().parents[3] / 'models' / 'piper'
        if models not in out:
            out.append(models)
        if self.extra_voice_dir:
            extra = Path(self.extra_voice_dir)
            if extra not in out:
                out.append(extra)
        return out

    def _resolve(self, lang: str, voice: str | None) -> Path:
        if not voice:
            path = self.paths.get(lang)
            if path and Path(path).is_file() and Path(path + '.json').is_file():
                return Path(path)
            # Giọng bổ sung (zh/ja/ko/de): tìm trong các thư mục model/giọng
            # tệp <lang>_<REGION>-*.onnx (vd ja_JP-kokoro-medium.onnx).
            prefix = f'{lang}_'
            for folder in self._dirs(lang):
                if not folder.is_dir():
                    continue
                for cand in sorted(folder.glob('*.onnx')):
                    if not cand.name.startswith(prefix):
                        continue
                    cfg_file = Path(str(cand) + '.json')
                    if not cfg_file.is_file():
                        continue
                    # zh/ja cần phonemizer đặc biệt (g2pW/Japanese) chưa đóng gói:
                    # bỏ qua giọng phoneme_type đặc biệt.
                    try:
                        import json as _json
                        ptype = (_json.loads(cfg_file.read_text(encoding='utf-8')).get('phoneme_type') or 'espeak')
                    except Exception:
                        ptype = 'espeak'
                    if ptype not in ('espeak', ''):
                        continue
                    return cand
            raise ProviderUnavailable(self.name, f'thiếu giọng {lang} (.onnx và .onnx.json)')
        stem = Path(voice).stem
        if stem.startswith('piper:'):
            stem = stem[len('piper:'):]
        for folder in self._dirs(lang):
            cand = folder / f'{stem}.onnx'
            if cand.is_file() and Path(str(cand) + '.json').is_file():
                return cand
        raise ProviderUnavailable(self.name, f'không có giọng {stem!r}')

    def _voice(self, lang: str, voice: str | None = None):
        path = self._resolve(lang, voice)
        key = str(path)
        if key not in self.voices:
            try:
                from piper_tts import PiperVoice
                self.voices[key] = PiperVoice.load(str(path))
            except Exception as exc:
                raise ProviderUnavailable(self.name, f'không nạp được giọng {path.name}: {type(exc).__name__}') from exc
        return self.voices[key], path

    def stream(self, text: str, lang: str, voice: str | None = None) -> Iterator[TtsResult]:
        start = time.perf_counter()
        # Không cắt ở dấu cách giữa các từ, dấu thập phân, viết tắt hay giờ phút.
        # `synthesize` bản thân nó là iterator theo câu, không phải theo phoneme.
        for phrase in re.split(r'(?<=[;!?…])\s+|(?<=,)\s+(?=\D)', text.strip()):
            if not phrase:
                continue
            with self._lock:
                piper_voice, path = self._voice(lang, voice)
                audio = iter(piper_voice.synthesize(phrase))
            while True:
                with self._lock:
                    part = next(audio, None)
                if part is None:
                    break
                if part.audio_int16_bytes:
                    yield TtsResult(part.audio_int16_bytes, part.sample_rate,
                                    int((time.perf_counter() - start) * 1000),
                                    'piper:' + path.stem)

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:
        parts = list(self.stream(text, lang, voice=voice))
        if not parts:
            raise ProviderUnavailable(self.name, 'không có âm thanh')
        end = parts[-1]
        return TtsResult(b''.join(p.pcm for p in parts), end.sample_rate, end.elapsed_ms, end.voice_id)
