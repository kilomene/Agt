#!/usr/bin/env python3
"""Build the Packages add on zip for the existing AddonStore road.

The add on carries bin/pkg, bin/agt-distro, bin/agt-shell-setup
plus the trusted public key. AddonStore links bin entries into
the shared addons bin directory, which already
stands first in the terminal PATH, so pkg works in a fresh terminal
with no APK change. Packages themselves install into the native
prefix through the signed index.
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
        "version": "1.0.7",
        "description": (
            "Signed AGT packages for the native prefix. "
            "Terminal commands: pkg, agt-distro, agt-shell-setup."
        ),
        "bin": ["pkg", "agt-distro", "agt-shell-setup"],
    }
    entries = [
        ("addon.json", json.dumps(manifest, indent=2, sort_keys=True).encode(), 0o644),
        ("bin/pkg", open(os.path.join(ROOT, "packages", "pkg"), "rb").read(), 0o755),
        ("bin/agt-distro", open(os.path.join(ROOT, "packages", "agt-distro"), "rb").read(), 0o755),
        ("bin/agt-shell-setup", open(os.path.join(ROOT, "packages", "shell", "agt-shell-setup"), "rb").read(), 0o755),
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
