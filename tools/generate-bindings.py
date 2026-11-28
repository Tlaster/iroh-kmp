#!/usr/bin/env python3
"""Regenerate Kotlin expect/actual code and its C header from the owned crate."""
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
crate = "iroh_kmp_ffi"
generator = os.environ.get("GOBLEY_BINDGEN", "gobley-uniffi-bindgen")
version = subprocess.check_output([generator, "--version"], text=True).strip()
if version != "gobley-uniffi-bindgen 0.3.7":
    raise SystemExit(f"Expected gobley-uniffi-bindgen 0.3.7, found {version}")
cargo = Path(os.environ.get("CARGO_TARGET_DIR", root / "build/cargo")).resolve()
env = dict(os.environ, CARGO_TARGET_DIR=str(cargo))
subprocess.run(["cargo", "build", "--locked", "--manifest-path", root / "native/Cargo.toml"],
               cwd=root, env=env, check=True)
filename = {"Darwin": f"lib{crate}.dylib", "Linux": f"lib{crate}.so", "Windows": f"{crate}.dll"}[platform.system()]
config = root / "native/uniffi.toml"
# Generate in a fresh directory so removed upstream symbols cannot leave stale files.
with tempfile.TemporaryDirectory() as tmp:
    subprocess.run([generator, "--library", cargo / "debug" / filename, "--out-dir", tmp,
                    "--crate", crate, "--config", config, "--crate-configs", f"{crate}={config}"],
                   cwd=root / "native", env=env, check=True)
    # Gobley 0.3.7 emits public top-level declarations. Keep its JNA methods
    # public for reflection, while exposing only our owned facade to Kotlin.
    for source in Path(tmp).rglob("*.kt"):
        code = source.read_text(encoding="utf-8")
        source.write_text(re.sub(r"^public ", "internal ", code, flags=re.MULTILINE), encoding="utf-8")
    # A future has already been allocated when uniffiRustCallAsync is entered.
    # Gobley's stock inner finally is skipped if a cancelled caller never enters IO.
    for target in ("android", "jvm", "native"):
        source, = (Path(tmp) / (target + "Main")).rglob("*.kt")
        code = source.read_text(encoding="utf-8")
        changes = (
            ("    return withContext(Dispatchers.IO) {\n        try {\n            do {",
             "    return try {\n        withContext(Dispatchers.IO) {\n            do {"),
            ("        } finally {\n            freeFunc(rustFuture)\n        }\n    }",
             "        }\n    } finally {\n        freeFunc(rustFuture)\n    }"),
        )
        for old, new in changes:
            if code.count(old) != 1:
                raise SystemExit(f"Review {target} future ownership for this Gobley template")
            code = code.replace(old, new)
        source.write_text(code, encoding="utf-8")
    bindings = root / "bindings"
    if bindings.exists():
        shutil.rmtree(bindings)
    shutil.copytree(tmp, bindings)
