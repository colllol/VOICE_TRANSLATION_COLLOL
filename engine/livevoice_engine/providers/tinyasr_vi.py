"""ASR tiếng Việt bằng tinyasr (Rust, INT4) qua DLL C API.

tinyasr là thư viện Rust mã Apache-2.0 (https://github.com/dkaraush/tinyasr)
cung cấp C API (`tinyasr_load_file` / `tinyasr_file_*`). Provider này nạp
`tinyasr.dll` (hoặc `.so`/`.dylib` trên nền tảng khác) bằng `ctypes`, trích
text từ JSON mà API trả về. Chỉ phục vụ tiếng Việt: model `.tzf` chứa mã
ngôn ngữ `vi`; mọi ngôn ngữ khác để router rơi về faster-whisper.

Lý do chọn: trên 10 câu giọng mic thật (người đọc thật, 2026-12-30) tinyasr
đạt CER trung bình 0,1389 / median 590 ms so với 0,2680 / 570 ms của
`asr-pho-tiny` hiện hành — giảm 48,2% CER tương đối, vượt ngưỡng 30% trong
kế hoạch. Không đổi mặc định đóng gói: provider này chỉ bật khi cấu hình
tường minh (`LV_ASR_VI_TINYASR_DLL` và `LV_ASR_VI_TINYASR_MODEL`), để bản
đã phát hành không đổi hành vi cho tới khi có phép đo rộng hơn.

Lỗi nạp DLL/model được ném `ProviderUnavailable` để registry/route rơi về
faster-whisper thay vì chết phiên. Giống `FasterWhisperAsr`, lớp này không
cần `transcribe_words`: router có thể rơi về model chung cho chữ tạm.
"""

from __future__ import annotations

import ctypes
import json
import os
import time
from pathlib import Path

from .base import AsrResult, ProviderUnavailable
from .whisper import TARGET_RATE, pcm_to_float

_DEFAULT_DLL_CANDIDATES = (
    "tinyasr.dll",
    "tinyasr.so",
    "libtinyasr.so",
    "libtinyasr.dylib",
)


def _resolve_dll(explicit: str) -> str | None:
    if explicit:
        return explicit
    env = os.environ.get("LV_ASR_VI_TINYASR_DLL", "").strip()
    if env:
        return env
    for cand in _DEFAULT_DLL_CANDIDATES:
        if Path(cand).is_file():
            return cand
    return None


def _resolve_model(explicit: str) -> str | None:
    if explicit:
        return explicit
    env = os.environ.get("LV_ASR_VI_TINYASR_MODEL", "").strip()
    if env:
        return env
    for cand in ("vi.tzf",):
        if Path(cand).is_file():
            return cand
    return None


def _bind(lib: ctypes.CDLL) -> None:
    """Thiết lập prototype C API cần thiết (không crash khi thiếu symbol)."""
    lib.tinyasr_load_file.restype = ctypes.c_void_p
    lib.tinyasr_load_file.argtypes = [
        ctypes.c_char_p, ctypes.c_char_p,
        ctypes.c_char_p, ctypes.c_size_t,
    ]
    lib.tinyasr_free.restype = None
    lib.tinyasr_free.argtypes = [ctypes.c_void_p]
    lib.tinyasr_file_new.restype = ctypes.c_void_p
    lib.tinyasr_file_new.argtypes = [
        ctypes.c_void_p, ctypes.c_char_p, ctypes.c_uint32,
        ctypes.c_char_p, ctypes.c_size_t,
    ]
    lib.tinyasr_file_push.restype = None
    lib.tinyasr_file_push.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_float), ctypes.c_size_t]
    lib.tinyasr_file_finish.restype = None
    lib.tinyasr_file_finish.argtypes = [ctypes.c_void_p]
    lib.tinyasr_file_next.restype = ctypes.c_char_p
    lib.tinyasr_file_next.argtypes = [ctypes.c_void_p]
    lib.tinyasr_file_free.restype = None
    lib.tinyasr_file_free.argtypes = [ctypes.c_void_p]
    lib.tinyasr_set_threads.restype = None
    lib.tinyasr_set_threads.argtypes = [ctypes.c_void_p, ctypes.c_uint32]


class TinyAsrVi:
    """Provider ASR tiếng Việt chạy qua DLL tinyasr. Chỉ nhận ``vi``."""

    name = "tinyasr:vi"

    def __init__(
        self,
        dll_path: str | None = None,
        model_path: str | None = None,
        vad_path: str | None = None,
        threads: int = 4,
    ) -> None:
        dll = _resolve_dll((dll_path or "").strip())
        if not dll:
            raise ProviderUnavailable(
                "tinyasr", "không tìm thấy tinyasr.dll — đặt LV_ASR_VI_TINYASR_DLL"
            )
        model = _resolve_model((model_path or "").strip())
        if not model:
            raise ProviderUnavailable(
                "tinyasr", "không tìm thấy model vi.tzf — đặt LV_ASR_VI_TINYASR_MODEL"
            )
        vad_explicit = (vad_path or "").strip()
        if vad_explicit:
            if not Path(vad_explicit).is_file():
                raise ProviderUnavailable("tinyasr", f"không tìm thấy VAD {vad_explicit!r}")
            vad = vad_explicit
        else:
            # Dùng cùng đường tìm VAD đã pin SHA-256 của SileroVad (env LV_VAD_ONNX
            # hoặc asset trong repo) thay vì phụ thuộc cwd.
            from .silero import _find_onnx

            vad = str(_find_onnx())

        try:
            self._lib = ctypes.CDLL(dll)
            _bind(self._lib)
        except Exception as exc:  # noqa: BLE001 - nạp DLL hỏng phải rơi về provider khác
            raise ProviderUnavailable("tinyasr", f"không nạp được DLL {dll!r}: {exc}") from exc

        self._err = ctypes.create_string_buffer(512)
        self._models = self._lib.tinyasr_load_file(
            str(model).encode("utf-8"), str(vad).encode("utf-8"),
            self._err, ctypes.sizeof(self._err),
        )
        if not self._models:
            raise ProviderUnavailable(
                "tinyasr", f"tinyasr_load_file thất bại: {self._err.value.decode('utf-8', 'replace')}"
            )
        self._lib.tinyasr_set_threads(self._models, int(threads))
        self.model_id = str(model)
        self.dll_path = dll

    def transcribe(self, pcm: bytes, sample_rate: int, lang: str | None) -> AsrResult:
        audio = pcm_to_float(pcm, sample_rate)
        if audio.size == 0:
            return AsrResult(text="", lang="vi", confidence=0.0, elapsed_ms=0)
        start = time.perf_counter()
        f = self._lib.tinyasr_file_new(
            self._models, b"vi", 0, self._err, ctypes.sizeof(self._err),
        )
        if not f:
            raise ProviderUnavailable(
                "tinyasr", f"tinyasr_file_new thất bại: {self._err.value.decode('utf-8', 'replace')}"
            )
        try:
            # Đẩy theo khối 100 ms để API xử lý dần; kết quả cuối lấy từ
            # JSON mảng [{"text": ...}, ...] mà tinyasr_file_next trả về.
            chunk = TARGET_RATE // 10
            base = int(audio.ctypes.data)
            pos, n = 0, int(audio.size)
            texts: list[str] = []
            while pos < n:
                take = min(chunk, n - pos)
                # Con trỏ phải trỏ vào dữ liệu trong mảng (base + pos*4), không phải
                # vào biến con trỏ — byref(arr, offset) cho kết quả rỗng (silence).
                ptr = ctypes.cast(base + pos * 4, ctypes.POINTER(ctypes.c_float))
                self._lib.tinyasr_file_push(f, ptr, take)
                pos += take
                while True:
                    j = self._lib.tinyasr_file_next(f)
                    if not j:
                        break
                    texts.extend(_extract_texts(j.decode("utf-8", "replace")))
            self._lib.tinyasr_file_finish(f)
            while True:
                j = self._lib.tinyasr_file_next(f)
                if not j:
                    break
                texts.extend(_extract_texts(j.decode("utf-8", "replace")))
        finally:
            self._lib.tinyasr_file_free(f)
        elapsed_ms = int((time.perf_counter() - start) * 1000)
        return AsrResult(
            text=" ".join(texts).strip(),
            lang="vi",
            confidence=0.0,
            elapsed_ms=elapsed_ms,
        )

    def close(self) -> None:
        if getattr(self, "_models", None):
            self._lib.tinyasr_free(self._models)
            self._models = None


def _extract_texts(payload: str) -> list[str]:
    """Trích trường ``text`` từ một JSON array của tinyasr (bỏ qua lỗi parse)."""
    try:
        data = json.loads(payload)
    except (ValueError, TypeError):
        return []
    out: list[str] = []
    if isinstance(data, list):
        for item in data:
            if isinstance(item, dict) and isinstance(item.get("text"), str):
                out.append(item["text"])
    return out
