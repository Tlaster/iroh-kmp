#!/usr/bin/env python3
"""Sign verified Gradle publications with the supplied base64 OpenPGP key."""
import base64
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

from staging import ARTIFACT_EXTENSIONS, BUILD, validate


def main(version):
    validate(version)
    maven = BUILD / "maven"
    destination = BUILD / "central-bundle.zip"
    key = base64.b64decode("".join(os.environ["SIGNING_KEY"].split()), validate=True)
    passphrase = (os.environ["SIGNING_PASSWORD"] + "\n").encode()
    key_id = os.environ["SIGNING_KEY_ID"]
    if not re.fullmatch(r"(?:0[xX])?[a-fA-F0-9]{8,64}", key_id):
        raise ValueError("SIGNING_KEY_ID must be a hex key ID or fingerprint")
    with tempfile.TemporaryDirectory() as home:
        os.chmod(home, 0o700)
        gpg = ["gpg", "--homedir", home, "--batch", "--no-tty"]
        try:
            subprocess.run(gpg + ["--import"], input=key, check=True)
            with zipfile.ZipFile(destination, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=1) as bundle:
                for file in sorted(maven.rglob("*")):
                    if file.parent.name != version or file.suffix not in ARTIFACT_EXTENSIONS:
                        continue
                    name = file.relative_to(maven).as_posix()
                    data = file.read_bytes()
                    sig = subprocess.run(gpg + ["--pinentry-mode", "loopback", "--passphrase-fd", "0",
                        "--local-user", key_id, "--armor", "--detach-sign", "--output", "-", str(file)],
                        input=passphrase, stdout=subprocess.PIPE, check=True)
                    bundle.writestr(name, data)
                    bundle.writestr(name + ".asc", sig.stdout)
                    for algo in ("md5", "sha1", "sha256", "sha512"):
                        bundle.writestr(f"{name}.{algo}", hashlib.new(algo, data).hexdigest())
        finally:
            subprocess.run(["gpgconf", "--homedir", home, "--kill", "gpg-agent"], check=False)
    print(destination)


if __name__ == "__main__":
    main(sys.argv[1])
