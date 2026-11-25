"""Giao diện provider dùng chung — Agent D hiện thực bản thật theo các Protocol này."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Protocol, runtime_checkable


class ProviderUnavailable(RuntimeError):
    """Provider chưa cấu hình / thiếu model / thiếu key."""

    def __init__(self, provider: str, detail: str) -> None:
        super().__init__(f"{provider}: {detail}")
        self.provider = provider
        self.detail = detail


@dataclass(slots=True)
class AsrResult:
    text: str
    lang: str
    confidence: float = 0.0
    elapsed_ms: int = 0


@dataclass(slots=True)
class MtResult:
    text: str
    src_lang: str
    tgt_lang: str
    elapsed_ms: int = 0


@dataclass(slots=True)
class TtsResult:
    pcm: bytes
    sample_rate: int
    elapsed_ms: int = 0
    voice_id: str = ""
    extra: dict[str, str] = field(default_factory=dict)


@runtime_checkable
class Vad(Protocol):
    name: str

    def is_speech(self, pcm: bytes) -> bool:
        """Trả True nếu frame 20 ms chứa tiếng nói."""
        ...

    def reset(self) -> None:
        """Xoá trạng thái giữa hai phiên."""
        ...


@runtime_checkable
class Asr(Protocol):
    name: str

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        """Nhận toàn bộ một cụm nói, trả text."""
        ...


@runtime_checkable
class Mt(Protocol):
    name: str

    def translate(self, text: str, src_lang: str, tgt_lang: str) -> MtResult:
        ...

    def supports(self, src_lang: str, tgt_lang: str) -> bool:
        ...


@runtime_checkable
class Tts(Protocol):
    name: str

    def synthesize(self, text: str, lang: str, voice: str | None = None) -> TtsResult:
        ...


@dataclass(slots=True)
class ProviderSet:
    vad: Vad
    asr: Asr
    mt: Mt
    tts: Tts

    def describe(self) -> dict[str, str]:
        return {
            "asr": self.asr.name,
            "nmt": self.mt.name,
            "tts": self.tts.name,
            "vad": self.vad.name,
        }
