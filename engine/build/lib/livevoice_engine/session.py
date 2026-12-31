"""Vòng đời một phiên dịch: nhận frame -> pipeline -> gửi kết quả về client."""

from __future__ import annotations

import asyncio
import logging
import time

from .config import Settings
from .langs import normalize, validate_session_langs
from .pipeline.orchestrator import LaneWorker
from .protocol import (
    ERR_SESSION_NOT_READY,
    ERR_UNSUPPORTED_LANG,
    AudioFrame,
    SessionStart,
    error,
    session_ready,
)
from .providers.base import ProviderSet
from .store.db import MetricsStore, SessionRow

log = logging.getLogger(__name__)


class Session:
    def __init__(
        self,
        payload: SessionStart,
        providers: ProviderSet,
        settings: Settings,
        store: MetricsStore | None,
    ) -> None:
        self.id = payload.sessionId
        self.start_payload = payload
        self.providers = providers
        self.settings = settings
        self.store = store
        self.queues: dict[str, asyncio.Queue] = {}
        self.workers: dict[str, LaneWorker] = {}
        self.tasks: list[asyncio.Task[None]] = []
        self.utterances = 0
        self.started_at = time.time()
        self.ready = False
        self.langs: dict[str, tuple[str, str]] = {}
        self._send: asyncio.Queue = asyncio.Queue(maxsize=400)
        self._loop = None

    async def start(self) -> None:
        self._loop = asyncio.get_running_loop()
        p = self.start_payload
        # Từ chối ngay khi mở phiên thay vì để từng câu báo lỗi: người dùng chọn
        # ngôn ngữ ngoài bộ 6 sẽ thấy lỗi rõ ràng một lần, không phải mỗi cụm nói.
        lang_problem = validate_session_langs(p.sourceLang, p.targetLang, p.direction)
        if not lang_problem and self.settings.mt_provider == 'opus-ct2':
            mt = self.providers.mt
            if not mt.supports(p.sourceLang, p.targetLang) or (
                p.direction == 'both' and not mt.supports(p.targetLang, p.sourceLang)
            ):
                lang_problem = 'OPUS CT2 chỉ dịch Việt ↔ Anh. Hãy chọn rõ hai ngôn ngữ.'
        if lang_problem:
            log.warning("session %s: %s", self.id, lang_problem)
            await self._send.put(error(ERR_UNSUPPORTED_LANG, lang_problem))
            return

        # Chuẩn hoá mã trước khi đưa vào lane: Whisper nhận "en", không nhận
        # "en-US"; OPUS-MT cũng tra cặp theo mã 2 ký tự. `auto` giữ nguyên để ASR
        # tự nhận diện (chỉ hợp lệ ở chiều một chiều, đã kiểm ở trên).
        src_code = normalize(p.sourceLang) or "auto"
        tgt_code = normalize(p.targetLang)

        if p.direction == "in":
            self.langs = {"in": (src_code, tgt_code)}
        elif p.direction == "out":
            self.langs = {"out": (src_code, tgt_code)}
        else:
            # both: lane in = B -> A (dịch sang tiếng A), lane out = A -> B
            self.langs = {
                "in": (src_code, tgt_code),
                "out": (tgt_code, src_code),
            }

        if self.store is not None:
            desc = self.providers.describe()
            self.store.start_session(
                SessionRow(
                    id=self.id,
                    mode=p.mode,
                    direction=p.direction,
                    source_lang=p.sourceLang,
                    target_lang=p.targetLang,
                    engine_asr=desc.get("asr", ""),
                    engine_nmt=desc.get("nmt", ""),
                    engine_tts=desc.get("tts", ""),
                )
            )

        for lane, (src, tgt) in self.langs.items():
            queue: asyncio.Queue = asyncio.Queue(maxsize=200)
            self.queues[lane] = queue
            worker = await asyncio.to_thread(
                LaneWorker,
                lane=lane,
                session_id=self.id,
                src_lang=src,
                tgt_lang=tgt,
                providers=self.providers,
                settings=self.settings,
                queue=queue,
                emit=self._emit,
                on_metric=self._on_metric,
                on_utterance_done=self._bump_utterances,
            )
            self.workers[lane] = worker
            self.tasks.append(asyncio.create_task(worker.run(), name=f"lane-{lane}"))

        self.ready = True
        await self._send.put(
            session_ready(
                session_id=self.id,
                engine=self.providers.describe(),
                budget_ms=self.settings.budget_ms,
                capabilities=['tts.stream'] if hasattr(self.providers.tts, 'stream') else [],
            )
        )

    async def feed(self, frame: AudioFrame) -> None:
        if not self.ready:
            await self._send.put(error(ERR_SESSION_NOT_READY, "chưa có session.start"))
            return
        queue = self.queues.get(frame.lane)
        if queue is None:
            await self._send.put(error(ERR_SESSION_NOT_READY, f"lane {frame.lane} không hoạt động"))
            return
        try:
            queue.put_nowait(frame)
        except asyncio.QueueFull:
            await self._send.put(error(ERR_SESSION_NOT_READY, "hàng đợi đầy, bỏ frame"))

    async def stop(self) -> None:
        self.ready = False
        # Khi WS đã đóng thì không phát lại phần tồn. Luôn chừa chỗ cho sentinel.
        for worker in self.workers.values():
            worker.abort()
        for queue in self.queues.values():
            while not queue.empty():
                queue.get_nowait()
            queue.put_nowait(None)
        if self.tasks:
            await asyncio.gather(*self.tasks, return_exceptions=True)
        if self.store is not None:
            self.store.end_session(self.id)

    # -- callback (có thể gọi từ thread của executor) ------------------------
    def _emit(self, payload: dict) -> None:
        if self._loop is not None and self.ready:
            self._loop.call_soon_threadsafe(self._enqueue, payload)

    def _enqueue(self, payload: dict) -> None:
        if not self.ready:
            return
        try:
            self._send.put_nowait(payload)
        except asyncio.QueueFull:
            log.warning("send queue đầy, bỏ %s", payload.get("type"))

    def _on_metric(self, payload: dict) -> None:
        if self.store is None:
            return
        try:
            self.store.add_metric(
                session_id=self.id,
                utterance_id=str(payload.get("utteranceId", "")),
                lane=str(payload.get("lane", "")),
                asr_ms=int(payload.get("asrMs", 0)),
                mt_ms=int(payload.get("mtMs", 0)),
                tts_ms=int(payload.get("ttsMs", 0)),
                e2e_ms=int(payload.get("e2eMs", 0)),
                rtf=float(payload.get("rtf", 0.0)),
                tier=str(payload.get("tier", "")),
            )
        except Exception:
            log.exception("ghi metrics thất bại")

    def _bump_utterances(self) -> None:
        self.utterances += 1

    def out_queue(self) -> asyncio.Queue:
        return self._send