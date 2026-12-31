"""Cài thêm / gỡ model ngôn ngữ trong ứng dụng LiveVoice V3 (Windows).

Đọc danh sách models từ ``scripts/windows-models.json`` (cùng manifest với
installer Inno), tải file còn thiếu hoặc sai SHA-256 từ cache bền
``{localappdata}\\LiveVoice V3\\SetupCache`` hoặc tải trực tiếp rồi copy sang
``{app}\\models``. Không can thiệp model lõi (group ``core``).
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
# Trong bản cài Inno: model_manager.py nằm cạnh models/ và scripts/.
# Trong repo: nằm ở packaging/windows-inno/, còn models/scripts ở gốc repo.
ROOT = HERE.parents[1] if HERE.parent.name == "packaging" else HERE
MODELS = ROOT / "models"
LOCK = ROOT / "scripts" / "windows-models.json"
CACHE = Path(os.environ.get("LOCALAPPDATA", str(HERE))) / "LiveVoice V3" / "SetupCache"

LANG_TITLES = {
    "zh": "Tiếng Trung (中文)",
    "ja": "Tiếng Nhật (日本語)",
    "ko": "Tiếng Hàn (한국어)",
    "de": "Tiếng Đức (Deutsch)",
}
PAIR_FILES = ("source.spm", "target.spm", "shared_vocabulary.json", "config.json", "model.bin")


def load_lock() -> dict[str, dict]:
    return json.loads(LOCK.read_text(encoding="utf-8"))


def language_groups(lock: dict[str, dict] | None = None) -> list[str]:
    """Các nhóm ngôn ngữ tùy chọn có trong manifest, thứ tự ổn định."""
    lock = lock if lock is not None else load_lock()
    return [g for g in ("zh", "ja", "ko", "de") if any(m.get("group") == g for m in lock.values())]


def group_status(group: str, lock: dict[str, dict] | None = None) -> dict:
    """Trạng thái ``installed/total/bytes`` của một nhóm ngôn ngữ."""
    lock = lock if lock is not None else load_lock()
    items = {k: v for k, v in lock.items() if v.get("group") == group}
    installed, total_bytes = 0, 0
    for rel, item in items.items():
        path = MODELS / Path(rel).relative_to("models")
        if path.is_file() and _sha256(path) == item["sha256"]:
            installed += 1
        else:
            total_bytes += _cache_size(path, item)
    return {"installed": installed, "total": len(items), "missing_bytes": total_bytes}


def _cache_size(dest: Path, item: dict) -> int:
    cache_file = CACHE / dest.relative_to(MODELS)
    if cache_file.is_file() and _sha256(cache_file) == item["sha256"]:
        return 0
    return int(item.get("size", 0) or 0)


def _sha256(path: Path) -> str:
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def active_opus_pairs() -> list[str]:
    root = MODELS / "opus-ct2"
    out = []
    if root.is_dir():
        for folder in sorted(root.iterdir()):
            if folder.is_dir() and "-" in folder.name and all((folder / f).is_file() for f in PAIR_FILES):
                out.append(folder.name)
    return out


def active_piper_voices() -> list[str]:
    folder = MODELS / "piper"
    if not folder.is_dir():
        return []
    out = []
    for p in folder.glob("*.onnx.json"):
        wav = folder / p.name[:-len(".json")]
        if wav.is_file():
            out.append(wav.name)
    return sorted(out)


def install_group(group: str, progress=None) -> dict:
    """Tải/copy đủ file của nhóm ngôn ngữ; trả ``{"ok", "installed", "error"}``."""
    lock = load_lock()
    items = {k: v for k, v in lock.items() if v.get("group") == group}
    if not items:
        return {"ok": False, "installed": 0, "error": f"Không có nhóm model {group!r}"}
    installed, failed = 0, []
    for rel, item in sorted(items.items()):
        dest = MODELS / Path(rel).relative_to("models")
        cache_file = CACHE / Path(rel).relative_to("models")
        if dest.is_file() and _sha256(dest) == item["sha256"]:
            installed += 1
            continue
        try:
            if not (cache_file.is_file() and _sha256(cache_file) == item["sha256"]):
                cache_file.parent.mkdir(parents=True, exist_ok=True)
                tmp = cache_file.with_suffix(cache_file.suffix + ".part")
                req = urllib.request.Request(item["url"], headers={"User-Agent": "LiveVoice-ModelManager"})
                with urllib.request.urlopen(req, timeout=180) as resp, tmp.open("wb") as out:
                    while True:
                        chunk = resp.read(1 << 20)
                        if not chunk:
                            break
                        out.write(chunk)
                if _sha256(tmp) != item["sha256"]:
                    tmp.unlink(missing_ok=True)
                    raise ValueError("Sai SHA-256 sau khi tải")
                tmp.replace(cache_file)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(cache_file, dest)
            installed += 1
            if progress:
                progress(rel, installed, len(items))
        except Exception as exc:  # noqa: BLE001 - báo lỗi từng file, không dừng cả ứng dụng
            failed.append(f"{Path(rel).name}: {type(exc).__name__}")
    return {
        "ok": not failed,
        "installed": installed,
        "total": len(items),
        "error": "; ".join(failed[:3]) if failed else "",
    }


def uninstall_group(group: str) -> dict:
    """Gỡ file model của nhóm ngôn ngữ tùy chọn (không đụng nhóm core)."""
    lock = load_lock()
    items = {k: v for k, v in lock.items() if v.get("group") == group}
    removed = 0
    for rel in items:
        dest = MODELS / Path(rel).relative_to("models")
        if dest.is_file():
            dest.unlink()
            removed += 1
    # Dọn thư mục cặp MT trống
    root = MODELS / "opus-ct2"
    if root.is_dir():
        for folder in root.iterdir():
            if folder.is_dir() and not any(folder.iterdir()):
                folder.rmdir()
    return {"ok": True, "removed": removed}
