#!/usr/bin/env python3
"""Rebuild the AGT bootstrap zip with Packages internal core.

Reads the tracked bootstrap parts, replaces etc/profile with the
core shell profile, and adds the internal core that must exist on
a fresh phone before any network road: bin/pkg, bin/agt-distro,
bin/agt-shell-setup wrappers, libexec engines, trusted key,
channel and sources, shell profile files, pip ensurepip wheel,
and apt, dpkg, proot plus their library packages extracted from
the signed pool debs. Native layer stays bionic prefix binaries.
Proot interception exists only for the distro layer.

Output is deterministic: sorted entries, fixed date, fixed
compression. The zip is split back into the two tracked parts
and the sha256 pin is printed for AgtConfig and Gradle.
"""
import hashlib
import io
import os
import tarfile
import zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PARTS = [
    os.path.join(ROOT, "native-bootstrap", "bootstrap-aarch64.zip.part1"),
    os.path.join(ROOT, "native-bootstrap", "bootstrap-aarch64.zip.part2"),
]
CORE_DEBS = [
    "apt_3.0.4_arm64.deb", "dpkg_1.22.22_arm64.deb",
    "proot_5.1.107.95+agt1_arm64.deb",
    "libz_1.3.1_arm64.deb", "libbz2_1.0.8_arm64.deb",
    "liblzma_5.6.3_arm64.deb", "liblz4_1.10.0_arm64.deb",
    "libzstd_1.5.6_arm64.deb", "libiconv_1.17_arm64.deb",
    "libcrypto_3.0.15_arm64.deb", "libxxhash_0.8.3_arm64.deb",
    "libssl_3.0.15_arm64.deb", "libmd_1.1.0_arm64.deb",
    "ca-certificates_2025.1_all.deb",
]
PIP_WRAPPER = b"""#!/data/data/com.novainc.agt/files/usr/bin/bash
# AGT core pip entry. Python ships in bootstrap with the
# ensurepip wheel; first use materializes pip into the prefix.
if ! "$PREFIX/bin/python3" -m pip --version >/dev/null 2>&1; then
  PYTHONNOUSERSITE=1 "$PREFIX/bin/python3" -m ensurepip --upgrade --default-pip >/dev/null
fi
exec "$PREFIX/bin/python3" -m pip "$@"
"""


def deb_files(path):
    """Yield (name, kind, data_or_target) from a .deb data tar."""
    raw = open(path, "rb").read()
    assert raw[:8] == b"!<arch>\n", path
    offset = 8
    data_tar = None
    while offset < len(raw):
        header = raw[offset:offset + 60]
        name = header[:16].decode().strip().rstrip("/")
        size = int(header[48:58].decode().strip())
        body = raw[offset + 60:offset + 60 + size]
        if name.startswith("data.tar"):
            data_tar = body
        offset += 60 + size + (size % 2)
    assert data_tar, path
    with tarfile.open(fileobj=io.BytesIO(data_tar), mode="r:gz") as tar:
        for member in tar.getmembers():
            name = member.name
            if name.startswith("./"):
                name = name[2:]
            if not name or name.endswith("/"):
                continue
            if member.issym() or member.islnk():
                yield name, "link", member.linkname
            elif member.isfile():
                yield name, "file", tar.extractfile(member).read()


def main():
    joined = b"".join(open(part, "rb").read() for part in PARTS)
    entries = {}
    links = {}
    with zipfile.ZipFile(io.BytesIO(joined)) as archive:
        for name in archive.namelist():
            if name == "SYMLINKS.txt":
                for line in archive.read(name).decode().splitlines():
                    if "←" in line:
                        target, path = line.split("←", 1)
                        links[path] = target
            elif not name.endswith("/"):
                entries[name] = archive.read(name)

    def source(rel):
        return open(os.path.join(ROOT, rel), "rb").read()

    # Internal core commands and engines.
    entries["bin/pkg"] = source("packages/bin/pkg")
    entries["libexec/agt-pkg/engine.py"] = source("packages/pkg")
    entries["bin/agt-distro"] = source("packages/bin/agt-distro")
    for alias in ("apt-distro", "proot-distro",
                  "aptdistro", "agtdistro"):
        links["bin/" + alias] = "agt-distro"
    entries["libexec/agt-distro/engine.py"] = source("packages/agt-distro")
    entries["bin/agt-shell-setup"] = source("packages/bin/agt-shell-setup")
    entries["libexec/agt-shell/setup.py"] = source("packages/shell/agt-shell-setup")
    entries["etc/profile"] = source("packages/shell/etc-profile.sh")
    entries["etc/agt-shell/etc-profile.sh"] = source("packages/shell/etc-profile.sh")
    entries["etc/agt-shell/agt-profile.sh"] = source("packages/shell/agt-profile.sh")
    entries["etc/agt-pkg/trusted.pub"] = source("packages/repo/trusted.pub")
    entries["etc/agt-pkg/channel"] = b"stable\n"
    entries["etc/agt-pkg/sources.list"] = (
        b"https://raw.githubusercontent.com/kilomene/Agt/"
        b"feature/deploy-platform/packages/repo\n")
    entries["lib/python3.12/ensurepip/_bundled/pip-25.0.1-py3-none-any.whl"] = source(
        "packages/defs/payload/python/pip-25.0.1-py3-none-any.whl")
    entries["bin/pip"] = PIP_WRAPPER
    entries["bin/pip3"] = PIP_WRAPPER

    # apt, dpkg, proot and dependency libraries from signed pool.
    for deb in CORE_DEBS:
        path = os.path.join(ROOT, "packages", "repo", "pool", "main", deb)
        for name, kind, data in deb_files(path):
            if kind == "link":
                if name not in entries:
                    links[name] = data
            else:
                entries[name] = data
                links.pop(name, None)

    # Real core files win over busybox applet links of same name.
    for name in list(links):
        if name in entries:
            del links[name]

    symlinks_txt = "".join(
        "%s←%s\n" % (links[path], path) for path in sorted(links))
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name in sorted(entries):
            info = zipfile.ZipInfo(name, date_time=(2026, 12, 24, 0, 0, 0))
            info.external_attr = 0o100644 << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, entries[name])
        info = zipfile.ZipInfo("tmp/", date_time=(2026, 12, 24, 0, 0, 0))
        info.external_attr = 0o40755 << 16
        archive.writestr(info, b"")
        info = zipfile.ZipInfo("SYMLINKS.txt", date_time=(2026, 12, 24, 0, 0, 0))
        info.external_attr = 0o100644 << 16
        info.compress_type = zipfile.ZIP_DEFLATED
        archive.writestr(info, symlinks_txt.encode())
    blob = out.getvalue()
    half = len(blob) // 2
    open(PARTS[0], "wb").write(blob[:half])
    open(PARTS[1], "wb").write(blob[half:])
    print("bootstrap entries %d links %d size %d" % (len(entries), len(links), len(blob)))
    print("sha256 " + hashlib.sha256(blob).hexdigest())
    for required in [
        "bin/pkg", "bin/apt", "bin/dpkg", "bin/pip", "bin/python3.12",
        "bin/node", "bin/agt-distro", "bin/proot",
        "bin/apt-distro", "bin/proot-distro",
        "libexec/agt-pkg/engine.py", "etc/agt-pkg/trusted.pub",
        "etc/profile",
    ]:
        assert required in entries or required in links, required
    print("core bootstrap proof entries present")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
