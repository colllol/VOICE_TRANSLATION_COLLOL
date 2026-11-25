"""Demo loopback LiveVoice chạy thật trên desktop (máy A, không cần điện thoại).

Thu micro (hoặc đọc file WAV) 16 kHz mono, gửi frame 20 ms tới engine qua
`LiveVoiceClient`, phát `tts.chunk` ra loa theo đúng `sampleRate` của message,
và in ra terminal: text ASR, bản dịch, `e2eMs`, `rtf`, tên engine.

Ví dụ::

    # từ micro
    python -m tools.loopback_demo --host 127.0.0.1 --port 8801 \
        --source en --target vi --seconds 15

    # không cần micro, ghi lại âm thanh dịch
    python -m tools.loopback_demo --host 127.0.0.1 --port 8801 \
        --wav-in in.wav --wav-out out.wav

Kết thúc in JSON tổng kết và ghi `tools/last_run.json` (không commit).
"""

from __future__ import annotations

import argparse
import array
import asyncio
import json
import logging
import math
import sys
import time
import wave
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable

# --- Đảm bảo import được `livevoice_engine` khi chạy từ gốc repo ------------
_REPO_ROOT = Path(__file__).resolve().parents[1]
_ENGINE_DIR = _REPO_ROOT / "engine"
if str(_ENGINE_DIR) not in sys.path:
    sys.path.insert(0, str(_ENGINE_DIR))

from livevoice_engine.client import LiveVoiceClient  # noqa: E402
from livevoice_engine.protocol import (  # noqa: E402
    BYTES_PER_FRAME,
    FRAME_MS,
    SAMPLE_RATE,
    SAMPLES_PER_FRAME,
)

log = logging.getLogger("loopback_demo")

LAST_RUN_PATH = Path(__file__).resolve().parent / "last_run.json"


# ==========================================================================
# Tiện ích âm thanh (không phụ thuộc numpy/sounddevice khi import)
# ==========================================================================
def read_wav_mono16(path: str | Path) -> tuple[bytes, int]:
    """Đọc WAV, trả (pcm s16le mono @16 kHz, sample_rate gốc)."""
    with wave.open(str(path), "rb") as wf:
        channels = wf.getnchannels()
        width = wf.getsampwidth()
        rate = wf.getframerate()
        raw = wf.readframes(wf.getnframes())
    if width != 2:
        raise ValueError(f"chỉ hỗ trợ WAV 16-bit, file có {width * 8}-bit: {path}")

    samples = array.array("h")
    samples.frombytes(raw[: len(raw) - (len(raw) % 2)])
    if sys.byteorder == "big":  # WAV là little-endian
        samples.byteswap()
    if channels > 1:  # trộn về mono
        mono = array.array("h", (0 for _ in range(len(samples) // channels)))
        for i in range(len(mono)):
            base = i * channels
            mono[i] = sum(samples[base : base + channels]) // channels
        samples = mono
    pcm = samples.tobytes()
    if rate != SAMPLE_RATE:
        pcm = resample_pcm(pcm, rate, SAMPLE_RATE)
    return pcm, rate


def resample_pcm(pcm: bytes, src_rate: int, dst_rate: int) -> bytes:
    """Resample tuyến tính s16le mono (đủ tốt cho demo, không cần numpy)."""
    if src_rate == dst_rate:
        return pcm
    src = array.array("h")
    src.frombytes(pcm[: len(pcm) - (len(pcm) % 2)])
    if not src:
        return b""
    n_out = max(1, int(len(src) * dst_rate / src_rate))
    out = array.array("h", bytes(2 * n_out))
    ratio = src_rate / dst_rate
    last = len(src) - 1
    for i in range(n_out):
        pos = i * ratio
        i0 = int(pos)
        frac = pos - i0
        s0 = src[i0] if i0 <= last else src[last]
        s1 = src[i0 + 1] if i0 + 1 <= last else s0
        out[i] = int(s0 + (s1 - s0) * frac)
    return out.tobytes()


def silence_pcm(ms: int, sample_rate: int = SAMPLE_RATE) -> bytes:
    n = max(0, int(sample_rate * ms / 1000))
    return bytes(2 * n)


def iter_frames(pcm: bytes, frame_bytes: int = BYTES_PER_FRAME) -> list[bytes]:
    """Chia pcm thành frame cố định; frame cuối pad 0 cho đủ."""
    frames: list[bytes] = []
    total = len(pcm)
    for start in range(0, total, frame_bytes):
        chunk = pcm[start : start + frame_bytes]
        if len(chunk) < frame_bytes:
            chunk = chunk + bytes(frame_bytes - len(chunk))
        frames.append(chunk)
    return frames


def frames_for_wav(path: str | Path, trailing_ms: int = 800) -> list[bytes]:
    """Đọc WAV -> danh sách frame 640 byte + đuôi im lặng để đóng cụm cuối."""
    pcm, _ = read_wav_mono16(path)
    pcm = pcm + silence_pcm(trailing_ms)
    return iter_frames(pcm)


def synthesize_speech_wav(
    path: str | Path,
    *,
    sample_rate: int = SAMPLE_RATE,
    amplitude: int = 7000,
    sentences: int = 2,
) -> int:
    """Tạo WAV "giống tiếng nói" (chuỗi âm tiết) để chạy demo không cần micro.

    Trả về số frame (20 ms) của file. Dùng cho kiểm chứng/không có micro.
    """
    pitches = [220.0, 247.0, 262.0, 294.0, 330.0, 262.0, 220.0]
    sr = sample_rate

    def tone(freq: float, ms: int) -> array.array:
        n = int(sr * ms / 1000)
        buf = array.array("h", bytes(2 * n))
        fade = max(1, int(0.012 * sr))
        for i in range(n):
            env = 1.0
            if i < fade:
                env = i / fade
            elif i > n - fade:
                env = max(0.0, (n - i) / fade)
            buf[i] = int(amplitude * env * math.sin(2 * math.pi * freq * i / sr))
        return buf

    def sil(ms: int) -> array.array:
        return array.array("h", bytes(2 * int(sr * ms / 1000)))

    pcm = array.array("h")
    pcm.extend(sil(300))
    for s in range(sentences):
        for k in range(6):
            pcm.extend(tone(pitches[(k + s) % len(pitches)], 140))
            pcm.extend(sil(40))
        pcm.extend(sil(500))
    pcm.extend(sil(800))

    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes(pcm.tobytes())
    return len(pcm) * 2 // BYTES_PER_FRAME


# ==========================================================================
# Ghi WAV kết quả
# ==========================================================================
class WavSink:
    """Gom pcm TTS và ghi ra WAV mono s16le (giữ sampleRate của chunk đầu)."""

    def __init__(self, path: str | Path | None) -> None:
        self.path = Path(path) if path else None
        self.sample_rate: int | None = None
        self._chunks: list[bytes] = []
        self.total_samples = 0
        self.bytes_written = 0

    def add(self, pcm: bytes, sample_rate: int) -> None:
        if not pcm:
            return
        if self.sample_rate is None:
            self.sample_rate = sample_rate
        elif sample_rate != self.sample_rate:
            pcm = resample_pcm(pcm, sample_rate, self.sample_rate)
        self._chunks.append(pcm)
        self.total_samples += len(pcm) // 2

    @property
    def duration_sec(self) -> float:
        if not self.sample_rate:
            return 0.0
        return self.total_samples / self.sample_rate

    def close(self) -> dict[str, Any]:
        pcm = b"".join(self._chunks)
        self.bytes_written = len(pcm)
        if self.path is not None and pcm and self.sample_rate:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            with wave.open(str(self.path), "wb") as wf:
                wf.setnchannels(1)
                wf.setsampwidth(2)
                wf.setframerate(self.sample_rate)
                wf.writeframes(pcm)
        return {
            "path": str(self.path) if self.path else None,
            "bytes": self.bytes_written,
            "sampleRate": self.sample_rate,
            "durationSec": round(self.duration_sec, 3),
        }


# ==========================================================================
# Phát âm thanh ra loa
# ==========================================================================
class Speaker:
    """Phát pcm qua sounddevice ở đúng sampleRate của từng chunk."""

    def __init__(self, enabled: bool = True) -> None:
        self.enabled = enabled
        self._sd = None
        self._queue: asyncio.Queue[tuple[bytes, int] | None] = asyncio.Queue()
        self._task: asyncio.Task[None] | None = None
        self.played_samples = 0
        self.error: str | None = None

    def _ensure_sd(self) -> Any:
        if self._sd is None:
            import sounddevice as sd  # import trễ: máy không có loa vẫn chạy được

            self._sd = sd
        return self._sd

    async def start(self) -> None:
        if not self.enabled:
            return
        try:
            self._ensure_sd()
        except Exception as exc:  # noqa: BLE001
            self.error = f"sounddevice: {exc}"
            log.warning("không có sounddevice, tắt phát loa: %s", exc)
            self.enabled = False
            return
        self._task = asyncio.create_task(self._run(), name="speaker")

    def enqueue(self, pcm: bytes, sample_rate: int) -> None:
        if not self.enabled:
            return
        self._queue.put_nowait((pcm, sample_rate))

    async def _run(self) -> None:
        loop = asyncio.get_running_loop()
        while True:
            item = await self._queue.get()
            if item is None:
                break
            pcm, rate = item
            try:
                await loop.run_in_executor(None, self._play_blocking, pcm, rate)
            except Exception as exc:  # noqa: BLE001
                self.error = f"play: {exc}"
                log.warning("phát loa lỗi: %s", exc)

    def _play_blocking(self, pcm: bytes, rate: int) -> None:
        sd = self._ensure_sd()
        with sd.RawOutputStream(samplerate=rate, channels=1, dtype="int16") as stream:
            stream.write(pcm)
        self.played_samples += len(pcm) // 2

    async def drain(self, timeout: float = 10.0) -> None:
        if self._task is None:
            return
        self._queue.put_nowait(None)
        try:
            await asyncio.wait_for(self._task, timeout)
        except asyncio.TimeoutError:
            self._task.cancel()
        self._task = None


# ==========================================================================
# Trạng thái thu thập để in tổng kết
# ==========================================================================
@dataclass
class RunStats:
    engine: dict[str, str] = field(default_factory=dict)
    budget_ms: int | None = None
    asr_final: list[dict[str, Any]] = field(default_factory=list)
    mt_final: list[dict[str, Any]] = field(default_factory=list)
    metrics: list[dict[str, Any]] = field(default_factory=list)
    errors: list[dict[str, Any]] = field(default_factory=list)
    tts_chunks: int = 0
    tts_samples: int = 0
    first_tts_ms: float | None = None
    started: float = field(default_factory=time.perf_counter)
    frames_sent: int = 0

    def summary_metrics(self) -> dict[str, Any]:
        e2e = [int(m.get("e2eMs", 0)) for m in self.metrics]
        rtf = [float(m.get("rtf", 0.0)) for m in self.metrics]
        return {
            "utterances": len(self.metrics),
            "meanE2eMs": round(sum(e2e) / len(e2e), 1) if e2e else 0.0,
            "minE2eMs": min(e2e) if e2e else 0,
            "maxE2eMs": max(e2e) if e2e else 0,
            "meanRtf": round(sum(rtf) / len(rtf), 4) if rtf else 0.0,
        }


# ==========================================================================
# Chạy demo
# ==========================================================================
def _p(line: str = "") -> None:
    print(line, flush=True)


async def run(args: argparse.Namespace) -> dict[str, Any]:
    stats = RunStats()
    sink = WavSink(args.wav_out)
    speaker = Speaker(enabled=not args.no_play)
    client = LiveVoiceClient(host=args.host, port=args.port)

    client.on_ready = lambda msg: _on_ready(msg, stats)
    client.on_asr_final = lambda msg: _on_asr(msg, stats)
    client.on_mt_final = lambda msg: _on_mt(msg, stats)
    client.on_tts_chunk = lambda pcm, sr, voice: _on_tts(pcm, sr, voice, stats, sink, speaker)
    client.on_metrics = lambda msg: _on_metrics(msg, stats)
    client.on_error = lambda msg: _on_error(msg, stats)

    _p(f"→ kết nối {client.uri} ...")
    await asyncio.wait_for(client.connect(), timeout=args.connect_timeout)
    _p(f"→ session.start  source={args.source} target={args.target} "
       f"direction={args.direction} lane={args.lane}")

    session_id = await client.start_session(
        source_lang=args.source,
        target_lang=args.target,
        direction=args.direction,
        mode="loopback",
    )
    try:
        ready = await client.wait_ready(timeout=args.ready_timeout)
    except asyncio.TimeoutError:
        _p("! hết hạn chờ session.ready")
        await client.close()
        raise

    if ready:
        stats.engine = ready.get("engine", {})
        stats.budget_ms = ready.get("budgetMs")
        _p(f"✓ ready  sessionId={session_id}")
        _p(f"  engine: asr={stats.engine.get('asr')}  nmt={stats.engine.get('nmt')}  "
           f"tts={stats.engine.get('tts')}  vad={stats.engine.get('vad')}")
        _p(f"  budget={stats.budget_ms}ms  capabilities={ready.get('capabilities')}")

    await speaker.start()

    # -- nguồn âm thanh ----------------------------------------------------
    if args.wav_in:
        frames = frames_for_wav(args.wav_in, trailing_ms=args.trailing_ms)
        if args.seconds and args.seconds > 0:
            max_frames = int(args.seconds * 1000 / FRAME_MS)
            if len(frames) > max_frames:
                tail = iter_frames(silence_pcm(max(400, args.trailing_ms)))
                frames = frames[:max_frames] + tail
        _p(f"→ nguồn: wav-in {args.wav_in}  ({len(frames)} frame, "
           f"{len(frames) * FRAME_MS / 1000:.2f}s)")
        await _feed_frames(client, args.lane, frames, stats, realtime=not args.fast)
    else:
        _p(f"→ nguồn: micro  {args.seconds:.1f}s  (16 kHz mono)")
        await _capture_mic(client, args.lane, args.seconds, stats)
        # đuôi im lặng để đóng cụm cuối
        tail = iter_frames(silence_pcm(max(600, args.trailing_ms)))
        await _feed_frames(client, args.lane, tail, stats, realtime=False)

    # -- chờ engine trả nốt -------------------------------------------------
    _p("→ chờ engine xử lý nốt ...")
    await _wait_results(stats, timeout=args.wait_after)

    await client.stop()
    await speaker.drain(timeout=args.play_drain)

    out_info = sink.close()
    summary = _build_summary(args, stats, out_info, speaker, session_id)
    _print_summary(summary)
    _write_last_run(summary)
    return summary


async def _feed_frames(
    client: LiveVoiceClient,
    lane: str,
    frames: Iterable[bytes],
    stats: RunStats,
    *,
    realtime: bool,
) -> None:
    for frame in frames:
        await client.send_frame(lane, frame)
        stats.frames_sent += 1
        if realtime:
            await asyncio.sleep(FRAME_MS / 1000)


async def _capture_mic(
    client: LiveVoiceClient,
    lane: str,
    seconds: float,
    stats: RunStats,
) -> None:
    try:
        import sounddevice as sd
    except Exception as exc:  # noqa: BLE001
        raise RuntimeError(
            f"không mở được sounddevice ({exc}); dùng --wav-in <file.wav>"
        ) from exc

    loop = asyncio.get_running_loop()
    queue: asyncio.Queue[bytes | None] = asyncio.Queue()

    def worker() -> None:
        try:
            with sd.RawInputStream(
                samplerate=SAMPLE_RATE,
                channels=1,
                dtype="int16",
                blocksize=SAMPLES_PER_FRAME,
            ) as stream:
                deadline = time.monotonic() + seconds
                while time.monotonic() < deadline:
                    data, _overflow = stream.read(SAMPLES_PER_FRAME)
                    loop.call_soon_threadsafe(queue.put_nowait, bytes(data))
        except Exception as exc:  # noqa: BLE001
            loop.call_soon_threadsafe(queue.put_nowait, None)
            log.warning("thu micro lỗi: %s", exc)
            return
        loop.call_soon_threadsafe(queue.put_nowait, None)

    capture = loop.run_in_executor(None, worker)
    try:
        while True:
            frame = await asyncio.wait_for(queue.get(), timeout=seconds + 5)
            if frame is None:
                break
            await client.send_frame(lane, frame)
            stats.frames_sent += 1
    finally:
        await capture


async def _wait_results(stats: RunStats, timeout: float) -> None:
    """Chờ tới khi có metrics và im lặng một nhịp, hoặc hết hạn."""
    deadline = time.monotonic() + timeout
    last_count = -1
    quiet_since = time.monotonic()
    while time.monotonic() < deadline:
        await asyncio.sleep(0.2)
        count = len(stats.metrics)
        if count != last_count:
            last_count = count
            quiet_since = time.monotonic()
        elif count > 0 and time.monotonic() - quiet_since > 1.2:
            return


# -- callback -------------------------------------------------------------
def _on_ready(msg: dict[str, Any], stats: RunStats) -> None:
    stats.engine = msg.get("engine", {})
    stats.budget_ms = msg.get("budgetMs")


def _on_asr(msg: dict[str, Any], stats: RunStats) -> None:
    stats.asr_final.append(msg)
    _p(f"[ASR {msg.get('lang')}/{msg.get('lane')}] {msg.get('text')}  "
       f"(asrMs={msg.get('asrMs')}, conf={msg.get('confidence')})")


def _on_mt(msg: dict[str, Any], stats: RunStats) -> None:
    stats.mt_final.append(msg)
    _p(f"[MT {msg.get('srcLang')}->{msg.get('tgtLang')}] {msg.get('text')}  "
       f"(mtMs={msg.get('mtMs')})")


def _on_tts(
    pcm: bytes,
    sample_rate: int,
    voice_id: str,
    stats: RunStats,
    sink: WavSink,
    speaker: Speaker,
) -> None:
    stats.tts_chunks += 1
    stats.tts_samples += len(pcm) // 2
    if stats.first_tts_ms is None:
        stats.first_tts_ms = round((time.perf_counter() - stats.started) * 1000, 1)
    sink.add(pcm, sample_rate)
    speaker.enqueue(pcm, sample_rate)
    _p(f"[TTS] chunk#{stats.tts_chunks - 1}  {len(pcm)} byte  "
       f"sampleRate={sample_rate}  voice={voice_id}")


def _on_metrics(msg: dict[str, Any], stats: RunStats) -> None:
    stats.metrics.append(msg)
    _p(f"[METRICS] e2eMs={msg.get('e2eMs')}  asrMs={msg.get('asrMs')}  "
       f"mtMs={msg.get('mtMs')}  ttsMs={msg.get('ttsMs')}  "
       f"rtf={msg.get('rtf')}  tier={msg.get('tier')}  lane={msg.get('lane')}")


def _on_error(msg: dict[str, Any], stats: RunStats) -> None:
    stats.errors.append(msg)
    _p(f"[ERROR] {msg.get('code')}: {msg.get('message')} "
       f"(recoverable={msg.get('recoverable')})")


# -- tổng kết -------------------------------------------------------------
def _build_summary(
    args: argparse.Namespace,
    stats: RunStats,
    out_info: dict[str, Any],
    speaker: Speaker,
    session_id: str | None,
) -> dict[str, Any]:
    m = stats.summary_metrics()
    return {
        "ok": bool(stats.metrics) and not stats.errors,
        "host": args.host,
        "port": args.port,
        "sessionId": session_id,
        "source": args.source,
        "target": args.target,
        "direction": args.direction,
        "lane": args.lane,
        "sourceKind": "wav-in" if args.wav_in else "mic",
        "engine": stats.engine,
        "budgetMs": stats.budget_ms,
        "framesSent": stats.frames_sent,
        "asrFinals": len(stats.asr_final),
        "mtFinals": len(stats.mt_final),
        "ttsChunks": stats.tts_chunks,
        "ttsSamples": stats.tts_samples,
        "firstTtsMs": stats.first_tts_ms,
        **m,
        "wavOut": out_info,
        "playback": {
            "enabled": speaker.enabled,
            "playedSamples": speaker.played_samples,
            "error": speaker.error,
        },
        "errors": stats.errors,
        "elapsedSec": round(time.perf_counter() - stats.started, 2),
        "finishedAt": time.strftime("%Y-%m-%dT%H:%M:%S"),
    }


def _print_summary(summary: dict[str, Any]) -> None:
    _p("")
    _p("=" * 60)
    _p("TỔNG KẾT")
    _p("=" * 60)
    _p(f"  engine     : asr={summary['engine'].get('asr')} "
       f"nmt={summary['engine'].get('nmt')} tts={summary['engine'].get('tts')}")
    _p(f"  cụm nói    : {summary['utterances']}  (ASR {summary['asrFinals']}, "
       f"MT {summary['mtFinals']}, TTS chunk {summary['ttsChunks']})")
    _p(f"  e2eMs      : mean={summary['meanE2eMs']}  min={summary['minE2eMs']}  "
       f"max={summary['maxE2eMs']}")
    _p(f"  rtf (mean) : {summary['meanRtf']}")
    _p(f"  frame gửi  : {summary['framesSent']}")
    w = summary["wavOut"]
    if w.get("path"):
        _p(f"  wav-out    : {w['path']}  {w['bytes']} byte  "
           f"{w['durationSec']}s @ {w['sampleRate']} Hz")
    if summary["errors"]:
        _p(f"  lỗi        : {summary['errors']}")
    _p("=" * 60)


def _write_last_run(summary: dict[str, Any]) -> None:
    try:
        LAST_RUN_PATH.write_text(
            json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8"
        )
    except OSError as exc:  # noqa: BLE001
        log.warning("không ghi được %s: %s", LAST_RUN_PATH, exc)


# ==========================================================================
# CLI
# ==========================================================================
def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="loopback_demo",
        description="Demo loopback LiveVoice: micro/wav -> engine -> loa",
    )
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--source", default="en", help="ngôn ngữ nguồn (ISO 639-1)")
    p.add_argument("--target", default="vi", help="ngôn ngữ đích")
    p.add_argument(
        "--seconds",
        type=float,
        default=None,
        help="số giây thu micro (mặc định 15); với wav-in là giới hạn độ dài",
    )
    p.add_argument("--direction", default="in", choices=["in", "out", "both"])
    p.add_argument("--lane", default="in", choices=["in", "out"])
    p.add_argument("--wav-in", default=None, help="file WAV nguồn (bỏ micro)")
    p.add_argument("--wav-out", default=None, help="ghi âm thanh dịch ra WAV")
    p.add_argument("--no-play", action="store_true", help="không phát ra loa")
    p.add_argument("--fast", action="store_true", help="gửi frame nhanh, không theo thời gian thực")
    p.add_argument("--trailing-ms", type=int, default=800, help="đuôi im lặng (ms)")
    p.add_argument("--wait-after", type=float, default=8.0, help="chờ kết quả cuối (s)")
    p.add_argument("--play-drain", type=float, default=10.0)
    p.add_argument("--connect-timeout", type=float, default=10.0)
    p.add_argument("--ready-timeout", type=float, default=10.0)
    p.add_argument("--log-level", default="info")
    return p


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.seconds is None:
        args.seconds = 15.0 if not args.wav_in else 0.0
    logging.basicConfig(
        level=getattr(logging, args.log_level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )
    try:
        summary = asyncio.run(run(args))
    except KeyboardInterrupt:
        _p("\n! người dùng dừng (Ctrl-C)")
        return 130
    except Exception as exc:  # noqa: BLE001
        _p(f"\n! demo lỗi: {type(exc).__name__}: {exc}")
        log.debug("chi tiết", exc_info=True)
        return 1
    return 0 if summary.get("utterances", 0) > 0 else 2


if __name__ == "__main__":
    raise SystemExit(main())
