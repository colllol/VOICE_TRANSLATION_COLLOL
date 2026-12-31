"""Endpoint WebSocket `/ws/session` — bám `docs/CONTRACT.md`."""

from __future__ import annotations

import asyncio
import json
import logging

from fastapi import WebSocket, WebSocketDisconnect

from .config import Settings
from .protocol import (
    ERR_BAD_MESSAGE,
    ERR_INTERNAL,
    AudioFrame,
    Ping,
    ProtocolError,
    SessionStart,
    SessionStop,
    error,
    parse_inbound,
    pong,
)
from .providers.registry import ProviderRegistry
from .session import Session
from .store.db import MetricsStore

log = logging.getLogger(__name__)


async def handle_session(
    ws: WebSocket,
    settings: Settings,
    registry: ProviderRegistry,
    store: MetricsStore | None,
) -> None:
    await ws.accept()
    session: Session | None = None
    sender: asyncio.Task[None] | None = None

    async def pump() -> None:
        assert session is not None
        queue = session.out_queue()
        while True:
            payload = await queue.get()
            await ws.send_json(payload)

    try:
        while True:
            raw = await ws.receive_text()
            try:
                message = parse_inbound(json.loads(raw))
            except json.JSONDecodeError:
                await ws.send_json(error(ERR_BAD_MESSAGE, "JSON không hợp lệ"))
                continue
            except ProtocolError as exc:
                await ws.send_json(error(exc.code, exc.message))
                continue

            if isinstance(message, SessionStart):
                if session is not None:
                    if sender is not None:
                        sender.cancel()
                        sender = None
                    await session.stop()
                try:
                    registry.apply_session(message)
                    providers = registry.get()
                except Exception as exc:  # noqa: BLE001
                    log.exception("khởi tạo provider lỗi")
                    await ws.send_json(error(ERR_INTERNAL, f"provider: {exc}"))
                    continue
                session = Session(message, providers, registry.settings_for(), store)
                sender = asyncio.create_task(pump(), name=f"pump-{message.sessionId}")
                await session.start()

            elif isinstance(message, AudioFrame):
                if session is None:
                    await ws.send_json(error(ERR_BAD_MESSAGE, "phải gửi session.start trước"))
                    continue
                await session.feed(message)

            elif isinstance(message, SessionStop):
                if session is not None:
                    if sender is not None:
                        sender.cancel()
                        sender = None
                    await session.stop()
                    session = None

            elif isinstance(message, Ping):
                await ws.send_json(pong(message.t))

    except WebSocketDisconnect:
        log.info("client ngắt kết nối")
    except Exception:  # noqa: BLE001
        log.exception("lỗi không mong đợi trong phiên ws")
        try:
            await ws.send_json(error(ERR_INTERNAL, "engine lỗi, xem log máy A"))
        except Exception:  # noqa: BLE001
            pass
    finally:
        if sender is not None:
            sender.cancel()
        if session is not None:
            await session.stop()
