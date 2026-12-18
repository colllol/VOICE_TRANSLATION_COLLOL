"""TTS Google Cloud Text-to-Speech — cần service account key.

Đọc key từ biến môi trường ``GOOGLE_APPLICATION_CREDENTIALS``. Thiếu key hoặc
thiếu gói ``google-cloud-texttospeech`` → `raise ProviderUnavailable` ngay trong
``__init__`` để registry hạ cấp xuống provider kế tiếp (edge/tone).

Google trả LINEAR16 trong container WAV (có 44-byte header); lớp này bóc header
để trả PCM thuần 24 kHz mono s16le như hợp đồng ngầm của các TTS provider khác.
"""

from __future__ import annotations

import os
import time

from .base import TtsResult, ProviderUnavailable

SAMPLE_RATE = 24_000

# ISO 639-1 -> BCP-47 giọng mặc định (Google STT/TTS cần mã vùng đầy đủ).
_LANG_TO_BCP47: dict[str, str] = {
    "en": "en-US",
    "vi": "vi-VN",
    "zh": "zh-CN",
    "ja": "ja-JP",
    "ko": "ko-KR",
    "fr": "fr-FR",
    "de": "de-DE",
    "es": "es-ES",
    "it": "it-IT",
    "pt": "pt-PT",
    "ru": "ru-RU",
    "th": "th-TH",
    "id": "id-ID",
}


def _strip_wav_header(data: bytes) -> bytes:
    """Bóc header WAV phân tích thô: tìm byte bắt đầu khối 'data'."""
    idx = data.find(b"data")
    if idx < 0:
        return data
    # 'data' + 4 byte size -> payload ngay sau
    return data[idx + 8:]


class GoogleTts:
    name = "google-tts"

    def __init__(self, voice: str | None = None, credentials_env: str = "GOOGLE_APPLICATION_CREDENTIALS") -> None:
        cred = os.environ.get(credentials_env)
        if not cred or not os.path.exists(cred):
            raise ProviderUnavailable(
                "google-tts", f"thiếu biến môi trường {credentials_env} (hoặc file không tồn tại)"
            )
        try:
            from google.cloud import texttospeech
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("google-tts", f"thiếu gói google-cloud-texttospeech: {exc}") from exc
        try:
            self._client = texttospeech.TextToSpeechClient()
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("google-tts", f"không tạo được client: {exc}") from exc

        self._tts = texttospeech
        self.voice = voice

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:
        start = time.perf_counter()
        language_code = _LANG_TO_BCP47.get((lang or "").split("-")[0].lower(), "en-US")
        synthesis_input = self._tts.SynthesisInput(text=text)
        name = voice or self.voice
        voice_params = self._tts.VoiceSelectionParams(
            language_code=language_code,
            name=name if name else None,
        )
        audio_config = self._tts.AudioConfig(
            audio_encoding=self._tts.AudioEncoding.LINEAR16,
            sample_rate_hertz=SAMPLE_RATE,
        )
        try:
            resp = self._client.synthesize_speech(
                input=synthesis_input, voice=voice_params, audio_config=audio_config
            )
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("google-tts", f"gọi API thất bại: {exc}") from exc
        pcm = _strip_wav_header(resp.audio_content or b"")
        elapsed = int((time.perf_counter() - start) * 1000)
        return TtsResult(
            pcm=pcm,
            sample_rate=SAMPLE_RATE,
            elapsed_ms=elapsed,
            voice_id=name or "google-default",
        )