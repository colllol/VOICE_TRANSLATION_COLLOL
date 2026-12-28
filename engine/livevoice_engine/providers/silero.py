"""VAD Silero thật (gói ``silero-vad``, model JIT đi kèm gói — không cần mạng).

Ràng buộc của model: mỗi lần gọi phải đúng 512 sample @ 16 kHz (32 ms) và model
giữ trạng thái nội bộ giữa các chunk. Segmenter lại đẩy vào frame 20 ms
(320 sample), nên lớp này đệm sample rồi chạy model mỗi khi đủ 512 sample liên
tiếp; các frame lẻ trả lại quyết định của chunk gần nhất. Các block 512 sample
được cắt liên tục trong luồng (phần dư được giữ lại) nên trạng thái streaming
của model vẫn đúng. Độ trễ quyết định tối đa ~2 frame (40 ms); Segmenter bù lại
bằng pre-roll 2 frame ở đầu cụm.

``hangover_ms`` giữ nguyên quyết định "có tiếng nói" thêm một khoảng sau khi
xác suất tụt dưới ngưỡng để không cắt vụn giữa từ. Lưu ý Segmenter cũng áp
hangover riêng; khi chạy end-to-end hai lớp cộng lại.
"""

from __future__ import annotations

import logging

import numpy as np

from .base import ProviderUnavailable

CHUNK_SAMPLES = 512  # silero yêu cầu đúng 512 sample @ 16 kHz
FRAME_MS = 20


class SileroVad:
    name = "silero-vad"

    def __init__(
        self,
        threshold: float = 0.5,
        hangover_ms: int = 240,
        sample_rate: int = 16_000,
    ) -> None:
        if sample_rate != 16_000:
            raise ProviderUnavailable("silero-vad", f"chỉ hỗ trợ 16 kHz, nhận {sample_rate}")
        try:
            import torch
            from silero_vad import load_silero_vad
        except Exception as exc:
            raise ProviderUnavailable("silero-vad", f"thiếu gói silero-vad/torch: {exc}") from exc

        # torch >= 2.6 (và 2.16 không kèm vision) không còn torch.jit.load, nên
        # model .jit đi kèm silero-vad không nạp được. Gói có sẵn model ONNX
        # (onnxruntime) cho cùng thuật toán: thử JIT trước, lỗi thì rơi sang ONNX.
        self._onnx = False
        try:
            self._model = load_silero_vad()
        except Exception as jit_exc:
            try:
                self._model = load_silero_vad(onnx=True)
                self._onnx = True
                logging.getLogger(__name__).debug(
                    "Silero VAD dùng model ONNX (JIT không khả dụng: %s)", jit_exc
                )
            except Exception as exc:
                raise ProviderUnavailable(
                    "silero-vad",
                    f"không nạp được model (JIT: {jit_exc}; ONNX: {exc})",
                ) from exc

        self._torch = torch
        self.threshold = float(threshold)
        self.hangover_ms = max(0, int(hangover_ms))
        self.sample_rate = sample_rate
        self._hold_frames = max(1, self.hangover_ms // FRAME_MS) if self.hangover_ms else 0
        self._buf = np.zeros(0, dtype=np.float32)
        self._prob = 0.0
        self._speech = False
        self._hold = 0

    def fork(self) -> SileroVad:
        # Model JIT giữ trạng thái LSTM: không thể dùng chung qua hai chiều.
        return SileroVad(self.threshold, self.hangover_ms, self.sample_rate)

    def is_speech(self, pcm: bytes) -> bool:
        if not pcm:
            return self._speech
        samples = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
        self._buf = np.concatenate((self._buf, samples)) if self._buf.size else samples

        while self._buf.size >= CHUNK_SAMPLES:
            chunk = np.ascontiguousarray(self._buf[:CHUNK_SAMPLES])
            self._buf = self._buf[CHUNK_SAMPLES:]
            tensor = self._torch.from_numpy(chunk)
            self._prob = float(self._model(tensor, self.sample_rate).detach().item())

        if self._prob >= self.threshold:
            self._speech = True
            self._hold = self._hold_frames
        elif self._hold > 0:
            self._hold -= 1
            self._speech = True
        else:
            self._speech = False
        return self._speech

    def reset(self) -> None:
        self._buf = np.zeros(0, dtype=np.float32)
        self._prob = 0.0
        self._speech = False
        self._hold = 0
        try:
            self._model.reset_states()
        except Exception:
            logging.getLogger(__name__).debug('Không thể đặt lại VAD Silero', exc_info=True)
