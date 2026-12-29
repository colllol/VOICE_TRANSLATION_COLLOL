"""Khởi chạy LiveVoice V3 từ bản cài đặt Inno Setup (không cần Python cài sẵn).

Script này nằm ở {app} cùng ``runtime/`` (Python 3.14 embeddable + site-packages)
và ``models/`` (26 file model đã tải/kiểm SHA-256 trong lúc cài đặt).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUNTIME = HERE / "runtime"
MODELS = HERE / "models"
LOCK = HERE / "scripts" / "windows-models.json"
PYTHON = RUNTIME / "python.exe"


def check_models() -> None:
    lock = json.loads(LOCK.read_text(encoding="utf-8"))
    missing, bad = [], []
    for rel, item in lock.items():
        path = MODELS / Path(rel).relative_to("models")
        if not path.is_file():
            missing.append(rel)
            continue
        with path.open("rb") as src:
            got = hashlib.file_digest(src, "sha256").hexdigest()
        if got != item["sha256"]:
            bad.append(rel)
    if missing or bad:
        raise SystemExit(
            "Model chưa đủ hoặc sai SHA-256. Chạy lại LiveVoiceSetup.exe để tải lại;\n"
            f"thiếu: {missing[:5]}, sai: {bad[:5]}"
        )
    print(f"OK   {len(lock)} model đúng SHA-256")


def main() -> int:
    ap = argparse.ArgumentParser(description="Chạy LiveVoice V3 (bản cài đặt Windows)")
    ap.add_argument("--port", type=int, default=8767, help="cổng WebSocket/HTTP (mặc định 8767)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--check-only", action="store_true", help="chỉ kiểm model rồi thoát")
    ap.add_argument("--gui", action="store_true", help="mở giao diện cửa sổ PySide6")
    args = ap.parse_args()

    if not PYTHON.is_file():
        raise SystemExit(f"Không tìm thấy runtime Python nhúng: {PYTHON}")
    check_models()
    if args.check_only:
        return 0

    env = os.environ.copy()
    env.update({
        "LV_ASR_MODEL": str(MODELS / "asr-base"),
        "LV_ASR_MODEL_VI": str(MODELS / "asr-pho-tiny"),
        "LV_ASR_MODEL_EN": str(MODELS / "asr-tiny.en"),
        "LV_OPUS_CT2_DIR": str(MODELS / "opus-ct2"),
        "LV_PIPER_EN": str(MODELS / "piper" / "en_US-ljspeech-medium.onnx"),
        "LV_PIPER_VI": str(MODELS / "piper" / "vi_VN-vais1000-medium.onnx"),
        "LV_VAD_ONNX": str(MODELS / "vad" / "silero_vad.onnx"),
        "HF_HUB_OFFLINE": "1",
        "TRANSFORMERS_OFFLINE": "1",
    })
    if args.gui:
        gui = HERE / "livevoice_gui.py"
        if not gui.is_file():
            raise SystemExit(f"Không tìm thấy giao diện: {gui}")
        env["QT_QPA_PLATFORM"] = "windows"
        cmd = [str(PYTHON), "-B", str(gui), "--host", args.host, "--port", str(args.port)]
        print("Chạy giao diện: " + " ".join(cmd))
        return subprocess.call(cmd, cwd=str(HERE), env=env)
    cmd = [
        str(PYTHON), "-B", str(HERE / "run_v3.py"),
        "--models", str(MODELS),
        "--opus-ct2", str(MODELS / "opus-ct2"),
        "--host", args.host,
        "--port", str(args.port),
    ]
    print("Chạy engine: " + " ".join(cmd))
    print(f"Kiểm tra: curl http://{args.host}:{args.port}/health")
    return subprocess.call(cmd, cwd=str(HERE), env=env)


if __name__ == "__main__":
    raise SystemExit(main())
