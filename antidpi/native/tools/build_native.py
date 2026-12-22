#!/usr/bin/env python3
"""Build libnfqws2.so and libspake2.so for arm64-v8a, armeabi-v7a, x86_64 into antidpi/src/main/jniLibs/."""
import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT.parent
ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--ndk", type=Path, default=os.environ.get("ANDROID_NDK_HOME"))
    parser.add_argument("--out", type=Path, default=ROOT / "build")
    parser.add_argument("--jni-libs", type=Path, default=MODULE / "src/main/jniLibs")
    args = parser.parse_args()
    if not args.ndk:
        raise SystemExit("Set --ndk or ANDROID_NDK_HOME")
    ndk = args.ndk.resolve()
    out = args.out.resolve()
    jni_libs = args.jni_libs.resolve()

    out.mkdir(parents=True, exist_ok=True)
    subprocess.run([sys.executable, str(ROOT / "tools/build_nfqws2.py"), "--ndk", str(ndk), "--output", str(out)], check=True)
    subprocess.run([sys.executable, str(ROOT / "tools/build_spake2.py"), "--ndk", str(ndk), "--output", str(out)], check=True)

    for abi in ABIS:
        dest = jni_libs / abi
        dest.mkdir(parents=True, exist_ok=True)
        for lib in ("libnfqws2.so", "libspake2.so"):
            src = out / "stage/lib" / abi / lib
            if not src.is_file():
                raise SystemExit(f"Missing built library: {src}")
            shutil.copy2(src, dest / lib)
            print(f"STAGED {dest / lib}", flush=True)


if __name__ == "__main__":
    main()
