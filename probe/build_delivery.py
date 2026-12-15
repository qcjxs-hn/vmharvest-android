"""Build ABI or universal packages, enforce the size ceiling, and preserve installable artifacts."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abis", choices=["arm64-v8a", "x86_64", "universal"], nargs="+", default=["arm64-v8a", "x86_64"])
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    output = args.output or root / "dist/0.6.0"
    output.mkdir(parents=True, exist_ok=True)
    manifest = output / "manifest.json"
    rows = json.loads(manifest.read_text(encoding="utf-8")) if manifest.exists() else []
    for abi in args.abis:
        for native_abi in (["arm64-v8a", "x86_64"] if abi == "universal" else [abi]):
            binary = root / "build/android-ai/jniLibs" / native_abi / "libvmharvest_llama.so"
            if not binary.is_file():
                raise SystemExit(f"Build the native engine first: python probe/build_local_ai.py --abi {native_abi}")
        abi_args = [] if abi == "universal" else [f"-PtargetAbi={abi}"]
        subprocess.run([str(root / "gradlew.bat"), "--offline", "-PpythonRuntime", *abi_args,
                        ":app:assembleDebug", ":python-runtime:assembleDebug", "--console=plain"], cwd=root, check=True)
        metadata = json.loads((root / "app/build/outputs/apk/debug/output-metadata.json").read_text())
        assert metadata["applicationId"] == "com.vmharvest.agent", "Never deliver the QA package"
        files = []
        for module, name in [("app", f"vmharvest-agent-0.6.0-{abi}.apk"),
                             ("python-runtime", f"vmharvest-python-1.0.0-{abi}.apk")]:
            source = root / module / f"build/outputs/apk/debug/{module}-debug.apk"
            target = output / name
            shutil.copy2(source, target)
            files.append(target)
            rows = [row for row in rows if row["file"] != name]
            rows.append({"file": name, "abi": abi, "bytes": target.stat().st_size,
                         "sha256": hashlib.file_digest(target.open("rb"), "sha256").hexdigest(),
                         "signing": "debug", "min_sdk": 30})
        subprocess.run([sys.executable, str(root / "probe/check_apk_size.py"), *map(str, files)], check=True)
    manifest.write_text(json.dumps(rows, indent=2), encoding="utf-8")
    shutil.copy2(root / "docs/android-pc-parity.md", output / "installation.md")
    print(json.dumps(rows, indent=2))


if __name__ == "__main__":
    main()
