"""Đo end-to-end qua đúng đường WS mà app dùng — không phải gọi hàm nội bộ.

Gửi frame 640 B theo nhịp thời gian thực (20 ms/frame) tới `/ws/session`, rồi tách
độ trễ thành ba phần đọc được từ chính message của engine:

  * chờ VAD chốt câu  = `tEndMs` của phiên − mốc hết tiếng của client
  * giải mã ASR        = `asrMs` trong `asr.final`
  * dịch MT            = `mtMs` trong `mt.final`

Engine chỉ chốt câu khi VAD thấy khoảng lặng sau tiếng nói, nên client phải gửi thêm
~1,5 s im lặng sau frame có tiếng cuối, nếu không sẽ không bao giờ có `asr.final`.

    py -3.14 test/quality/ws_latency_probe.py --wav test/fixtures/wav/vi_02.wav \
        --src vi --tgt en --json .dsh-tmp/ws_vi_02.json

Cần engine đang chạy (mặc định `ws://127.0.0.1:8765/ws/session`).
"""

from __future__ import annotations

import argparse
import base64
import json
import threading
import time
import uuid
import wave
from pathlib import Path

import websocket

FRAME_BYTES = 640  # 20 ms @ 16 kHz mono PCM16
FRAME_S = 0.020


def read_wav(path: Path) -> bytes:
    with wave.open(str(path), "rb") as w:
        assert w.getnchannels() == 1, "cần mono"
        assert w.getframerate() == 16000, f"cần 16 kHz, thấy {w.getframerate()}"
        assert w.getsampwidth() == 2, "cần PCM16"
        return w.readframes(w.getnframes())


def peak(frame: bytes) -> int:
    p = 0
    for i in range(0, len(frame) - 1, 2):
        v = abs(int.from_bytes(frame[i:i + 2], "little", signed=True))
        p = max(p, v)
    return p


def run(args) -> dict:
    pcm = read_wav(Path(args.wav))
    frames = [pcm[i:i + FRAME_BYTES] for i in range(0, len(pcm), FRAME_BYTES)]
    voiced = [i for i, f in enumerate(frames) if peak(f) > 700]
    if not voiced:
        raise ValueError('Không xác định được mốc hết tiếng')
    last_voiced = voiced[-1]

    sid = str(uuid.uuid4())
    events: list[tuple[str, float, dict]] = []
    t0 = time.monotonic()
    stop = threading.Event()

    ws = websocket.create_connection(args.url, timeout=30)
    ws.send(json.dumps({
        "type": "session.start",
        "sessionId": sid,
        "sourceLang": args.src,
        "targetLang": args.tgt,
        "direction": args.direction,
        "mode": "loopback",
        "clientVersion": "2.0.0",
    }))

    first = json.loads(ws.recv())
    if first.get('type') != 'session.ready':
        ws.close()
        raise RuntimeError('Engine từ chối mở phiên')
    events.append(('session.ready', (time.monotonic() - t0) * 1000, first))

    def reader() -> None:
        while not stop.is_set():
            try:
                ws.settimeout(0.5)
                raw = ws.recv()
            except websocket.WebSocketTimeoutException:
                continue
            except Exception as exc:  # noqa: BLE001
                events.append((f"recv-error:{type(exc).__name__}", 0.0, {}))
                return
            if not raw:
                return
            ev = json.loads(raw)
            events.append((ev.get("type", "?"), (time.monotonic() - t0) * 1000, ev))

    th = threading.Thread(target=reader, daemon=True)
    th.start()
    origin = time.monotonic()

    t_end = 0.0
    # Gửi hết file rồi thêm 1,5 s im lặng: engine chỉ chốt câu khi VAD thấy khoảng lặng
    # sau tiếng nói, nên dừng ngay ở frame có tiếng cuối thì không bao giờ có asr.final.
    tail = [b"\x00" * FRAME_BYTES] * 75
    for i, frame in enumerate(frames + tail):
        is_voiced = peak(frame) > 700
        ws.send(json.dumps({
            "type": "audio.frame",
            "sessionId": sid,
            "lane": "out" if args.direction == 'out' else 'in',
            "seq": i,
            "tMs": int((time.monotonic() - t0) * 1000),
            "vad": is_voiced,
            "pcm": base64.b64encode(frame.ljust(FRAME_BYTES, b'\x00')).decode(),
        }))
        if i == last_voiced:
            t_end = time.monotonic() - t0
        time.sleep(max(0, origin + (i + 1) * FRAME_S - time.monotonic()))

    # đợi tối đa 8 s sau khi hết tiếng
    limit = t_end + 8
    while (time.monotonic() - t0) < limit:
        done = {e.get('utteranceId') for k, _, e in events if k == 'metrics' or e.get('speechSuppressed')}
        ids = {e.get('utteranceId') for k, _, e in events if k == 'asr.final'}
        if (ids and ids <= done) or any(k == 'error' for k, _, _ in events):
            break
        time.sleep(0.02)
    time.sleep(0.3)
    # Chỉ dừng khi đã nhận metrics hoặc hết hạn. Stop không đảm bảo phát nốt hàng đợi.
    try:
        ws.send(json.dumps({"type": "session.stop", "sessionId": sid}))
    except (OSError, websocket.WebSocketException):
        stop.set()
    time.sleep(0.5)
    stop.set()
    ws.close()
    th.join(timeout=1)

    end_ms = t_end * 1000
    out = {
        "wav": Path(args.wav).name, "src": args.src, "tgt": args.tgt,
        "speechMs": len(voiced[: last_voiced + 1]) * 20,
        "tEndMs": int(end_ms),
        "events": [],
    }
    for kind, at_ms, ev in events:
        if kind == "session.ready":
            out["events"].append({"type": kind, "atMs": int(at_ms),
                                  "engine": ev.get("engine"), "budgetMs": ev.get("budgetMs")})
        elif kind == 'tts.chunk':
            data = base64.b64decode(ev['pcm'], validate=True)
            offset = next((i for i in range(0, len(data), 2)
                           if abs(int.from_bytes(data[i:i+2], 'little', signed=True)) > 700), None)
            out['events'].append({'type': kind, 'atMs': int(at_ms), 'afterEndMs': int(at_ms-end_ms),
                                  'seq': ev['seq'], 'utteranceId': ev['utteranceId'], 'bytes': len(data),
                                  'isLast': ev['isLast'], 'sampleRate': ev['sampleRate'],
                                  'onsetInPacketMs': None if offset is None else offset*500/ev['sampleRate']})
        elif kind in ("asr.partial", "asr.final", "mt.partial", "mt.final"):
            out["events"].append({"type": kind, "atMs": int(at_ms),
                                  "utteranceId": ev.get('utteranceId'), "speechSuppressed": ev.get('speechSuppressed'),
                                  "afterEndMs": int(at_ms - end_ms), "text": ev.get("text", ""),
                                  "tStartMs": ev.get("tStartMs"), "tEndMs": ev.get("tEndMs"),
                                  "asrMs": ev.get("asrMs"), "mtMs": ev.get("mtMs")})
        else:
            out["events"].append({"type": kind, "atMs": int(at_ms), "payload": ev})
    chunks = [e for e in out['events'] if e['type'] == 'tts.chunk']
    out['firstPacketMs'] = next((e['afterEndMs'] for e in chunks if e['bytes']), None)
    out['firstVoicedPacketMs'] = next((e['afterEndMs'] for e in chunks if e['onsetInPacketMs'] is not None), None)
    out['speechSuppressed'] = [e['speechSuppressed'] for e in out['events'] if e.get('speechSuppressed')]
    out['finalCount'] = sum(e['type'] == 'mt.final' for e in out['events'])
    out['streamComplete'] = (out['finalCount'] > 0 and not out['speechSuppressed']
        and sum(e['isLast'] for e in chunks) == out['finalCount']
        and sum(e['type'] == 'metrics' for e in out['events']) == out['finalCount']
        and out['firstVoicedPacketMs'] is not None
        and not any(e['type'].startswith(('error', 'recv-error')) for e in out['events'])
        and all([c['seq'] for c in chunks if c['utteranceId'] == uid] == list(range(len([c for c in chunks if c['utteranceId'] == uid])))
                for uid in {c['utteranceId'] for c in chunks}))
    return out


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--wav", required=True)
    ap.add_argument("--src", default="vi")
    ap.add_argument("--tgt", default="en")
    ap.add_argument("--direction", default="in")
    ap.add_argument("--url", default="ws://127.0.0.1:8765/ws/session")
    ap.add_argument("--json")
    args = ap.parse_args()
    result = run(args)
    print(json.dumps(result, ensure_ascii=False, indent=1))
    if args.json:
        Path(args.json).write_text(json.dumps(result, ensure_ascii=False, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main()