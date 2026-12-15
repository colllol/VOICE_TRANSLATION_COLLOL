"""Prepare the pinned Android/arm64 voice runtime and model; run before Gradle."""
import hashlib
import shutil
import tarfile
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / "models" / "pocket-dev6"
ASSETS = ROOT / "assets" / "pocket"
RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
MODEL = "sherpa-onnx-pocket-tts-int8-2026-01-26"
FILES = ("lm_flow.int8.onnx", "lm_main.int8.onnx", "encoder.onnx", "decoder.int8.onnx",
         "text_conditioner.onnx", "vocab.json", "token_scores.json", "LICENSE", "README.md")


def digest(path):
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def fetch(url, checksum, dest):
    if not dest.is_file() or digest(dest) != checksum:
        with tempfile.TemporaryDirectory(dir=ROOT) as folder:
            temp = Path(folder) / "download"
            with urllib.request.urlopen(url, timeout=120) as response, temp.open("wb") as out:
                shutil.copyfileobj(response, out)
            if digest(temp) != checksum:
                raise ValueError(f"SHA-256 mismatch: {dest.name}")
            temp.replace(dest)
    print(f"OK {dest.name} {checksum}")
    return dest


def main():
    ASSETS.mkdir(exist_ok=True, parents=True)
    aar = "sherpa-onnx-static-link-onnxruntime-1.13.0.aar"
    fetch(RELEASES + "v1.13.0/" + aar,
          "03efd25ed3c9e8b4ff96ab7806ceb42e7606c49448e9cf6ef8686dcbe79f2e4f", ROOT / aar)
    model = fetch(RELEASES + f"tts-models/{MODEL}.tar.bz2",
                  "f4da7c7bd465f7b91e89191487fe90504396a51d6f0bcf94d0787633e2657293",
                  ROOT / f"{MODEL}.tar.bz2")
    fetch("https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v1.13.0/LICENSE",
          "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
          ASSETS / "LICENSE-sherpa.txt")
    fetch("https://raw.githubusercontent.com/microsoft/onnxruntime/v1.22.0/LICENSE",
          "2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c",
          ASSETS / "LICENSE-onnxruntime.txt")
    # Only these named files: never put reference voices or the tarball into the APK.
    with tarfile.open(model, "r:bz2") as archive, tempfile.TemporaryDirectory(dir=ROOT) as tmp:
        wanted = {f"{MODEL}/{name}": name for name in FILES}
        for member in archive:
            if member.name not in wanted:
                continue
            name = wanted.pop(member.name)
            if not member.isfile():
                raise ValueError(name)
            path = Path(tmp) / name
            source = archive.extractfile(member)
            if source is None:
                raise ValueError(name)
            with source, path.open("wb") as out:
                shutil.copyfileobj(source, out)
        if wanted:
            raise ValueError(f"Missing files: {wanted}")
        for name in FILES:
            (Path(tmp) / name).replace(ASSETS / name)
    print(f"Prepared {len(FILES)} model and attribution files in {ASSETS}")


if __name__ == "__main__":
    main()
