"""Đóng gói bản demo: APK + mã nguồn + fixture + tài liệu + manifest kiểm tra.

Vì sao có script này: gói phát hành phải tái lập được bằng một lệnh, và mọi
con số trong manifest phải sinh ra từ file thật trên đĩa (kích thước, SHA-256,
phiên bản) chứ không chép tay — chép tay là cách nhanh nhất để gói sai lệch
với mã nguồn.

Gói phải **tự chạy được**: `engine/tests/test_e2e_loopback.py` import
`tools.loopback_demo`, nên `tools/` phải nằm cùng cấp `engine/` như trong repo.
Thiếu nó thì `pytest` chết ngay lúc collect — đã gặp thật.

Chạy: python tools/package_demo.py
Kết quả: dist/livevoice-demo-<version>/ và dist/livevoice-demo-<version>.zip
"""

from __future__ import annotations

import hashlib
import shutil
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENGINE = ROOT / "engine"
APK = ROOT / "android/app/build/outputs/apk/debug/app-debug.apk"

# Cây nguồn đưa vào zip, giữ đúng đường dẫn tương đối của repo.
SOURCE_TREES = ["engine", "tools", "test"]

# Tài liệu đi kèm gói: người dùng cần mấy file này, phần còn lại là nội bộ.
DOCS = ["USER-GUIDE.md", "ARCHITECTURE.md", "CONTRACT.md", "QUALITY-REPORT.md"]

# Không đóng gói model/cache/dữ liệu sinh ra khi chạy: gói phải nhẹ và không
# chứa trọng số tải về được (bản quyền + dung lượng).
EXCLUDE_DIRS = {"__pycache__", ".pytest_cache", ".gradle", "build", ".venv", "node_modules"}
# `.wav` KHÔNG bị loại: fixture là đầu vào bắt buộc của demo loopback, không có
# thì người nhận gói không chạy thử được gì. Chúng chỉ ~670 KB tổng.
EXCLUDE_SUFFIX = {".pyc", ".pyo", ".log", ".zip"}
EXCLUDE_FILES = {
    "tools/package_demo.py",  # script đóng gói của repo, vô nghĩa trong gói
    "tools/last_run.json",  # kết quả lần chạy trước, dễ gây hiểu nhầm
    "test/quality/bench_real.json",  # output đo, không phải nguồn
    "test/quality/eval_quality.json",
}


def version() -> str:
    for line in (ENGINE / "pyproject.toml").read_text(encoding="utf-8").splitlines():
        if line.startswith("version"):
            return line.split("=", 1)[1].strip().strip('"').strip("'")
    raise SystemExit("không đọc được version trong engine/pyproject.toml")


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def source_files() -> list[Path]:
    """Liệt kê file nguồn cần đóng, đã áp bộ lọc."""
    picked: list[Path] = []
    for tree in SOURCE_TREES:
        base = ROOT / tree
        if not base.is_dir():
            raise SystemExit(f"thiếu thư mục nguồn: {base}")
        for path in sorted(base.rglob("*")):
            if path.is_dir() or any(part in EXCLUDE_DIRS for part in path.parts):
                continue
            rel = path.relative_to(ROOT).as_posix()
            if path.suffix in EXCLUDE_SUFFIX or rel in EXCLUDE_FILES:
                continue
            picked.append(path)
    return picked


def add_source(zip_path: Path) -> int:
    """Nén cây nguồn giữ nguyên đường dẫn repo, trả về số file đã thêm."""
    files = source_files()
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
        for path in files:
            zf.write(path, path.relative_to(ROOT))
    return len(files)


def run_scripts(dest: Path) -> None:
    """Sinh script chạy engine cho cả Windows và POSIX.

    Ghi bằng `newline=""` để không bị Windows đổi `\\n` thành `\\r\\n`: file .sh
    có `\\r` sẽ hỏng shebang, còn .bat thì thành `\\r\\r\\n`.
    """
    win = (
        "@echo off\r\n"
        "REM Chay engine LiveVoice. Doi cong bang: set LV_PORT=8765\r\n"
        "setlocal\r\n"
        "if \"%LV_HOST%\"==\"\" set LV_HOST=0.0.0.0\r\n"
        "if \"%LV_PORT%\"==\"\" set LV_PORT=8765\r\n"
        "cd /d \"%~dp0engine\"\r\n"
        "python -m livevoice_engine --host %LV_HOST% --port %LV_PORT%\r\n"
    )
    (dest / "run-engine.bat").write_text(win, encoding="utf-8", newline="")

    sh = (
        "#!/usr/bin/env sh\n"
        "# Chạy engine LiveVoice. Đổi cổng bằng: LV_PORT=8765 ./run-engine.sh\n"
        "set -e\n"
        ": \"${LV_HOST:=0.0.0.0}\"\n"
        ": \"${LV_PORT:=8765}\"\n"
        "cd \"$(dirname \"$0\")/engine\"\n"
        "exec python -m livevoice_engine --host \"$LV_HOST\" --port \"$LV_PORT\"\n"
    )
    p = dest / "run-engine.sh"
    p.write_text(sh, encoding="utf-8", newline="")
    p.chmod(0o755)


def main() -> int:
    if not APK.is_file():
        raise SystemExit(f"thiếu APK: {APK}\nChạy trước: cd android && ./gradlew :app:assembleDebug")

    ver = version()
    out = ROOT / "dist" / f"livevoice-demo-{ver}"
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)

    # 1) APK
    apk_dst = out / f"LiveVoice-{ver}-debug.apk"
    shutil.copy2(APK, apk_dst)

    # 2) Mã nguồn + fixture
    src_zip = out / f"livevoice-src-{ver}.zip"
    n_files = add_source(src_zip)

    # 3) Tài liệu
    docs_out = out / "docs"
    docs_out.mkdir()
    missing = []
    for name in DOCS:
        src = ROOT / "docs" / name
        if src.is_file():
            shutil.copy2(src, docs_out / name)
        else:
            missing.append(name)
    shutil.copy2(ROOT / "README.md", out / "README.md")
    if (ROOT / "dist/EVIDENCE.md").is_file():
        shutil.copy2(ROOT / "dist/EVIDENCE.md", docs_out / "EVIDENCE.md")

    # 4) Script chạy
    run_scripts(out)

    # 5) Checksum — sinh từ chính các file vừa tạo
    lines = []
    for path in sorted(out.rglob("*")):
        if path.is_file() and path.name != "SHA256SUMS.txt":
            rel = path.relative_to(out).as_posix()
            lines.append(f"{sha256(path)}  {rel}")
    (out / "SHA256SUMS.txt").write_text(
        "\n".join(lines) + "\n", encoding="utf-8", newline=""
    )

    # 6) Nén cả thư mục thành một file để gửi đi
    final = ROOT / "dist" / f"livevoice-demo-{ver}.zip"
    if final.exists():
        final.unlink()
    with zipfile.ZipFile(final, "w", zipfile.ZIP_DEFLATED) as zf:
        for path in sorted(out.rglob("*")):
            if path.is_file():
                zf.write(path, Path(out.name) / path.relative_to(out))

    print(f"version      : {ver}")
    print(f"file nguồn   : {n_files}")
    print(f"apk          : {apk_dst.stat().st_size} B  sha={sha256(apk_dst)[:16]}")
    print(f"gói          : {final}  ({final.stat().st_size} B)")
    if missing:
        print(f"THIẾU tài liệu: {', '.join(missing)}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())