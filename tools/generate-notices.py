#!/usr/bin/env python3
"""Regenerate the notices distributed with the Rust binaries (Python 3.9+)."""
import argparse
from html.parser import HTMLParser
import json
from pathlib import Path
import re
import runpy
import subprocess

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "notices/iroh-kmp/THIRD-PARTY-NOTICES.txt"
MANIFEST = ["--manifest-path", str(ROOT / "native/Cargo.toml"), "--locked"]
SUPPLEMENTS = ROOT / "tools/license-texts"

# These registry archives omit the workspace license. The MIT-only objc2
# crates descend from rust-objc; preserve its original MIT attribution.
SUPPLEMENT_SOURCES = {
    "dlopen2-MIT.txt": "https://github.com/OpenByteDev/dlopen2/blob/cc80e4a0a90d499b677fdf7743699b4b3a43a989/LICENSE",
    "objc-MIT.txt": "https://github.com/madsmtm/objc2/blob/2f906ee24ffbaead6e18e1d573e2de5865e19b8f/LICENSE.txt",
    "UniFFI-MPL-2.0.txt": "https://github.com/mozilla/uniffi-rs/blob/00cd7e313cf73c78637161831ff17f8f53f7b824/LICENSE",
}


def command(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True)


def packages():
    platforms = runpy.run_path(str(ROOT / "tools/build-native.py"))
    wanted = set()
    for triple, _ in [*platforms["TARGETS"].values(), *platforms["ANDROID"].values()]:
        tree = command("cargo", "tree", *MANIFEST, "--target", triple, "--edges", "normal",
                       "--prefix", "none", "--format", "{p}", "--charset", "ascii")
        for line in tree.splitlines():
            name, version = line.split()[:2]
            wanted.add((name, version))
    metadata = json.loads(command("cargo", "metadata", *MANIFEST, "--format-version", "1"))
    return [pkg for pkg in metadata["packages"]
            if pkg["source"] and (pkg["name"], "v" + pkg["version"]) in wanted]


def notice_files(folder):
    # Include nested vendored notices (notably ring's BoringSSL, fiat and
    # once_cell licenses), but skip workflow YAML and similarly named code.
    return sorted(p for p in folder.rglob("*") if p.is_file()
                  and re.match(r"^(licen[cs]e|copying|notice|copyright|unlicense)(?:[-_.]|$)", p.name, re.I)
                  and p.suffix.lower() not in {".rs", ".yml", ".yaml", ".json"})


def texts_for(pkg):
    folder = Path(pkg["manifest_path"]).parent
    files = notice_files(folder)
    if pkg["license_file"]:
        files = sorted(set([*files, folder / pkg["license_file"]]))
    for path in files:
        yield path.relative_to(folder).as_posix(), path.read_text(encoding="utf-8")

    if pkg["name"] == "ring":
        # ring's LICENSE points to the per-file BoringSSL/ISC attributions.
        holders = set()
        for path in folder.rglob("*"):
            if path.suffix.lower() in {".rs", ".c", ".h", ".inl", ".pl", ".s", ".asm"}:
                for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
                    holder = re.match(r"^[/*#;@\s]*(Copyright\s+(?:\(c\)\s*)?[0-9].*?)\s*(?:\*/)?$", line, re.I)
                    if holder:
                        holders.add(holder.group(1))
        yield "Source file copyright notices", "\n".join(sorted(holders))

    if files and pkg["name"] != "siphasher":
        return
    # siphasher's COPYING states its terms by reference. Other workspaces
    # omit license files in subcrate archives but permit Apache-2.0.
    license_id = pkg["license"]
    if license_id == "MPL-2.0" and pkg["repository"] == "https://github.com/mozilla/uniffi-rs":
        supplement = "UniFFI-MPL-2.0.txt"
    elif license_id == "MIT" and pkg["name"] == "dlopen2":
        supplement = "dlopen2-MIT.txt"
    elif license_id == "MIT" and pkg["repository"] == "https://github.com/madsmtm/objc2":
        supplement = "objc-MIT.txt"
    elif "Apache-2.0" in re.split(r" OR |/", license_id):
        yield "Apache-2.0", (ROOT / "LICENSE").read_text(encoding="utf-8")
        return
    else:
        raise ValueError(f"Review missing upstream notices for {pkg['name']} {pkg['version']}")
    yield SUPPLEMENT_SOURCES[supplement], (SUPPLEMENTS / supplement).read_text(encoding="utf-8")


class VisibleText(HTMLParser):
    def __init__(self):
        super().__init__()
        self.chunks = []

    def handle_data(self, data):
        self.chunks.append(data)


def clean(value):
    return "\n".join(line.expandtabs(4).rstrip() for line in value.strip().splitlines())


def render():
    lines = ["Third-party notices for iroh-kmp", "",
             "The native binaries use the following locked Rust packages across supported targets.",
             "Source for each unmodified package, including MPL-covered UniFFI, is available at",
             "https://crates.io/api/v1/crates/<package>/<version>/download using the names below.",
             "Identical license texts are printed once. Numbers refer to the texts below.", ""]
    texts = {}
    for pkg in sorted(packages(), key=lambda p: (p["name"], p["version"])):
        lines.append(f"{pkg['name']} {pkg['version']}  |  {pkg['license']}")
        if pkg["authors"]:
            lines.append("  Authors: " + ", ".join(pkg["authors"]))
        for name, value in texts_for(pkg):
            number = texts.setdefault(clean(value), len(texts) + 1)
            lines.append(f"  [{number}] {name}")
        lines.append("")
    # The Kotlin bindings contain (and adapt) code from Gobley templates.
    # Gobley 0.3.7 and UniFFI 0.29.4 carry byte-identical MPL-2.0 files.
    mpl = clean((SUPPLEMENTS / "UniFFI-MPL-2.0.txt").read_text(encoding="utf-8"))
    lines.extend(["Gobley 0.3.7 Kotlin binding templates  |  MPL-2.0",
                  "  Source: https://github.com/gobley/gobley/tree/0309dc04fd8dbf89eb3cf9cd796c746b1979cce2",
                  "  The generated and adapted Kotlin sources are in this version's Maven sources JAR.",
                  f"  [{texts.setdefault(mpl, len(texts) + 1)}] LICENSE", ""])
    for value, number in texts.items():
        lines.extend([f"----- [{number}] -----", value, ""])

    sysroot = Path(command("rustc", "--print", "sysroot").strip())
    std = VisibleText()
    std.feed((sysroot / "share/doc/rust/COPYRIGHT-library.html").read_text(encoding="utf-8"))
    lines += [command("rustc", "--version").strip().split(" (")[0] + " standard library", "",
              re.sub(r"\n{3,}", "\n\n", clean("".join(std.chunks)))]
    return ("\n".join(lines) + "\n").encode("utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    result = render()
    if args.check:
        if not OUTPUT.is_file() or OUTPUT.read_bytes() != result:
            raise SystemExit("Third-party notices are stale. Run python3 tools/generate-notices.py")
    else:
        OUTPUT.parent.mkdir(parents=True, exist_ok=True)
        OUTPUT.write_bytes(result)
