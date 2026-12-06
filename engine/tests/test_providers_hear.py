"""Audio-LLM tùy chọn: hợp đồng HTTP, cổng cấu hình, và hạ cấp trong pipeline.

Mọi test chạy **offline**: HTTP được giả bằng một server cục bộ trong thread,
không gọi mạng thật, không cần key thật.
"""

from __future__ import annotations

import asyncio
import base64
import contextlib
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Iterator

import pytest

from livevoice_engine.config import Settings
from livevoice_engine.pipeline.orchestrator import LaneWorker
from livevoice_engine.pipeline.segmenter import Utterance
from livevoice_engine.providers.base import (
    AsrResult,
    HearResult,
    ProviderSet,
    ProviderUnavailable,
)
from livevoice_engine.providers.fake import FakeAsr, FakeMt, FakeTts, FakeVad
from livevoice_engine.providers.hear import HearAudioLlm
from livevoice_engine.providers.registry import ProviderRegistry

PCM = b"\x01\x00" * 320  # 20 ms s16le @16 kHz


@contextlib.contextmanager
def fake_hear_server(
    status: int = 200, body: object = None
) -> Iterator[tuple[str, list[dict], list[str | None]]]:
    """Server HTTP một-lần-mỗi-request; trả (url, bodies, auth headers)."""
    bodies: list[dict] = []
    auths: list[str | None] = []
    raw = body if isinstance(body, bytes) else json.dumps(body or {}).encode("utf-8")

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:  # noqa: N802 - tên do BaseHTTPRequestHandler quy định
            length = int(self.headers.get("Content-Length") or 0)
            bodies.append(json.loads(self.rfile.read(length).decode("utf-8")))
            auths.append(self.headers.get("Authorization"))
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def log_message(self, *args: object) -> None:  # tắt log stderr
            return None

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{server.server_address[1]}/v1/hear"
    try:
        yield url, bodies, auths
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


# ---------------------------------------------------------------------------
# Hợp đồng provider
# ---------------------------------------------------------------------------


def test_hear_sends_one_request_and_parses_result() -> None:
    with fake_hear_server(body={"source": "hello there", "translation": "xin chào", "lang": "en"}) as (
        url,
        bodies,
        auths,
    ):
        provider = HearAudioLlm(url, model="hear-1", api_key="sk-test")
        result = provider.hear(PCM, 16_000, "en", "vi")

    assert isinstance(result, HearResult)
    assert (result.source, result.translation, result.lang) == ("hello there", "xin chào", "en")
    assert result.elapsed_ms >= 0

    assert len(bodies) == 1, "một cụm nói chỉ được một request"
    sent = bodies[0]
    assert sent["model"] == "hear-1"
    assert sent["sample_rate"] == 16_000
    assert sent["source_lang"] == "en"
    assert sent["target_lang"] == "vi"
    assert base64.b64decode(sent["audio"]) == PCM
    assert auths == ["Bearer sk-test"]


def test_hear_accepts_alias_keys() -> None:
    with fake_hear_server(body={"text": "hi", "translated": "chào", "source_lang": "en"}) as (url, _, _):
        result = HearAudioLlm(url, model="m", api_key="k").hear(PCM, 16_000, None, "vi")
    assert (result.source, result.translation, result.lang) == ("hi", "chào", "en")


def test_hear_http_error_raises_provider_unavailable() -> None:
    with fake_hear_server(status=503, body={"error": "down"}) as (url, _, _):
        with pytest.raises(ProviderUnavailable) as excinfo:
            HearAudioLlm(url, model="m", api_key="k").hear(PCM, 16_000, "en", "vi")
    assert excinfo.value.provider == "hear-audio-llm"


def test_hear_missing_fields_raises_provider_unavailable() -> None:
    with fake_hear_server(body={"source": "only source"}) as (url, _, _):
        with pytest.raises(ProviderUnavailable):
            HearAudioLlm(url, model="m", api_key="k").hear(PCM, 16_000, "en", "vi")


def test_hear_rejects_incomplete_construction() -> None:
    with pytest.raises(ProviderUnavailable):
        HearAudioLlm("", model="m", api_key="k")
    with pytest.raises(ProviderUnavailable):
        HearAudioLlm("http://x", model="", api_key="k")
    with pytest.raises(ProviderUnavailable):
        HearAudioLlm("http://x", model="m", api_key="")


# ---------------------------------------------------------------------------
# Cổng cấu hình (registry)
# ---------------------------------------------------------------------------


def _clear_hear_env(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in ("LV_HEAR_BASE", "LV_HEAR_MODEL", "LV_HEAR_KEY"):
        monkeypatch.delenv(name, raising=False)


def test_registry_hear_off_by_default(monkeypatch: pytest.MonkeyPatch) -> None:
    _clear_hear_env(monkeypatch)
    settings = Settings()
    assert settings.hear_enabled() is False
    registry = ProviderRegistry(settings)
    providers = registry.get()
    assert providers.hear is None
    assert "hear" not in providers.describe()
    assert settings.describe()["hear"] == "off"


def test_registry_enables_hear_when_all_env_set(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("LV_HEAR_BASE", "http://127.0.0.1:9/v1/hear")
    monkeypatch.setenv("LV_HEAR_MODEL", "hear-1")
    monkeypatch.setenv("LV_HEAR_KEY", "sk-test")
    settings = Settings()
    assert settings.hear_enabled() is True
    providers = ProviderRegistry(settings).get()
    assert providers.hear is not None
    assert providers.hear.name == "hear-audio-llm"
    assert providers.describe()["hear"] == "hear-audio-llm"
    assert settings.describe()["hear"] == "on"


def test_registry_partial_env_stays_off(monkeypatch: pytest.MonkeyPatch) -> None:
    """Thiếu một biến là tắt hẳn — không đoán endpoint/model còn thiếu."""
    _clear_hear_env(monkeypatch)
    monkeypatch.setenv("LV_HEAR_BASE", "http://127.0.0.1:9/v1/hear")
    monkeypatch.setenv("LV_HEAR_MODEL", "hear-1")
    settings = Settings()
    assert settings.hear_enabled() is False
    assert ProviderRegistry(settings).get().hear is None


# ---------------------------------------------------------------------------
# /health báo cáo trung thực
# ---------------------------------------------------------------------------


def _health_client(tmp_path):
    from fastapi.testclient import TestClient

    from livevoice_engine.app import create_app

    cfg = Settings()
    cfg.allow_heavy = False
    cfg.vad_provider = "fake"
    cfg.asr_provider = "fake"
    cfg.mt_provider = "fake"
    cfg.tts_provider = "tone"
    cfg.db_path = str(tmp_path / "metrics.db")
    return TestClient(create_app(cfg))


def test_health_reports_hear_off_and_on(monkeypatch: pytest.MonkeyPatch, tmp_path) -> None:
    _clear_hear_env(monkeypatch)
    with _health_client(tmp_path) as client:
        body = client.get("/health").json()
    assert "hear" not in body["providers"]
    assert body["config"]["hear"] == "off"

    monkeypatch.setenv("LV_HEAR_BASE", "http://127.0.0.1:9/v1/hear")
    monkeypatch.setenv("LV_HEAR_MODEL", "hear-1")
    monkeypatch.setenv("LV_HEAR_KEY", "sk-test")
    with _health_client(tmp_path) as client:
        body = client.get("/health").json()
    assert body["providers"]["hear"] == "hear-audio-llm"
    assert body["config"]["hear"] == "on"
    # Key không được lộ ra /health.
    assert "sk-test" not in json.dumps(body)


# ---------------------------------------------------------------------------
# Pipeline: dùng audio-LLM, và hạ cấp về ASR -> MT
# ---------------------------------------------------------------------------


class _NoCallAsr:
    name = "no-call-asr"

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        raise AssertionError("ASR không được gọi khi audio-LLM trả đủ")


class _NoCallMt:
    name = "no-call-mt"

    def translate(self, text: str, src_lang: str, tgt_lang: str):  # pragma: no cover - không được gọi
        raise AssertionError("MT không được gọi khi audio-LLM trả đủ")

    def supports(self, src_lang: str, tgt_lang: str) -> bool:  # pragma: no cover - không được gọi
        raise AssertionError("supports() không được gọi khi audio-LLM trả đủ")


class _FailingHear:
    name = "failing-hear"

    def __init__(self, exc: Exception) -> None:
        self.exc = exc

    def hear(self, pcm: bytes, sample_rate: int, src_lang: str | None, tgt_lang: str) -> HearResult:
        raise self.exc


class _EmptyHear:
    name = "empty-hear"

    def hear(self, pcm: bytes, sample_rate: int, src_lang: str | None, tgt_lang: str) -> HearResult:
        return HearResult(source="  ", translation="", lang="en", elapsed_ms=3)


def _worker(providers: ProviderSet) -> tuple[LaneWorker, list[dict], list[dict]]:
    emitted: list[dict] = []
    metric_msgs: list[dict] = []
    worker = LaneWorker(
        lane="in",
        session_id="s1",
        src_lang="en",
        tgt_lang="vi",
        providers=providers,
        settings=Settings(),
        queue=asyncio.Queue(),
        emit=emitted.append,
        on_metric=metric_msgs.append,
        on_utterance_done=lambda: None,
    )
    return worker, emitted, metric_msgs


def _utt() -> Utterance:
    return Utterance(pcm=PCM * 10, t_start_ms=0, t_end_ms=200, frames=10)


def test_pipeline_uses_hear_result_and_skips_asr_mt() -> None:
    with fake_hear_server(body={"source": "hello there", "translation": "xin chào", "lang": "en"}) as (
        url,
        bodies,
        _,
    ):
        hear = HearAudioLlm(url, model="hear-1", api_key="sk-test")
        providers = ProviderSet(
            vad=FakeVad(), asr=_NoCallAsr(), mt=_NoCallMt(), tts=FakeTts(), hear=hear
        )
        worker, emitted, metric_msgs = _worker(providers)
        worker.process(_utt())

    assert len(bodies) == 1
    kinds = [m["type"] for m in emitted]
    assert kinds == ["asr.final", "mt.final", "tts.chunk", "metrics"]

    asr_msg = emitted[0]
    assert (asr_msg["text"], asr_msg["lang"]) == ("hello there", "en")
    mt_msg = emitted[1]
    assert (mt_msg["text"], mt_msg["srcLang"], mt_msg["tgtLang"]) == ("xin chào", "en", "vi")
    assert mt_msg["mtMs"] == 0

    payload = metric_msgs[0]
    assert payload["provider"] == "hear-audio-llm"
    assert payload["hearMs"] == payload["asrMs"] > 0
    assert payload["mtMs"] == 0
    assert payload["ttsMs"] >= 0


def test_pipeline_falls_back_when_hear_unavailable() -> None:
    hear = _FailingHear(ProviderUnavailable("hear-audio-llm", "503"))
    providers = ProviderSet(
        vad=FakeVad(), asr=FakeAsr(), mt=FakeMt(), tts=FakeTts(), hear=hear
    )
    worker, emitted, metric_msgs = _worker(providers)
    worker.process(_utt())

    kinds = [m["type"] for m in emitted]
    assert kinds == ["asr.final", "mt.final", "tts.chunk", "metrics"]
    assert emitted[0]["text"].startswith("utt-")  # từ FakeAsr
    assert emitted[1]["text"].startswith("vi:")  # từ FakeMt
    # Hạ cấp trong suốt: không phát error cho người dùng.
    assert not any(m["type"] == "error" for m in emitted)
    assert "hearMs" not in metric_msgs[0]
    assert "provider" not in metric_msgs[0]


def test_pipeline_falls_back_when_hear_returns_empty_fields() -> None:
    providers = ProviderSet(
        vad=FakeVad(), asr=FakeAsr(), mt=FakeMt(), tts=FakeTts(), hear=_EmptyHear()
    )
    worker, emitted, metric_msgs = _worker(providers)
    worker.process(_utt())

    assert [m["type"] for m in emitted] == ["asr.final", "mt.final", "tts.chunk", "metrics"]
    assert emitted[0]["text"].startswith("utt-")
    assert "hearMs" not in metric_msgs[0]


def test_pipeline_without_hear_keeps_existing_path() -> None:
    providers = ProviderSet(vad=FakeVad(), asr=FakeAsr(), mt=FakeMt(), tts=FakeTts())
    worker, emitted, metric_msgs = _worker(providers)
    worker.process(_utt())

    assert [m["type"] for m in emitted] == ["asr.final", "mt.final", "tts.chunk", "metrics"]
    assert metric_msgs[0]["provider"] if "provider" in metric_msgs[0] else True
    assert "hearMs" not in metric_msgs[0]
