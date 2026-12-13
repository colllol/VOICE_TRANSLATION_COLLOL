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


def test_default_hangover_gives_whisper_a_release_tail():
    """240 ms hangover cắt quá sát khiến whisper lặp/bịa đuôi (đo trên vi_02)."""
    seg = Segmenter(vad=FakeVad())

    assert seg.hangover_frames == 20  # 400 ms / 20 ms

    for _ in range(10):
        assert seg.feed(speech_frame()) is None
    out = None
    for _ in range(21):
        out = seg.feed(silence_frame())
        if out is not None:
            break

    assert out is not None
    assert out.duration_ms >= 440


def test_short_utterance_waits_longer_before_closing():
    """Cụm ngắn bị ngắt giữa lúc ngừng lấy hơi thì phải đợi lâu hơn hangover.

    Đo trên ``vi_01``: cụm 1,00 s bị chốt sau 400 ms im lặng → whisper bịa
    ``tranh chào và hẹn gặp lại.``. Nối cả câu thì ra đúng, nên cụm ngắn phải
    chờ ``short_boost_ms`` mới được phát.
    """
    seg = Segmenter(
        vad=FakeVad(), hangover_ms=400, min_speech_ms=60,
        short_boost_ms=600, short_window_ms=1200,
    )

    for _ in range(10):  # 200 ms nói -> cụm còn ngắn
        assert seg.feed(speech_frame()) is None

    # 500 ms im lặng: đã quá hangover 400 ms nhưng chưa tới boost 600 ms.
    for _ in range(25):
        assert seg.feed(silence_frame()) is None

    out = None
    for _ in range(10):  # thêm 200 ms -> vượt 600 ms
        out = seg.feed(silence_frame())
        if out is not None:
            break

    assert out is not None


def test_long_utterance_closes_at_plain_hangover():
    """Cụm đã dài thì không cộng thêm độ trễ: vẫn chốt ở hangover thường."""
    seg = Segmenter(
        vad=FakeVad(), hangover_ms=400, min_speech_ms=60,
        short_boost_ms=600, short_window_ms=1200,
    )

    for _ in range(70):  # 1400 ms nói > short_window 1200 ms
        assert seg.feed(speech_frame()) is None

    out = None
    for _ in range(21):  # 420 ms im lặng, chỉ hơn hangover 400 ms
        out = seg.feed(silence_frame())
        if out is not None:
            break

    assert out is not None
    # 70 khung nói + 20 khung im lặng (400 ms) — không bị giữ tới 30 khung (600 ms).
    assert out.frames == 90


def test_short_boost_disabled_keeps_plain_hangover():
    """``short_boost_ms=0`` phải giữ nguyên hành vi cũ."""
    seg = Segmenter(vad=FakeVad(), hangover_ms=400, min_speech_ms=60, short_boost_ms=0)

    for _ in range(10):
        assert seg.feed(speech_frame()) is None

    out = None
    for _ in range(21):
        out = seg.feed(silence_frame())
        if out is not None:
            break

    assert out is not None