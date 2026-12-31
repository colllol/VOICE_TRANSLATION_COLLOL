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
# python314._pth thêm runtime/ vào sys.path, không phải {app}; thêm {app}
# để các module cạnh launcher (livevoice_gui, model_manager) import được
# và {app}\livevoice_engine là bản engine duy nhất, mới nhất.
APP = HERE
if str(APP) not in sys.path:
    sys.path.insert(0, str(APP))
MODELS = HERE / "models"
LOCK = HERE / "scripts" / "windows-models.json"
PYTHON = RUNTIME / "python.exe"


PAIR_FILES = ("source.spm", "target.spm", "shared_vocabulary.json", "config.json", "model.bin")


def _pair_ready(folder: Path) -> bool:
    return all((folder / f).is_file() for f in PAIR_FILES)


def extra_opus_pairs() -> str:
    """Cặp OPUS CT2 ngoài vi<->en đã tải đủ trên đĩa (sắp xếp ổn định)."""
    root = MODELS / "opus-ct2"
    found = []
    if root.is_dir():
        for folder in sorted(root.iterdir()):
            if folder.is_dir() and "-" in folder.name and _pair_ready(folder):
                found.append(folder.name)
    return ",".join(found)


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
    # Chỉ model lõi (group core) là bắt buộc; model ngôn ngữ tùy chọn
    # (zh/ja/ko/de) được chọn qua checkbox ở Cài đặt nên thiếu không chặn khởi động.
    core = {k: v for k, v in lock.items() if v.get("group", "core") == "core"}
    core_missing = [r for r in missing if r in core]
    core_bad = [r for r in bad if r in core]
    optional_missing = [r for r in missing if r not in core]
    if core_missing or core_bad:
        raise SystemExit(
            "Model lõi chưa đủ hoặc sai SHA-256. Chạy lại LiveVoiceSetup.exe để tải lại;\n"
            f"thiếu: {core_missing[:5]}, sai: {core_bad[:5]}"
        )
    print(f"OK   {len(core)} model lõi đúng SHA-256 ({len(optional_missing)} model tùy chọn chưa tải — dùng mục Cài đặt trong ứng dụng để cài thêm)")


def main() -> int:
    ap = argparse.ArgumentParser(description="Chạy LiveVoice V3 (bản cài đặt Windows)")
    ap.add_argument("--port", type=int, default=8767, help="cổng WebSocket/HTTP (mặc định 8767)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--check-only", action="store_true", help="chỉ kiểm model rồi thoát")
    ap.add_argument("--gui", action="store_true", help="mở giao diện cửa sổ PySide6 (mặc định)")
    ap.add_argument("--engine", action="store_true", help="chạy riêng engine trong terminal (chế độ cũ)")
    args = ap.parse_args()

    if not PYTHON.is_file():
        raise SystemExit(f"Không tìm thấy runtime Python nhúng: {PYTHON}")
    # Chế độ mặc định là giao diện: double-click LiveVoiceStart.bat / shortcut
    # Desktop phải mở cửa sổ, không mở terminal engine. GUI có nút "Chạy Engine"
    # tự bật engine khi cần; ai muốn chạy riêng engine thì dùng --engine.
    if not args.engine:
        gui = HERE / "livevoice_gui.py"
        if not gui.is_file():
            raise SystemExit(f"Không tìm thấy giao diện: {gui}")
        check_models()
        env = os.environ.copy()
        env.update({
            "LV_MT": "opus-ct2",
            "LV_TTS": "piper",
            "LV_ALLOW_HEAVY": "1",
            "LV_STREAMING": "1",
            "LV_OPUS_EXTRA_PAIRS": extra_opus_pairs(),
            "LV_PIPER_VOICE_DIR": str(MODELS / "piper"),
            "LV_ASR_MODEL": str(MODELS / "asr-base"),
            "LV_ASR_MODEL_VI": str(MODELS / "asr-pho-tiny"),
            "LV_ASR_MODEL_EN": str(MODELS / "asr-tiny.en"),
            "LV_OPUS_CT2_DIR": str(MODELS / "opus-ct2"),
            "LV_PIPER_EN": str(MODELS / "piper" / "en_US-ljspeech-medium.onnx"),
            "LV_PIPER_VI": str(MODELS / "piper" / "vi_VN-vais1000-medium.onnx"),
            "LV_VAD_ONNX": str(MODELS / "vad" / "silero_vad.onnx"),
            "HF_HUB_OFFLINE": "1",
            "TRANSFORMERS_OFFLINE": "1",
            "QT_QPA_PLATFORM": "windows",
        })
        cmd = [str(PYTHON), "-B", str(gui), "--host", args.host, "--port", str(args.port)]
        print("Chạy giao diện: " + " ".join(cmd))
        return subprocess.call(cmd, cwd=str(HERE), env=env)

    check_models()
    if args.check_only:
        return 0

    env = os.environ.copy()
    env.update({
        "LV_MT": "opus-ct2",
        "LV_TTS": "piper",
        "LV_ALLOW_HEAVY": "1",
        "LV_STREAMING": "1",
        "LV_OPUS_EXTRA_PAIRS": extra_opus_pairs(),
        "LV_PIPER_VOICE_DIR": str(MODELS / "piper"),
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
