"""Đóng gói bản Windows cho LiveVoice V3 (script + mã nguồn + lock model).

Không nhét model hay venv vào zip: 25 file model nặng ~880 MB nên được tải và
kiểm SHA-256 trực tiếp bởi ``scripts/install_windows.py`` khi người dùng chạy.
Zip chứa đúng những gì cần để cài một lệnh trên Windows 10/11 64-bit có Python 3.12+.

Cách dùng:
    py -3.14 scripts/package_windows.py
    py -3.14 scripts/package_windows.py --out D:/duong/ra
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import zipfile
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
REPO = "colllol/VOICE_TRANSLATION_COLLOL"
PREFIX = "livevoice-windows-v3"

# (đường dẫn tương đối trong repo, đích trong zip) — tất cả là văn bản/Python.
FILES = [
    ("scripts/install_windows.py", f"{PREFIX}/scripts/install_windows.py"),
    ("scripts/windows-models.json", f"{PREFIX}/scripts/windows-models.json"),
    ("engine/run_v3.py", f"{PREFIX}/engine/run_v3.py"),
    ("engine/pyproject.toml", f"{PREFIX}/engine/pyproject.toml"),
    ("docs/WINDOWS-V3.md", f"{PREFIX}/docs/WINDOWS-V3.md"),
    ("docs/LIVEVOICE-V3.md", f"{PREFIX}/docs/LIVEVOICE-V3.md"),
    ("docs/PC-BRIDGE.md", f"{PREFIX}/docs/PC-BRIDGE.md"),
    ("THIRD-PARTY-NOTICES.md", f"{PREFIX}/THIRD-PARTY-NOTICES.md"),
    ("README.md", f"{PREFIX}/README.md"),
]


def engine_paths() -> list[tuple[Path, str]]:
    src = ROOT / "engine" / "livevoice_engine"
    return [
        (p, f"{PREFIX}/engine/livevoice_engine/{p.relative_to(src).as_posix()}")
        for p in sorted(src.rglob("*.py"))
    ]


def license_paths() -> list[tuple[Path, str]]:
    src = ROOT / "docs" / "offline-licenses"
    return [
        (p, f"{PREFIX}/docs/offline-licenses/{p.name}")
        for p in sorted(src.glob("*.txt"))
    ]


def requirements() -> str:
    return "\n".join([
        f"# LiveVoice V3 Windows bundle — sinh {datetime.now(timezone.utc).isoformat(timespec='seconds')}",
        "# Cài một lệnh (PowerShell, từ thư mục giải nén):",
        "",
        "    py -3.14 scripts/install_windows.py",
        "",
        "# Chỉ cài venv + model, không chạy server:",
        "    py -3.14 scripts/install_windows.py --setup",
        "",
        "# Chạy sau khi đã có model đúng SHA-256 (không cần mạng):",
        "    py -3.14 scripts/install_windows.py --offline",
        "",
        "# Mặc định cổng 8767; đổi bằng --port 8771",
        "# Kiểm tra: curl http://127.0.0.1:8767/health",
        "",
        "# Yêu cầu: Windows 10/11 64-bit, Python 3.12+ có pip/ensurepip, mạng lần đầu.",
        "# Cầu âm thanh hai cáp (pc_bridge) xem docs/PC-BRIDGE.md trong repo.",
        "# Giấy phép model và thành phần bên thứ ba: THIRD-PARTY-NOTICES.md, docs/offline-licenses/.",
        "",
    ]) + "\n"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", type=Path, default=ROOT / "dist", help="thư mục chứa zip")
    args = ap.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)

    commit = subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=str(ROOT), text=True
    ).strip()
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    zip_path = args.out / f"livevoice-windows-v3-{stamp}.zip"

    entries: list[tuple[Path, str]] = []
    for rel, dest in FILES:
        entries.append((ROOT / rel, dest))
    entries.extend(engine_paths())
    entries.extend(license_paths())
    for src, dest in entries:
        if not src.is_file():
            raise SystemExit(f"Thiếu file đóng gói: {src}")

    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for src, dest in entries:
            zf.write(src, dest)
        zf.writestr(f"{PREFIX}/HUONG-DAN.txt", requirements())
        zf.writestr(f"{PREFIX}/VERSION.json", json.dumps({
            "bundle": "livevoice-windows-v3",
            "commit": commit,
            "generated_utc": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "model_lock": "scripts/windows-models.json",
            "model_count": len(json.loads((HERE / "windows-models.json").read_text(encoding="utf-8"))),
        }, indent=2, ensure_ascii=False) + "\n")

    # Kiểm zip độc lập: CRC + đủ file + manifest khớp Local.
    with zipfile.ZipFile(zip_path, "r") as zf:
        bad = zf.testzip()
        if bad:
            raise SystemExit(f"CRC lỗi tại {bad}")
        names = set(zf.namelist())
        must = {dest for _, dest in entries} | {
            f"{PREFIX}/HUONG-DAN.txt", f"{PREFIX}/VERSION.json"
        }
        missing = must - names
        if missing:
            raise SystemExit("Zip thiếu: " + ", ".join(sorted(missing)))
        meta = json.loads(zf.read(f"{PREFIX}/VERSION.json"))
        if meta["commit"] != commit:
            raise SystemExit("VERSION.json commit không khớp HEAD")

    sha = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    print(f"ZIP:      {zip_path.resolve()}")
    print(f"COMMIT:   {commit}")
    print(f"FILES:    {len(entries) + 2}")
    print(f"SIZE:     {zip_path.stat().st_size} bytes")
    print(f"SHA256:   {sha}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
