"""Hai WAV đồng thời, một socket V3. Đo tại PC, không mở mic, không phát ra loa."""
from __future__ import annotations

import argparse
import asyncio
import base64
import json
import time
import uuid
from pathlib import Path

import websockets
from ws_latency_probe import FRAME_BYTES, FRAME_S, peak, read_wav

ROOT = Path(__file__).resolve().parents[1] / 'fixtures' / 'wav'


def load(name):
    data = read_wav(ROOT / (name + '.wav'))
    frames = [data[i:i + FRAME_BYTES].ljust(FRAME_BYTES, b'\0')
              for i in range(0, len(data), FRAME_BYTES)]
    voice = [peak(f) > 700 for f in frames]
    end = max(i for i, v in enumerate(voice) if v)
    return [(base64.b64encode(f).decode('ascii'), v) for f, v in zip(frames, voice, strict=True)], end


async def pair(port, en, vi, *, align=False):
    sources = {'in': (en, 'en', 'vi'), 'out': (vi, 'vi', 'en')}
    audio = {k: load(src[0]) for k, src in sources.items()}
    silence = (base64.b64encode(bytes(FRAME_BYTES)).decode('ascii'), False)
    end_frame = max(idx for _, idx in audio.values())
    rows = {lane: {'lane': lane, 'wav': name, 'packets': 0} for lane, (name, _, _) in sources.items()}
    sid = str(uuid.uuid4())
    end = {}
    async with websockets.connect(f'ws://127.0.0.1:{port}/ws/session', close_timeout=2) as ws:
        await ws.send(json.dumps({'type': 'session.start', 'sessionId': sid, 'mode': 'loopback',
                                  'direction': 'both', 'sourceLang': 'en', 'targetLang': 'vi',
                                  'clientVersion': '3.0.0-dev2'}))
        first = json.loads(await asyncio.wait_for(ws.recv(), 45))
        if first['type'] != 'session.ready' or first.get('sessionId') != sid:
            raise RuntimeError('Không mở được phiên V3')
        if first['engine']['tts'] != 'piper-local' or first['engine']['nmt'] not in ('opus-mt', 'opus-ct2-int8'):
            raise RuntimeError('Sai provider V3')
        for row in rows.values():
            row['engine'] = first['engine']
        origin = time.monotonic()

        async def send():
            for i in range(max(len(f) + (end_frame - n if align else 0) for f, n in audio.values()) + 75):
                await asyncio.sleep(max(0, origin + i * FRAME_S - time.monotonic()))
                for lane, (frames, idx) in audio.items():
                    j = i - (end_frame - idx if align else 0)
                    pcm, vad = frames[j] if 0 <= j < len(frames) else silence
                    await ws.send(json.dumps({'type': 'audio.frame', 'sessionId': sid, 'lane': lane,
                                              'seq': i, 'tMs': i * 20, 'vad': vad, 'pcm': pcm}))
                    if j == idx:
                        end[lane] = time.monotonic()

        async def receive():
            while not all(r.get('done') for r in rows.values()):
                msg = json.loads(await ws.recv())
                at = time.monotonic()
                kind = msg['type']
                if kind == 'error':
                    raise RuntimeError(str(msg.get('code')))
                if kind not in ('asr.final', 'mt.partial', 'mt.final', 'tts.chunk', 'metrics'):
                    continue
                lane = msg['lane']
                row = rows[lane]
                if msg['sessionId'] != sid or msg['utteranceId'] != lane + '-1':
                    raise ValueError('Sai phiên/chiều hoặc WAV đã bị tách câu')
                if kind == 'mt.partial':
                    row['partial'] = row.get('partial', 0) + 1
                    continue
                if lane not in end:
                    raise ValueError('Đóng cụm trước khi hết tiếng')
                after = round((at - end[lane]) * 1000)
                if kind == 'asr.final':
                    row.update(asr=msg['text'], asrFinalMs=after)
                elif kind == 'mt.final':
                    if (msg['srcLang'], msg['tgtLang']) != sources[lane][1:]:
                        raise ValueError('Sai cặp ngôn ngữ')
                    row.update(mt=msg['text'], mtFinalMs=after, suppressed=msg.get('speechSuppressed'))
                    if row['suppressed']:
                        row['done'] = True
                elif kind == 'tts.chunk':
                    if row.get('last') or msg['seq'] != row['packets'] or not row.get('mt') or row.get('suppressed'):
                        raise ValueError('Sai thứ tự PCM hoặc phát bản chưa chốt')
                    if not msg['voiceId'].startswith('piper:' + sources[lane][2] + '_'):
                        raise ValueError('Sai giọng')
                    row['packets'] += 1
                    row['last'] = msg['isLast']
                    pcm = base64.b64decode(msg['pcm'], validate=True)
                    if pcm:
                        row.setdefault('firstPcmMs', after)
                        if peak(pcm) > 700:
                            row.setdefault('voicedMs', after)
                else:
                    row.update(streamAsr=msg['streamAsr'], mtReused=msg['mtReused'], done=True)
                    if not row.get('last') or 'voicedMs' not in row:
                        raise ValueError('Thiếu tiếng hoặc thiếu gói kết thúc')

        await asyncio.wait_for(asyncio.gather(send(), receive()), timeout=30)
        await ws.send(json.dumps({'type': 'session.stop', 'sessionId': sid}))
    return list(rows.values())


async def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--port', type=int, default=8767)
    ap.add_argument('--align', action='store_true', help='Canh hai câu hết tiếng cùng lúc')
    ap.add_argument('--json', type=Path)
    args = ap.parse_args()
    rows = []
    # Dùng hai nội dung khác nhau để lộ lỗi lẫn chiều.
    for en, vi in [('en_01', 'vi_02'), ('en_02', 'vi_03'), ('en_03', 'vi_01')]:
        result = await pair(args.port, en, vi, align=args.align)
        for row in result:
            print(row['wav'], row['lane'], row.get('voicedMs'), row.get('streamAsr'), row.get('suppressed'), row['mt'])
        rows.extend(result)
    if args.json:
        args.json.write_text(json.dumps({'aligned': args.align, 'rows': rows}, ensure_ascii=False, indent=2), encoding='utf-8')
    if any(r.get('suppressed') for r in rows):
        raise SystemExit('Có câu bị chặn, không tính là lượt phát thành công')


if __name__ == '__main__':
    asyncio.run(main())
