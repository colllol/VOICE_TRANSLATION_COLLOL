"""Cắt cụm nói từ luồng frame 20 ms dựa trên VAD."""

from __future__ import annotations

from dataclasses import dataclass

from ..providers.base import Vad

FRAME_MS = 20


@dataclass(slots=True)
class Utterance:
    pcm: bytes
    t_start_ms: int
    t_end_ms: int
    frames: int

    @property
    def duration_ms(self) -> int:
        return self.t_end_ms - self.t_start_ms


class Segmenter:
    """Máy trạng thái: im lặng -> nói -> hangover -> phát cụm."""

    def __init__(
        self,
        vad: Vad,
        hangover_ms: int = 400,
        min_speech_ms: int = 200,
        max_utterance_ms: int = 12_000,
        pre_roll_frames: int = 2,
        short_boost_ms: int = 0,
        short_window_ms: int = 1200,
    ) -> None:
        self.vad = vad
        self.hangover_frames = max(1, hangover_ms // FRAME_MS)
        self.min_speech_frames = max(1, min_speech_ms // FRAME_MS)
        self.max_frames = max(1, max_utterance_ms // FRAME_MS)
        self.pre_roll_frames = pre_roll_frames
        # Chống chặt giữa câu: khi cụm còn ngắn, người nói rất dễ ngừng lấy hơi ở giữa
        # ("Xin chào, | bạn có nghe rõ tôi không?") và hangover thường chỉ 400 ms nên
        # cắt ngay đó. Cụm ngắn bị cắt là cụm whisper hay bịa nhất — đo trên `vi_01`:
        # cắt ở 1,00 s thì ra `tranh chào và hẹn gặp lại.`, nối cả câu thì ra đúng.
        # Vì vậy cụm chưa dài tới `short_window_ms` phải im lặng lâu hơn mới được chốt.
        # Cụm đã dài thì vẫn dùng hangover thường, không tốn thêm độ trễ.
        self.short_window_frames = max(0, short_window_ms // FRAME_MS)
        self.short_boost_frames = max(self.hangover_frames, short_boost_ms // FRAME_MS)
        self._pre: list[bytes] = []
        self._buf: list[bytes] = []
        self._speech_frames = 0
        self._silence_run = 0
        self._clock_ms = 0
        self._start_ms = 0

    def _required_silence_frames(self) -> int:
        if self.short_boost_frames <= self.hangover_frames:
            return self.hangover_frames
        if self._speech_frames < self.short_window_frames:
            return self.short_boost_frames
        return self.hangover_frames

    @property
    def active_frames(self) -> int:
        return len(self._buf)

    def stream_start(self) -> bytes:
        """Lấy đúng phần pre-roll và frame đầu mà VAD đã chọn cho cụm này."""
        return b"".join(self._buf)

    def reset(self) -> None:
        self._pre.clear()
        self._buf.clear()
        self._speech_frames = 0
        self._silence_run = 0
        self._clock_ms = 0
        self._start_ms = 0
        self.vad.reset()

    def feed(self, pcm: bytes) -> Utterance | None:
        """Nhận một frame 20 ms, trả cụm nói nếu vừa kết thúc."""
        self._clock_ms += FRAME_MS
        active = bool(self._buf)
        speech = self.vad.is_speech(pcm)

        if not active:
            if speech:
                self._buf.extend(self._pre)
                self._pre.clear()
                self._buf.append(pcm)
                self._speech_frames = 1
                self._silence_run = 0
                self._start_ms = self._clock_ms - FRAME_MS * (len(self._buf) - 1)
            else:
                self._pre.append(pcm)
                if len(self._pre) > self.pre_roll_frames:
                    self._pre.pop(0)
            return None

        self._buf.append(pcm)
        if speech:
            self._speech_frames += 1
            self._silence_run = 0
        else:
            self._silence_run += 1

        too_long = len(self._buf) >= self.max_frames
        ended = self._silence_run >= self._required_silence_frames()
        if not (ended or too_long):
            return None

        utterance = self._flush()
        if utterance is None:
            return None
        return utterance

    def flush(self) -> Utterance | None:
        """Kết thúc phiên: phát nốt cụm đang giữ."""
        return self._flush()

    def _flush(self) -> Utterance | None:
        buf, speech_frames = self._buf, self._speech_frames
        self._buf = []
        self._speech_frames = 0
        self._silence_run = 0
        self._pre = []
        if not buf or speech_frames < self.min_speech_frames:
            return None
        duration = FRAME_MS * len(buf)
        end = self._start_ms + duration
        return Utterance(
            pcm=b"".join(buf),
            t_start_ms=self._start_ms,
            t_end_ms=end,
            frames=len(buf),
        )
