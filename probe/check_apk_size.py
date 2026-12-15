"""Enforce the requested 100 MB ceiling and keep GGUF weights out of every delivered APK."""
import argparse
import json
from pathlib import Path
import zipfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apks", type=Path, nargs="+")
    args = parser.parse_args()
    for file in args.apks:
        with zipfile.ZipFile(file) as archive:
            entries = archive.namelist()
            assert not any(name.lower().endswith(".gguf") for name in entries), "Model weights must stay outside APKs"
            abis = sorted({name.split("/")[1] for name in entries if name.startswith("lib/")})
        size = file.stat().st_size
        assert size < 100_000_000, f"APK exceeds 100 MB: {file}"
        print(json.dumps({"apk": str(file), "bytes": size, "MiB": round(size / 1048576, 2), "abis": abis}))


if __name__ == "__main__":
    main()
