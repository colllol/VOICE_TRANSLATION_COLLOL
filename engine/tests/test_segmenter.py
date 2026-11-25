"""Kiểm tra Segmenter cắt cụm nói bằng VAD giả."""

import array

from livevoice_engine.pipeline.segmenter import Segmenter
from livevoice_engine.providers.fake import FakeVad

FRAME = 320  # sample @ 16 kHz


def speech_frame(v: int = 1000) -> bytes:
    return array.array("h", [v] * FRAME).tobytes()


def silence_frame() -> bytes:
    return array.array("h", [0] * FRAME).tobytes()


def make_segmenter() -> Segmenter:
    return Segmenter(vad=FakeVad(), hangover_ms=200, min_speech_ms=60)


def test_no_speech_no_utterance():
    seg = make_segmenter()
    for _ in range(20):  # 400 ms im lặng
        assert seg.feed(silence_frame()) is None
    assert seg.flush() is None


def test_full_utterance():
    seg = make_segmenter()
    for _ in range(10):  # 200 ms nói
        assert seg.feed(speech_frame()) is None
    utt = None
    for _ in range(12):  # 240 ms im lặng -> vượt hangover
        utt = seg.feed(silence_frame())
        if utt is not None:
            break
    assert utt is not None
    assert utt.frames >= 10
    assert utt.duration_ms >= 200


def test_pre_roll_captures_start_of_word():
    seg = make_segmenter()
    seg.feed(silence_frame())
    seg.feed(silence_frame())
    for _ in range(10):
        seg.feed(speech_frame())
    utt = None
    for _ in range(12):
        utt = seg.feed(silence_frame())
        if utt is not None:
            break
    assert utt is not None
    # pre-roll 2 frame -> cụm phải dài hơn 10 frame
    assert utt.frames >= 11