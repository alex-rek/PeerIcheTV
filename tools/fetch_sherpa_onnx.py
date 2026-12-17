"""Download the sherpa-onnx Android library used for speech subtitles and check its checksum.

The library is about 40 MB, so it is kept out of git: run this once before building.
"""
import hashlib
import pathlib
import urllib.request

VERSION = "2.0.4"
NAME = f"sherpa-onnx-static-link-onnxruntime-{VERSION}.aar"
URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/v{VERSION}/{NAME}"
SHA256 = "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087"
TARGET = pathlib.Path(__file__).resolve().parents[1] / "app" / "libs" / NAME


def digest(path):
    sha = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            sha.update(block)
    return sha.hexdigest()


def main():
    if TARGET.exists() and digest(TARGET) == SHA256:
        print(f"{NAME} is present")
        return
    TARGET.parent.mkdir(parents=True, exist_ok=True)
    partial = TARGET.with_suffix(".part")
    with urllib.request.urlopen(URL, timeout=60) as reply, open(partial, "wb") as out:
        while block := reply.read(1 << 20):
            out.write(block)
    actual = digest(partial)
    if actual != SHA256:
        partial.unlink()
        raise SystemExit(f"Checksum mismatch for {NAME}: {actual}")
    partial.replace(TARGET)
    print(f"Downloaded {NAME}")


if __name__ == "__main__":
    main()
