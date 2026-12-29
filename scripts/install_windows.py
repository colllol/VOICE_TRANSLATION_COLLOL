"""Cài LiveVoice engine V3 lên Windows bằng một lệnh duy nhất.

Vì sao có script này: engine V3 chạy trên Windows cần Python 3.12+, một venv
riêng, các gói Python và bộ model đã đo (Whisper base/PhoWhisper-tiny/tiny.en,
OPUS CT2 int8 vi-en/en-vi, Piper en/vi). Gõ tay dễ sai đường dẫn, dễ tải nhầm
model chưa đo, và không ai biết model nào đã qua kiểm chứng. Script tải đúng
file đã ghi SHA-256 trong ``scripts/windows-models.json``, kiểm tra digest
trước khi dùng, rồi chạy ``run_v3.py`` với biến môi trường trỏ vào các model đó.

Cách dùng (PowerShell hoặc Git Bash, từ thư mục gốc dự án):

    py -3.14 scripts/install_windows.py            # cài venv + model rồi chạy server
    py -3.14 scripts/install_windows.py --setup    # chỉ cài, không chạy server
    py -3.14 scripts/install_windows.py --offline  # không tải model (dùng bản đã có)
    py -3.14 scripts/install_windows.py --port 8771

Mặc định model nằm trong ``models/windows-v3`` (đã bị .gitignore bỏ qua),
venv trong ``.venv-windows``. Model đã đúng SHA-256 thì không tải lại.

Lưu ý: script cần mạng ở lần đầu để tạo venv và tải model. Nếu thư mục model
đã có đủ file đúng digest thì chạy được ngoại tuyến với ``--offline``.

Giấy phép: xem ``THIRD-PARTY-NOTICES.md`` và ``docs/offline-licenses``.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
LOCK = HERE / "windows-models.json"
MODELS = ROOT / "models" / "windows-v3"
VENV = ROOT / ".venv-windows"
VENV_PY = VENV / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
# Asset VAD (snakers4/silero-vad v6.3, MIT) nằm trong lock như mọi model khác;
# engine gọi onnxruntime trực tiếp nên venv không cần gói silero-vad/torch.
VAD_ONNX = MODELS / "vad" / "silero_vad.onnx"


def digest(path: Path) -> str:
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def fetch(url: str, sha256: str, dest: Path, retries: int = 3) -> Path:
    """Tải một asset và kiểm SHA-256; bỏ file tạm nếu lần tải sau lỗi."""
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and digest(dest) == sha256:
        print(f"OK   {dest.relative_to(ROOT)}")
        return dest
    part = dest.with_name(dest.name + ".part")
    last_exc: Exception | None = None
    for attempt in range(1, retries + 1):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "livevoice-installer"})
            with urllib.request.urlopen(req, timeout=120) as response, part.open("wb") as out:
                shutil.copyfileobj(response, out)
            got = digest(part)
            if got != sha256:
                raise ValueError(f"SHA-256 sai: {dest.name} (nhận {got[:12]}…, cần {sha256[:12]}…)")
            part.replace(dest)
            print(f"OK   {dest.relative_to(ROOT)} ({dest.stat().st_size} bytes)")
            return dest
        except Exception as exc:  # noqa: BLE001 - in lý do rồi thử lại
            last_exc = exc
            part.unlink(missing_ok=True)
            print(f"LỖI  {dest.relative_to(ROOT)} lần {attempt}: {exc}")
            if attempt < retries:
                continue
    raise SystemExit(f"Không tải được {dest.relative_to(ROOT)}: {last_exc}")


def find_python() -> str:
    """Tìm Python 3.12+ để tạo venv: ưu tiên bản đang chạy script."""
    if sys.version_info >= (3, 12):
        return sys.executable
    for candidate in ("py", "python3", "python"):
        exe = shutil.which(candidate)
        if exe:
            try:
                out = subprocess.run(
                    [exe, "-c", "import sys; print(sys.version_info >= (3, 12))"],
                    capture_output=True, text=True, check=False,
                ).stdout.strip()
                if out == "True":
                    return exe
            except OSError:
                pass
    raise SystemExit("Cần Python 3.12+. Cài từ https://www.python.org/downloads/ rồi chạy lại.")


def create_venv() -> None:
    if VENV_PY.is_file():
        print(f"OK   venv đã có: {VENV.relative_to(ROOT)}")
        return
    exe = find_python()
    print(f"Tạo venv bằng {exe} …")
    subprocess.run([exe, "-m", "venv", str(VENV)], check=True)
    if not VENV_PY.is_file():
        raise SystemExit(f"Tạo venv xong nhưng không thấy {VENV_PY}")


def _probe() -> subprocess.CompletedProcess[str]:
    # silero-vad/torch không cần nữa: VAD chạy ONNX trực tiếp qua onnxruntime.
    return subprocess.run(
        [str(VENV_PY), "-c", "import livevoice_engine, faster_whisper, ctranslate2, piper_tts, onnxruntime, PySide6"],
        capture_output=True, text=True, check=False,
    )


def install_packages() -> None:
    """Cài gói cần cho engine V3. Không dùng extra ``nmt``/``tts`` (cần cloud/GPU)."""
    probe = _probe()
    if probe.returncode == 0:
        print("OK   gói Python đã có trong venv")
        return
    uv = shutil.which("uv")
    packages = [
        "fastapi", "uvicorn[standard]", "websockets>=12", "pydantic>=2.6",
        "ctranslate2>=4.6,<5", "sentencepiece", "faster-whisper>=1.0",
        "piper-tts>=1.9.1,<2", "numpy>=1.26",
        "onnxruntime>=1.17", "websocket-client>=1.8", "httpx",
        f"{ROOT / 'engine'}[pc-bridge]",
        "PySide6-Essentials==6.11.0",
    ]
    print("Cài gói Python vào venv …")
    if uv:
        cmd = [uv, "pip", "install", "--python", str(VENV_PY), *packages]
    else:
        cmd = [str(VENV_PY), "-m", "pip", "install", "--upgrade", "pip", *packages]
    subprocess.run(cmd, check=True)
    # Kiểm tra import thật, không tin riêng khi pip báo thành công.
    probe = _probe()
    if probe.returncode != 0:
        print(probe.stderr[-2000:])
        raise SystemExit("Thiếu gói sau khi cài; xem lỗi phía trên.")


def download_models(offline: bool) -> None:
    """Tải model theo lock (gồm cả VAD onnx) và đối chiếu SHA-256."""
    lock = json.loads(LOCK.read_text(encoding="utf-8"))
    if offline:
        missing = []
        for name, item in lock.items():
            dest = MODELS / Path(name).relative_to("models")
            if not dest.is_file() or digest(dest) != item["sha256"]:
                missing.append(str(dest.relative_to(ROOT)))
        if missing:
            raise SystemExit("--offline nhưng thiếu/sai model: " + ", ".join(missing))
        print(f"OK   {len(lock)} model đã có đúng SHA-256: {MODELS.relative_to(ROOT)}")
        return
    print(f"Tải {len(lock)} file model vào {MODELS.relative_to(ROOT)} …")
    for name, item in lock.items():
        dest = MODELS / Path(name).relative_to("models")
        fetch(item["url"], item["sha256"], dest)


def run_engine(port: int, host: str) -> int:
    env = os.environ.copy()
    m = MODELS
    env.update({
        "LV_ASR_MODEL": str(m / "asr-base"),
        "LV_ASR_MODEL_VI": str(m / "asr-pho-tiny"),
        "LV_ASR_MODEL_EN": str(m / "asr-tiny.en"),
        "LV_OPUS_CT2_DIR": str(m / "opus-ct2"),
        "LV_PIPER_EN": str(m / "piper" / "en_US-ljspeech-medium.onnx"),
        "LV_PIPER_VI": str(m / "piper" / "vi_VN-vais1000-medium.onnx"),
        "LV_VAD_ONNX": str(VAD_ONNX),
        "HF_HUB_OFFLINE": "1",
        "TRANSFORMERS_OFFLINE": "1",
    })
    cmd = [
        str(VENV_PY), "-B", str(ROOT / "engine" / "run_v3.py"),
        "--models", str(m), "--opus-ct2", str(m / "opus-ct2"),
        "--host", host, "--port", str(port),
    ]
    print("Chạy engine: " + " ".join(cmd))
    print(f"Kiểm tra: curl http://{host}:{port}/health")
    return subprocess.call(cmd, cwd=str(ROOT / "engine"), env=env)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--setup", action="store_true", help="chỉ cài venv + model, không chạy server")
    ap.add_argument("--offline", action="store_true", help="không tải model; báo lỗi nếu thiếu")
    ap.add_argument("--port", type=int, default=8767, help="cổng WebSocket (mặc định 8767)")
    ap.add_argument("--host", default="127.0.0.1")
    args = ap.parse_args(argv)

    if os.name != "nt":
        print("Lưu ý: script này viết cho Windows; trên hệ khác đường dẫn venv khác có thể vẫn chạy.")
    create_venv()
    install_packages()
    download_models(args.offline)
    if args.setup:
        print("Đã cài xong. Chạy lại không kèm --setup để khởi động server.")
        return 0
    return run_engine(args.port, args.host)


if __name__ == "__main__":
    raise SystemExit(main())
