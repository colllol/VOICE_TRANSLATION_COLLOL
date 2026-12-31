"""Test asyncio thật: `LiveVoiceClient` nói chuyện với engine qua uvicorn.Server.

Khởi động app bằng `uvicorn.Server` ở cổng ngẫu nhiên (in-process), dùng provider
fake (`LV_ALLOW_HEAVY=0`, vad/asr/mt=fake, tts=tone) để vòng lặp chạy tất định.
Mọi thao tác mạng đều bọc `asyncio.wait_for` để test không treo.
"""

from __future__ import annotations

import array
import asyncio
import base64
import contextlib
import socket
import tempfile
from pathlib import Path

import pytest

from livevoice_engine.client import LiveVoiceClient, LiveVoiceError

FRAME_SAMPLES = 320
FRAME_BYTES = 640


# --------------------------------------------------------------------------
# Hạ tầng: dựng engine trong process
# --------------------------------------------------------------------------
def _free_port() -> int:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def _fake_settings(db_path: str):
    from livevoice_engine.config import Settings

    cfg = Settings()
    cfg.allow_heavy = False
    cfg.vad_provider = "fake"
    cfg.asr_provider = "fake"
    cfg.mt_provider = "fake"
    cfg.tts_provider = "tone"
    cfg.db_path = db_path
    cfg.host = "127.0.0.1"
    return cfg


@contextlib.asynccontextmanager
async def engine_server():
    """Chạy engine ở cổng ngẫu nhiên, yield (host, port)."""
    import uvicorn

    from livevoice_engine.app import create_app

    port = _free_port()
    cfg = _fake_settings(str(Path(tempfile.mkdtemp()) / "metrics.db"))
    cfg.port = port
    app = create_app(cfg)
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    server = uvicorn.Server(config)
    task = asyncio.create_task(server.serve(), name="uvicorn-test")
    try:
        for _ in range(300):  # ~15s trần khởi động
            if server.started:
                break
            if task.done():
                task.result()  # ném lỗi nếu server chết sớm
            await asyncio.sleep(0.05)
        else:
            raise RuntimeError("engine không khởi động kịp")
        yield "127.0.0.1", port
    finally:
        server.should_exit = True
        with contextlib.suppress(Exception):
            await asyncio.wait_for(task, timeout=10)


def speech_frame(level: int = 1000) -> bytes:
    return array.array("h", [level] * FRAME_SAMPLES).tobytes()


def silence_frame() -> bytes:
    return bytes(FRAME_BYTES)


async def _send_utterance(client: LiveVoiceClient, lane: str = "in") -> None:
    """10 frame nói (200 ms) + 25 frame im lặng (500 ms) để đóng một cụm."""
    for _ in range(10):
        await client.send_frame(lane, speech_frame())
    for _ in range(25):
        await client.send_frame(lane, silence_frame())


# --------------------------------------------------------------------------
# Test
# --------------------------------------------------------------------------
@pytest.mark.asyncio
async def test_connect_and_ready():
    async with engine_server() as (host, port):
        collected: dict[str, list] = {"asr": [], "mt": [], "tts": [], "metrics": [], "errors": []}
        ready_msg: dict = {}
        metrics_event = asyncio.Event()

        async with LiveVoiceClient(host=host, port=port) as client:
            client.on_ready = lambda m: ready_msg.update(m)
            client.on_asr_final = lambda m: collected["asr"].append(m)
            client.on_mt_final = lambda m: collected["mt"].append(m)
            client.on_tts_chunk = lambda pcm, sr, voice: collected["tts"].append((pcm, sr, voice))
            client.on_metrics = lambda m: (collected["metrics"].append(m), metrics_event.set())
            client.on_error = lambda m: collected["errors"].append(m)

            session_id = await client.start_session("en", "vi", "in")
            assert session_id == client.session_id

            ready = await asyncio.wait_for(client.wait_ready(timeout=10), timeout=10)
            assert ready is not None
            assert ready["type"] == "session.ready"
            assert ready["sessionId"] == session_id
            assert ready["engine"]["asr"] == "fake-asr"
            assert ready["engine"]["nmt"] == "fake-mt"
            assert ready["engine"]["tts"] == "tone-tts"

            await asyncio.wait_for(_send_utterance(client), timeout=10)
            await asyncio.wait_for(metrics_event.wait(), timeout=10)

            assert collected["asr"], "phải nhận asr.final"
            assert collected["mt"], "phải nhận mt.final"
            assert collected["tts"], "phải nhận tts.chunk"
            assert collected["metrics"], "phải nhận metrics"

            pcm, sr, voice = collected["tts"][0]
            assert len(pcm) > 0
            assert sr == 24000
            assert voice == "tone-fallback"

            m = collected["metrics"][0]
            assert m["e2eMs"] >= 0
            assert m["lane"] == "in"
            assert m["utteranceId"] == collected["asr"][0]["utteranceId"]

            await asyncio.wait_for(client.stop(), timeout=10)


@pytest.mark.asyncio
async def test_tts_chunks_carry_playable_pcm():
    async with engine_server() as (host, port):
        tts_chunks: list[tuple[bytes, int, str]] = []
        metrics_event = asyncio.Event()

        async with LiveVoiceClient(host=host, port=port) as client:
            client.on_tts_chunk = lambda pcm, sr, voice: tts_chunks.append((pcm, sr, voice))
            client.on_metrics = lambda m: metrics_event.set()
            await client.start_session("en", "vi", "in")
            await asyncio.wait_for(client.wait_ready(timeout=10), timeout=10)
            await asyncio.wait_for(_send_utterance(client), timeout=10)
            await asyncio.wait_for(metrics_event.wait(), timeout=10)
            await client.stop()

        assert tts_chunks
        pcm, sr, _voice = tts_chunks[0]
        # pcm s16le -> số sample chẵn, phát được ở sampleRate nhận được
        assert len(pcm) % 2 == 0
        assert len(pcm) // 2 > 0
        assert sr in (16000, 24000, 48000)


@pytest.mark.asyncio
async def test_ping_pong():
    async with engine_server() as (host, port):
        pong: dict = {}
        async with LiveVoiceClient(host=host, port=port) as client:
            client.on_pong = lambda m: pong.update(m)
            sent_t = await client.ping(1234)
            assert sent_t == 1234
            for _ in range(100):
                if pong:
                    break
                await asyncio.sleep(0.02)
            assert pong.get("type") == "pong"
            assert pong.get("t") == 1234
            await client.stop()


@pytest.mark.asyncio
async def test_unknown_message_type_is_ignored():
    """Hợp đồng mục 5: type lạ không được làm client crash."""
    async with engine_server() as (host, port):
        seen: list[dict] = []
        async with LiveVoiceClient(host=host, port=port) as client:
            client.on_unknown = lambda m: seen.append(m)
            # bơm một message lạ trực tiếp vào bộ xử lý để không phụ thuộc server
            await client._dispatch('{"type": "weird.thing", "x": 1}')
            assert seen and seen[0]["type"] == "weird.thing"
            await client.stop()


# --------------------------------------------------------------------------
# Ngắt kết nối bất thường -> on_disconnect (GUI cần biết để dừng phiên)
# --------------------------------------------------------------------------
@pytest.mark.asyncio
async def test_on_disconnect_fires_once_when_engine_closes():
    async with engine_server() as (host, port):
        reasons: list[str] = []
        async with LiveVoiceClient(host=host, port=port) as client:
            client.on_disconnect = lambda why: reasons.append(why)
            await client.start_session("en", "vi", "in")
            await asyncio.wait_for(client.wait_ready(timeout=10), timeout=10)
            # Đóng socket từ phía client nhưng giả lập engine cắt kết nối:
            # _closing=False nên vòng nhận phải báo on_disconnect.
            ws = client._ws
            assert ws is not None
            await ws.close()
            for _ in range(100):
                if reasons:
                    break
                await asyncio.sleep(0.02)
        assert len(reasons) == 1, f"on_disconnect phải báo đúng 1 lần, nhận {reasons!r}"


@pytest.mark.asyncio
async def test_on_disconnect_silent_on_graceful_close():
    async with engine_server() as (host, port):
        reasons: list[str] = []
        client = LiveVoiceClient(host=host, port=port)
        client.on_disconnect = lambda why: reasons.append(why)
        await client.connect()
        await client.start_session("en", "vi", "in")
        await asyncio.wait_for(client.wait_ready(timeout=10), timeout=10)
        await client.stop()  # close() chủ động: _closing=True, không báo
        await asyncio.sleep(0.2)
        assert reasons == [], f"close() chủ động không được báo on_disconnect: {reasons!r}"


# --------------------------------------------------------------------------
# Test đóng gói frame (không cần mạng)
# --------------------------------------------------------------------------
@pytest.mark.asyncio
async def test_frame_sequencing_and_packing():
    client = LiveVoiceClient(host="127.0.0.1", port=1)
    client._ws = object()  # giả lập đã kết nối
    client._session_id = "sess-x"
    sent: list[dict] = []

    async def fake_send(payload: dict) -> None:
        sent.append(payload)

    client._send = fake_send  # type: ignore[method-assign]

    pcm = bytes(range(256)) * 2 + bytes(128)  # 640 byte
    await client.send_frame("in", pcm, vad=True)
    await client.send_frame("out", silence_frame())
    await client.send_frame("in", speech_frame())

    assert [m["type"] for m in sent] == ["audio.frame"] * 3
    assert [m["seq"] for m in sent] == [0, 1, 2]
    assert [m["tMs"] for m in sent] == [0, 20, 40]
    assert sent[0]["vad"] is True
    assert sent[1]["vad"] is False
    assert sent[0]["lane"] == "in" and sent[1]["lane"] == "out"
    assert base64.b64decode(sent[0]["pcm"]) == pcm
    assert client.frames_sent == 3


@pytest.mark.asyncio
async def test_send_frame_requires_session():
    client = LiveVoiceClient(host="127.0.0.1", port=1)
    with pytest.raises(LiveVoiceError):
        await client.send_frame("in", silence_frame())

    client._ws = object()
    with pytest.raises(LiveVoiceError):  # chưa start_session
        await client.send_frame("in", silence_frame())

    client._session_id = "s"
    with pytest.raises(LiveVoiceError):  # lane sai
        await client.send_frame("bogus", silence_frame())