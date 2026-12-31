r"""LiveVoice V3 Windows (Inno Setup) — build script.

Thay cho ``scripts/install_windows.py`` khi phát hành cho người dùng không có
Python: đóng gói cây ``build-setup/app`` = mã nguồn engine + runtime Python
3.14.9 embeddable + ``Lib/site-packages`` từ ``.venv-windows`` (399 MB, không
torch) thành ``LiveVoiceSetup-v3.0.0-win4-b1.exe`` (~106 MB) bằng Inno Setup 6.

26 model (~740 MB) **không nhét vào setup**: script cài đặt tải chúng ở bước
chuẩn bị cài đặt (``CreateDownloadPage`` + thử lại tối đa 5 lần/file, kiểm
SHA-256) vào cache bền ``%LOCALAPPDATA%\LiveVoice V3\SetupCache`` (hoặc override
``/CACHE=<dir>``), rồi ``[Files]`` trong ``LiveVoiceSetup.iss`` copy vào
``{app}\models``. File đã đúng digest trong cache được giữ nguyên khi chạy lại.

Theo mặc định scripts này (a) dựng lại cây ``app`` sạch từ repo (trừ phần
``models/`` do setup tải; không tự tạo ``.venv-windows`` — chạy
``install_windows.py --offline --setup`` trước nếu chưa có), (b) sinh
``download_code.iss.inc`` + ``model_files.iss.inc`` **đúng thứ tự khóa** từ
``scripts/windows-models.json`` (URL, SHA-256) và kích thước cục bộ nếu
``--models-dir`` có layout đầy đủ, (c) kiểm tra cài đặt im lặng bằng
``/VERYSILENT`` + ``unins000.exe`` vào thư mục thử.

Inno Setup được tìm theo thứ tự: ``--iscc <path>``, env ``LV_ISCC``,
``%LOCALAPPDATA%\Programs\Inno Setup 6\ISCC.exe`` (winget), ``PATH``.
Script **không tự tải** Inno Setup. Nếu chưa có ISCC.exe: tải bản chính thức
Inno Setup 6.6.1 (``innosetup-6.6.1.exe``, SHA-256
``d243ce440c02705530699554fb9612b9b2bd7a2a90629cdb7f41e66f5faeb91f``), cài
portable ``/VERYSILENT /PORTABLE=1 /DIR=<repo>\build-setup\inno`` rồi truyền
``--iscc`` hoặc đặt biến môi trường ``LV_ISCC``.

``--models-dir`` là tuỳ chọn: thiếu nó thì ``ExternalSize`` ghi 0 và bộ cài bỏ
qua so khớp kích thước, vẫn bắt buộc đúng SHA-256.

Cách dùng:
    py -3.14 scripts/build_setup_inno.py --models-dir C:\\path\\win-models-layout
    py -3.14 scripts/build_setup_inno.py --skip-test
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
LOCK = HERE / "windows-models.json"
BS = chr(92)
PACKAGING = ROOT / "packaging" / "windows-inno"
BUILD = ROOT / "build-setup"
APP_DIR = BUILD / "app"
OUTPUT_DIR = BUILD / "output"
APP_NAME = "LiveVoiceSetup-v3.0.0-win4-b1.exe"

# Gói dev/test không dùng lúc chạy offline: pip (không cài gì thêm lúc chạy),
# pytest/_pytest, pygments (chỉ pytest cần). Bỏ hẳn khỏi runtime đóng gói
# giúp setup nhỏ hơn ~23 MB và giải nén nhanh hơn.
PRUNE_SITE_PACKAGES = ("pip", "_pytest", "pytest", "pygments")
# Thư mục ngôn ngữ thật sự không dùng (chỉ giữ vi/en/ko/de + cmn/yue cho
# giọng zh/cmn nếu sau này bật): ru_dict 8.7 MB và hàng chục dict khác.
# Tashkeel (ar) được giữ: piper_tts.voice import TashkeelDiacritizer ở top-level,
# dù chỉ kích hoạt khi voice == "ar" — gỡ thư mục sẽ làm import chết.
KEEP_ESPEAK_DICTS = {"vi_dict", "en_dict", "ko_dict", "de_dict", "cmn_dict", "yue_dict", "ar_dict"}
PRUNE_PYPI_CACHE = ("__pycache__", ".mypy_cache")


def find_iscc(explicit: str | None) -> Path | None:
    if explicit:
        p = Path(explicit)
        return p if p.is_file() else None
    env = os.environ.get("LV_ISCC")
    if env and Path(env).is_file():
        return Path(env)
    candidates = [
        Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Inno Setup 6" / "ISCC.exe",
        Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Inno Setup 6.6.1" / "ISCC.exe",
        BUILD / "inno" / "ISCC.exe",
    ]
    for c in candidates:
        if c.is_file():
            return c
    found = shutil.which("ISCC")
    return Path(found) if found else None


GROUP_COMPONENTS = {
    "core": "core",
    "zh": "langzh",
    "ja": "langja",
    "ko": "langko",
    "de": "langde",
    "opus-en-zh": "langzh",
    "opus-en-ja": "langja",
    "opus-en-ko": "langko",
    "opus-en-de": "langde",
    "piper-zh": "langzh",
    "piper-ja": "langja",
    "piper-ko": "langko",
    "piper-de": "langde",
}


def model_component(item: dict) -> str:
    """Component Inno của model theo khóa ``group`` trong lock (mặc định core)."""
    g = str(item.get("group", "core") or "core")
    return GROUP_COMPONENTS.get(g, g.replace("-", "").lower() or "core")


def gen_includes(models_dir: Path | None) -> tuple[list[str], list[str]]:
    lock = json.loads(LOCK.read_text(encoding="utf-8"))
    code, files = [], []
    for rel, item in lock.items():
        dest = Path(rel).relative_to("models")
        size = (models_dir / dest).stat().st_size if models_dir and (models_dir / dest).is_file() else 0
        d = dest.parent.as_posix()
        dd = d.replace("/", "\\")
        comp = model_component(item)
        code.append(
            "  Add('{}', '{}', '{}', '{}', '{}', {});".format(item["url"], d, dest.name, item["sha256"], comp, size)
        )
        files.append(
            'Source: "{code:GetCacheRoot}' + BS + dd + BS + dest.name + '"; '
            'DestDir: "{app}' + BS + 'models' + BS + dd + '"; Flags: external ignoreversion; '
            f"Components: {comp}"
        )
    return code, files


# DLL/pyd bắt buộc cho QtCore/QtGui/QtWidgets/QtNetwork (đã đo bằng probe runtime
# đóng gói: thiếu pyside6.abi3.dll hoặc Qt6Svg.dll thì QtWidgets không nạp).
PYSIDE6_KEEP_TOP = {
    "QtCore.pyd", "QtGui.pyd", "QtWidgets.pyd", "QtNetwork.pyd",
    "Qt6Core.dll", "Qt6Gui.dll", "Qt6Widgets.dll", "Qt6Network.dll",
    "Qt6DBus.dll", "Qt6Svg.dll", "Qt6OpenGL.dll", "Qt6OpenGLWidgets.dll",
    "pyside6.abi3.dll", "opengl32sw.dll",
    "concrt140.dll", "msvcp140.dll", "msvcp140_1.dll", "msvcp140_2.dll",
    "msvcp140_codecvt_ids.dll", "vcamp140.dll", "vccorlib140.dll",
    "vcomp140.dll", "vcruntime140.dll", "vcruntime140_1.dll",
    "__init__.py", "__init__.pyi", "_config.py", "py.typed",
}
PYSIDE6_KEEP_PLUGINS = {
    "platforms/qwindows.dll", "platforms/qoffscreen.dll",
    "styles/qmodernwindowsstyle.dll", "generic/qtuiotouchplugin.dll",
    "imageformats/qico.dll", "imageformats/qsvg.dll", "iconengines/qsvgicon.dll",
}


def _stage_pyside6(dst_sp: Path) -> None:
    """Chép PySide6 tối thiểu (QtWidgets) từ .venv-windows vào runtime đóng gói.

    Bản đầy đủ 201 MB chứa qml/translations/doc; ta chỉ giữ DLL/pyd/plugin thật
    sự cần cho cửa sổ (_probe runtime phải import PySide6 + mở QApplication).
    """
    src = ROOT / ".venv-windows" / "Lib" / "site-packages"
    pyside = src / "PySide6"
    if not pyside.is_dir():
        raise SystemExit("Thiếu PySide6 trong .venv-windows (cần PySide6-Essentials==6.11.0).")
    dst = dst_sp / "PySide6"
    if dst.exists():
        shutil.rmtree(dst)
    dst.mkdir(parents=True)
    for item in pyside.iterdir():
        if item.is_dir():
            if item.name == "plugins":
                for sub in item.iterdir():
                    target = dst / "plugins" / sub.name
                    if sub.is_dir():
                        target.mkdir(parents=True, exist_ok=True)
                        for f in sub.iterdir():
                            if f.is_file() and f"{sub.name}/{f.name}" in PYSIDE6_KEEP_PLUGINS:
                                shutil.copy2(f, target / f.name)
                    elif f"plugins/{sub.name}" in PYSIDE6_KEEP_PLUGINS:
                        target.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copy2(sub, target)
            elif item.name == "support":
                shutil.copytree(item, dst / "support")
        elif item.name in PYSIDE6_KEEP_TOP:
            shutil.copy2(item, dst / item.name)
    for name in ("shiboken6",):
        target = dst_sp / name
        if target.exists():
            shutil.rmtree(target)
        shutil.copytree(src / name, target)
        for sub in ("include", "__pycache__"):
            junk = target / sub
            if junk.exists():
                shutil.rmtree(junk, ignore_errors=True)
    for name in ("pyside6_essentials-6.11.0.dist-info", "shiboken6-6.11.0.dist-info"):
        target = dst_sp / name
        if target.exists():
            shutil.rmtree(target)
        shutil.copytree(src / name, target)


def _prune_runtime_packages(sp: Path) -> None:
    """Bỏ gói dev/test và dict espeak không dùng khỏi cây runtime đóng gói."""
    for name in PRUNE_SITE_PACKAGES:
        target = sp / name
        if target.exists():
            shutil.rmtree(target, ignore_errors=True)
    piper = sp / "piper_tts" / "espeak-ng-data"
    if piper.is_dir():
        for d in piper.iterdir():
            # Thư mục *_dict (phần lớn 12 MB/19 MB) và voices/ của ngôn ngữ khác.
            if d.is_file() and d.name not in KEEP_ESPEAK_DICTS and d.name.endswith("_dict"):
                d.unlink()
            elif d.is_dir() and d.name.endswith("_dict") and d.name not in KEEP_ESPEAK_DICTS:
                shutil.rmtree(d, ignore_errors=True)

def build_app_tree() -> None:
    """Dựng build-setup/app từ repo + embeddable + site-packages của .venv-windows."""
    venv_sp = ROOT / ".venv-windows" / "Lib" / "site-packages"
    if not venv_sp.is_dir():
        raise SystemExit(
            "Chưa có .venv-windows. Chạy trước: py -3.14 scripts/install_windows.py --offline --setup "
            "(hoặc --setup trực tuyến lần đầu), rồi chạy lại script này."
        )
    embed_zip = BUILD / "dl" / "python-3.14.9-embed-amd64.zip"
    if not embed_zip.is_file():
        raise SystemExit(f"Thiếu {embed_zip}. Tải python-3.14.9-embed-amd64.zip vào {embed_zip.parent} rồi chạy lại.")
    if APP_DIR.exists():
        shutil.rmtree(APP_DIR)
    runtime = APP_DIR / "runtime"
    runtime.mkdir(parents=True)
    shutil.unpack_archive(embed_zip, runtime)
    (runtime / "Lib").mkdir(exist_ok=True)
    shutil.copytree(venv_sp, runtime / "Lib" / "site-packages")
    # Gỡ bản livevoice_engine đã cài trong venv để {app}\livevoice_engine
    # (bản mới nhất vừa đóng gói) là nguồn duy nhất khi chạy từ {app}.
    for stale in (runtime / "Lib" / "site-packages" / "livevoice_engine",
                  runtime / "Lib" / "site-packages" / "livevoice_engine-3.0.0.dev1.dist-info"):
        if stale.exists():
            shutil.rmtree(stale)
    shutil.copytree(ROOT / "engine" / "livevoice_engine", APP_DIR / "livevoice_engine")
    shutil.copy(ROOT / "engine" / "run_v3.py", APP_DIR / "run_v3.py")
    # Không copy nguyên scripts/ và docs/ (chứa test, tài liệu nội bộ):
    # launcher/model_manager chỉ cần đúng file manifest windows-models.json.
    (APP_DIR / "scripts").mkdir(parents=True, exist_ok=True)
    shutil.copy2(ROOT / "scripts" / "windows-models.json",
                 APP_DIR / "scripts" / "windows-models.json")
    shutil.copy(ROOT / "THIRD-PARTY-NOTICES.md", APP_DIR)
    shutil.copy(ROOT / "README.md", APP_DIR)
    shutil.copy(HERE / "windows_setup_launcher.py", APP_DIR)
    shutil.copy(PACKAGING / "LiveVoiceStart.bat", APP_DIR)
    shutil.copy(PACKAGING / "HUONG-DAN.txt", APP_DIR)
    shutil.copy(PACKAGING / "LiveVoice.ico", APP_DIR)
    shutil.copy(PACKAGING / "livevoice_gui.py", APP_DIR)
    for module in ("summary_ai.py", "summary_export.py", "app_audio_routing.py", "wasapi_loopback.py", "model_manager.py"):
        shutil.copy(PACKAGING / module, APP_DIR)
    _stage_pyside6(runtime / "Lib" / "site-packages")
    _prune_runtime_packages(runtime / "Lib" / "site-packages")
    for cache in APP_DIR.rglob("__pycache__"):
        shutil.rmtree(cache, ignore_errors=True)
    # Ghi newline="\n": trên Windows text mode sẽ biến \r\n thành \r\r\n
    # khiến các mục trong ._pth bị dính \r và mất khỏi sys.path.
    # Cần "..": ._pth là thư mục runtime/, nên "." trỏ vào runtime chứ không phải
    # {app}; thiếu ".." thì python.exe <{app}>/livevoice_gui.py không import được
    # livevoice_engine (sys.path[0] = thư mục script bị chế độ _pth tắt).
    (runtime / "python314._pth").write_text(
        "python314.zip\n.\n..\nLib\\site-packages\n", encoding="ascii", newline="\n")
    probe = subprocess.run(
        [str(runtime / "python.exe"), "-B", "-c",
         "import livevoice_engine, faster_whisper, ctranslate2, piper_tts, onnxruntime, sounddevice, av, PySide6; "
         "print('ALL IMPORTS OK', livevoice_engine.__version__, 'PySide6', PySide6.__version__)"],
        capture_output=True, text=True, timeout=120, cwd=str(APP_DIR),
    )
    print(probe.stdout.strip())
    if probe.returncode != 0:
        raise SystemExit(f"Probe runtime thất bại:\n{probe.stderr[-2000:]}")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--iscc", help="đường dẫn ISCC.exe (Inno Setup 6 compiler)")
    ap.add_argument("--models-dir", help="layout model đã kiểm digest (để lấy kích thước thật)")
    ap.add_argument("--skip-test", action="store_true", help="bỏ bước cài thử im lặng + gỡ cài đặt")
    ap.add_argument("--keep-app", action="store_true", help="giữ cây app đã dựng (không dựng lại)")
    args = ap.parse_args()

    iscc = find_iscc(args.iscc)
    if iscc is None:
        print("Không tìm thấy ISCC.exe. Xem docstring script này để tải Inno Setup 6.6.1 chính thức.", file=sys.stderr)
        return 2
    models_dir = Path(args.models_dir) if args.models_dir else None
    if models_dir and not models_dir.is_dir():
        print(f"--models-dir không tồn tại: {models_dir}", file=sys.stderr)
        return 2

    if not args.keep_app:
        build_app_tree()

    code, files = gen_includes(models_dir)
    (PACKAGING / "download_code.iss.inc").write_text("\r\n".join(code) + "\r\n", encoding="utf-8")
    (PACKAGING / "model_files.iss.inc").write_text("\r\n".join(files) + "\r\n", encoding="utf-8")
    iss = PACKAGING / "LiveVoiceSetup.iss"
    print(f"ISCC: {iscc}")
    print("Biên dịch", iss)
    r = subprocess.run([str(iscc), str(iss)], capture_output=True, text=True)
    print((r.stdout or "")[-2000:])
    print((r.stderr or "")[-2000:])
    if r.returncode != 0:
        return r.returncode
    setup = OUTPUT_DIR / APP_NAME
    if not setup.is_file():
        print(f"Không tìm thấy file cài đặt sau biên dịch: {setup}", file=sys.stderr)
        return 1
    digest = hashlib.sha256(setup.read_bytes()).hexdigest()
    print(f"SETUP: {setup} ({setup.stat().st_size} bytes, sha256 {digest})")

    if not args.skip_test:
        test_dir = BUILD / "install-test"
        cache = BUILD / "models-cache"
        for d in (test_dir,):
            if d.exists():
                shutil.rmtree(d)
        cache_arg = f"/CACHE={cache}"
        cmd = [str(setup), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART",
               f"/DIR={test_dir}", cache_arg, f"/LOG={BUILD/'install.log'}"]
        print("Cài thử:", " ".join(cmd))
        r = subprocess.run(cmd, timeout=900)
        if r.returncode != 0:
            print(f"Cài thử thất bại (exit {r.returncode}); xem {BUILD/'install.log'}", file=sys.stderr)
            return r.returncode
        unins = test_dir / "unins000.exe"
        r = subprocess.run([str(unins), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART"], timeout=600)
        print("Gỡ cài đặt thử exit", r.returncode)
        if r.returncode != 0 or test_dir.exists():
            print("Gỡ cài đặt chưa sạch; xem log.", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
