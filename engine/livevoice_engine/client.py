"""Client WebSocket cho engine LiveVoice (asyncio + `websockets`).

Đóng gói đúng hợp đồng `docs/CONTRACT.md` (WS v1): session.start, audio.frame
20 ms (640 byte s16le @16 kHz), session.stop, ping; nhận session.ready,
asr.partial/final, mt.final, tts.chunk, metrics, error, pong qua callback.

Thiết kế:
- `seq` tăng 1 mỗi frame, `tMs` tăng `FRAME_MS` (20) mỗi frame — monotonic.
- Callback có thể là hàm thường hoặc coroutine; client tự await nếu cần.
- Message `type` lạ bị bỏ qua (không crash) theo mục 5 của hợp đồng.

Ví dụ::

    async def main():
        client = LiveVoiceClient(host="127.0.0.1", port=8765)
        client.on_tts_chunk = lambda pcm, sr, voice: print("tts", len(pcm), sr)
        async with client:
            await client.start_session(source_lang="en", target_lang="vi")
            await client.wait_ready(timeout=5)
            await client.send_frame("in", b"\\x00" * 640)
        # hoặc: await client.connect(); ...; await client.stop()
"""

from __future__ import annotations

import asyncio
import base64
import inspect
import json
import logging
import uuid
from typing import Any, Callable

import websockets

from .protocol import (
    BYTES_PER_FRAME,
    FRAME_MS,
    SAMPLES_PER_FRAME,
    SAMPLE_RATE,
)

try:  # websockets >= 13 (package `websockets.asyncio.client`)
    from websockets.asyncio.client import ClientConnection as _ClientConnection
except Exception:  # pragma: no cover - fallback cho bản cũ
    _ClientConnection = Any  # type: ignore[assignment,misc]

# Kiểu của kết nối WS; dùng `Any` khi bản websockets cũ không có lớp này.
ClientConnection: Any = _ClientConnection

log = logging.getLogger(__name__)

Callback = Callable[..., Any]


class LiveVoiceError(RuntimeError):
    """Lỗi phía client (chưa kết nối, sai trạng thái, lane không hợp lệ...)."""


class LiveVoiceClient:
    """Client WS bất đồng bộ cho engine LiveVoice.

    Tham số kết nối ở hàm khởi tạo; tham số phiên ở `start_session`.
    Gán callback dạng thuộc tính::

        on_ready(msg)                       # session.ready
        on_asr_partial(msg)                 # asr.partial (nếu có)
        on_asr_final(msg)                   # asr.final
        on_mt_partial(msg)                  # mt.partial (bản dịch nháp khi còn nói)
        on_mt_final(msg)                    # mt.final
        on_tts_chunk(pcm, sample_rate, voice_id)  # tts.chunk (pcm đã giải base64)
        on_metrics(msg)                     # metrics
        on_error(msg)                       # error
        on_pong(msg)                        # pong
        on_unknown(msg)                     # type không nhận biết
    """

    def __init__(
        self,
        host: str = "127.0.0.1",
        port: int = 8765,
        *,
        path: str = "/ws/session",
        open_timeout: float = 10.0,
        close_timeout: float = 5.0,
        ping_interval: float | None = None,
        max_size: int | None = 2**22,
    ) -> None:
        self.host = host
        self.port = port
        self.path = path
        self.uri = f"ws://{host}:{port}{path}"
        self.open_timeout = open_timeout
        self.close_timeout = close_timeout
        self.ping_interval = ping_interval
        self.max_size = max_size

        # callback (gán sau khi tạo cũng được)
        self.on_ready: Callback | None = None
        self.on_asr_partial: Callback | None = None
        self.on_asr_final: Callback | None = None
        self.on_mt_partial: Callback | None = None
        self.on_mt_final: Callback | None = None
        self.on_tts_chunk: Callback | None = None
        self.on_metrics: Callback | None = None
        self.on_error: Callback | None = None
        self.on_disconnect: Callback | None = None
        self.on_pong: Callback | None = None
        self.on_unknown: Callback | None = None

        self._ws: ClientConnection | None = None
        self._recv_task: asyncio.Task[None] | None = None
        self._session_id: str | None = None
        self._seq = 0
        self._t_ms = 0
        self._ready_message: dict[str, Any] | None = None
        self._ready_event = asyncio.Event()
        self._closing = False
        # thống kê
        self.frames_sent = 0
        self.bytes_sent = 0
        self.messages_received = 0
        self.errors: list[dict[str, Any]] = []

    # -- trạng thái --------------------------------------------------------
    @property
    def session_id(self) -> str | None:
        return self._session_id

    @property
    def is_connected(self) -> bool:
        return self._ws is not None and not self._closing

    @property
    def ready_message(self) -> dict[str, Any] | None:
        return self._ready_message

    def engine_info(self) -> dict[str, Any]:
        """`engine` + `budgetMs` từ session.ready (nếu đã nhận)."""
        msg = self._ready_message or {}
        return {"engine": msg.get("engine", {}), "budgetMs": msg.get("budgetMs")}

    # -- vòng đời ----------------------------------------------------------
    async def connect(self) -> None:
        """Mở kết nối WS và khởi động vòng nhận message."""
        if self._ws is not None:
            raise LiveVoiceError("đã kết nối, gọi stop() trước")
        self._closing = False
        self._ready_event = asyncio.Event()
        self._ready_message = None
        self._ws = await websockets.connect(
            self.uri,
            open_timeout=self.open_timeout,
            close_timeout=self.close_timeout,
            ping_interval=self.ping_interval,
            max_size=self.max_size,
        )
        self._recv_task = asyncio.create_task(self._recv_loop(), name="livevoice-recv")

    async def start_session(
        self,
        source_lang: str = "en",
        target_lang: str = "vi",
        direction: str = "both",
        mode: str = "loopback",
        *,
        sample_rate: int = SAMPLE_RATE,
        noise_suppression: bool = False,
        client_version: str = "2.0.0",
        session_id: str | None = None,
        tts_provider: str | None = None,
        tts_voice: str | None = None,
        tts_voice_out: str | None = None,
    ) -> str:
        """Gửi `session.start`, trả về `sessionId`."""
        if self._ws is None:
            raise LiveVoiceError("chưa kết nối: gọi connect() trước")
        if direction not in {"in", "out", "both"}:
            raise LiveVoiceError(f"direction không hợp lệ: {direction}")
        if mode not in {"sip", "overlay", "loopback"}:
            raise LiveVoiceError(f"mode không hợp lệ: {mode}")

        self._session_id = session_id or str(uuid.uuid4())
        self._seq = 0
        self._t_ms = 0
        self._ready_event = asyncio.Event()
        self._ready_message = None
        payload: dict[str, Any] = {
            "type": "session.start",
            "sessionId": self._session_id,
            "sourceLang": source_lang,
            "targetLang": target_lang,
            "direction": direction,
            "mode": mode,
            "noiseSuppression": bool(noise_suppression),
            "sampleRate": int(sample_rate),
            "clientVersion": client_version,
        }
        if tts_provider:
            payload["ttsProvider"] = str(tts_provider).strip()
        if tts_voice:
            payload["ttsVoice"] = str(tts_voice).strip()
        if tts_voice_out:
            payload["ttsVoiceOut"] = str(tts_voice_out).strip()
        await self._send(payload)
        return self._session_id

    async def wait_ready(self, timeout: float | None = None) -> dict[str, Any] | None:
        """Chờ tới khi nhận `session.ready`. Ném `asyncio.TimeoutError` nếu quá hạn."""
        await asyncio.wait_for(self._ready_event.wait(), timeout)
        return self._ready_message

    async def send_frame(self, lane: str, pcm: bytes, vad: bool = False) -> None:
        """Gửi một frame `audio.frame` (đóng gói base64, tự tăng `seq`/`tMs`)."""
        if self._ws is None:
            raise LiveVoiceError("chưa kết nối: gọi connect() trước")
        if self._session_id is None:
            raise LiveVoiceError("chưa có session: gọi start_session() trước")
        if lane not in {"in", "out"}:
            raise LiveVoiceError(f"lane không hợp lệ: {lane}")
        payload = {
            "type": "audio.frame",
            "sessionId": self._session_id,
            "lane": lane,
            "seq": self._seq,
            "tMs": self._t_ms,
            "vad": bool(vad),
            "pcm": base64.b64encode(pcm).decode("ascii"),
        }
        await self._send(payload)
        self._seq += 1
        self._t_ms += FRAME_MS
        self.frames_sent += 1
        self.bytes_sent += len(pcm)

    async def ping(self, t: int | None = None) -> int:
        """Gửi `ping`; trả về giá trị `t` đã dùng."""
        value = 0 if t is None else int(t)
        await self._send({"type": "ping", "t": value})
        return value

    async def stop(self) -> None:
        """Gửi `session.stop` (best-effort) rồi đóng kết nối."""
        if self._session_id is not None and self._ws is not None:
            try:
                await self._send({"type": "session.stop", "sessionId": self._session_id})
            except Exception:  # noqa: BLE001 - đóng socket có thể đã hỏng
                log.debug("gửi session.stop thất bại", exc_info=True)
        self._session_id = None
        await self.close()

    async def close(self) -> None:
        """Đóng socket và dừng vòng nhận (không gửi session.stop)."""
        self._closing = True
        if self._recv_task is not None:
            self._recv_task.cancel()
            try:
                await self._recv_task
            except (asyncio.CancelledError, Exception):  # noqa: BLE001
                pass
            self._recv_task = None
        if self._ws is not None:
            try:
                await self._ws.close()
            except Exception:  # noqa: BLE001
                log.debug("đóng ws thất bại", exc_info=True)
            self._ws = None

    # -- context manager --------------------------------------------------
    async def __aenter__(self) -> "LiveVoiceClient":
        await self.connect()
        return self

    async def __aexit__(self, *exc: object) -> None:
        await self.stop()

    # -- nội bộ ------------------------------------------------------------
    async def _send(self, payload: dict[str, Any]) -> None:
        if self._ws is None:
            raise LiveVoiceError("chưa kết nối")
        await self._ws.send(json.dumps(payload))

    async def _recv_loop(self) -> None:
        assert self._ws is not None
        reason: str | None = None
        try:
            async for raw in self._ws:
                self.messages_received += 1
                await self._dispatch(raw)
            if not self._closing:
                reason = "engine đóng kết nối"
        except asyncio.CancelledError:
            raise
        except websockets.ConnectionClosed:
            log.info("engine đóng kết nối")
            if not self._closing:
                reason = "engine đóng kết nối"
        except Exception as exc:  # noqa: BLE001
            log.exception("vòng nhận lỗi")
            if not self._closing:
                reason = f"vòng nhận lỗi: {exc}"
        if reason is not None and not self._closing:
            # Chỉ báo một lần khi đóng bất thường (không phải do close()/stop()).
            self._ws = None
            await self._invoke(self.on_disconnect, reason)

    async def _dispatch(self, raw: str | bytes) -> None:
        if isinstance(raw, bytes):
            try:
                raw = raw.decode("utf-8")
            except UnicodeDecodeError:
                log.warning("message nhị phân không giải mã được")
                return
        try:
            msg = json.loads(raw)
        except json.JSONDecodeError:
            log.warning("message không phải JSON: %.120s", raw)
            return
        if not isinstance(msg, dict):
            log.warning("message không phải object: %.120s", raw)
            return

        mtype = msg.get("type")
        if mtype == "session.ready":
            self._ready_message = msg
            self._ready_event.set()
            await self._invoke(self.on_ready, msg)
        elif mtype == "asr.partial":
            await self._invoke(self.on_asr_partial, msg)
        elif mtype == "asr.final":
            await self._invoke(self.on_asr_final, msg)
        elif mtype == "mt.partial":
            await self._invoke(self.on_mt_partial, msg)
        elif mtype == "mt.final":
            await self._invoke(self.on_mt_final, msg)
        elif mtype == "tts.chunk":
            try:
                pcm = base64.b64decode(msg.get("pcm", ""), validate=False)
            except Exception:  # noqa: BLE001
                log.warning("tts.chunk base64 hỏng")
                return
            sample_rate = int(msg.get("sampleRate", SAMPLE_RATE))
            voice_id = str(msg.get("voiceId", ""))
            await self._invoke(self.on_tts_chunk, pcm, sample_rate, voice_id)
        elif mtype == "metrics":
            await self._invoke(self.on_metrics, msg)
        elif mtype == "error":
            self.errors.append(msg)
            await self._invoke(self.on_error, msg)
        elif mtype == "pong":
            await self._invoke(self.on_pong, msg)
        else:
            # hợp đồng mục 5: bỏ qua type lạ, không crash
            log.debug("bỏ qua message type lạ: %s", mtype)
            await self._invoke(self.on_unknown, msg)

    async def _invoke(self, cb: Callback | None, *args: Any) -> None:
        if cb is None:
            return
        try:
            result = cb(*args)
            if inspect.isawaitable(result):
                await result
        except Exception:  # noqa: BLE001 - callback hỏng không được giết vòng nhận
            log.exception("callback %s lỗi", getattr(cb, "__name__", cb))


def frame_size_bytes() -> int:
    """640 — số byte một frame 20 ms s16le @16 kHz."""
    return BYTES_PER_FRAME


def frame_size_samples() -> int:
    """320 — số sample một frame 20 ms @16 kHz."""
    return SAMPLES_PER_FRAME


__all__ = [
    "LiveVoiceClient",
    "LiveVoiceError",
    "frame_size_bytes",
    "frame_size_samples",
    "BYTES_PER_FRAME",
    "SAMPLES_PER_FRAME",
    "FRAME_MS",
    "SAMPLE_RATE",
]
