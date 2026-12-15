"""ASR Moonshine cục bộ; mỗi cụm dùng một Stream, không phát lại PCM cũ.

LV_MOONSHINE_VI và LV_MOONSHINE_EN trỏ tới thư mục chứa streaming_config.json
mà moonshine-voice trả về. Chỉ nạp khi mở luồng, không gọi API tải model.
"""

from __future__ import annotations

import json
import os
import struct
from importlib import import_module
from pathlib import Path
from threading import RLock
from time import perf_counter
from typing import Any

from ..langs import normalize
from .base import AsrResult, ProviderUnavailable

_SAMPLE_RATE = 16_000
_INTERVAL = 0.25
_COMPONENTS = (
    "adapter.ort",
    "cross_kv.ort",
    "decoder_kv.ort",
    "encoder.ort",
    "frontend.model.ort",
    "frontend.weights.ort",
    "tokenizer.bin",
)
# Các cấu hình streaming chính thức của moonshine-voice 0.1.6. Tên thư mục
# sau khi sao chép không nhất thiết chứa kiến trúc; EN mặc định là Medium.
_ARCH = {
    ("vi", 320, 12288): "TINY_STREAMING",
    ("en", 320, 32768): "TINY_STREAMING",
    ("en", 620, 32768): "SMALL_STREAMING",
    ("en", 768, 32768): "MEDIUM_STREAMING",
}


def _load_model(path: Path, lang: str) -> Any:
    config = json.loads((path / "streaming_config.json").read_text(encoding="utf-8"))
    arch = _ARCH.get((lang, config["encoder_dim"], config["vocab_size"]))
    if not arch:
        raise ValueError(f"Cấu hình streaming không tương thích với {lang}")
    for filename in _COMPONENTS:
        component = path / filename
        if not component.is_file() or not component.stat().st_size:
            raise ValueError(f"Thiếu hoặc rỗng: {filename}")
    sdk = import_module("moonshine_voice")
    return sdk.Transcriber(
        model_path=str(path),
        model_arch=getattr(sdk.ModelArch, arch),
        update_interval=_INTERVAL,
        # Cả SDK Python và bộ giải mã C++ đều có ngưỡng riêng. Không cần
        # sao chép ngược toàn bộ audio của từng dòng khi chỉ lấy văn bản.
        options={"transcription_interval": _INTERVAL, "return_audio_data": "false"},
    )


class MoonshineAsr:
    name = "moonshine"

    def __init__(self) -> None:
        # Vùng nhớ transcript chỉ hợp lệ tới lần gọi kế tiếp trên cùng model.
        # Khoá cả bước đọc kết quả, nhưng không bắt hai ngôn ngữ chờ nhau.
        self._locks = {lang: RLock() for lang in ("vi", "en")}
        self._models: dict[str, tuple[Path, Any]] = {}

    def open_stream(self, lang: str) -> _MoonshineStream:
        code = normalize(lang)
        if code not in self._locks:
            raise ProviderUnavailable(self.name, f"Không hỗ trợ ngôn ngữ {lang!r}")
        env = f"LV_MOONSHINE_{code.upper()}"
        folder = os.getenv(env, "").strip()
        if not folder or not Path(folder).is_dir():
            raise ProviderUnavailable(self.name, f"{env} chưa trỏ đến thư mục model")
        path = Path(folder).resolve()
        lock = self._locks[code]
        with lock:
            cached = self._models.get(code)
            if cached is None or cached[0] != path:
                try:
                    self._models[code] = (path, _load_model(path, code))
                except Exception as exc:  # Lỗi cấu hình, import hoặc nạp DLL/model.
                    raise ProviderUnavailable(self.name, f"{env}: {exc}") from exc
            model = self._models[code][1]
            return _MoonshineStream(model.create_stream(), code, lock)

    def close(self) -> None:
        # Stream của SDK giữ tham chiếu đến Transcriber. Bỏ cache để SDK giải
        # phóng model khi luồng cuối cùng đóng, không huỷ handle đang dùng.
        for code, lock in self._locks.items():
            with lock:
                self._models.pop(code, None)


class _MoonshineStream:
    def __init__(self, native: Any, lang: str, lock: RLock) -> None:
        self._native = native
        self._lang = lang
        self._lock = lock
        self._lines: dict[int, str] = {}
        self._elapsed = 0.0
        self._error: Exception | None = None
        try:
            native.add_listener(self._on_event)
            native.start()
            self._check_error()
        except Exception:
            self.close()
            raise

    def _on_event(self, event: Any) -> None:
        # Nhiều sự kiện có thể cập nhật cùng một dòng. Giữ thứ tự xuất hiện,
        # không sắp xếp theo ID ngẫu nhiên và không cộng dồn các bản nháp.
        if event.line is None:
            # SDK bắt ngoại lệ trong listener và cả lỗi giải mã lúc stop().
            # Chuyển lỗi ra ngoài callback để lane có thể dùng ASR dự phòng.
            self._error = event.error
        else:
            self._lines[event.line.line_id] = event.line.text.strip()

    def _check_error(self) -> None:
        if self._error is not None:
            raise RuntimeError(f"Moonshine: {self._error}") from self._error

    def _active(self) -> Any:
        if self._native is None:
            raise RuntimeError("Luồng Moonshine đã đóng")
        return self._native

    def feed(self, pcm: bytes) -> str:
        with self._lock:
            native = self._active()
            if len(pcm) % 2:
                raise ValueError("PCM16 phải có số byte chẵn")
            start = perf_counter()
            if pcm:
                samples = [v / 32768.0 for (v,) in struct.iter_unpack("<h", pcm)]
                try:
                    native.add_audio(samples, _SAMPLE_RATE)
                    self._check_error()
                except Exception:
                    self.close()
                    raise
            self._elapsed += perf_counter() - start
            return " ".join(filter(None, self._lines.values()))

    def finish(self) -> AsrResult:
        with self._lock:
            start = perf_counter()
            try:
                # stop() tự giải mã nốt đuôi và trả toàn văn, kể cả dòng đã chốt.
                transcript = self._active().stop()
                self._check_error()
                if transcript is None:
                    raise RuntimeError("Moonshine không trả kết quả cuối")
                text = " ".join(
                    filter(None, (line.text.strip() for line in transcript.lines))
                )
                # Chỉ tính thời gian xử lý, không tính khoảng đợi giữa các frame.
                # Không bật mốc thời gian từng từ nên để confidence mặc định (chưa đo).
                elapsed = self._elapsed + (perf_counter() - start)
                return AsrResult(
                    text=text, lang=self._lang, elapsed_ms=round(elapsed * 1000)
                )
            finally:
                self.close()

    def close(self) -> None:
        with self._lock:
            if self._native is not None:
                native, self._native = self._native, None
                native.close()
