"""为 Windows x64 构建同一组 DLL 与 C# 绑定。"""
import os
from pathlib import Path
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
GENERATOR = "https://github.com/NordSecurity/uniffi-bindgen-cs"
REVISION = "fc32e9bbf91ee66b0b92241f575cbce1bf5e3151"


def main():
    tools_dir = ROOT / "build/tools"
    generator = tools_dir / "bin/uniffi-bindgen-cs.exe"
    output = ROOT / "build/windows-core"
    output.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, CARGO_TARGET_DIR=str(ROOT / "build/rust"))
    if not generator.is_file() or "0.12.0+v0.32.0" not in subprocess.check_output([generator, "--version"], text=True):
        subprocess.run(["cargo", "install", "uniffi-bindgen-cs", "--locked", "--git", GENERATOR,
                        "--rev", REVISION, "--root", tools_dir], cwd=ROOT, env=env, check=True)
    target = "x86_64-pc-windows-msvc"
    subprocess.run(["cargo", "build", "--locked", "-p", "park-ffi", "--target", target, "--release"], cwd=ROOT, env=env, check=True)
    lib = ROOT / "build/rust" / target / "release/park_ffi.dll"
    subprocess.run([generator, "--library", lib, "--config", ROOT/"native/park-ffi/uniffi.toml",
                    "--no-format", "--out-dir", output], cwd=ROOT, check=True)
    shutil.copy2(lib, output / lib.name)


if __name__ == "__main__":
    main()
