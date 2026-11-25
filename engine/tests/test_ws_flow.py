"""Test tích hợp: client WS -> engine -> asr/mt/tts/metrics (provider giả)."""

import array

from fastapi.testclient import TestClient

from livevoice_engine.app import create_app
from livevoice_engine.config import Settings
from livevoice_engine.protocol import encode_pcm

FRAME_SAMPLES = 320


def speech_frame(level: int = 1000) -> str:
    return encode_pcm(array.array("h", [level] * FRAME_SAMPLES).tobytes())


def silence_frame() -> str:
    return encode_pcm(array.array("h", [0] * FRAME_SAMPLES).tobytes())


def make_client(tmp_path) -> TestClient:
    cfg = Settings()
    cfg.allow_heavy = False
    cfg.vad_provider = "fake"
    cfg.asr_provider = "fake"
    cfg.mt_provider = "fake"
    cfg.tts_provider = "tone"
    cfg.db_path = str(tmp_path / "metrics.db")
    return TestClient(create_app(cfg))


def test_health_reports_providers(tmp_path):
    with make_client(tmp_path) as client:
        body = client.get("/health").json()
        assert body["status"] == "ok"
        assert body["providers"]["asr"] == "fake-asr"
        assert body["providers"]["tts"] == "tone-tts"
        assert body["budgetMs"] == 900


def test_full_round_trip(tmp_path):
    with make_client(tmp_path) as client:
        with client.websocket_connect("/ws/session") as ws:
            ws.send_json(
                {
                    "type": "session.start",
                    "sessionId": "sess-1",
                    "sourceLang": "en",
                    "targetLang": "vi",
                    "direction": "in",
                    "mode": "loopback",
                }
            )
            ready = ws.receive_json()
            assert ready["type"] == "session.ready"
            assert ready["sessionId"] == "sess-1"
            assert ready["capabilities"] == ["partial", "barge_in"]

            seq = 0
            for _ in range(10):  # 200 ms nói
                ws.send_json(
                    {
                        "type": "audio.frame",
                        "sessionId": "sess-1",
                        "lane": "in",
                        "seq": seq,
                        "tMs": seq * 20,
                        "pcm": speech_frame(),
                    }
                )
                seq += 1
            for _ in range(14):  # 280 ms im lặng -> đóng cụm
                ws.send_json(
                    {
                        "type": "audio.frame",
                        "sessionId": "sess-1",
                        "lane": "in",
                        "seq": seq,
                        "tMs": seq * 20,
                        "pcm": silence_frame(),
                    }
                )
                seq += 1

            seen = []
            for _ in range(12):
                msg = ws.receive_json()
                seen.append(msg["type"])
                if msg["type"] == "metrics":
                    break

            assert "asr.final" in seen
            assert "mt.final" in seen
            assert "tts.chunk" in seen
            assert "metrics" in seen
            assert seen.index("asr.final") < seen.index("mt.final") < seen.index("tts.chunk")


def test_metrics_persisted(tmp_path):
    with make_client(tmp_path) as client:
        with client.websocket_connect("/ws/session") as ws:
            ws.send_json(
                {
                    "type": "session.start",
                    "sessionId": "sess-2",
                    "sourceLang": "en",
                    "targetLang": "vi",
                    "direction": "in",
                }
            )
            ws.receive_json()
            seq = 0
            for _ in range(10):
                ws.send_json(
                    {"type": "audio.frame", "sessionId": "sess-2", "lane": "in", "seq": seq, "pcm": speech_frame()}
                )
                seq += 1
            for _ in range(14):
                ws.send_json(
                    {"type": "audio.frame", "sessionId": "sess-2", "lane": "in", "seq": seq, "pcm": silence_frame()}
                )
                seq += 1
            for _ in range(12):
                if ws.receive_json()["type"] == "metrics":
                    break
            ws.send_json({"type": "session.stop", "sessionId": "sess-2"})

        summary = client.get("/metrics").json()
        assert summary["sessions"] >= 1
        assert summary["utterances"] >= 1
        assert summary["meanE2eMs"] > 0


def test_ping_pong(tmp_path):
    with make_client(tmp_path) as client:
        with client.websocket_connect("/ws/session") as ws:
            ws.send_json({"type": "ping", "t": 42})
            assert ws.receive_json() == {"type": "pong", "t": 42}


def test_audio_before_start_is_error(tmp_path):
    with make_client(tmp_path) as client:
        with client.websocket_connect("/ws/session") as ws:
            ws.send_json(
                {"type": "audio.frame", "sessionId": "x", "lane": "in", "seq": 0, "pcm": silence_frame()}
            )
            msg = ws.receive_json()
            assert msg["type"] == "error"
            assert msg["code"] == "BAD_MESSAGE"