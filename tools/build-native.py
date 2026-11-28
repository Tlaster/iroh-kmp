#!/usr/bin/env python3
"""Build one platform's Rust library and prepare its Kotlin/Native or JNA inputs."""
import argparse
import os
from pathlib import Path
import platform
import shlex
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
LIB = "iroh_kmp_ffi"
TARGETS = {
    "macosArm64": ("aarch64-apple-darwin", "darwin-aarch64"),
    "macosX64": ("x86_64-apple-darwin", "darwin-x86-64"),
    "iosArm64": ("aarch64-apple-ios", None),
    "iosSimulatorArm64": ("aarch64-apple-ios-sim", None),
    "iosX64": ("x86_64-apple-ios", None),
    "linuxX64": ("x86_64-unknown-linux-gnu", "linux-x86-64"),
    "mingwX64": ("x86_64-pc-windows-gnu", "win32-x86-64"),
}
# NDK compiler prefixes differ from Rust's target triple on ARMv7.
ANDROID = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android"),
    "armeabi-v7a": ("armv7-linux-androideabi", "armv7a-linux-androideabi"),
    "x86": ("i686-linux-android", "i686-linux-android"),
    "x86_64": ("x86_64-linux-android", "x86_64-linux-android"),
}
NDK = "28.2.13676358"


def stage(source, dest):
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.unlink(missing_ok=True)
    try:
        os.link(source, dest)
    except OSError:
        shutil.copy2(source, dest)


def android_tools():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    ndk = os.environ.get("ANDROID_NDK_HOME") or os.environ.get("ANDROID_NDK_ROOT")
    # Prefer the pinned version, even if a CI image also exports a different default.
    if sdk and (Path(sdk) / "ndk" / NDK).is_dir():
        ndk = Path(sdk) / "ndk" / NDK
    if not ndk:
        sys.exit(f"Install Android NDK {NDK} and set ANDROID_HOME or ANDROID_NDK_HOME")
    host = {"Darwin": "darwin", "Linux": "linux", "Windows": "windows"}[platform.system()]
    return Path(ndk) / "toolchains" / "llvm" / "prebuilt" / f"{host}-x86_64" / "bin"


def android_env(env, target, prefix, tools):
    # Invoke the actual clang executable (including on Windows) with an NDK target.
    suffix = ".exe" if platform.system() == "Windows" else ""
    cc = tools / f"clang{suffix}"
    cxx = tools / f"clang++{suffix}"
    ar = tools / f"llvm-ar{suffix}"
    driver = tools / (f"{prefix}26-clang.cmd" if suffix else f"{prefix}26-clang")
    key = target.replace("-", "_")
    return dict(env, **{
        f"CARGO_TARGET_{key.upper()}_LINKER": str(driver),
        f"CC_{key}": str(cc), f"CXX_{key}": str(cxx), f"AR_{key}": str(ar),
        f"CFLAGS_{key}": f"--target={prefix}26",
        f"CXXFLAGS_{key}": f"--target={prefix}26",
    })


def cargo_build(target, profile, env, static):
    command = ["cargo", "rustc" if static else "build", "--locked", "--lib",
               "--manifest-path", str(ROOT / "native/Cargo.toml"), "--target", target]
    if profile == "release":
        command.append("--release")
    flags = []
    if static:
        proc = subprocess.Popen(command + ["--", "--print", "native-static-libs"],
                                cwd=ROOT, env=env, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True)
        for line in proc.stdout:
            print(line, end="", flush=True)
            if line.startswith("note: native-static-libs:"):
                flags = shlex.split(line.split("native-static-libs:", 1)[1])
        if proc.wait():
            raise subprocess.CalledProcessError(proc.returncode, command)
        if not flags:
            sys.exit(f"Rust did not report native linker inputs for {target}")
    else:
        subprocess.run(command, check=True, env=env, cwd=ROOT)
    return Path(env["CARGO_TARGET_DIR"]) / target / profile, flags


def mac_jna(target, rust_dir, flags, dest, env):
    # Keep the JNA export set small and produce a dyld/code-signable Mach-O.
    lib = rust_dir / f"lib{LIB}.dylib"
    symbols = subprocess.check_output(["xcrun", "nm", "-gjU", lib], text=True)
    exported = [s for s in symbols.splitlines() if s.startswith((f"_ffi_{LIB}_", f"_uniffi_{LIB}_"))]
    if not exported:
        sys.exit("No UniFFI exports found")
    dest.parent.mkdir(parents=True, exist_ok=True)
    exports = dest.parent.parent.parent / "exports.txt"
    exports.write_text("\n".join(exported) + "\n")
    arch = "arm64" if target.startswith("aarch64") else "x86_64"
    subprocess.run(["xcrun", "--sdk", "macosx", "clang", "-dynamiclib", "-arch", arch,
                    "-mmacosx-version-min=11.0", f"-Wl,-force_load,{rust_dir}/lib{LIB}.a",
                    f"-Wl,-exported_symbols_list,{exports}", "-Wl,-dead_strip",
                    f"-Wl,-install_name,@rpath/lib{LIB}.dylib", *flags, "-o", dest],
                   env=env, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=[*TARGETS, "android"])
    parser.add_argument("--profile", choices=["debug", "release"], default="release")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ)
    env["CARGO_TARGET_DIR"] = str(Path(env.get("CARGO_TARGET_DIR", ROOT / "build/cargo")).resolve())
    env.update(MACOSX_DEPLOYMENT_TARGET="11.0", IPHONEOS_DEPLOYMENT_TARGET="14.0")
    if args.target == "android":
        tools = android_tools()
        for abi, (triple, prefix) in ANDROID.items():
            build, _ = cargo_build(triple, args.profile, android_env(env, triple, prefix, tools), False)
            stage(build / f"lib{LIB}.so", out / abi / f"lib{LIB}.so")
        return

    triple, jna_path = TARGETS[args.target]
    build, flags = cargo_build(triple, args.profile, env, True)
    archive = f"lib{LIB}.a"
    stage(build / archive, out / archive)
    # cinterop embeds the archive. The directory and search path are local to the
    # producer; the consumer only needs the public system link flags in the KLIB.
    search_path = Path(os.path.relpath(out, ROOT)).as_posix()
    definition = f'staticLibraries = {archive}\nlibraryPaths = "{search_path}"\n'
    (out / "iroh.def").write_text(definition + "linkerOpts = " + " ".join(flags) + "\n")
    if jna_path:
        jna_dir = out / "jna" / jna_path
        if args.target.startswith("macos"):
            mac_jna(triple, build, flags, jna_dir / f"lib{LIB}.dylib", env)
        else:
            dyn = f"{LIB}.dll" if args.target == "mingwX64" else f"lib{LIB}.so"
            stage(build / dyn, jna_dir / dyn)


if __name__ == "__main__":
    main()
