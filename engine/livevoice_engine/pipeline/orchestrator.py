"""Pipeline một lane: Segmenter -> ASR -> MT -> TTS.

Mỗi lane có một `LaneWorker` riêng, tiêu thụ `asyncio.Queue` frame 20 ms.
Phần nặng (VAD, ASR, MT, TTS) chạy trong thread pool để không chặn event loop.

Nếu cấu hình audio-LLM (``ProviderSet.hear`` khác ``None``), mỗi cụm nói được
gửi một request trả thẳng source + translation + lang; lỗi hoặc thiếu trường
thì tự động rơi về đường ASR -> MT -> TTS vốn có.
"""

from __future__ import annotations

import asyncio
import logging
import threading
import time
from collections.abc import Callable
from copy import deepcopy

from ..adaptive.controller import AdaptiveController
from ..config import Settings
from ..protocol import (
    ERR_PROVIDER_UNAVAILABLE,
    ERR_UNSUPPORTED_LANG,
    SAMPLE_RATE,
    asr_final,
    asr_partial,
    encode_pcm,
    error,
    metrics,
    mt_final,
    mt_partial,
    tts_chunk,
)
from ..providers.base import AsrResult, MtResult, ProviderSet, ProviderUnavailable
from .incremental import Draft, Glossary, mt_input, restore_time, risk
from .partial import appended_text, committed_text, has_energy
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
        queue: asyncio.Queue,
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
        fork = getattr(providers.vad, 'fork', None)
        self.segmenter = Segmenter(
            vad=fork() if fork else deepcopy(providers.vad),
            hangover_ms=settings.vad_hangover_ms,
            min_speech_ms=settings.vad_min_speech_ms,
            max_utterance_ms=settings.vad_max_utterance_ms,
            pre_roll_frames=max(0, settings.vad_pre_roll_ms // 20),
            short_boost_ms=settings.vad_short_boost_ms,
            short_window_ms=settings.vad_short_window_ms,
        )
        self._utterance_seq = 0
        # Bộ điều khiển tier riêng cho lane này; ngân sách lấy từ settings.
        self.adaptive = AdaptiveController(budget_ms=settings.budget_ms)

        # --- chữ tạm (partial) -------------------------------------------
        # `_partial_gen` tăng mỗi lần câu bị chốt hoặc bắt đầu lại: một lượt giải mã
        # đang chạy dở khi câu kết thúc phải **bị bỏ**, nếu không chữ tạm của câu cũ
        # sẽ hiện đè lên bản dịch cuối của câu mới.
        self._partial_buf = bytearray()
        self._partial_task: asyncio.Task | None = None
        self._partial_last_dispatch = 0.0
        self._partial_prev = ""
        self._partial_stable = ""
        self._partial_gen = 0
        # OPUS-MT/Marian giữ session ONNX dùng chung; gọi translate từ hai thread
        # (partial và bản cuối) cùng lúc là tranh tài nguyên không an toàn.
        self._mt_lock = threading.Lock()
        self.glossary = Glossary(settings.glossary_path)
        self.native = None
        self._speech = None
        self._draft = Draft(self)
        self._live_asr: AsrResult | None = None
        self._live_mt: MtResult | None = None
        self._aborted = threading.Event()
        self._closed_at: float | None = None
        if settings.streaming and src_lang in {'vi', 'en'}:
            try:
                from ..providers.moonshine_asr import MoonshineAsr
                self.native = MoonshineAsr()
            except Exception as exc:  # noqa: BLE001 - giữ ASR nền khi SDK tuỳ chọn lỗi
                log.warning('ASR streaming chưa sẵn sàng (%s), dùng ASR nền', type(exc).__name__)

    def abort(self):
        self._aborted.set()
        self._reset_partial()
        self._draft.discard()

    async def _discard_stream(self):
        speech, self._speech = self._speech, None
        self._draft.discard()
        self._draft = Draft(self)
        if speech is not None:
            try:
                await asyncio.to_thread(speech.close)
            except Exception:  # noqa: BLE001 - SDK đã đóng không chặn dọn phiên
                log.warning('Không thể giải phóng luồng ASR')

    async def _stream_step(self, pcm, utt):
        if self.native is None:
            return
        count = self.segmenter.active_frames
        if not count and utt is None:
            if self._speech is not None:
                await self._discard_stream()  # VAD loại cụm quá ngắn
            return
        try:
            if self._speech is None:
                self._speech = await asyncio.to_thread(self.native.open_stream, self.src_lang)
                pcm = self.segmenter.stream_start() if count else utt.pcm
            partial = await asyncio.to_thread(self._speech.feed, pcm)
            if utt is None:
                self._draft.observe(partial or '', count)
                return
            final = await asyncio.to_thread(self._speech.finish)
            if final.text.strip() and final.lang == self.src_lang:
                self._live_asr = final
                self._live_mt = await self._draft.finish(final.text.strip())
        except Exception as exc:  # noqa: BLE001 - chuyển ASR nền khi SDK lỗi giữa câu
            self.native = None
            log.warning('Tắt ASR streaming cho lane %s (%s), dùng ASR nền', self.lane, type(exc).__name__)
        if utt is not None or self.native is None:
            await self._discard_stream()

    async def run(self) -> None:
        try:
            await self._consume()
        finally:
            await self._discard_stream()
            self._reset_partial()
            if self._partial_task and not self._partial_task.done():
                self._partial_task.cancel()

    async def _consume(self) -> None:
        loop = asyncio.get_running_loop()
        while True:
            frame = await self.queue.get()
            if frame is None or self._aborted.is_set():
                break
            try:
                pcm = frame.pcm_bytes()
            except Exception as exc:  # noqa: BLE001 - frame hỏng thì bỏ, không chết lane
                self.emit(error("BAD_MESSAGE", str(exc)))
                continue
            if self.native is None:
                self._feed_partial(loop, pcm)
            utterance = await loop.run_in_executor(None, self.segmenter.feed, pcm)
            if utterance is not None:
                self._closed_at = time.perf_counter()
            if self.native is not None:
                await self._stream_step(pcm, utterance)
            if utterance is not None:
                self._reset_partial()
                try:
                    if not self._aborted.is_set():
                        await loop.run_in_executor(None, self.process, utterance)
                finally:
                    self._live_asr = self._live_mt = None

    # ------------------------------------------------------------------
    # Chữ tạm: giải mã phần đã nói trong lúc người kia vẫn đang nói.
    # ------------------------------------------------------------------
    def _feed_partial(self, loop: asyncio.AbstractEventLoop, pcm: bytes) -> None:
        """Gom frame và gửi một lượt giải mã tạm khi đủ điều kiện.

        Không bao giờ chờ ở đây: nếu lượt trước chưa xong thì bỏ lượt này. Chờ sẽ
        đẩy độ trễ của cả lane, mà mục tiêu của partial là **giảm** độ trễ.
        """
        if not self.settings.partial_enabled or self.providers.asr_partial is None:
            return
        self._partial_buf.extend(pcm)
        cap = max(1, self.settings.partial_max_window_ms) * 32  # 16 kHz s16 = 32 B/ms
        if len(self._partial_buf) > cap:
            del self._partial_buf[: len(self._partial_buf) - cap]
        if self._partial_task is not None and not self._partial_task.done():
            return
        if len(self._partial_buf) // 32 < self.settings.partial_min_ms:
            return
        now = time.monotonic()
        if (now - self._partial_last_dispatch) * 1000 < self.settings.partial_interval_ms:
            return
        snapshot = bytes(self._partial_buf)
        if not has_energy(snapshot):
            return
        self._partial_last_dispatch = now
        self._partial_gen += 1
        gen = self._partial_gen
        self._partial_task = loop.create_task(
            self._partial_pass(snapshot, f"{self.lane}-p{gen}", gen)
        )

    async def _partial_pass(self, pcm: bytes, utterance_id: str, gen: int) -> None:
        loop = asyncio.get_running_loop()
        t_pass = time.perf_counter()
        asr = self.providers.asr_partial
        if asr is None:
            return
        words_fn = getattr(asr, "transcribe_words", None)
        if words_fn is None:
            return
        audio_ms = len(pcm) // 32
        try:
            words, lang = await loop.run_in_executor(
                None, words_fn, pcm, SAMPLE_RATE, self.src_lang or None
            )
        except Exception:
            log.debug("partial asr lỗi", exc_info=True)
            return
        if gen != self._partial_gen:
            log.info("partial bỏ: câu đã chốt trong lúc giải mã (audioMs=%d)", audio_ms)
            return  # câu đã chốt trong lúc giải mã
        text = committed_text(words, audio_ms, self.settings.partial_lag_ms, self._partial_stable)
        delta = appended_text(self._partial_stable, text)
        log.debug("partial pass audioMs=%d", audio_ms)
        if not delta:
            return
        self._partial_stable = text
        self.emit(asr_partial(self.session_id, self.lane, utterance_id, text, lang))

        if not self.providers.mt.supports(lang, self.tgt_lang):
            return
        try:
            # Dịch cả chuỗi đã chốt chứ không chỉ phần mới: MT không ghép được từng
            # mẩu rời mà cần cả câu làm ngữ cảnh. Phần chữ mới hiện ra nhờ so sánh
            # bản dịch với bản dịch trước đó.
            mt_res = await loop.run_in_executor(
                None, self._translate_locked, text, lang, self.tgt_lang
            )
        except Exception:
            log.debug("partial mt lỗi", exc_info=True)
            return
        if gen != self._partial_gen:
            return
        out = (mt_res.text or "").strip()
        if not out:
            return
        payload = mt_partial(
            self.session_id,
            self.lane,
            utterance_id,
            out,
            text,
            lang,
            self.tgt_lang,
            mt_res.elapsed_ms,
        )
        # Thời gian của cả lượt tạm (ASR + MT) — con số nói đúng "trễ bao lâu kể từ
        # lúc từ vừa rồi được nói xong", tách khỏi asrMs/mtMs của bản cuối.
        payload["partialMs"] = int((time.perf_counter() - t_pass) * 1000)
        payload["partialAudioMs"] = audio_ms
        self.emit(payload)

    def _translate_locked(self, text: str, src_lang: str, tgt_lang: str):
        with self._mt_lock:
            normalized = mt_input(text, src_lang) if self.settings.streaming else text
            res = self.providers.mt.translate(normalized, src_lang, tgt_lang)
            out = self.glossary.apply(text, res.text, src_lang, tgt_lang)
            if self.settings.streaming and (src_lang, tgt_lang) == ('en', 'vi'):
                out = restore_time(normalized, out)
            return MtResult(out, src_lang, tgt_lang, res.elapsed_ms)

    def _reset_partial(self) -> None:
        self._partial_gen += 1
        self._partial_buf.clear()
        self._partial_prev = ""
        self._partial_stable = ""
        self._partial_last_dispatch = 0.0

    def flush(self) -> None:
        """Phát nốt cụm đang giữ khi phiên dừng."""
        self._reset_partial()
        utterance = self.segmenter.flush()
        if utterance is not None:
            self.process(utterance)

    # ------------------------------------------------------------------
    def process(self, utt: Utterance) -> None:
        self._utterance_seq += 1
        utterance_id = f"{self.lane}-{self._utterance_seq}"
        audio_ms = utt.duration_ms
        wall_start = self._closed_at or time.perf_counter()
        self._closed_at = None

        result = self._run_asr_mt(utt, utterance_id)
        if result is None:
            return
        tgt_text, asr_ms, mt_ms, hear_ms = result

        first_ms = None
        seq = 0
        duration = 0.0
        start = time.perf_counter()
        streaming = getattr(self.providers.tts, 'stream', None)
        voice = ''
        if self.lane == 'out':
            voice = self.settings.tts_voice_out or self.settings.tts_voice
        else:
            voice = self.settings.tts_voice
        voice = (voice or '').strip() or None
        try:
            if self._aborted.is_set():
                return
            if voice and streaming:
                parts = streaming(tgt_text, self.tgt_lang, voice)
            elif voice:
                parts = (self.providers.tts.synthesize(tgt_text, self.tgt_lang, voice),)
            else:
                parts = (streaming(tgt_text, self.tgt_lang) if streaming else
                         (self.providers.tts.synthesize(tgt_text, self.tgt_lang),))
            for part in parts:
                if not part.pcm:
                    continue
                if len(part.pcm) % 2 or not 8000 <= part.sample_rate <= 48000:
                    raise ValueError('PCM16 không hợp lệ')
                # Cắt gói truyền tải 80 ms; không đợi suy luận cụm tiếp theo.
                step = (part.sample_rate * 80 // 1000) * 2 if streaming else len(part.pcm)
                duration += len(part.pcm) * 500 / part.sample_rate
                for offset in range(0, len(part.pcm), step):
                    if self._aborted.is_set():
                        return
                    if first_ms is None:
                        first_ms = int(1000 * (time.perf_counter() - wall_start))
                    self.emit(tts_chunk(self.session_id, self.lane, utterance_id, seq, part.sample_rate,
                                        encode_pcm(part.pcm[offset:offset + step]), not streaming, part.voice_id))
                    seq += 1
            if not seq:
                raise ValueError('TTS không sinh PCM')
            if streaming:
                self.emit(tts_chunk(self.session_id, self.lane, utterance_id, seq,
                                    part.sample_rate, '', True, part.voice_id))
            tts_ms = int((time.perf_counter() - start) * 1000) if streaming else part.elapsed_ms
        except ProviderUnavailable as exc:
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, str(exc)))
            return
        except Exception as exc:
            log.exception("tts lỗi")
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, f"TTS lỗi: {exc}"))
            return

        out_audio_ms = max(1, int(duration))
        e2e_ms = int((time.perf_counter() - wall_start) * 1000) + audio_ms
        rtf = e2e_ms / max(1, out_audio_ms)
        # Quan sát độ trễ thật rồi lấy tier hiện hành (fast/balanced/accurate).
        tier = self.adaptive.observe(e2e_ms, audio_ms)

        payload = metrics(
            self.session_id,
            utterance_id,
            asr_ms,
            mt_ms,
            tts_ms,
            e2e_ms,
            rtf,
            tier,
        )
        payload["lane"] = self.lane
        payload["firstPcmMs"] = first_ms  # từ khi đóng VAD, chưa qua mạng/loa
        payload["mtReused"] = self._live_mt is not None
        payload["streamAsr"] = self._live_asr is not None
        if hear_ms:
            # Một request audio-LLM làm cả nhận dạng lẫn dịch: asrMs đã là
            # thời gian của request đó, mtMs = 0. Ghi thêm để đọc log không nhầm.
            payload["hearMs"] = hear_ms
            payload["provider"] = self.providers.hear.name if self.providers.hear else ""
        self.emit(payload)
        self.on_metric(payload)
        self.on_utterance_done()

    # ------------------------------------------------------------------
    def _run_asr_mt(self, utt: Utterance, utterance_id: str) -> tuple[str, int, int, int] | None:
        """Emit asr.final/mt.final và trả ``(tgt_text, asr_ms, mt_ms, hear_ms)``.

        Trả ``None`` khi đã phát lỗi hoặc kết quả rỗng (không còn gì để TTS).
        Đường audio-LLM chỉ được dùng khi nó trả đủ source + translation;
        mọi lỗi/thiếu trường đều rơi về ASR -> MT như trước.
        """
        if self.providers.hear is not None:
            heard = self._try_hear(utt, utterance_id)
            if heard is not None:
                return heard

        try:
            asr_res = self._live_asr or self.providers.asr.transcribe(utt.pcm, SAMPLE_RATE, self.src_lang or None)
        except ProviderUnavailable as exc:
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, str(exc)))
            return None
        except Exception as exc:
            log.exception("asr lỗi")
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, f"ASR lỗi: {exc}"))
            return None

        text = (asr_res.text or "").strip()
        if not text:
            return None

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
            return None

        try:
            mt_res = self._live_mt or self._translate_locked(text, asr_res.lang, self.tgt_lang)
        except ProviderUnavailable as exc:
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, str(exc)))
            return None
        except Exception as exc:
            log.exception("mt lỗi")
            self.emit(error(ERR_PROVIDER_UNAVAILABLE, f"MT lỗi: {exc}"))
            return None

        if not (mt_res.text or "").strip():
            return None

        reason = ''
        if self.settings.streaming and self.settings.guard_voice:
            reason = risk(text, mt_res.text, asr_res.lang, self.tgt_lang)
        caption = mt_final(self.session_id, self.lane, utterance_id, mt_res.text,
                           asr_res.lang, self.tgt_lang, mt_res.elapsed_ms)
        if reason:
            caption['speechSuppressed'] = reason
        self.emit(caption)
        if reason:
            # Đây không phải lỗi WS. Không tự ngắt cả phiên chỉ vì một câu cần kiểm tra.
            self.on_utterance_done()
            return None
        return mt_res.text, asr_res.elapsed_ms, mt_res.elapsed_ms, 0

    # ------------------------------------------------------------------
    def _try_hear(self, utt: Utterance, utterance_id: str) -> tuple[str, int, int, int] | None:
        """Một request cho cả cụm; lỗi/thiếu trường -> ``None`` để hạ cấp.

        Không phát `error` ở đây: đường dự phòng vẫn chạy được nên người dùng
        không nên thấy lỗi chỉ vì audio-LLM tạm thời không phản hồi.
        """
        hear = self.providers.hear
        assert hear is not None
        try:
            heard = hear.hear(utt.pcm, SAMPLE_RATE, self.src_lang or None, self.tgt_lang)
        except ProviderUnavailable as exc:
            log.warning("audio LLM không khả dụng, dùng asr->mt: %s", exc)
            return None
        except Exception as exc:  # noqa: BLE001 - provider lạ không được giết lane
            log.warning("audio LLM lỗi, dùng asr->mt: %s", exc)
            return None

        src_text = (heard.source or "").strip()
        tgt_text = (heard.translation or "").strip()
        if not src_text or not tgt_text:
            log.warning("audio LLM trả thiếu source/translation, dùng asr->mt")
            return None

        self.emit(
            asr_final(
                self.session_id,
                self.lane,
                utterance_id,
                src_text,
                heard.lang,
                0.0,  # audio-LLM không trả confidence; 0 = chưa đo
                utt.t_start_ms,
                utt.t_end_ms,
                heard.elapsed_ms,
            )
        )
        self.emit(
            mt_final(
                self.session_id,
                self.lane,
                utterance_id,
                tgt_text,
                heard.lang,
                self.tgt_lang,
                0,  # không có lời gọi MT riêng
            )
        )
        return tgt_text, heard.elapsed_ms, 0, heard.elapsed_ms