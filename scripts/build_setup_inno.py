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


def gen_includes(models_dir: Path | None) -> tuple[list[str], list[str]]:
    lock = json.loads(LOCK.read_text(encoding="utf-8"))
    code, files = [], []
    for rel, item in lock.items():
        dest = Path(rel).relative_to("models")
        size = (models_dir / dest).stat().st_size if models_dir and (models_dir / dest).is_file() else 0
        d = dest.parent.as_posix()
        dd = d.replace("/", "\\")
        code.append("  Add('{}', '{}', '{}', '{}', {});".format(item["url"], d, dest.name, item["sha256"], size))
        files.append(
            'Source: "{code:GetCacheRoot}' + BS + dd + BS + dest.name + '"; '
            'DestDir: "{app}' + BS + 'models' + BS + dd + '"; Flags: external ignoreversion'
        )
    return code, files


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
    shutil.copytree(ROOT / "engine" / "livevoice_engine", APP_DIR / "livevoice_engine")
    shutil.copy(ROOT / "engine" / "run_v3.py", APP_DIR / "run_v3.py")
    shutil.copytree(ROOT / "scripts", APP_DIR / "scripts")
    shutil.copytree(ROOT / "docs", APP_DIR / "docs")
    shutil.copy(ROOT / "THIRD-PARTY-NOTICES.md", APP_DIR)
    shutil.copy(ROOT / "README.md", APP_DIR)
    shutil.copy(HERE / "windows_setup_launcher.py", APP_DIR)
    shutil.copy(PACKAGING / "LiveVoiceStart.bat", APP_DIR)
    shutil.copy(PACKAGING / "HUONG-DAN.txt", APP_DIR)
    shutil.copy(PACKAGING / "LiveVoice.ico", APP_DIR)
    for cache in APP_DIR.rglob("__pycache__"):
        shutil.rmtree(cache, ignore_errors=True)
    (runtime / "python314._pth").write_text("python314.zip\r\n.\r\nLib\\site-packages\r\n", encoding="ascii")
    probe = subprocess.run(
        [str(runtime / "python.exe"), "-B", "-c",
         "import livevoice_engine, faster_whisper, ctranslate2, piper_tts, onnxruntime, sounddevice, av; "
         "print('ALL IMPORTS OK', livevoice_engine.__version__)"],
        capture_output=True, text=True, timeout=120,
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
