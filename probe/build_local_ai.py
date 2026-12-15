"""Build the pinned llama.cpp server for Android. GGUF weights stay outside all APKs."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", choices=["arm64-v8a", "x86_64"], default="arm64-v8a")
    parser.add_argument("--source", type=Path)
    parser.add_argument("--api", type=int, default=30)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    source = args.source or root / "build/llama-source/llama.cpp-b13171"
    if not (source / "CMakeLists.txt").is_file():
        raise SystemExit("Download llama.cpp tag b13171 into build/llama-source/llama.cpp-b13171, or pass --source")
    sdk = Path(os.getenv("ANDROID_HOME", "E:/android/sdk"))
    ndk = sdk / "ndk/27.2.12479018"
    cmake = sdk / "cmake/3.22.1/bin/cmake.exe"
    ninja = sdk / "cmake/3.22.1/bin/ninja.exe"
    build = root / "build/android-ai" / (args.abi + ("-api"+str(args.api) if args.api!=30 else ""))
    subprocess.run([str(cmake), "-S", str(source), "-B", str(build), "-G", "Ninja",
                    f"-DCMAKE_MAKE_PROGRAM={ninja}",
                    f"-DCMAKE_TOOLCHAIN_FILE={ndk / 'build/cmake/android.toolchain.cmake'}",
                    f"-DANDROID_ABI={args.abi}", f"-DANDROID_PLATFORM=android-{args.api}", "-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release",
                    "-DBUILD_SHARED_LIBS=OFF", "-DGGML_NATIVE=OFF", "-DGGML_OPENMP=OFF",
                    "-DGGML_BACKEND_DL=OFF", "-DGGML_LLAMAFILE=OFF", "-DLLAMA_OPENSSL=OFF",
                    "-DLLAMA_CURL=OFF", "-DLLAMA_BUILD_TESTS=OFF", "-DLLAMA_BUILD_EXAMPLES=OFF",
                    "-DLLAMA_BUILD_SERVER=ON"], check=True)
    subprocess.run([str(cmake), "--build", str(build), "--target", "llama-server", "-j", "6"], check=True)
    target = root / "build/android-ai/jniLibs" / args.abi / "libvmharvest_llama.so"
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(build / "bin/llama-server", target)
    strip = ndk / "toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe"
    subprocess.run([str(strip), str(target)], check=True)
    # A static libc++ avoids shipping another duplicate shared runtime.
    print(json.dumps({"abi": args.abi, "bytes": target.stat().st_size, "path": str(target)}))


if __name__ == "__main__":
    main()
