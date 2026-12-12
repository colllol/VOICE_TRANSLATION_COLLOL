"""Chữ tạm: chỉ chốt từ đã có đủ ngữ cảnh bên phải, và không bao giờ rút lại chữ."""

from __future__ import annotations

from livevoice_engine.pipeline.partial import appended_text, committed_text, has_energy


def _words(*pairs: tuple[float, str]) -> list[tuple[float, str]]:
    return list(pairs)


def test_word_without_right_context_is_not_committed():
    words = _words((0.30, " Cục"), (0.60, " hợp"), (0.90, " đã"))
    # lag 600 ms trên 900 ms audio: chỉ từ kết thúc <= 0,3 s được chốt.
    assert committed_text(words, 900, 600, "") == "Cục"


def test_committed_text_only_grows():
    first = committed_text(_words((0.30, " Cục"), (0.60, " hợp")), 1200, 600, "")
    assert first == "Cục hợp"
    second = committed_text(
        _words((0.30, " Cục"), (0.60, " hợp"), (1.00, " đã"), (1.40, " được")),
        2000,
        600,
        first,
    )
    assert second == "Cục hợp đã được"


def test_rewritten_prefix_does_not_shrink_screen_text():
    previous = "Cục hợp đã"
    # Lần giải mã sau nghe khác đi: không được để chữ trên màn hình nhảy lại.
    words = _words((0.30, " Cuộc"), (0.60, " họp"), (0.90, " đã"))
    assert committed_text(words, 2000, 600, previous) == previous


def test_appended_text_returns_only_the_new_tail():
    assert appended_text("Cục hợp", "Cục hợp đã") == " đã"
    assert appended_text("Cục hợp", "Cục hợp") == ""
    assert appended_text("Cục hợp", "Cuộc họp") == ""
    assert appended_text("", "Cục") == "Cục"


def test_has_energy_separates_silence_from_speech():
    silence = b"\x00\x00" * 1600
    loud = (b"\x10\x27" * 1600)  # ~0,3 biên độ
    assert not has_energy(silence)
    assert has_energy(loud)
    assert not has_energy(b"")
