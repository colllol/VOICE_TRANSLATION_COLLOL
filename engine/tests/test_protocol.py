"""Kiểm tra giao thức WS v1: parse inbound + encode PCM."""

import base64

import pytest

from livevoice_engine.protocol import (
    ERR_BAD_MESSAGE,
    AudioFrame,
    ProtocolError,
    SessionStart,
    encode_pcm,
    parse_inbound,
)


def test_session_start_defaults():
    msg = parse_inbound(
        {
            "type": "session.start",
            "sessionId": "s1",
            "sourceLang": "en",
            "targetLang": "vi",
            "direction": "both",
        }
    )
    assert isinstance(msg, SessionStart)
    assert msg.sessionId == "s1"
    assert msg.sampleRate == 16000


def test_audio_frame_decode():
    raw = b"\x01\x00\xff\x7f" * 80
    msg = parse_inbound(
        {
            "type": "audio.frame",
            "sessionId": "s1",
            "lane": "in",
            "seq": 0,
            "pcm": encode_pcm(raw),
        }
    )
    assert isinstance(msg, AudioFrame)
    assert msg.pcm_bytes() == raw


def test_bad_message_missing_type():
    with pytest.raises(ProtocolError) as exc:
        parse_inbound({"sessionId": "s1"})
    assert exc.value.code == ERR_BAD_MESSAGE


def test_bad_base64():
    raw = parse_inbound(
        {"type": "audio.frame", "sessionId": "s1", "lane": "in", "pcm": "!!!not-base64!!!"}
    )
    assert isinstance(raw, AudioFrame)
    raw_frame: AudioFrame = raw
    with pytest.raises(ProtocolError) as exc:
        raw_frame.pcm_bytes()
    assert exc.value.code == ERR_BAD_MESSAGE


def test_unknown_type():
    with pytest.raises(ProtocolError) as exc:
        parse_inbound({"type": "nope"})
    assert exc.value.code == ERR_BAD_MESSAGE