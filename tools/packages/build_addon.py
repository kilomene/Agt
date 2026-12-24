#!/usr/bin/env python3
"""Build the legacy Packages migration shim zip.

Packages is internal core in the prefix. This zip is only a
rollback and migration vehicle for older phones: its bin wrappers
exec the prefix libexec engines and carry no engine of their own.
Core PATH never depends on the addons bin directory.
"""
import hashlib
import json
import os
import sys
import zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))


def build(out_path):
    manifest = {
        "id": "packages",
        "name": "Packages",
        "version": "1.0.8",
        "description": (
            "Legacy migration shim. Packages core lives in the AGT prefix: "
            "pkg, agt-distro, agt-shell-setup."
        ),
        "bin": ["pkg", "agt-distro", "agt-shell-setup"],
    }
    entries = [
        ("addon.json", json.dumps(manifest, indent=2, sort_keys=True).encode(), 0o644),
        ("bin/pkg", open(os.path.join(ROOT, "packages", "bin", "pkg"), "rb").read(), 0o755),
        ("bin/agt-distro", open(os.path.join(ROOT, "packages", "bin", "agt-distro"), "rb").read(), 0o755),
        ("bin/agt-shell-setup", open(os.path.join(ROOT, "packages", "bin", "agt-shell-setup"), "rb").read(), 0o755),
        ("etc/agt-shell/agt-profile.sh", open(os.path.join(ROOT, "packages", "shell", "agt-profile.sh"), "rb").read(), 0o644),
        ("etc/agt-shell/etc-profile.sh", open(os.path.join(ROOT, "packages", "shell", "etc-profile.sh"), "rb").read(), 0o644),
        (
            "trusted.pub",
            open(os.path.join(ROOT, "packages", "repo", "trusted.pub"), "rb").read(),
            0o644,
        ),
    ]
    with zipfile.ZipFile(out_path, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data, mode in entries:
            info = zipfile.ZipInfo(name, date_time=(2026, 12, 23, 0, 0, 0))
            info.external_attr = (0o100000 | mode) << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, data)
    digest = hashlib.sha256(open(out_path, "rb").read()).hexdigest()
    return digest, os.path.getsize(out_path)


if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        ROOT, "packages", "packages-addon.zip"
    )
    digest, size = build(out)
    print("addon " + out)
    print("sha256 " + digest)
    print("size " + str(size))
