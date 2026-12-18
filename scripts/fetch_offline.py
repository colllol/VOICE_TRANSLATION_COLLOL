"""Prepare offline assets with pinned sources. Run after fetch_personal_voice.py."""
import json
import os
import shutil
import subprocess
from pathlib import Path

from fetch_personal_voice import digest, fetch

HERE = Path(__file__).resolve().parent
LOCK = HERE / "offline-models.json"
ROOT = HERE.parent / "models/offline-dev7"
OUT = ROOT / "assets/offline"
DEFAULT_QUANTIZER = HERE.parent / ("third_party/whisper.cpp/build-desk/bin/whisper-quantize" + (".exe" if os.name == "nt" else ""))
LICENSE_FILES = ("M2M100.txt", "OpenRAIL-M.txt", "PhoWhisper.txt", "Whisper.txt", "NOTICE.txt")


def prepare_asset(source, dest, root, quantizer=None):
    """Install one locked asset. Verified files need no network or tools."""
    dest = Path(dest)
    root = Path(root) if root is not None else ROOT
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and digest(dest) == source["sha256"]:
        print(f"OK {dest.name} {source['sha256']}")
        return dest
    if "url" in source:
        fetch(source["url"] + "?download=true", source["sha256"], dest)
        return dest
    rule = source["quantize"]
    tool = quantizer or os.environ.get("WHISPER_QUANTIZE") or DEFAULT_QUANTIZER
    if not Path(tool).is_file():
        raise RuntimeError(
            f"whisper-quantize is required for {dest.name}; set WHISPER_QUANTIZE or build "
            f"whisper.cpp at {rule['whisper_cpp_commit']}"
        )
    source_file = root / ".cache" / Path(rule["url"]).name
    fetch(rule["url"], rule["sha256"], source_file)
    temp = dest.with_name(dest.name + ".part")
    subprocess.run(
        [str(tool), str(source_file), str(temp), rule["type"]],
        check=True, cwd=str(root),
    )
    if digest(temp) != source["sha256"]:
        temp.unlink(missing_ok=True)
        raise ValueError(
            f"Quantized SHA-256 mismatch: {dest.name} (source {rule['sha256']}, "
            f"whisper.cpp {rule['whisper_cpp_commit']})"
        )
    temp.replace(dest)
    print(f"OK {dest.name} {source['sha256']} (quantized)")
    return dest


def main():
    root = Path(os.environ.get("LV_OFFLINE_ROOT", ROOT))
    out = root / "assets/offline"
    for name, source in json.loads(LOCK.read_text(encoding="utf-8")).items():
        dest = (root if name.endswith("tokenizer.json") else out) / name
        prepare_asset(source, dest, root)

    model = json.loads((root / "mt/tokenizer.json").read_text(encoding="utf-8"))["model"]
    # Keep original ids, including language tokens. Never reorder the merge ranks.
    with (out / "mt/bpe.tsv").open("w", encoding="utf-8", newline="\n") as dst:
        for piece, idx in sorted(model["vocab"].items(), key=lambda item: item[1]):
            dst.write(f"{idx}\t{piece}\n")
        for merge in model["merges"]:
            dst.write(merge + "\n")
    terms = out / "terms"
    terms.mkdir(exist_ok=True)
    for name in LICENSE_FILES:
        shutil.copyfile(HERE.parent / "docs/offline-licenses" / name, terms / name)
    shutil.copyfile(LOCK, terms / LOCK.name)
    allowed = set(json.loads(LOCK.read_text(encoding="utf-8"))) - {"mt/tokenizer.json"}
    allowed.add("mt/bpe.tsv")
    allowed.update("terms/" + f for f in (*LICENSE_FILES, LOCK.name))
    paths = sorted(out / name for name in allowed)
    if set(p for p in out.rglob("*") if p.is_file()) - set(paths) - {out / "manifest.tsv"}:
        raise ValueError("Unexpected files in offline assets; refusing to package")
    with (out / "manifest.tsv").open("w", encoding="utf-8", newline="\n") as manifest:
        for path in paths:
            manifest.write(f"{digest(path)}\t{path.stat().st_size}\t{path.relative_to(out).as_posix()}\n")


if __name__ == "__main__":
    main()