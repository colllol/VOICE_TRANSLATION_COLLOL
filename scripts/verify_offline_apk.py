"""Verify an offline LiveVoice APK against its packaged manifest and model lock.

The APK is the only artifact a user installs, so its provenance has to be
readable from the file itself: which commit built it, which offline assets it
carries, and whether every one of those assets still hashes to the pinned value.
"""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import zipfile

OFFLINE = "assets/offline/"
MANIFEST = OFFLINE + "manifest.tsv"
PROVENANCE = "assets/build-provenance.json"
LOCK = OFFLINE + "terms/offline-models.json"
REQUIRED_ASR = ("asr/ggml-PhoWhisper-base-q5_1.bin", "asr/ggml-base-q5_1.bin")


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    with Path(path).open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def read_manifest(text, origin):
    rows = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip():
            continue
        fields = line.split("\t")
        if len(fields) != 3:
            raise ValueError(f"{origin}:{number} cần 3 cột, thấy {len(fields)}")
        digest, size, name = fields
        if name in rows:
            raise ValueError(f"{origin}:{number} trùng mục {name}")
        rows[name] = (digest, int(size))
    if not rows:
        raise ValueError(f"{origin} rỗng")
    return rows


def verify_apk(apk, expected_source=None):
    apk = Path(apk)
    if not apk.is_file():
        raise ValueError(f"Không thấy APK: {apk}")
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        duplicates = sorted({n for n in names if names.count(n) > 1})
        if duplicates:
            raise ValueError(f"Duplicate ZIP entries: {duplicates[:5]}")
        if MANIFEST not in names:
            raise ValueError(f"APK thiếu {MANIFEST}")
        entries = read_manifest(archive.read(MANIFEST).decode("utf-8"), MANIFEST)

        packaged = {n[len(OFFLINE):] for n in names if n.startswith(OFFLINE) and n != MANIFEST}
        if packaged != set(entries):
            missing = sorted(set(entries) - packaged)
            extra = sorted(packaged - set(entries))
            raise ValueError(f"Offline file set không khớp manifest: thiếu {missing[:5]}, thừa {extra[:5]}")

        for name, (digest, size) in entries.items():
            data = archive.read(OFFLINE + name)
            if len(data) != size or sha256_bytes(data) != digest:
                raise ValueError(f"SHA-256/size sai cho {name}: {len(data)} bytes")

        for required in REQUIRED_ASR:
            if required not in entries:
                raise ValueError(f"APK thiếu model ASR bắt buộc: {required}")

        if LOCK in names:
            lock = json.loads(archive.read(LOCK).decode("utf-8"))
            for name, pinned in lock.items():
                if name in entries and pinned.get("sha256") != entries[name][0]:
                    raise ValueError(f"Lock và manifest lệch SHA-256 cho {name}")

        provenance = json.loads(archive.read(PROVENANCE).decode("utf-8")) if PROVENANCE in names else None
        if provenance is None:
            raise ValueError(f"APK thiếu {PROVENANCE}; build lại qua gradlew để ghi nguồn")

    if expected_source is not None:
        for key, value in expected_source.items():
            if provenance.get(key) != value:
                raise ValueError(f"Provenance lệch trường {key}: {provenance.get(key)!r} != {value!r}")

    return {
        "apk": str(apk),
        "sha256": sha256_file(apk),
        "bytes": apk.stat().st_size,
        "offline_files": len(entries),
        "asr_models": [n for n in REQUIRED_ASR if n in entries],
        "provenance": provenance,
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--expected-source", type=Path,
                        help="JSON với các trường provenance phải khớp (source_commit, dirty, ...)")
    args = parser.parse_args(argv)
    expected = json.loads(args.expected_source.read_text(encoding="utf-8")) if args.expected_source else None
    try:
        result = verify_apk(args.apk, expected_source=expected)
    except ValueError as error:
        print(f"FAILED: {error}", file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
