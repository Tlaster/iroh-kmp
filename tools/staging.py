#!/usr/bin/env python3
"""Collect host-specific Gradle publications and verify the merged Maven repository."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import zipfile

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "build"
GROUP = Path("moe/tlaster")
NAME = "iroh-kmp"
NATIVES = ("macosarm64", "macosx64", "iosarm64", "iossimulatorarm64", "iosx64", "linuxx64", "mingwx64")
PARTS = {
    "apple": ("", *NATIVES[:5]),
    "linux": ("linuxx64",),
    "windows": ("mingwx64",),
    "android": ("android",),
}
JNA = {
    "macosArm64": "darwin-aarch64/libiroh_kmp_ffi.dylib",
    "macosX64": "darwin-x86-64/libiroh_kmp_ffi.dylib",
    "linuxX64": "linux-x86-64/libiroh_kmp_ffi.so",
    "mingwX64": "win32-x86-64/iroh_kmp_ffi.dll",
}
ANDROID_ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
ARTIFACT_EXTENSIONS = {".jar", ".klib", ".aar", ".module", ".pom"}


def is_publication_artifact(path):
    return path.suffix in ARTIFACT_EXTENSIONS or path.name.endswith("-kotlin-tooling-metadata.json")


def coordinate(target, version):
    return GROUP / (f"{NAME}-{target}" if target else NAME) / version


def copy_new(source, destination):
    if destination.exists():
        raise ValueError(f"Two build jobs produced {destination}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, destination)


def export(part, version):
    dest = BUILD / "part" / part
    for target in PARTS[part]:
        folder = coordinate(target, version)
        artifacts = [p for p in (BUILD / "maven" / folder).iterdir() if is_publication_artifact(p)]
        if not artifacts:
            raise ValueError(f"Missing {folder}")
        for artifact in artifacts:
            copy_new(artifact, dest / "maven" / folder / artifact.name)
    for target, path in JNA.items():
        if target.lower() in PARTS[part]:
            copy_new(BUILD / "rust-libs/release" / target / "jna" / path, dest / "desktop" / path)


def merge(parts):
    for part in PARTS:
        source = parts / f"part-{part}"
        if not source.is_dir():
            raise ValueError(f"Missing {source}")
        for file in source.rglob("*"):
            if file.is_file():
                copy_new(file, BUILD / file.relative_to(source))


NOTICES = ROOT / "notices/iroh-kmp/THIRD-PARTY-NOTICES.txt"


def validate_notices(archive, member):
    with zipfile.ZipFile(archive) as zipped:
        if zipped.read(member) != NOTICES.read_bytes():
            raise ValueError(f"Outdated third-party notices in {archive}")


def validate(version):
    maven = BUILD / "maven"
    resolved = set()
    for target in ("", "jvm", "android", *NATIVES):
        folder = maven / coordinate(target, version)
        artifact_id = folder.parent.name
        stem = f"{artifact_id}-{version}"
        ext = "klib" if target in NATIVES else ("aar" if target == "android" else "jar")
        for suffix in (".pom", ".module", "-sources.jar", "-javadoc.jar", f".{ext}"):
            if not (folder / (stem + suffix)).is_file():
                raise ValueError(f"Missing {folder / (stem + suffix)}")
        notice = "iroh-kmp/THIRD-PARTY-NOTICES.txt"
        validate_notices(folder / f"{stem}-notices.jar", "META-INF/" + notice)
        if target == "jvm":
            validate_notices(folder / f"{stem}.jar", "META-INF/" + notice)
        if target == "android":
            validate_notices(folder / f"{stem}.aar", "assets/" + notice)
        if not target:
            json.loads((folder / f"{stem}-kotlin-tooling-metadata.json").read_text())
        metadata = json.loads((folder / f"{stem}.module").read_text())
        for variant in metadata["variants"]:
            for item in variant.get("files", []):
                file = folder / item["url"]
                if file.stat().st_size != item["size"] or hashlib.sha256(file.read_bytes()).hexdigest() != item["sha256"]:
                    raise ValueError(f"Gradle metadata integrity mismatch: {file}")
            external = variant.get("available-at")
            if external:
                ref = folder / external["url"]
                if not ref.is_file():
                    raise ValueError(f"Missing Gradle module {ref}")
                if not target:
                    resolved.add(external["module"])
        if target in NATIVES:
            with zipfile.ZipFile(folder / f"{stem}-cinterop-iroh.klib") as klib:
                archives = [p for p in klib.namelist() if p.endswith("/libiroh_kmp_ffi.a")]
                if len(archives) != 1 or NOTICES.read_bytes() not in klib.read(archives[0]):
                    raise ValueError(f"Missing Rust archive or embedded third-party notices in {target}")
        if target in ("jvm", "android"):
            with zipfile.ZipFile(folder / f"{stem}.{ext}") as archive:
                required = JNA.values() if target == "jvm" else (
                    f"jni/{abi}/libiroh_kmp_ffi.so" for abi in ANDROID_ABIS)
                for name in required:
                    if archive.getinfo(name).file_size == 0:
                        raise ValueError(f"Empty {name}")
    expected = {f"{NAME}-{target}" for target in ("jvm", "android", *NATIVES)}
    if resolved != expected:
        raise ValueError(f"KMP metadata platform mismatch: {resolved ^ expected}")
    print(f"Verified {NAME}:{version}: {len(expected) + 1} Maven publications, 4 desktop and 4 Android binaries.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    subs = parser.add_subparsers(dest="op", required=True)
    ex = subs.add_parser("export")
    ex.add_argument("part", choices=PARTS)
    ex.add_argument("version")
    me = subs.add_parser("merge")
    me.add_argument("parts", type=Path)
    subs.add_parser("validate").add_argument("version")
    args = parser.parse_args()
    if args.op == "export":
        export(args.part, args.version)
    elif args.op == "merge":
        merge(args.parts)
    else:
        validate(args.version)
