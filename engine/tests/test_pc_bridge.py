"""Chỉ PCM tổng hợp, sounddevice giả và WebSocket loopback; không dùng mic/loa."""

import asyncio
import json
import sys
from types import SimpleNamespace

import pytest
from livevoice_engine import pc_bridge as bridge
from livevoice_engine import protocol

ROUTE = ["--mic-in", "0", "--cable-a-out", "1", "--cable-b-in", "2", "--headphones-out", "3"]


@pytest.fixture
def audio(monkeypatch):
    def device(name, inputs, outputs):
        return {"name": name, "hostapi": 0, "max_input_channels": inputs, "max_output_channels": outputs}

    devices = [device("Microphone (USB)", 1, 0), device("CABLE-A Input (VB-Audio Cable A)", 0, 2),
               device("CABLE-B Output (VB-Audio Cable B)", 2, 0), device("Headphones (USB)", 0, 2)]
    checks = []
    sd = SimpleNamespace(query_devices=lambda: devices, query_hostapis=lambda: [{"name": "MME"}],
                         check_input_settings=lambda **kw: checks.append(("input", kw)),
                         check_output_settings=lambda **kw: checks.append(("output", kw)))
    monkeypatch.setitem(sys.modules, "sounddevice", sd)
    return sd, devices, checks


def test_list_and_default_dry_run_never_stream(audio, capsys, monkeypatch):
    _, _, checks = audio
    monkeypatch.setattr(bridge, "run", lambda *a: pytest.fail("không được kết nối"))
    assert bridge.main(["--list-devices"]) == 0
    listing = capsys.readouterr().out
    assert "CABLE-A Input" in listing and "MME" in listing and not checks
    for mode in ([], ["--dry-run"], ["--validate"]):
        checks.clear()
        assert bridge.main(ROUTE + mode) == 0
        assert {(kind, cfg["device"]) for kind, cfg in checks} == {
            ("input", 0), ("input", 2), ("output", 1), ("output", 3)
        }
        assert all(cfg == {"device": cfg["device"], "channels": 1, "dtype": "int16", "samplerate": 16000}
                   for _, cfg in checks)


@pytest.mark.parametrize("args", [ROUTE[:-2], ROUTE[:-1] + ["-1"], ROUTE[:-1] + ["0"],
                                 ROUTE[:-1] + ["99"], ROUTE + ["--ru"], ROUTE + ["--dry-run", "--run"],
                                 ROUTE + ["--port", "0"], ROUTE + ["--remote-lang", "vi"],
                                 ROUTE + ["--local-lang", "zh"], ROUTE + ["--host", "example.invalid"]])
def test_invalid_cli_fails_before_io(audio, args):
    with pytest.raises(SystemExit) as exc:
        bridge.main(args)
    assert exc.value.code == 2 and not audio[2]


@pytest.mark.parametrize("index,change", [
    (0, {"name": "Stereo Mix"}), (0, {"name": "Microphone (CABLE-A Output)"}),
    (1, {"name": "Speakers"}), (1, {"name": "CABLE-B Input"}),
    (2, {"name": "CABLE-A Output"}), (2, {"name": "CABLE-B Input"}),
    (2, {"max_input_channels": 0}), (3, {"name": "Primary Sound Driver"}),
    (3, {"name": "Speakers"}), (3, {"max_output_channels": 0}),
    (3, {"name": "Speakers/Headphones (Realtek)"}), (0, {"name": "Microphone (Stereo Mix)"}),
])
def test_rejects_unsafe_wiring_before_format_check(audio, index, change, monkeypatch):
    monkeypatch.setattr(bridge, "run", lambda *a: pytest.fail("không được kết nối"))
    audio[1][index].update(change)
    with pytest.raises(SystemExit) as exc:
        bridge.main(ROUTE + ["--run"])
    assert exc.value.code == 2 and not audio[2]


# Tên giả lập trên dây; không khởi tạo provider, model, store hoặc app thật.
LOCAL = {"vad": "energy-vad", "asr": "faster-whisper:small", "nmt": "opus-mt", "tts": "piper-local"}
MIC = b"\x11\x00" * 320
REMOTE = b"\x22\x00" * 320


class FakeStream:
    def __init__(self, *, device, callback, **settings):
        assert settings == {"channels": 1, "samplerate": 16000, "dtype": "int16", "blocksize": 320}
        self.device, self.callback = device, callback
        self.active = self.closed = self.aborted = False

    def start(self):
        self.active = True
        if self.device in (0, 2):
            for _ in range(2):
                self.callback(MIC if self.device == 0 else REMOTE, 320, None, None)

    def render(self):
        out = bytearray(b"\xff" * 640)
        self.callback(out, 320, None, None)
        return bytes(out)

    def abort(self):
        self.aborted, self.active = True, False

    def close(self):
        self.closed = True


@pytest.fixture
def streams(audio):
    sd = audio[0]
    opened = {}

    def open_fake(**kw):
        stream = FakeStream(**kw)
        opened[stream.device] = stream
        return stream

    sd.RawInputStream = sd.RawOutputStream = open_fake
    return opened


def chunk(sid, lane, seq, rate, pcm, last=False):
    return protocol.tts_chunk(sid, lane, "u", seq, rate, protocol.encode_pcm(pcm), last, "test")


async def test_loopback_both_lanes_and_cancel(audio, streams, capsys):
    from websockets import serve

    # Trao đổi qua WS thật trên cổng tạm loopback; điều khiển bên server từ test.
    peer = asyncio.get_running_loop().create_future()

    async def engine(ws):
        peer.set_result(ws)
        await ws.wait_closed()

    async with serve(engine, "127.0.0.1", 0) as server:
        args = SimpleNamespace(mic_in=0, cable_a_out=1, cable_b_in=2, headphones_out=3,
                               local_lang="vi", remote_lang="en", port=next(iter(server.sockets)).getsockname()[1])
        task = asyncio.create_task(bridge.run(audio[0], args))
        try:
            done, _ = await asyncio.wait([peer, task], timeout=3, return_when=asyncio.FIRST_COMPLETED)
            if task in done:
                await task
            assert peer in done
            ws = peer.result()
            assert getattr(ws, "request", ws).path == "/ws/session"

            async def receive():
                return protocol.parse_inbound(json.loads(await asyncio.wait_for(ws.recv(), 3)))

            start = await receive()
            assert (start.type, start.direction, start.sourceLang, start.targetLang, start.sampleRate) == (
                "session.start", "both", "en", "vi", 16000)
            assert not streams
            sid = start.sessionId
            await ws.send(json.dumps(protocol.session_ready(sid, LOCAL, 900, ["tts.stream"])))
            frames = [await receive() for _ in range(4)]
            for lane, pcm in (("in", REMOTE), ("out", MIC)):
                actual = [f for f in frames if f.lane == lane]
                assert [(f.seq, f.tMs) for f in actual] == [(0, 0), (1, 20)]
                assert all(f.sessionId == sid and f.pcm_bytes() == pcm for f in actual)
            assert streams[1].render() == streams[3].render() == bytes(640)

            voice = b"\x00\x10" * 480
            reply = b"\x00\x08" * 320
            for msg in [protocol.asr_final(sid, "in", "u", "private-test", "en", 1.0, 0, 40, 1),
                        chunk(sid, "in", 0, 24000, voice), chunk(sid, "out", 0, 16000, reply[:42]),
                        chunk(sid, "in", 1, 24000, voice), chunk(sid, "in", 2, 24000, b"", True),
                        chunk(sid, "out", 1, 16000, reply[42:], True)]:
                await ws.send(json.dumps(msg))

            async def next_audio(device):
                while True:
                    data = streams[device].render()
                    if any(data):
                        return data
                    await asyncio.sleep(0.005)

            assert await asyncio.wait_for(next_audio(1), 3) == reply
            heard = b"".join([await asyncio.wait_for(next_audio(3), 3) for _ in range(2)])
            assert all(abs(s - 4096) <= 2 for s in memoryview(heard).cast("h"))
            assert streams[1].render() == streams[3].render() == bytes(640)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(task, 3)
            stop = await receive()
            assert (stop.type, stop.sessionId) == ("session.stop", sid)
            assert all(s.closed and s.aborted for s in streams.values())
            assert "private-test" not in "".join(capsys.readouterr())
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)


@pytest.mark.parametrize("change", [
    {"tts": "edge-tts"}, {"tts": "google-tts"}, {"tts": "tone-tts"}, {"hear": "audio-llm"},
    {"nmt": "unknown"}, {"asr": "faster-whisper:small|cloud:other"}, {"asr": None},
])
async def test_refuse_nonlocal_session_before_opening_devices(audio, streams, change):
    sent = []

    async def send(payload):
        sent.append(json.loads(payload))

    async def recv():
        if len(sent) != 1 or streams:
            pytest.fail("đã mở phiên âm thanh không an toàn")
        return json.dumps(protocol.session_ready(sent[0]["sessionId"], LOCAL | change, 900, ["tts.stream"]))

    args = SimpleNamespace(local_lang="vi", remote_lang="en", mic_in=0, cable_a_out=1, cable_b_in=2, headphones_out=3)
    with pytest.raises(bridge.BridgeError):
        await bridge.session(audio[0], args, SimpleNamespace(send=send, recv=recv))
    assert not streams and [m["type"] for m in sent] == ["session.start", "session.stop"]


def test_accept_local_engine_with_vi_router():
    providers = LOCAL | {"vad": "silero-vad", "asr": "faster-whisper:base|vi:diepho/PhoWhisper-base-ct2",
                         "nmt": "opus-mt|vi<->en:VietAI/envit5-translation"}
    bridge.check_ready(protocol.session_ready("session", providers, 900, ["tts.stream"]), "session")
    bridge.check_ready(protocol.session_ready("session", LOCAL | {"nmt": "opus-ct2-int8"}, 900, ["tts.stream"]), "session")


def test_accept_local_engine_with_en_router():
    providers = LOCAL | {"vad": "silero-vad", "asr": "faster-whisper:base|en:Systran/faster-whisper-tiny.en",
                         "nmt": "opus-ct2-int8"}
    bridge.check_ready(protocol.session_ready("session", providers, 900, ["tts.stream"]), "session")


def test_streaming_before_last_and_padding_only_at_end():
    lane = bridge.LaneAudio()
    lane.accept(chunk("s", "in", 0, 16000, MIC + REMOTE[:2]))
    assert lane.playback.get_nowait() == MIC and lane.playback.empty()
    lane.accept(chunk("s", "in", 1, 16000, b"", True))
    assert lane.playback.get_nowait() == REMOTE[:2] + bytes(638)
    lane.accept(chunk("s", "in", 0, 16000, REMOTE, True) | {"utteranceId": "u2"})
    assert lane.playback.get_nowait() == REMOTE and lane.playback.empty()


@pytest.mark.parametrize("change", [{"seq": 0}, {"seq": 2}, {"utteranceId": "other"},
                                    {"sampleRate": 8000}, {"pcm": "AQ=="}, {"pcm": ""}])
def test_invalid_continuation_never_plays(change):
    lane = bridge.LaneAudio()
    lane.accept(chunk("s", "out", 0, 16000, MIC[:2]))
    with pytest.raises(bridge.BridgeError):
        lane.accept(chunk("s", "out", 1, 16000, MIC[2:]) | change)
    assert lane.playback.empty()


def test_queue_limits_fail_closed():
    lane = bridge.LaneAudio()
    for _ in range(26):
        lane.capture(MIC, 320, None, None)
    assert lane.failed and lane.captured.qsize() == 25
    lane = bridge.LaneAudio()
    with pytest.raises(bridge.BridgeError):
        lane.accept(chunk("s", "out", 0, 16000, MIC * 751, True))
    out = bytearray(MIC)
    lane.render(out, 320, None, None)
    assert out == bytes(640)


@pytest.mark.parametrize("fault", ["wrong-lane", "wrong-session", "engine-error", "disconnect"])
async def test_failure_closes_both_paths(audio, streams, fault):
    async def recv():
        if fault == "disconnect":
            raise ConnectionError
        if fault == "engine-error":
            return json.dumps({"type": "error", "message": "private-test"})
        return json.dumps(chunk("wrong" if fault == "wrong-session" else "s",
                                "bad" if fault == "wrong-lane" else "in", 0, 16000, MIC, True))

    async def send(_):
        pass

    args = SimpleNamespace(mic_in=0, cable_a_out=1, cable_b_in=2, headphones_out=3)
    with pytest.raises((bridge.BridgeError, ConnectionError)) as exc:
        await asyncio.wait_for(bridge.stream_audio(audio[0], args, SimpleNamespace(send=send, recv=recv), "s"), 2)
    assert "private-test" not in str(exc.value)
    assert len(streams) == 4 and all(s.closed and s.aborted for s in streams.values())


def _custom_devices(monkeypatch):
    def device(name, inputs, outputs):
        return {"name": name, "hostapi": 0, "max_input_channels": inputs, "max_output_channels": outputs}

    devices = [device("Microphone (USB)", 1, 0), device("CABLE-A Input (VB-Audio Cable A)", 0, 2),
               device("CABLE-B Output (VB-Audio Cable B)", 2, 0), device("Headphones (USB)", 0, 2),
               device("VB-Cable A Input (Virtual)", 0, 2), device("VB-Cable B Output (Virtual)", 2, 0)]
    checks = []
    sd = SimpleNamespace(query_devices=lambda: devices, query_hostapis=lambda: [{"name": "MME"}],
                         check_input_settings=lambda **kw: checks.append(("input", kw)),
                         check_output_settings=lambda **kw: checks.append(("output", kw)))
    monkeypatch.setitem(sys.modules, "sounddevice", sd)
    return sd, devices, checks


CUSTOM = ["--topology", "custom", "--mic-in", "0", "--cable-a-out", "4",
          "--cable-b-in", "5", "--headphones-out", "3"]


def test_custom_topology_accepts_two_distinct_virtual_buses(monkeypatch):
    sd, _, checks = _custom_devices(monkeypatch)
    args = SimpleNamespace(mic_in=0, cable_a_out=4, cable_b_in=5, headphones_out=3,
                           local_lang="vi", remote_lang="en", port=8767, topology="custom")
    bridge.validate(sd, sd.query_devices(), args)
    assert {(kind, cfg["device"]) for kind, cfg in checks} == {
        ("input", 0), ("input", 5), ("output", 4), ("output", 3)}


def _dev(name, inputs, outputs):
    return {"name": name, "hostapi": 0, "max_input_channels": inputs, "max_output_channels": outputs}


@pytest.mark.parametrize("names,ok", [
    (("Microphone (USB)", "Headphones (USB)", "VB-Cable A Input (Virtual)", "VB-Cable B Output (Virtual)"), True),
    (("Microphone (USB)", "Headphones (USB)", "VB-Cable A Input (Virtual)", "VB-Cable A Output (Virtual)"), False),
    (("VB-Cable A Input (Virtual)", "Headphones (USB)", "VB-Cable A Input (Virtual)", "VB-Cable B Output (Virtual)"), False),
    (("Microphone (USB)", "VB-Cable B Output (Virtual)", "VB-Cable A Input (Virtual)", "VB-Cable B Output (Virtual)"), False),
    (("Microphone (USB)", "Headphones (USB)", "Speakers (Realtek)", "VB-Cable B Output (Virtual)"), False),
    (("Microphone (USB)", "Headphones (USB)", "VB-Cable A Input (Virtual)", "Stereo Mix"), False),
    (("Microphone (USB)", "Headphones (USB)", "Voicemeeter VAIO Input", "Voicemeeter AUX Output"), True),
], ids=["two-buses", "same-bus-both-sides", "mic-is-bus", "ears-is-bus",
        "a-not-virtual", "b-is-stereo-mix", "voicemeeter-two-buses"])
def test_custom_topology_bus_rules(monkeypatch, names, ok):
    devices = [_dev(names[0], 1, 0), _dev(names[1], 0, 2),
               _dev(names[2], 2, 2), _dev(names[3], 2, 2)]
    sd = SimpleNamespace(query_devices=lambda: devices, query_hostapis=lambda: [{"name": "MME"}],
                         check_input_settings=lambda **kw: None,
                         check_output_settings=lambda **kw: None)
    monkeypatch.setitem(sys.modules, "sounddevice", sd)
    args = SimpleNamespace(mic_in=0, cable_a_out=2, cable_b_in=3, headphones_out=1,
                           local_lang="vi", remote_lang="en", port=8767, topology="custom")
    if ok:
        bridge.validate(sd, devices, args)
    else:
        with pytest.raises(bridge.BridgeError):
            bridge.validate(sd, devices, args)


def test_custom_topology_cli_dry_run(monkeypatch, capsys):
    sd, _, checks = _custom_devices(monkeypatch)
    monkeypatch.setattr(bridge, "run", lambda *a: pytest.fail("không được kết nối"))
    assert bridge.main(CUSTOM + ["--dry-run"]) == 0
    assert len(checks) == 4 and "Dry-run OK" in capsys.readouterr().out


def test_default_topology_still_rejects_custom_buses(monkeypatch):
    sd, _, _ = _custom_devices(monkeypatch)
    args = SimpleNamespace(mic_in=0, cable_a_out=4, cable_b_in=5, headphones_out=3,
                           local_lang="vi", remote_lang="en", port=8767)
    with pytest.raises(bridge.BridgeError):
        bridge.validate(sd, sd.query_devices(), args)


def test_default_topology_accepts_livevoice_virtual_cables(monkeypatch):
    devices = [_dev("Microphone (USB)", 1, 0), _dev("LiveVoice A Input", 0, 2),
               _dev("LiveVoice B", 2, 0), _dev("Headphones (USB)", 0, 2)]
    sd = SimpleNamespace(query_devices=lambda: devices, query_hostapis=lambda: [{"name": "MME"}],
                         check_input_settings=lambda **kw: None,
                         check_output_settings=lambda **kw: None)
    monkeypatch.setitem(sys.modules, "sounddevice", sd)
    args = SimpleNamespace(mic_in=0, cable_a_out=1, cable_b_in=2, headphones_out=3,
                           local_lang="vi", remote_lang="en", port=8767, topology="cable-ab")
    bridge.validate(sd, devices, args)


def test_custom_topology_accepts_livevoice_virtual_cables(monkeypatch):
    devices = [_dev("Microphone (USB)", 1, 0), _dev("LiveVoice A Input", 0, 2),
               _dev("LiveVoice B", 2, 0), _dev("Headphones (USB)", 0, 2)]
    sd = SimpleNamespace(query_devices=lambda: devices, query_hostapis=lambda: [{"name": "MME"}],
                         check_input_settings=lambda **kw: None,
                         check_output_settings=lambda **kw: None)
    monkeypatch.setitem(sys.modules, "sounddevice", sd)
    args = SimpleNamespace(mic_in=0, cable_a_out=1, cable_b_in=2, headphones_out=3,
                           local_lang="vi", remote_lang="en", port=8767, topology="custom")
    bridge.validate(sd, devices, args)
