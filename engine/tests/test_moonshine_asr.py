"""Hợp đồng ASR theo cụm; thay riêng biên DLL để CI không cần model hay mạng."""

from __future__ import annotations

import json
import os
import struct
import sys
import wave
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from livevoice_engine.providers.base import AsrResult, ProviderUnavailable
from livevoice_engine.providers.moonshine_asr import MoonshineAsr


@pytest.fixture
def sdk(monkeypatch, tmp_path):
    # Tên và kích thước kiến trúc từ các bản Tiny Streaming của moonshine-voice 0.1.6.
    for lang, vocab in (("vi", 12288), ("en", 32768)):
        path = tmp_path / f"tiny-streaming-{lang}" / "quantized"
        path.mkdir(parents=True)
        config = {"encoder_dim": 320, "vocab_size": vocab}
        (path / "streaming_config.json").write_text(
            json.dumps(config), encoding="utf-8"
        )
        for file in (
            "adapter.ort",
            "cross_kv.ort",
            "decoder_kv.ort",
            "encoder.ort",
            "frontend.model.ort",
            "frontend.weights.ort",
            "tokenizer.bin",
        ):
            (path / file).write_bytes(b"x")
        monkeypatch.setenv(f"LV_MOONSHINE_{lang.upper()}", str(path))
    module = SimpleNamespace(
        ModelArch=SimpleNamespace(
            TINY_STREAMING=2, SMALL_STREAMING=4, MEDIUM_STREAMING=5
        ),
        Transcriber=Mock(),
        get_model_for_language=Mock(
            side_effect=AssertionError("Không được tự tải model")
        ),
    )
    monkeypatch.setitem(sys.modules, "moonshine_voice", module)
    return module


def line(number, text):
    return SimpleNamespace(line_id=number, text=text)


def test_revisions_replace_one_line_and_finish_flushes_tail(sdk):
    native = sdk.Transcriber.return_value.create_stream.return_value
    provider = MoonshineAsr()
    stream = provider.open_stream("vi-VN")
    assert provider.name == "moonshine"
    native.start.assert_called_once()
    notify = native.add_listener.call_args.args[0]
    assert stream.feed(struct.pack("<4h", -32768, 0, 16384, 32767)) == ""
    native.add_audio.assert_called_once_with([-1.0, 0.0, 0.5, 32767 / 32768], 16000)
    notify(SimpleNamespace(line=line(91, " Xin ")))
    assert stream.feed(b"\0\0") == "Xin"
    # ID không phải số thứ tự. Một dòng có thể được thông báo nhiều lần.
    for n, text in [(91, "Xin chào."), (91, "Xin chào."), (7, " Bạn")]:
        notify(SimpleNamespace(line=line(n, text)))
    assert stream.feed(b"\0\0") == "Xin chào. Bạn"
    assert stream.feed(b"") == "Xin chào. Bạn"
    native.stop.return_value = SimpleNamespace(
        lines=[line(91, "Xin chào."), line(7, " Bạn ổn chứ?")]
    )
    result = stream.finish()
    assert isinstance(result, AsrResult)
    assert (result.text, result.lang) == ("Xin chào. Bạn ổn chứ?", "vi")
    assert result.elapsed_ms >= 0
    stream.close()
    native.stop.assert_called_once()
    native.close.assert_called_once()
    sdk.get_model_for_language.assert_not_called()


@pytest.mark.parametrize("lang", ["auto", "fr", "", "de"])
def test_no_implicit_language_or_download(lang, sdk):
    with pytest.raises(ProviderUnavailable):
        MoonshineAsr().open_stream(lang)
    sdk.Transcriber.assert_not_called()
    sdk.get_model_for_language.assert_not_called()


@pytest.mark.parametrize(
    "problem", ["unset", "missing", "incomplete", "legacy", "wrong_lang"]
)
def test_bad_model_rejected_before_native_load(problem, sdk, monkeypatch, tmp_path):
    path = Path(os.environ["LV_MOONSHINE_VI"])
    if problem == "unset":
        monkeypatch.delenv("LV_MOONSHINE_VI")
    elif problem == "missing":
        monkeypatch.setenv("LV_MOONSHINE_VI", str(tmp_path / "missing"))
    elif problem == "incomplete":
        (path / "encoder.ort").unlink()
    elif problem == "legacy":
        (path / "streaming_config.json").unlink()
    else:
        monkeypatch.setenv("LV_MOONSHINE_VI", os.environ["LV_MOONSHINE_EN"])
    with pytest.raises(ProviderUnavailable, match="LV_MOONSHINE_VI"):
        MoonshineAsr().open_stream("vi")
    sdk.Transcriber.assert_not_called()
    sdk.get_model_for_language.assert_not_called()


def test_missing_package_and_load_failure_can_retry(sdk, monkeypatch):
    provider = MoonshineAsr()
    with monkeypatch.context() as m:
        m.setitem(sys.modules, "moonshine_voice", None)
        with pytest.raises(ProviderUnavailable, match="moonshine_voice"):
            provider.open_stream("en")
    sdk.Transcriber.side_effect = OSError("DLL")
    with pytest.raises(ProviderUnavailable, match="DLL"):
        provider.open_stream("en")
    sdk.Transcriber.side_effect = None
    provider.open_stream("en").close()


@pytest.mark.parametrize("dim, arch", [(320, 2), (620, 4), (768, 5)])
def test_en_arch_from_local_config(dim, arch, sdk, monkeypatch, tmp_path):
    path = Path(os.environ["LV_MOONSHINE_EN"]).rename(tmp_path / "renamed")
    monkeypatch.setenv("LV_MOONSHINE_EN", str(path))
    (path / "streaming_config.json").write_text(
        json.dumps({"encoder_dim": dim, "vocab_size": 32768}), encoding="utf-8"
    )
    MoonshineAsr().open_stream("en_US").close()
    assert sdk.Transcriber.call_args.kwargs["model_arch"] == arch
    assert Path(sdk.Transcriber.call_args.kwargs["model_path"]) == path


def test_only_weights_shared_between_phrases(sdk):
    provider = MoonshineAsr()
    a, b, c = Mock(), Mock(), Mock()
    sdk.Transcriber.return_value.create_stream.side_effect = [a, b, c]
    first = provider.open_stream("vi")
    second = provider.open_stream("vi")
    assert sdk.Transcriber.call_count == 1
    a.add_listener.call_args.args[0](SimpleNamespace(line=line(1, "chào")))
    assert first.feed(b"") == "chào"
    assert second.feed(b"") == ""
    first.close()
    first.close()
    a.close.assert_called_once()
    a.stop.assert_not_called()
    b.stop.return_value = SimpleNamespace(lines=[])
    assert second.finish().text == ""
    provider.open_stream("en").close()
    assert sdk.Transcriber.call_count == 2
    provider.close()


def test_repeated_lines_are_not_deduplicated(sdk):
    native = sdk.Transcriber.return_value.create_stream.return_value
    stream = MoonshineAsr().open_stream("vi")
    lines = [line(11, "Vâng."), line(12, "Vâng.")]
    for item in lines:
        native.add_listener.call_args.args[0](SimpleNamespace(line=item))
    native.stop.return_value = SimpleNamespace(lines=lines)
    assert stream.feed(b"") == "Vâng. Vâng."
    assert stream.finish().text == "Vâng. Vâng."


@pytest.mark.parametrize("stage", ["start", "add_audio", "stop"])
def test_native_failure_releases_handle(sdk, stage):
    native = sdk.Transcriber.return_value.create_stream.return_value
    getattr(native, stage).side_effect = RuntimeError("native failure")
    with pytest.raises(RuntimeError, match="native failure"):
        stream = MoonshineAsr().open_stream("vi")
        stream.feed(bytes(640))
        stream.finish()
    native.close.assert_called_once()


@pytest.mark.parametrize("stage", ["add_audio", "stop"])
def test_error_event_is_not_silence_or_partial(sdk, stage):
    native = sdk.Transcriber.return_value.create_stream.return_value
    stream = MoonshineAsr().open_stream("vi")
    notify = native.add_listener.call_args.args[0]
    notify(SimpleNamespace(line=line(1, "tạm")))

    def signal_error(*args):
        notify(SimpleNamespace(line=None, error=RuntimeError("decoder")))

    getattr(native, stage).side_effect = signal_error
    with pytest.raises(RuntimeError, match="decoder"):
        if stage == "add_audio":
            stream.feed(bytes(640))
        else:
            stream.finish()
    stream.close()
    native.close.assert_called_once()


def test_missing_final_transcript_is_not_success(sdk):
    native = sdk.Transcriber.return_value.create_stream.return_value
    native.stop.return_value = None
    with pytest.raises(RuntimeError):
        MoonshineAsr().open_stream("en").finish()
    native.close.assert_called_once()


def test_reject_unaligned_pcm_and_access_after_cancel(sdk):
    native = sdk.Transcriber.return_value.create_stream.return_value
    stream = MoonshineAsr().open_stream("en")
    with pytest.raises(ValueError, match="PCM16"):
        stream.feed(b"x")
    native.add_audio.assert_not_called()
    stream.close()
    with pytest.raises(RuntimeError):
        stream.feed(b"")
    with pytest.raises(RuntimeError):
        stream.finish()
    native.stop.assert_not_called()


@pytest.mark.parametrize("lang", ["vi", "en"])
def test_offline_wav_in_threadpool_when_configured(lang):
    if not os.getenv(f"LV_MOONSHINE_{lang.upper()}"):
        pytest.skip(f"Chưa cấu hình model {lang} cục bộ")
    wav = (
        Path(__file__).resolve().parents[2]
        / "test"
        / "fixtures"
        / "wav"
        / f"{lang}_01.wav"
    )
    with wave.open(str(wav), "rb") as audio:
        pcm = audio.readframes(audio.getnframes())
    provider = MoonshineAsr()

    def run(data):
        stream = provider.open_stream(lang)
        try:
            partials = [
                stream.feed(data[i : i + 640]) for i in range(0, len(data), 640)
            ]
            return any(partials), stream.finish().text
        finally:
            stream.close()

    with ThreadPoolExecutor(max_workers=2) as pool:
        speech, silence = pool.map(run, [pcm, bytes(len(pcm))])
    provider.close()
    assert speech[0] and speech[1]
    assert silence == (False, "")


def test_bench_weights_by_reference_words_and_counts_tail(monkeypatch):
    quality = Path(__file__).resolve().parents[2] / "test" / "quality"
    monkeypatch.syspath_prepend(str(quality))
    import moonshine_bench as bench

    # Lỗi ở câu ngắn: WER toàn tập là 1/4, không phải trung bình câu 1/2.
    stream = Mock()
    stream.feed.side_effect = ["", "x", ""]
    stream.finish.side_effect = [
        AsrResult("XIN chào, bạn!", "vi"),
        AsrResult("ma", "vi"),
    ]
    provider = Mock()
    provider.open_stream.return_value = stream
    feeds = []
    rows = [
        bench.measure(provider, "vi", bytes(672), "xin chào bạn", feeds),
        bench.measure(provider, "vi", bytes(640), "má", feeds),
    ]
    assert [len(call.args[0]) for call in stream.feed.call_args_list] == [640, 32, 640]
    assert rows[0]["first_partial_audio_ms"] == 21
    assert rows[1]["first_partial_audio_ms"] is None
    stats = bench.summarize(rows, feeds)
    assert stats["wer"] == 0.25
    assert stats["first_word_ok"] == 1
    assert stats["with_partial"] == 1
