"""Cầu PC hai chiều cho LiveVoice V3. Không mở luồng nếu thiếu --run; xem docs/PC-BRIDGE.md."""

from __future__ import annotations

import argparse
import asyncio
import base64
import json
import queue
import re
import socket
import sys
from contextlib import ExitStack, suppress
from uuid import uuid4

from .protocol import (
    BYTES_PER_FRAME,
    FRAME_MS,
    SAMPLE_RATE,
    SAMPLES_PER_FRAME,
    AudioFrame,
    SessionStart,
    SessionStop,
    encode_pcm,
)

FORMAT = {"channels": 1, "dtype": "int16", "samplerate": SAMPLE_RATE}
PIPER_LANGS = ("vi", "en")
SILENCE = bytes(BYTES_PER_FRAME)
# Chế độ --topology custom: hai bus ảo độc lập (VB-Cable A/B, Voicemeeter VAIO/AUX,
# BlackHole…) cho ứng dụng khác ngoài Telegram. Bất kỳ tên bus nào cũng được miễn là
# thiết bị ảo và hai bus khác nhau theo tên đã chuẩn hoá — không dựa vào ID hay API.
VIRTUAL_BUS = re.compile(r"\b(vb-?cable|vb-?audio|livevoice|virtual cable|voicemeeter|blackhole|virtual\s+(in|out|bus|mic|speaker|cable))\b")
BANNED_MIC_EARS = (r"cable|virtual|loopback|stereo mix|mapper|primary|monitor|"
                   r"voicemeeter|speaker|\bloa\b")


class BridgeError(RuntimeError):
    """Chỉ dùng thông báo cố định, không kèm nội dung phiên."""


def _matches_any(name: str, patterns) -> bool:
    return any(re.search(p, name) for p in patterns)


def validate(sd, devices, args):
    ids = (args.mic_in, args.cable_a_out, args.cable_b_in, args.headphones_out)
    if any(i is None or not 0 <= i < len(devices) for i in ids) or len(set(ids)) != 4:
        raise BridgeError("Cần 4 ID khác nhau từ --list-devices; không dùng thiết bị mặc định.")
    if args.local_lang == args.remote_lang or not 1 <= args.port <= 65535:
        raise BridgeError("Cần hai ngôn ngữ khác nhau và cổng 1..65535.")
    topology = getattr(args, "topology", "cable-ab")
    if topology not in ("cable-ab", "custom"):
        raise BridgeError("Topology chỉ hỗ trợ cable-ab hoặc custom.")

    mic, cable_a, cable_b, ears = (devices[i]["name"].casefold() for i in ids)
    if topology == "cable-ab":
        # Không suy đoán theo ID: Windows liệt kê cùng một cáp dưới nhiều host API.
        cable_ab_match = (re.match(r"^cable[- ]a input\b", cable_a) and re.match(r"^cable[- ]b output\b", cable_b))
        livevoice_match = (re.match(r"^livevoice a input\b", cable_a) and re.match(r"^livevoice b\b", cable_b))
        if not (cable_ab_match or livevoice_match):
            raise BridgeError("Phải phát vào CABLE-A Input (VB-CABLE A+B) hoặc LiveVoice A Input (LiveVoice Virtual Cables) và thu từ CABLE-B Output hoặc LiveVoice B.")
        if (not re.search(r"\b(mic|microphone|headset)\b", mic)
                or not re.search(r"\b(headphones?|headset|earphones?|tai nghe)\b", ears)
                or re.search(r"cable|virtual|loopback|stereo mix|mapper|primary|monitor|voicemeeter|speaker|\bloa\b",
                             mic + " " + ears)):
            raise BridgeError("Chỉ nhận mic và tai nghe riêng, không loa, mix, cáp hay loopback.")
    else:
        # Chế độ mở rộng cho ứng dụng khác: hai bus ảo riêng biệt, không đụng
        # mic/tai nghe thật và không dùng chung ID/API trùng tên.

        def bus_key(name: str) -> str:
            # Bỏ hậu tố host API/channels và token chung (input/output/virtual...) để
            # chỉ so tên bus: "CABLE-A Input (VB-Audio Cable A)" và "CABLE-B Output
            # (VB-Audio Cable B)" là hai bus khác nhau dù cùng họ driver.
            tokens = re.findall(r"[a-z0-9]+", name)
            stop = {"input", "output", "in", "out", "virtual", "vb", "cable", "audio", "device", "driver"}
            return "".join(t for t in tokens if t not in stop)

        a_virtual = bool(VIRTUAL_BUS.search(cable_a))
        b_virtual = bool(VIRTUAL_BUS.search(cable_b))
        if not (a_virtual and b_virtual and bus_key(cable_a) != bus_key(cable_b)):
            raise BridgeError("custom cần hai bus ảo khác nhau: một đầu phát ra app và một đầu thu từ app.")
        if not (re.search(r"\b(mic|microphone|headset)\b", mic)
                and re.search(r"\b(headphones?|headset|earphones?|tai nghe)\b", ears)):
            raise BridgeError("custom cần mic vật lý riêng và tai nghe riêng (không dùng bus ảo cho hai đầu này).")
        if re.search(BANNED_MIC_EARS, mic + " " + ears):
            raise BridgeError("Không nhận loa, mix, cáp, loopback hay đường trộn cho mic/tai nghe.")
        if bus_key(mic) == bus_key(ears) or bus_key(mic) == bus_key(cable_b) or bus_key(ears) == bus_key(cable_a):
            raise BridgeError("custom cần bốn luồng tên thiết bị khác nhau; không gộp chung bus.")
    for i, kind in zip(ids, ("input", "output", "input", "output")):
        if devices[i][f"max_{kind}_channels"] < 1:
            raise BridgeError(f"ID {i} không hỗ trợ {kind}.")
    for i in (args.mic_in, args.cable_b_in):
        sd.check_input_settings(device=i, **FORMAT)
    for i in (args.cable_a_out, args.headphones_out):
        sd.check_output_settings(device=i, **FORMAT)


class LaneAudio:
    """Hai hàng đợi độc lập. Callback PortAudio không làm I/O mạng hay resample."""

    def __init__(self):
        self.captured = queue.Queue(maxsize=500 // FRAME_MS)
        self.playback = queue.Queue(maxsize=15_000 // FRAME_MS)
        self.failed = False
        self.frame_seq = 0
        self.utterance = None
        self.chunk_seq = 0
        self.resampler = None
        self.tail = b""

    def capture(self, data, frames, timing, status):
        if self.failed or status or frames != SAMPLES_PER_FRAME or len(data) != BYTES_PER_FRAME:
            self.failed = True
            return
        try:
            self.captured.put_nowait(bytes(data))
        except queue.Full:
            self.failed = True

    def render(self, data, frames, timing, status):
        if status or frames != SAMPLES_PER_FRAME or len(data) != BYTES_PER_FRAME:
            self.failed = True
            data[:] = bytes(len(data))
            return
        try:
            data[:] = SILENCE if self.failed else self.playback.get_nowait()
        except queue.Empty:
            data[:] = SILENCE

    def _convert(self, pcm: bytes, rate: int, last: bool) -> bytes:
        if rate == SAMPLE_RATE:
            return pcm
        import av

        frames = []
        if pcm:
            if self.resampler is None:
                self.resampler = av.AudioResampler(format="s16", layout="mono", rate=SAMPLE_RATE)
            frame = av.AudioFrame(format="s16", layout="mono", samples=len(pcm) // 2)
            frame.sample_rate = rate
            frame.planes[0].update(pcm)
            frames = self.resampler.resample(frame)
        if last and self.resampler is not None:
            frames.extend(self.resampler.resample(None))
            self.resampler = None
        # FFmpeg có thể cấp phát plane lớn hơn số mẫu thật, nhất là lúc flush.
        return b"".join(memoryview(f.planes[0])[:2 * f.samples] for f in frames)

    def accept(self, msg):
        uid, rate, last = msg["utteranceId"], msg["sampleRate"], msg["isLast"]
        if (not isinstance(uid, str) or not uid or type(last) is not bool
                or type(rate) is not int or not 8000 <= rate <= 48000
                or type(msg["seq"]) is not int or msg["seq"] != self.chunk_seq
                or self.utterance not in (None, (uid, rate))):
            raise BridgeError("Gói TTS sai thứ tự, câu hoặc định dạng.")
        pcm = base64.b64decode(msg["pcm"], validate=True)
        if len(pcm) % 2 or not (pcm or last):
            raise BridgeError("PCM16 TTS không hợp lệ.")
        data = self.tail + self._convert(pcm, rate, last)
        if last:
            data += bytes(-len(data) % BYTES_PER_FRAME)
        end = len(data) - len(data) % BYTES_PER_FRAME
        try:
            for pos in range(0, end, BYTES_PER_FRAME):
                self.playback.put_nowait(data[pos:pos + BYTES_PER_FRAME])
        except queue.Full:
            self.failed = True
            raise BridgeError("Hàng đợi phát đầy; dừng thay vì phát trễ.") from None
        self.tail = data[end:]
        self.utterance = None if last else (uid, rate)
        self.chunk_seq = 0 if last else self.chunk_seq + 1


def check_ready(msg, sid):
    if msg.get("type") != "session.ready" or msg.get("sessionId") != sid:
        raise BridgeError("Engine chưa xác nhận đúng phiên.")
    # ProviderSet.describe(): có thêm `hear` nghĩa là có thể chuyển PCM sang audio LLM.
    engine = msg.get("engine")
    if (not isinstance(engine, dict) or set(engine) != {"vad", "asr", "nmt", "tts"}
            or not all(isinstance(v, str) for v in engine.values())):
        raise BridgeError("Thiếu thông tin provider cục bộ hoặc có provider bổ sung (hear).")
    model = r"(?:[A-Za-z]:)?[\w./\\ -]+"
    if not (engine["vad"] in ("silero-vad", "energy-vad")
            and (engine["asr"] == "moonshine" or re.fullmatch(
                rf"faster-whisper:{model}(?:\|vi:(?:{model}|tinyasr:vi))?(?:\|en:{model})?", engine["asr"]))
            and (engine["nmt"] in ("opus-mt", "opus-ct2-int8", "opus-mt|vi<->en:VietAI/envit5-translation")
                 or re.fullmatch(r"nllb:[\w.-]+", engine["nmt"]))
            and engine["tts"] == "piper-local"):
        raise BridgeError("Từ chối phiên: cần VAD/ASR/MT cục bộ, Piper và không có hear.")


async def send_audio(ws, sid, lanes, streams):
    while True:
        if any(a.failed for a in lanes.values()) or not all(s.active for s in streams):
            raise BridgeError("Mất luồng hoặc lỗi bộ đệm âm thanh.")
        for name, audio in lanes.items():
            try:
                pcm = audio.captured.get_nowait()
            except queue.Empty:
                continue
            seq = audio.frame_seq
            frame = AudioFrame(type="audio.frame", sessionId=sid, lane=name, seq=seq,
                               tMs=seq * FRAME_MS, vad=False, pcm=encode_pcm(pcm))
            await asyncio.wait_for(ws.send(frame.model_dump_json()), 0.5)
            audio.frame_seq += 1
        await asyncio.sleep(0.005)


async def receive_audio(ws, sid, lanes):
    while True:
        msg = json.loads(await ws.recv())
        if msg["type"] in ("error", "session.ready"):
            raise BridgeError("Engine báo lỗi; đã dừng cả hai chiều.")
        if msg["type"] == "tts.chunk":
            if msg.get("sessionId") != sid or msg.get("lane") not in lanes:
                raise BridgeError("Gói TTS sai phiên hoặc chiều.")
            lanes[msg["lane"]].accept(msg)


async def stream_audio(sd, args, ws, sid):
    lanes = {"in": LaneAudio(), "out": LaneAudio()}
    routes = [(sd.RawOutputStream, args.cable_a_out, lanes["out"].render),
              (sd.RawOutputStream, args.headphones_out, lanes["in"].render),
              (sd.RawInputStream, args.cable_b_in, lanes["in"].capture),
              (sd.RawInputStream, args.mic_in, lanes["out"].capture)]
    with ExitStack() as stack:
        streams = []
        for factory, device, callback in routes:
            stream = factory(device=device, callback=callback, blocksize=SAMPLES_PER_FRAME, **FORMAT)
            stack.callback(stream.close)
            streams.append(stream)
        for stream in streams:
            stack.callback(stream.abort)
            stream.start()
        tasks = [asyncio.create_task(send_audio(ws, sid, lanes, streams)),
                 asyncio.create_task(receive_audio(ws, sid, lanes))]
        try:
            await asyncio.gather(*tasks)
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)


async def session(sd, args, ws):
    sid = uuid4().hex
    start = SessionStart(type="session.start", sessionId=sid, direction="both", mode="loopback",
                         sourceLang=args.remote_lang, targetLang=args.local_lang, sampleRate=SAMPLE_RATE,
                         noiseSuppression=False, clientVersion="pc-bridge-v3")
    await ws.send(start.model_dump_json())
    try:
        check_ready(json.loads(await asyncio.wait_for(ws.recv(), 30)), sid)
        await stream_audio(sd, args, ws, sid)
    finally:
        with suppress(Exception):  # Có thể WS đã đóng; không che lỗi gốc.
            stop = SessionStop(type="session.stop", sessionId=sid)
            await asyncio.wait_for(ws.send(stop.model_dump_json()), 1)


async def run(sd, args):
    import av  # noqa: F401 - nạp codec trước khi mở thiết bị
    import websockets

    # Socket đã nối ghim đích loopback, không qua proxy hệ thống hay theo HTTP redirect.
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.setblocking(False)
        connect = asyncio.get_running_loop().sock_connect(sock, ("127.0.0.1", args.port))
        await asyncio.wait_for(connect, 5)
        async with websockets.connect(f"ws://127.0.0.1:{args.port}/ws/session", sock=sock,
                                      max_size=2**21, max_queue=8, compression=None,
                                      open_timeout=5, close_timeout=1) as ws:
            await session(sd, args, ws)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--list-devices", action="store_true", help="Chỉ liệt kê ID, API và số kênh")
    mode.add_argument("--dry-run", "--validate", action="store_true", help="Kiểm tra, không thu/phát (mặc định)")
    mode.add_argument("--run", action="store_true", help="Mở phiên và thu/phát thật; Ctrl+C để dừng")
    for flag in ("--mic-in", "--cable-a-out", "--cable-b-in", "--headphones-out"):
        parser.add_argument(flag, type=int, metavar="ID")
    parser.add_argument("--local-lang", choices=PIPER_LANGS, default="vi")
    parser.add_argument("--remote-lang", choices=PIPER_LANGS, default="en")
    parser.add_argument("--port", type=int, default=8767, help="Cổng engine V3 trên 127.0.0.1")
    parser.add_argument("--topology", choices=("cable-ab", "custom"), default="cable-ab",
                        help="cable-ab: cặp CABLE-A/B cố định (mặc định); custom: hai bus ảo "
                             "riêng cho ứng dụng khác (Zalo, Meet, Zoom…)")
    args = parser.parse_args(argv)
    try:
        import sounddevice as sd

        devices = sd.query_devices()
        if args.list_devices:
            apis = sd.query_hostapis()
            print("ID  IN OUT  API / thiết bị")
            for i, d in enumerate(devices):
                name = " ".join(d["name"].split())
                print(f"{i:2} {d['max_input_channels']:3} {d['max_output_channels']:3}  "
                      f"{apis[d['hostapi']]['name']} / {name}")
            return 0
        try:
            validate(sd, devices, args)
        except BridgeError as exc:
            parser.error(str(exc))
        print(f"out {args.local_lang}->{args.remote_lang}: {args.mic_in} -> {args.cable_a_out}; "
              f"in {args.remote_lang}->{args.local_lang}: {args.cable_b_in} -> {args.headphones_out}")
        if not args.run:
            print("Dry-run OK: không kết nối WS, không mở luồng âm thanh.")
            return 0
        asyncio.run(run(sd, args))
        return 0
    except KeyboardInterrupt:
        return 130
    except BridgeError as exc:
        print(str(exc), file=sys.stderr)
    except Exception as exc:  # noqa: BLE001 - ranh giới CLI
        # Không in chuỗi lỗi của WS/codec: có thể chứa văn bản hoặc PCM.
        print(f"Không thể chạy cầu PC ({type(exc).__name__}). Xem docs/PC-BRIDGE.md.", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
