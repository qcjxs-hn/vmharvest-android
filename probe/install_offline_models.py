"""Install model data separately; this does not install APKs or start the Agent."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="com.vmharvest.agent")
    parser.add_argument("--models", type=Path, default=Path(__file__).resolve().parents[2] / "vmharvest-models")
    args = parser.parse_args()
    if args.package not in {"com.vmharvest.agent", "com.vmharvest.agent.qa"}:
        parser.error("Use the Agent or its dedicated QA package")
    names = {"model.gguf": "Qwen3VL-2B-Instruct-Q4_K_M.gguf",
             "mmproj.gguf": "mmproj-Qwen3VL-2B-Instruct-Q8_0.gguf"}
    root = f"/sdcard/Android/data/{args.package}/files/offline-ai"
    adb = ["adb", "-s", args.serial]
    subprocess.run([*adb, "shell", "mkdir", "-p", root], check=True)
    manifest = {}
    for dest, source in names.items():
        file = args.models / source
        with file.open("rb") as stream:
            if stream.read(4) != b"GGUF": raise ValueError("Invalid GGUF model header")
        with file.open("rb") as stream: sha = hashlib.file_digest(stream, "sha256").hexdigest()
        manifest[dest] = {"bytes": file.stat().st_size, "sha256": sha}
        subprocess.run([*adb, "push", str(file), f"{root}/{dest}"], check=True)
    with tempfile.TemporaryDirectory(prefix="offline-models-") as temp:
        file = Path(temp) / "manifest.json"
        file.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        subprocess.run([*adb, "push", str(file), root + "/manifest.json"], check=True)
    print(json.dumps({"directory": root, "total_bytes": sum(row["bytes"] for row in manifest.values())}))


if __name__ == "__main__":
    main()
