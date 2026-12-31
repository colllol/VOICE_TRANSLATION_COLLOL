"""Ép thiết bị âm thanh theo từng ứng dụng qua COM (IAudioPolicyConfigFactory).

Cơ chế `SetAppDefaultEndpoint` là API nội bộ không tài liệu của Windows
Audio Policy Config (combase.dll) — được nhiều công cụ dùng (SoundSwitch bản
mới hơn, EarTrumpet…), không phải API công khai. Module này:

- `snapshot(pid)` / `force(pid, ...)` / `restore(pid, snapshot)` — gói ctypes,
  COINIT_MULTITHREADED, mọi lỗi COM → `RoutingUnavailable` có thông điệp.
- Máy không có COM (xem kiểm chứng 2026-12-30: CoCreateInstance trả
  REGDB_E_CLASSNOTREG) → raise `RoutingUnavailable` rõ ràng; GUI fail-soft
  sang hướng dẫn Volume mixer và **vẫn cho chạy phiên**, không đổi thiết bị
  mặc định toàn hệ thống.

Thuần hàm module (không Qt) để test bằng đối tượng giả (fake) không đụng COM.
"""
from __future__ import annotations

import ctypes
from ctypes import wintypes

CLSID_AUDIO_POLICY_CONFIG_FACTORY = "{F8678D73-FFD5-433C-B4A3-618F7C653A64}"
IID_IAUDIO_POLICY_CONFIG_FACTORY = "{2CE227F1-0195-4E9B-8E72-EE3A4F2DCC2B}"

# EDataFlow (nội bộ): 0=render (output), 1=capture (input)
FLOW_RENDER = 0
FLOW_CAPTURE = 1
# ERole: eConsole=0, eMultimedia=1, eCommunications=2. Ép cả ba vai trò + hệ thống.
ROLES = (0, 1, 2)

GUID_KIND_ARRAYS = 0  # guidKindArrays — session theo tiến trình


class RoutingUnavailable(RuntimeError):
    """COM/định tuyến theo app không khả dụng trên máy này."""


class _GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", wintypes.DWORD),
        ("Data2", wintypes.WORD),
        ("Data3", wintypes.WORD),
        ("Data4", ctypes.c_ubyte * 8),
    ]


def _hr_text(hr: int) -> str:
    if hr == 0x80040154:
        return "REGDB_E_CLASSNOTREG (máy này không đăng ký Audio Policy Config — COM không có)"
    if hr == 0x800401F0:
        return "CO_E_NOTINITIALIZED (COM chưa khởi tạo)"
    return f"0x{hr & 0xFFFFFFFF:08X}"


def _check(hr: int, what: str) -> None:
    if hr < 0:
        raise RoutingUnavailable(f"{what} thất bại: {_hr_text(hr)}")


class _ComAudioPolicy:
    """Trình bao ctypes tối thiểu cho IAudioPolicyConfigFactory.

    Hàm ảo (vtable): IUnknown QueryInterface/AddRef/Release ở 0..2,
    SetPersistedDefaultAudioEndpoint ở 3, ClearAllPersistedApplicationDefaultEndpoints ở 4,
    GetPersistedDefaultAudioEndpoint ở 5, SetAppDefaultEndpoint ở 6,
    ClearAppDefaultEndpoint ở 7.
    """

    def __init__(self) -> None:
        windll = getattr(ctypes, "windll", None)
        if windll is None:
            raise RoutingUnavailable("Không có ctypes.windll — module này chỉ chạy trên Windows.")
        self._ole32 = windll.ole32
        self._ole32.CoInitializeEx(None, 0)  # COINIT_MULTITHREADED
        clsid = _GUID()
        iid = _GUID()
        if self._ole32.CLSIDFromString(
            ctypes.c_wchar_p(CLSID_AUDIO_POLICY_CONFIG_FACTORY), ctypes.byref(clsid)
        ) != 0:
            raise RoutingUnavailable("CLSIDFromString thất bại.")
        if self._ole32.IIDFromString(
            ctypes.c_wchar_p(IID_IAUDIO_POLICY_CONFIG_FACTORY), ctypes.byref(iid)
        ) != 0:
            raise RoutingUnavailable("IIDFromString thất bại.")
        ptr = ctypes.c_void_p()
        hr = self._ole32.CoCreateInstance(
            ctypes.byref(clsid), None, 0x17, ctypes.byref(iid), ctypes.byref(ptr)  # CLSCTX_ALL
        )
        _check(hr, "CoCreateInstance AudioPolicyConfigFactory")
        if not ptr.value:
            raise RoutingUnavailable("CoCreateInstance trả con trỏ rỗng.")
        self._ptr = ptr
        self._vtable = ctypes.cast(
            int(ptr.value), ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))
        ).contents

    def _call(self, index: int, argtypes, *args) -> int:
        proto = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, *argtypes)
        fn = proto(self._vtable[index])
        return int(fn(self._ptr, *args))

    # -- phương thức (COM không tài liệu thì GUI fail-soft) -----------------
    def set_app_default_endpoint(self, pid: int, flow: int, role: int, endpoint_id: str) -> None:
        hr = self._call(
            6, (ctypes.c_uint, ctypes.c_int, ctypes.c_int, ctypes.c_wchar_p),
            int(pid), int(flow), int(role), endpoint_id,
        )
        _check(hr, f"SetAppDefaultEndpoint(pid={pid}, flow={flow}, role={role})")

    def get_app_default_endpoint(self, pid: int, flow: int, role: int) -> str:
        out = ctypes.c_wchar_p()
        hr = self._call(
            5, (ctypes.c_uint, ctypes.c_int, ctypes.c_int, ctypes.POINTER(ctypes.c_wchar_p)),
            int(pid), int(flow), int(role), ctypes.byref(out),
        )
        _check(hr, f"GetPersistedDefaultAudioEndpoint(pid={pid}, flow={flow}, role={role})")
        return out.value or ""

    def clear_app_default_endpoint(self, pid: int, flow: int, role: int) -> None:
        hr = self._call(
            7, (ctypes.c_uint, ctypes.c_int, ctypes.c_int),
            int(pid), int(flow), int(role),
        )
        _check(hr, f"ClearAppDefaultEndpoint(pid={pid}, flow={flow}, role={role})")


def _open_com(factory=None):
    """Mở factory COM (hoặc dùng fake cho test)."""
    if factory is not None:
        return factory
    return _ComAudioPolicy()


def snapshot(pid: int, *, factory=None) -> dict:
    """Đọc endpoint hiện tại của tiến trình cho cả hai chiều (snapshot khôi phục).

    Trả dict {(flow, role): endpoint_id}. API không hỗ trợ đọc → snapshot
    rỗng và restore() sẽ khôi phục về mặc định hệ thống đã lưu (xem restore).
    """
    f = _open_com(factory)
    snap: dict = {}
    for flow in (FLOW_RENDER, FLOW_CAPTURE):
        for role in ROLES:
            try:
                snap[(flow, role)] = f.get_app_default_endpoint(int(pid), flow, role)
            except RoutingUnavailable:
                snap[(flow, role)] = ""
    return snap


def force(pid: int, out_endpoint_id: str, in_endpoint_id: str, *, factory=None) -> None:
    """Ép output của app → bus thu (render), input của app → bus phát (capture).

    out_endpoint_id/in_endpoint_id là ID endpoint Windows (chuỗi {0.0.0.…}),
    không phải ID của sounddevice. Endpoint rỗng → bỏ qua chiều đó.
    """
    f = _open_com(factory)
    if out_endpoint_id:
        for role in ROLES:
            f.set_app_default_endpoint(int(pid), FLOW_RENDER, role, out_endpoint_id)
    if in_endpoint_id:
        for role in ROLES:
            f.set_app_default_endpoint(int(pid), FLOW_CAPTURE, role, in_endpoint_id)


def clear_flow(pid: int, flow: int, *, factory=None) -> None:
    """Xoá ép cấu hình của một chiều (về mặc định hệ thống của Windows)."""
    f = _open_com(factory)
    for role in ROLES:
        f.clear_app_default_endpoint(int(pid), flow, role)


def restore(pid: int, snap: dict, *, factory=None, system_defaults: dict | None = None) -> None:
    """Khôi phục endpoint của tiến trình.

    snap có endpoint riêng → ép lại như trước. snap rỗng/không đọc được →
    ép về ``system_defaults`` (đã lưu trước phiên) nếu có, hoặc xoá ép
    (clear) để trả về mặc định hệ thống — ghi rõ giới hạn ở GUI/log.
    """
    f = _open_com(factory)
    system_defaults = system_defaults or {}
    keys = set(snap.keys()) | set(system_defaults.keys())
    # force() luôn ép cả 2 chiều × 3 vai trò → khôi phục mọi khoá đã biết, kể cả
    # khi snapshot chỉ đọc được một phần.
    for flow, role in sorted(keys):
        endpoint = snap.get((flow, role)) or system_defaults.get((flow, role), "")
        if endpoint:
            f.set_app_default_endpoint(int(pid), flow, role, endpoint)
        else:
            f.clear_app_default_endpoint(int(pid), flow, role)


def system_default_endpoints(*, factory=None) -> dict:
    """Endpoint mặc định hệ thống hiện tại theo (flow, role) — pid=0 toàn cục.

    Dùng làm fallback khôi phục khi snapshot không đọc được. Thất bại →
    dict rỗng (restore sẽ clear thay vì ép).
    """
    f = _open_com(factory)
    result: dict = {}
    for flow in (FLOW_RENDER, FLOW_CAPTURE):
        for role in ROLES:
            try:
                result[(flow, role)] = f.get_app_default_endpoint(0, flow, role)
            except RoutingUnavailable:
                result[(flow, role)] = ""
    return result


# --------------------------------------------------------------------------
# Đọc endpoint ID từ registry (MMDevices) để map tên thiết bị → endpoint COM
# --------------------------------------------------------------------------

_MMDEVICES_KEY = r"SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio"
_PKEY_FRIENDLY_NAME = "{a45c254e-df1c-4efd-8020-67d146a850e0},2"
_PKEY_DEVICE_DESC = "{a45c254e-df1c-4efd-8020-67d146a850e0},14"
# Tên driver (PKEY_DeviceInterface_FriendlyName của driver / DeviceDesc khác
# nguồn) — VB-CABLE ghi "VB-Audio Virtual Cable" ở đây trong khi FriendlyName
# chỉ là "CABLE Input"/"CABLE Output".
_PKEY_DRIVER = "{b3f8fa53-0004-438e-9003-51a46e139bfc},6"


def list_endpoint_details(flow: int) -> list[tuple[str, str, str]]:
    """[(friendly_name, driver_name, endpoint_id)] cho flow render/capture.

    Không cần COM — chỉ đọc registry MMDevices; endpoint_id dạng
    "{0.0.0.00000000}.{guid}". Máy không phải Windows / không đọc được → [].
    """
    try:
        import winreg  # type: ignore[import-not-found]
    except ImportError:
        return []
    sub = "Render" if flow == FLOW_RENDER else "Capture"
    prefix = "0.0.0.00000000" if flow == FLOW_RENDER else "0.0.1.00000000"
    result: list[tuple[str, str, str]] = []
    try:
        root = winreg.OpenKey(
            winreg.HKEY_LOCAL_MACHINE, f"{_MMDEVICES_KEY}\\{sub}", 0,
            winreg.KEY_READ | winreg.KEY_WOW64_64KEY,
        )
    except OSError:
        return []
    try:
        with root:
            i = 0
            while True:
                try:
                    guid = winreg.EnumKey(root, i)
                except OSError:
                    break
                i += 1
                try:
                    with winreg.OpenKey(root, f"{guid}\\Properties", 0,
                                        winreg.KEY_READ | winreg.KEY_WOW64_64KEY) as prop:
                        name = ""
                        driver = ""
                        for key, slot in ((_PKEY_FRIENDLY_NAME, "name"),
                                          (_PKEY_DEVICE_DESC, "name"),
                                          (_PKEY_DRIVER, "driver")):
                            try:
                                value, _kind = winreg.QueryValueEx(prop, key)
                            except OSError:
                                continue
                            if isinstance(value, str) and value.strip():
                                if slot == "name" and not name:
                                    name = value.strip()
                                elif slot == "driver" and not driver:
                                    driver = value.strip()
                    if name:
                        result.append((name, driver, f"{{{prefix}}}.{guid}"))
                except OSError:
                    continue
    except OSError:
        pass
    return result


def list_endpoints(flow: int) -> list[tuple[str, str]]:
    """[(friendly_name, endpoint_id)] của MMDevices cho flow render/capture."""
    return [(name, endpoint_id) for name, _driver, endpoint_id in list_endpoint_details(flow)]


def find_endpoint(flow: int, *patterns: str) -> str:
    """Endpoint đầu tiên có tên HOẶC tên driver khớp patterns (không phân biệt hoa thường).

    Trên Windows, thiết bị VB-CABLE có FriendlyName "CABLE Input"/"CABLE Output"
    và Driver "VB-Audio Virtual Cable"; cả hai đều được so khớp.
    """
    endpoints = list_endpoint_details(flow)
    for pat in patterns:
        needle = pat.casefold()
        for name, driver, endpoint_id in endpoints:
            haystack = f"{name} {driver}".casefold()
            if needle in haystack:
                return endpoint_id
    return ""
