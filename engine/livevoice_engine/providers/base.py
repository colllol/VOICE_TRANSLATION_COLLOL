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
class HearResult:
    source: str
    translation: str
    lang: str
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


@runtime_checkable
class Hear(Protocol):
    name: str

    def hear(
        self,
        pcm: bytes,
        sample_rate: int,
        src_lang: str | None,
        tgt_lang: str,
    ) -> HearResult:
        ...


@dataclass(slots=True)
class ProviderSet:
    vad: Vad
    asr: Asr
    mt: Mt
    tts: Tts
    hear: Hear | None = None
    #: ASR phụ chỉ dùng cho chữ tạm. Khác model với ``asr`` vì partial phải xong
    #: trong một nhịp ngắn hơn khoảng cách giữa hai lần gửi.
    asr_partial: Asr | None = None

    def describe(self) -> dict[str, str]:
        out = {
            "asr": self.asr.name,
            "nmt": self.mt.name,
            "tts": self.tts.name,
            "vad": self.vad.name,
        }
        if self.hear is not None:
            out["hear"] = self.hear.name
        return out
