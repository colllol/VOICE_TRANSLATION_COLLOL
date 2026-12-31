"""VAD Silero thật, chạy ONNX trực tiếp bằng numpy + onnxruntime (không cần torch).

Ràng buộc của model: mỗi lần gọi phải đúng 512 sample @ 16 kHz (32 ms) và model
giữ trạng thái nội bộ giữa các chunk. Segmenter đẩy frame 20 ms (320 sample),
nên lớp này đệm sample rồi chạy model mỗi khi đủ 512 sample liên tiếp; các frame
lẻ trả lại quyết định của chunk gần nhất. Các block 512 sample được cắt liên tục
trong luồng (phần dư được giữ lại) nên trạng thái streaming của model vẫn đúng.
Độ trễ quyết định tối đa ~2 frame (40 ms); Segmenter bù bằng pre-roll 2 frame.

Vì sao bỏ torch: trên Windows, `silero-vad 6.3` kéo `torch` (~566 MB, import
~2,06 s) dù chỉ dùng một vài phép tạo tensor để gọi `silero_vad.onnx`. Gọi
trực tiếp `onnxruntime.InferenceSession` với cùng ma trận state/context cho **0
khác biệt** trên 623 frame của 6 fixture (xem docs/QUALITY-REPORT.md) và giảm
thời gian xử lý VAD từ 28,1–36,3 ms xuống 18,4–23,9 ms (trung vị 5 lượt).
Đường torch JIT/ONNX vẫn giữ làm fallback cho môi trường không có onnxruntime.

``hangover_ms`` giữ nguyên quyết định "có tiếng nói" thêm một khoảng sau khi
xác suất tụt dưới ngưỡng để không cắt vụn giữa từ. Lưu ý Segmenter cũng áp
hangover riêng; khi chạy end-to-end hai lớp cộng lại.
"""

from __future__ import annotations

import importlib
import logging
from pathlib import Path

import numpy as np

from .base import ProviderUnavailable

CHUNK_SAMPLES = 512  # silero yêu cầu đúng 512 sample @ 16 kHz
CONTEXT_SAMPLES = 64
FRAME_MS = 20
SAMPLE_RATE = 16_000
ONNX_FILE = "silero_vad.onnx"
ONNX_SHA256 = "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31"

log = logging.getLogger(__name__)


class _OnnxModel:
    """State LSTM của Silero ONNX, thuần numpy + onnxruntime."""

    def __init__(self, path: str | Path) -> None:
        try:
            import onnxruntime as ort
        except Exception as exc:  # noqa: BLE001
            raise ProviderUnavailable("silero-vad", f"thiếu onnxruntime: {exc}") from exc
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 1
        opts.inter_op_num_threads = 1
        self._session = ort.InferenceSession(
            str(path), sess_options=opts, providers=["CPUExecutionProvider"]
        )
        self._sr = np.array(SAMPLE_RATE, dtype="int64")
        self.reset_states()

    def reset_states(self) -> None:
        self._state = np.zeros((2, 1, 128), dtype=np.float32)
        self._context = np.zeros((1, CONTEXT_SAMPLES), dtype=np.float32)

    def __call__(self, chunk: np.ndarray) -> float:
        x = np.concatenate((self._context, chunk.reshape(1, -1)), axis=1)
        out, self._state = self._session.run(
            None, {"input": x, "state": self._state, "sr": self._sr}
        )
        self._context = x[:, -CONTEXT_SAMPLES:]
        return float(out[0, 0])


def _find_onnx() -> Path:
    """Ưu tiên asset đã pin SHA-256 trong thư mục model; rồi tới gói silero_vad."""
    import os

    candidates: list[Path] = []
    env = os.environ.get("LV_VAD_ONNX", "").strip()
    if env:
        candidates.append(Path(env))
    here = Path(__file__).resolve().parent
    candidates.extend(
        [
            here.parent.parent.parent / "models" / "windows-v3" / "vad" / ONNX_FILE,
            here.parent.parent.parent / "models" / "livevoice-v3" / "vad" / ONNX_FILE,
        ]
    )
    # Dò gói silero_vad (nếu có) bằng find_spec: không import gói, vì
    # silero_vad/__init__.py kéo torch và như vậy mất luôn lợi ích bỏ torch.
    try:
        import importlib.util

        spec = importlib.util.find_spec("silero_vad")
        if spec and spec.submodule_search_locations:
            for base in spec.submodule_search_locations:
                candidates.append(Path(base) / "data" / ONNX_FILE)
    except Exception:  # noqa: BLE001 - gói có thể nằm ở đường khác
        pass
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    raise ProviderUnavailable("silero-vad", f"không tìm thấy {ONNX_FILE}")


class SileroVad:
    name = "silero-vad"

    def __init__(
        self,
        threshold: float = 0.5,
        hangover_ms: int = 240,
        sample_rate: int = 16_000,
        *,
        allow_onnx: bool = True,
    ) -> None:
        if sample_rate != SAMPLE_RATE:
            raise ProviderUnavailable("silero-vad", f"chỉ hỗ trợ 16 kHz, nhận {sample_rate}")

        self._onnx = True
        self._torch = None
        onnx_path = _find_onnx() if allow_onnx else None
        if onnx_path is not None:
            self._model = _OnnxModel(onnx_path)
        else:
            # Đường torch (dự phòng): dùng khi không có asset ONNX riêng.
            try:
                torch = importlib.import_module("torch")
                silero_vad = importlib.import_module("silero_vad")
            except Exception as torch_exc:  # noqa: BLE001
                raise ProviderUnavailable(
                    "silero-vad",
                    f"không nạp được ONNX lẫn torch: {torch_exc}",
                ) from torch_exc
            try:
                self._model = silero_vad.load_silero_vad()
            except Exception as jit_exc:
                try:
                    self._model = silero_vad.load_silero_vad(onnx=True)
                except Exception as exc:
                    raise ProviderUnavailable(
                        "silero-vad",
                        f"không nạp được model (JIT: {jit_exc}; ONNX: {exc})",
                    ) from exc
            self._torch = torch
            self._onnx = False

        self.threshold = float(threshold)
        self.hangover_ms = max(0, int(hangover_ms))
        self.sample_rate = sample_rate
        self._hold_frames = max(1, self.hangover_ms // FRAME_MS) if self.hangover_ms else 0
        self._buf = np.zeros(0, dtype=np.float32)
        self._prob = 0.0
        self._speech = False
        self._hold = 0

    def fork(self) -> SileroVad:
        # Model giữ trạng thái LSTM: không thể dùng chung qua hai chiều.
        other = SileroVad(
            self.threshold, self.hangover_ms, self.sample_rate, allow_onnx=self._onnx
        )
        if not self._onnx:
            other._model = self._model  # torch model: shared stateless weights
        return other

    def is_speech(self, pcm: bytes) -> bool:
        if not pcm:
            return self._speech
        samples = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
        self._buf = np.concatenate((self._buf, samples)) if self._buf.size else samples

        while self._buf.size >= CHUNK_SAMPLES:
            chunk = np.ascontiguousarray(self._buf[:CHUNK_SAMPLES])
            self._buf = self._buf[CHUNK_SAMPLES:]
            if self._onnx:
                self._prob = self._model(chunk)
            else:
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
            log.debug("Không thể đặt lại VAD Silero", exc_info=True)
