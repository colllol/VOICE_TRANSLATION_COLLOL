"""Pipeline một lane: Segmenter -> ASR -> MT -> TTS.

Mỗi lane có một `LaneWorker` riêng, tiêu thụ `asyncio.Queue` frame 20 ms.
Phần nặng (VAD, ASR, MT, TTS) chạy trong thread pool để không chặn event loop.
"""

from __future__ import annotations

import asyncio
import logging
import time
from typing import Callable

from ..config import Settings
from ..protocol import (
    ERR_PROVIDER_UNAVAILABLE,
    ERR_UNSUPPORTED_LANG,
    SAMPLE_RATE,
    asr_final,
    encode_pcm,
    error,
    metrics,
    mt_final,
    tts_chunk,
)
from ..adaptive.controller import AdaptiveController
from ..providers.base import ProviderSet, ProviderUnavailable
from .segmenter import Segmenter, Utterance

log = logging.getLogger(__name__)

Emit = Callable[[dict], None]
MetricCb = Callable[[dict], None]


class LaneWorker:
    def __init__(
        self,
        lane: str,
        session_id: str,
        src_lang: str,
        tgt_lang: str,
        providers: ProviderSet,
        settings: Settings,
        queue: "asyncio.Queue",
        emit: Emit,
        on_metric: MetricCb,
        on_utterance_done: Callable[[], None],
    ) -> None:
        self.lane = lane
        self.session_id = session_id
        self.src_lang = src_lang
        self.tgt_lang = tgt_lang
        self.providers = providers
        self.settings = settings
        self.queue = queue
        self.emit = emit
        self.on_metric = on_metric
        self.on_utterance_done = on_utterance_done
        self.segmenter = Segmenter(
            vad=providers.vad,
            hangover_ms=settings.vad_hangover_ms,
            min_speech_ms=settings.vad_min_speech_ms,
            max_utterance_ms=settings.vad_max_utterance_ms,
        )
        self._utterance_seq = 0
        # Bộ điều khiển tier riêng cho lane này; ngân sách lấy từ settings.
        self.adaptive = AdaptiveController(budget_ms=settings.budget_ms)

    async def run(self) -> None:
        loop = asyncio.get_running_loop()
        while True:
            frame = await self.queue.get()
            if frame is None:
                break
            try:
                pcm = frame.pcm_bytes()
            except Exception as exc:  # noqa: BLE001 - frame hỏng thì bỏ, không chết lane
                self.emit(error("BAD_MESSAGE", str(exc)))
                continue
            utterance = await loop.run_in_executor(None, self.segmenter.feed, pcm)
            if utterance is not None:
                await loop.run_in_executor(None, self.process, utterance)

    def flush(self) -> None:
        """Phát nốt cụm đang giữ khi phiên dừng."""
        utterance = self.segmenter.flush()
        if utterance is not None:
            self.process(utterance)

    # ------------------------------------------------------------------
    def process(self, utt: Utterance) -> None:
        self._utterance_seq += 1
        utterance_id = f"{self.lane}-{self._utterance_seq}"
        audio_ms = utt.duration_ms
        wall_start = time.perf_counter()

        try:
            asr_res = self.providers.asr.transcribe(utt.pcm, SAMPLE_RATE, self.src_lang or None)
        except ProviderUnavailable as exc:
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, str(exc)))
            return
        except Exception as exc:  # noqa: BLE001
            log.exception("asr lỗi")
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, f"ASR lỗi: {exc}"))
            return

        text = (asr_res.text or "").strip()
        if not text:
            return

        self.emit(
            asr_final(
                self.session_id,
                self.lane,
                utterance_id,
                text,
                asr_res.lang,
                asr_res.confidence,
                utt.t_start_ms,
                utt.t_end_ms,
                asr_res.elapsed_ms,
            )
        )

        if not self.providers.mt.supports(asr_res.lang, self.tgt_lang):
            self.emit(error(ERR_UNSUPPORTED_LANG, f"{asr_res.lang}->{self.tgt_lang} không hỗ trợ"))
            return

        try:
            mt_res = self.providers.mt.translate(text, asr_res.lang, self.tgt_lang)
        except ProviderUnavailable as exc:
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, str(exc)))
            return
        except Exception as exc:  # noqa: BLE001
            log.exception("mt lỗi")
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, f"MT lỗi: {exc}"))
            return

        if not (mt_res.text or "").strip():
            return

        self.emit(
            mt_final(
                self.session_id,
                self.lane,
                utterance_id,
                mt_res.text,
                asr_res.lang,
                self.tgt_lang,
                mt_res.elapsed_ms,
            )
        )

        try:
            tts_res = self.providers.tts.synthesize(mt_res.text, self.tgt_lang)
        except ProviderUnavailable as exc:
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, str(exc)))
            return
        except Exception as exc:  # noqa: BLE001
            log.exception("tts lỗi")
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, f"TTS lỗi: {exc}"))
            return

        out_audio_ms = max(1, len(tts_res.pcm) // 2 * 1000 // max(1, tts_res.sample_rate))
        e2e_ms = int((time.perf_counter() - wall_start) * 1000) + audio_ms
        rtf = e2e_ms / max(1, out_audio_ms)
        # Quan sát độ trễ thật rồi lấy tier hiện hành (fast/balanced/accurate).
        tier = self.adaptive.observe(e2e_ms, audio_ms)

        self.emit(
            tts_chunk(
                self.session_id,
                self.lane,
                utterance_id,
                0,
                tts_res.sample_rate,
                encode_pcm(tts_res.pcm),
                True,
                tts_res.voice_id,
            )
        )

        payload = metrics(
            self.session_id,
            utterance_id,
            asr_res.elapsed_ms,
            mt_res.elapsed_ms,
            tts_res.elapsed_ms,
            e2e_ms,
            rtf,
            tier,
        )
        payload["lane"] = self.lane
        self.emit(payload)
        self.on_metric(payload)
        self.on_utterance_done()