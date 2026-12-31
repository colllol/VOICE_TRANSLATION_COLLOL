"""WASAPI loopback bằng stdlib (ctypes/COM) — không cần driver kernel tự ký.

Chạy được khi Secure Boot bật: không cài driver, mở endpoint *render* của
Windows với cờ AUDCLNT_STREAMFLAGS_LOOPBACK rồi đọc PCM đang phát ra thiết
bị đó. ``WasapiLoopbackReader(callback)`` phát từng khung PCM16 mono 16 kHz;
gọi ``close()`` để dừng. Trên hệ không phải Windows, import vẫn thành công để
unit test, còn mở stream raise LoopbackUnavailable.
"""

from __future__ import annotations

import ctypes
import struct
import sys
import threading
import time

if sys.platform == "win32":
    from ctypes import POINTER, byref, c_byte, c_int32, c_int64, c_uint16, c_uint32, c_void_p, c_wchar_p

    ole32 = ctypes.OleDLL("ole32")
    CLSID_MMDeviceEnumerator = "{BCDE0395-E52F-467C-8E3D-C4579291692E}"
    IID_IMMDeviceEnumerator = "{A95664D2-9614-4F35-A746-DE8DB63617E6}"
    E_RENDER = 0
    E_CONSOLE = 0
    WAVE_FORMAT_IEEE_FLOAT = 3
    WAVE_FORMAT_EXTENSIBLE = 0xFFFE

    class GUID(ctypes.Structure):
        _fields_ = [("d1", c_uint32), ("d2", c_uint16), ("d3", c_uint16), ("d4", c_byte * 8)]

    class WAVEFORMATEX(ctypes.Structure):
        _fields_ = [("wFormatTag", c_uint16), ("nChannels", c_uint16),
                    ("nSamplesPerSec", c_uint32), ("nAvgBytesPerSec", c_uint32),
                    ("nBlockAlign", c_uint16), ("wBitsPerSample", c_uint16),
                    ("cbSize", c_uint16)]

    class PROPERTYKEY(ctypes.Structure):
        _fields_ = [("fmtid", GUID), ("pid", c_uint32)]

    PROPVARIANT = c_byte * 24

    def guid(text: str) -> GUID:
        g = GUID()
        ole32.CLSIDFromString(c_wchar_p(text), byref(g))
        return g

    PKEY_FRIENDLYNAME = PROPERTYKEY(guid("{A45C254E-DF1C-4EFD-8020-67D146A850E0}"), 2)
    PKEY_DEVICE_NAME = PROPERTYKEY(guid("{A45C254E-DF1C-4EFD-8020-67D146A850E0}"), 14)

    def vtbl(ptr):
        return ctypes.cast(ptr, POINTER(POINTER(c_void_p))).contents

    def com_call(ptr, index, restype=c_int32, *argtypes):
        return ctypes.WINFUNCTYPE(restype, c_void_p, *argtypes)(vtbl(ptr)[index])

    def rel(ptr):
        if ptr:
            com_call(ptr, 2, c_uint32)(ptr)

    def ok(hr, where):
        if hr < 0:
            raise LoopbackUnavailable(f"{where} failed: 0x{hr & 0xFFFFFFFF:08X}")
        return hr

    def com_init():
        ole32.CoInitializeEx(None, 2)  # COINIT_MULTITHREADED, idempotent


class LoopbackUnavailable(RuntimeError):
    pass


def is_wasapi_available() -> bool:
    return sys.platform == "win32"


def mixdown_int16(raw: bytes, *, channels: int, bits: int, fmt_tag: int,
                  sample_rate: int) -> bytes:
    """Chuyển PCM16 / PCM32 / float32 đa kênh thành PCM16 mono 16 kHz."""
    if channels <= 0 or bits not in (16, 32):
        raise LoopbackUnavailable(f"định dạng không hỗ trợ: {channels} kênh, {bits} bit")
    step = bits // 8
    usable = len(raw) - (len(raw) % (step * channels))
    raw = raw[:usable]
    if not raw:
        return b""
    is_float = fmt_tag == WAVE_FORMAT_IEEE_FLOAT and bits == 32
    fmt = "<" + ("f" if is_float else ("h" if bits == 16 else "i")) * (len(raw) // step)
    values = struct.unpack(fmt, raw)
    mono = []
    for i in range(0, len(values), channels):
        chunk = values[i:i + channels]
        avg = sum(chunk) / channels
        v = avg * 32767 if is_float else (avg if bits == 16 else avg / 65536.0)
        mono.append(max(-32768, min(32767, int(round(v)))))
    if sample_rate != 16000 and mono:
        out_n = max(1, int(round(len(mono) * 16000.0 / sample_rate)))
        mono = [mono[min(len(mono) - 1, i * sample_rate // 16000)] for i in range(out_n)]
    return struct.pack("<" + "h" * len(mono), *mono)


def _propvariant_string(pv) -> str:
    """Đọc PWSTR (VT_LPWSTR = 31) trong PROPVARIANT."""
    addr = ctypes.addressof(pv)
    if ctypes.c_uint16.from_address(addr).value != 31:
        return ""
    ptr = ctypes.c_void_p.from_address(addr + 8).value
    return ctypes.wstring_at(ptr) or "" if ptr else ""


def _make_enumerator():
    enum = c_void_p()
    ok(ole32.CoCreateInstance(byref(guid(CLSID_MMDeviceEnumerator)), None, 23,
                              byref(guid(IID_IMMDeviceEnumerator)), byref(enum)),
       "CoCreateInstance(MMDeviceEnumerator)")
    return enum


def list_render_endpoints() -> list[dict]:
    """Liệt kê (id, FriendlyName) của thiết bị render WASAPI."""
    if sys.platform != "win32":
        return []
    com_init()
    enum = _make_enumerator()
    coll = c_void_p()
    try:
        ok(com_call(enum, 3, c_int32, c_int32, c_int32, POINTER(c_void_p))(
            enum, E_RENDER, 0x1, byref(coll)), "EnumAudioEndpoints")
        cnt = c_uint32()
        ok(com_call(coll, 3, c_int32, POINTER(c_uint32))(coll, byref(cnt)), "GetCount")
        out = []
        for i in range(cnt.value):
            dev = c_void_p()
            ok(com_call(coll, 4, c_int32, c_uint32, POINTER(c_void_p))(coll, i, byref(dev)), "Item")
            try:
                store = c_void_p()
                ok(com_call(dev, 4, c_int32, c_int32, POINTER(c_void_p))(dev, 0, byref(store)), "OpenPropertyStore")
                pv = PROPVARIANT()
                ok(com_call(store, 5, c_int32, POINTER(PROPERTYKEY), POINTER(PROPVARIANT))(
                    store, byref(PKEY_FRIENDLYNAME), byref(pv)), "GetValue(FriendlyName)")
                name = _propvariant_string(pv)
                ole32.PropVariantClear(byref(pv))
                if not name:
                    pv = PROPVARIANT()
                    if com_call(store, 5, c_int32, POINTER(PROPERTYKEY), POINTER(PROPVARIANT))(
                            store, byref(PKEY_DEVICE_NAME), byref(pv)) >= 0:
                        name = _propvariant_string(pv)
                        ole32.PropVariantClear(byref(pv))
                rel(store)
                eid = c_wchar_p()
                ok(com_call(dev, 5, c_int32, POINTER(c_wchar_p))(dev, byref(eid)), "GetId")
                out.append({"id": eid.value or "", "name": name})
            finally:
                rel(dev)
        return out
    finally:
        rel(coll)
        rel(enum)
        ole32.CoUninitialize()


class WasapiLoopbackReader(threading.Thread):
    """Đọc WASAPI loopback của endpoint render (mặc định hoặc theo ``endpoint_id``).

    ``callback`` nhận từng khung ``bytes`` PCM16 mono 16 kHz (~320 mẫu).
    """

    def __init__(self, callback, *, endpoint_id: str | None = None) -> None:
        super().__init__(name="wasapi_loopback", daemon=True)
        self.callback = callback
        self.endpoint_id = endpoint_id
        self._stop = threading.Event()
        self.error: Exception | None = None
        self.info: dict = {}

    def close(self) -> None:
        self._stop.set()

    def run(self) -> None:
        try:
            self._run()
        except Exception as exc:  # noqa: BLE001
            self.error = exc

    def _run(self) -> None:
        if sys.platform != "win32":
            raise LoopbackUnavailable("WASAPI loopback chỉ chạy trên Windows.")
        com_init()
        enum = _make_enumerator()
        dev = c_void_p()
        client = c_void_p()
        capture = c_void_p()
        mix = c_void_p()
        try:
            if self.endpoint_id:
                ok(com_call(enum, 5, c_int32, c_wchar_p, POINTER(c_void_p))(
                    enum, c_wchar_p(self.endpoint_id), byref(dev)), "GetDevice")
            else:
                ok(com_call(enum, 4, c_int32, c_int32, c_int32, POINTER(c_void_p))(
                    enum, E_RENDER, E_CONSOLE, byref(dev)), "GetDefaultAudioEndpoint")
            ok(com_call(dev, 3, c_int32, POINTER(GUID), c_uint32, c_void_p, POINTER(c_void_p))(
                dev, byref(guid("{1CB9AD4C-DBFA-4C32-B178-C2F568A703B2}")), 23, None, byref(client)),
               "Activate(IAudioClient)")
            ok(com_call(client, 8, c_int32, POINTER(c_void_p))(client, byref(mix)), "GetMixFormat")
            wf = WAVEFORMATEX.from_buffer_copy(ctypes.string_at(mix.value, ctypes.sizeof(WAVEFORMATEX)))
            tag = int(wf.wFormatTag)
            if tag == WAVE_FORMAT_EXTENSIBLE and int(wf.cbSize) >= 22:
                sub_tag = int.from_bytes(ctypes.string_at(mix.value + 24, 4), "little")
                tag = WAVE_FORMAT_IEEE_FLOAT if sub_tag == 3 else 1
            info = {"tag": tag, "channels": int(wf.nChannels),
                    "sample_rate": int(wf.nSamplesPerSec), "bits": int(wf.wBitsPerSample)}
            self.info = info
            if info["channels"] <= 0 or info["bits"] not in (16, 32):
                raise LoopbackUnavailable(f"định dạng mix không hỗ trợ: {info}")
            ok(com_call(client, 3, c_int32, c_int32, c_uint32, c_int64, c_int64, c_void_p, c_void_p)(
                client, 0, 0x00020000, 0, 0, mix, None), "Initialize(LOOPBACK)")
            ok(com_call(client, 14, c_int32, POINTER(GUID), POINTER(c_void_p))(
                client, byref(guid("{C8ADBD64-E71E-48A0-A4DE-185C395CD317}")), byref(capture)),
               "GetService(IAudioCaptureClient)")
            ok(com_call(client, 10, c_int32)(client), "Start")
            step = info["bits"] // 8
            while not self._stop.is_set():
                packet = c_uint32()
                ok(com_call(capture, 5, c_int32, POINTER(c_uint32))(capture, byref(packet)),
                   "GetNextPacketSize")
                if packet.value == 0:
                    time.sleep(0.005)
                    continue
                data = c_void_p()
                frames = c_uint32()
                flags = c_uint32()
                ok(com_call(capture, 3, c_int32, POINTER(c_void_p), POINTER(c_uint32),
                            POINTER(c_uint32), POINTER(c_int64), POINTER(c_uint32))(
                    capture, byref(data), byref(frames), byref(flags), None, None), "GetBuffer")
                n = frames.value
                if data.value and n:
                    raw = ctypes.string_at(data.value, n * info["channels"] * step)
                    pcm = mixdown_int16(raw, channels=info["channels"], bits=info["bits"],
                                        fmt_tag=info["tag"], sample_rate=info["sample_rate"])
                    if pcm:
                        self.callback(pcm)
                ok(com_call(capture, 4, c_int32, c_uint32)(capture, n), "ReleaseBuffer")
            com_call(client, 11, c_int32)(client)
        finally:
            if mix.value:
                ole32.CoTaskMemFree(mix)
            for p in (capture, client, dev, enum):
                rel(p)
            try:
                ole32.CoUninitialize()
            except Exception:
                pass
