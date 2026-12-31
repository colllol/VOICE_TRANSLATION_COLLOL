"""Hằng số + model cho giao thức WS v1 (khớp `docs/CONTRACT.md`)."""

from __future__ import annotations

import base64
from typing import Any, Literal

from pydantic import BaseModel, Field, ValidationError

SAMPLE_RATE = 16_000
FRAME_MS = 20
SAMPLES_PER_FRAME = SAMPLE_RATE * FRAME_MS // 1000  # 320
BYTES_PER_FRAME = SAMPLES_PER_FRAME * 2  # 640

Lane = Literal["in", "out"]
Direction = Literal["in", "out", "both"]
Mode = Literal["sip", "overlay", "loopback"]

# Mã lỗi theo CONTRACT.md mục 3
ERR_BAD_MESSAGE = "BAD_MESSAGE"
ERR_SESSION_NOT_READY = "SESSION_NOT_READY"
ERR_UNSUPPORTED_LANG = "UNSUPPORTED_LANG"
ERR_PROVIDER_UNAVAILABLE = "PROVIDER_UNAVAILABLE"
ERR_BUDGET_EXCEEDED = "BUDGET_EXCEEDED"
ERR_INTERNAL = "INTERNAL"

RECOVERABLE = {
    ERR_BAD_MESSAGE: False,
    ERR_SESSION_NOT_READY: True,
    ERR_UNSUPPORTED_LANG: False,
    ERR_PROVIDER_UNAVAILABLE: True,
    ERR_BUDGET_EXCEEDED: True,
    ERR_INTERNAL: False,
}


class ProtocolError(Exception):
    """Message sai định dạng hoặc sai thứ tự."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


class SessionStart(BaseModel):
    type: Literal["session.start"]
    sessionId: str
    sourceLang: str = "auto"
    targetLang: str = "vi"
    direction: Direction = "both"
    mode: Mode = "loopback"
    noiseSuppression: bool = False
    sampleRate: int = SAMPLE_RATE
    clientVersion: str = "2.0.0"
    ttsProvider: str | None = None
    ttsVoice: str | None = None
    ttsVoiceOut: str | None = None


class AudioFrame(BaseModel):
    type: Literal["audio.frame"]
    sessionId: str
    lane: Lane
    seq: int = 0
    tMs: int = 0
    vad: bool = False
    pcm: str

    def pcm_bytes(self) -> bytes:
        try:
            raw = base64.b64decode(self.pcm, validate=True)
        except Exception as exc:  # noqa: BLE001 - báo lỗi giao thức, không crash
            raise ProtocolError(ERR_BAD_MESSAGE, f"pcm không phải base64 hợp lệ: {exc}") from exc
        return raw


class SessionStop(BaseModel):
    type: Literal["session.stop"]
    sessionId: str


class Ping(BaseModel):
    type: Literal["ping"]
    t: int = 0


INBOUND: dict[str, type[BaseModel]] = {
    "session.start": SessionStart,
    "audio.frame": AudioFrame,
    "session.stop": SessionStop,
    "ping": Ping,
}


def parse_inbound(payload: Any) -> BaseModel:
    """Chuyển dict thô thành model. Ném `ProtocolError` khi sai."""
    if not isinstance(payload, dict):
        raise ProtocolError(ERR_BAD_MESSAGE, "message phải là JSON object")
    mtype = payload.get("type")
    if not isinstance(mtype, str):
        raise ProtocolError(ERR_BAD_MESSAGE, "thiếu trường 'type'")
    model = INBOUND.get(mtype)
    if model is None:
        raise ProtocolError(ERR_BAD_MESSAGE, f"type không hỗ trợ: {mtype}")
    try:
        return model.model_validate(payload)
    except ValidationError as exc:
        raise ProtocolError(ERR_BAD_MESSAGE, f"{mtype} sai định dạng: {exc.error_count()} lỗi") from exc


# --------------------------------------------------------------------------
# Server -> Client
# --------------------------------------------------------------------------


def session_ready(
    session_id: str, engine: dict[str, str], budget_ms: int, capabilities: list[str]
) -> dict[str, Any]:
    return {
        "type": "session.ready",
        "sessionId": session_id,
        "engine": engine,
        "budgetMs": budget_ms,
        "capabilities": capabilities,
    }


def asr_partial(session_id: str, lane: str, utterance_id: str, text: str, lang: str) -> dict[str, Any]:
    return {
        "type": "asr.partial",
        "sessionId": session_id,
        "lane": lane,
        "utteranceId": utterance_id,
        "text": text,
        "lang": lang,
    }


def asr_final(
    session_id: str,
    lane: str,
    utterance_id: str,
    text: str,
    lang: str,
    confidence: float,
    t_start_ms: int,
    t_end_ms: int,
    asr_ms: int,
) -> dict[str, Any]:
    return {
        "type": "asr.final",
        "sessionId": session_id,
        "lane": lane,
        "utteranceId": utterance_id,
        "text": text,
        "lang": lang,
        "confidence": confidence,
        "tStartMs": t_start_ms,
        "tEndMs": t_end_ms,
        "asrMs": asr_ms,
    }


def mt_final(
    session_id: str,
    lane: str,
    utterance_id: str,
    text: str,
    src_lang: str,
    tgt_lang: str,
    mt_ms: int,
) -> dict[str, Any]:
    return {
        "type": "mt.final",
        "sessionId": session_id,
        "lane": lane,
        "utteranceId": utterance_id,
        "text": text,
        "srcLang": src_lang,
        "tgtLang": tgt_lang,
        "mtMs": mt_ms,
    }


def mt_partial(
    session_id: str,
    lane: str,
    utterance_id: str,
    text: str,
    stable_text: str,
    src_lang: str,
    tgt_lang: str,
    mt_ms: int,
) -> dict[str, Any]:
    """Bản dịch tạm của phần chữ đã ổn định, gửi **trong khi người kia còn nói**.

    ``text`` là bản dịch của ``stableText``; ``stableText`` là tiền tố mà hai lần
    giải mã liên tiếp đồng ý (LocalAgreement-2) nên không bị sửa lại về sau.
    Client phải coi đây là bản nháp: cập nhật chữ hiển thị, **không** ghi vào
    nhật ký hội thoại và **không** đọc lên.
    """
    return {
        "type": "mt.partial",
        "sessionId": session_id,
        "lane": lane,
        "utteranceId": utterance_id,
        "text": text,
        "stableText": stable_text,
        "srcLang": src_lang,
        "tgtLang": tgt_lang,
        "mtMs": mt_ms,
    }


def tts_chunk(
    session_id: str,
    lane: str,
    utterance_id: str,
    seq: int,
    sample_rate: int,
    pcm_b64: str,
    is_last: bool,
    voice_id: str,
) -> dict[str, Any]:
    return {
        "type": "tts.chunk",
        "sessionId": session_id,
        "lane": lane,
        "utteranceId": utterance_id,
        "seq": seq,
        "sampleRate": sample_rate,
        "pcm": pcm_b64,
        "isLast": is_last,
        "voiceId": voice_id,
    }


def metrics(
    session_id: str,
    utterance_id: str,
    asr_ms: int,
    mt_ms: int,
    tts_ms: int,
    e2e_ms: int,
    rtf: float,
    tier: str,
) -> dict[str, Any]:
    return {
        "type": "metrics",
        "sessionId": session_id,
        "utteranceId": utterance_id,
        "asrMs": asr_ms,
        "mtMs": mt_ms,
        "ttsMs": tts_ms,
        "e2eMs": e2e_ms,
        "rtf": round(rtf, 4),
        "tier": tier,
    }


def error(code: str, message: str, recoverable: bool | None = None) -> dict[str, Any]:
    if recoverable is None:
        recoverable = RECOVERABLE.get(code, False)
    return {"type": "error", "code": code, "message": message, "recoverable": recoverable}


def pong(t: int) -> dict[str, Any]:
    return {"type": "pong", "t": t}


def encode_pcm(pcm: bytes) -> str:
    return base64.b64encode(pcm).decode("ascii")
