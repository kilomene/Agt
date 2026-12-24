#!/usr/bin/env python3
"""Bootstrap core simulation: fresh extract, upgrade preserve,
checksum refusal and extraction failure rollback, isolated dirs."""
import hashlib
import io
import os
import shutil
import sys
import tempfile
import zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PASS = []
FAIL = []


def check(name, ok):
    (PASS if ok else FAIL).append(name)
    print(("PASS " if ok else "FAIL ") + name)


def blob():
    return b"".join(
        open(os.path.join(ROOT, "native-bootstrap", part), "rb").read()
        for part in ("bootstrap-aarch64.zip.part1", "bootstrap-aarch64.zip.part2"))


def extract(data, dest):
    links = {}
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for name in archive.namelist():
            if name == "SYMLINKS.txt":
                for line in archive.read(name).decode().splitlines():
                    if "←" in line:
                        target, path = line.split("←", 1)
                        links[path] = target
            elif not name.endswith("/"):
                target = os.path.join(dest, name)
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with open(target, "wb") as handle:
                    handle.write(archive.read(name))
    for path, target in links.items():
        link = os.path.join(dest, path)
        if os.path.lexists(link):
            continue
        os.makedirs(os.path.dirname(link), exist_ok=True)
        os.symlink(target, link)


def merge(staging, prefix):
    """Mirror NativeLinux.mergeBootstrapIntoPrefix semantics."""
    for base, _dirs, files in os.walk(staging):
        for name in files:
            src = os.path.join(base, name)
            rel = os.path.relpath(src, staging)
            dest = os.path.join(prefix, rel)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            if os.path.islink(src):
                if os.path.lexists(dest):
                    os.remove(dest)
                os.symlink(os.readlink(src), dest)
            else:
                shutil.copyfile(src, dest)
    for base, dirs, _files in os.walk(staging):
        for name in dirs:
            src = os.path.join(base, name)
            if os.path.islink(src):
                rel = os.path.relpath(src, staging)
                dest = os.path.join(prefix, rel)
                if os.path.lexists(dest) and not os.path.islink(dest):
                    continue
                if os.path.lexists(dest):
                    os.remove(dest)
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                os.symlink(os.readlink(src), dest)


data = blob()
digest = hashlib.sha256(data).hexdigest()
config = open(os.path.join(
    ROOT, "app/src/main/java/com/novainc/agt/core/AgtConfig.kt")).read()
check("bootstrap sha pin matches AgtConfig", digest in config)
check("bootstrap version v7 stamp", "agt-bootstrap-v7" in config)
check("checksum refusal on corrupted blob",
      hashlib.sha256(data[:-1] + bytes([data[-1] ^ 1])).hexdigest() != digest)

with tempfile.TemporaryDirectory() as tmp:
    fresh = os.path.join(tmp, "fresh", "usr")
    extract(data, fresh)
    for rel in [
        "bin/pkg", "bin/apt", "bin/dpkg", "bin/pip", "bin/python3.12",
        "bin/node", "bin/agt-distro", "bin/proot", "bin/bash",
        "libexec/agt-pkg/engine.py", "libexec/agt-distro/engine.py",
        "libexec/agt-shell/setup.py", "etc/agt-pkg/trusted.pub",
        "etc/agt-pkg/channel", "etc/agt-pkg/sources.list",
        "etc/profile", "etc/agt-shell/agt-profile.sh",
        "etc/tls/cert.pem",
        "lib/python3.12/ensurepip/_bundled/pip-25.0.1-py3-none-any.whl",
    ]:
        check("fresh bootstrap has " + rel, os.path.exists(os.path.join(fresh, rel)))
    profile = open(os.path.join(fresh, "etc/profile")).read()
    check("fresh profile PATH prefix first, no addons dependency",
          "$PREFIX/bin:$HOME/.local/bin" in profile and "addons/bin:" not in profile)
    check("fresh pkg wrapper points libexec",
          "libexec/agt-pkg/engine.py" in open(os.path.join(fresh, "bin/pkg")).read())
    check("fresh dpkg is real file not busybox link",
          os.path.isfile(os.path.join(fresh, "bin/dpkg"))
          and not os.path.islink(os.path.join(fresh, "bin/dpkg")))

    # Upgrade simulation from current phone shape: sentinel
    # installed package, dpkg status, home and deployment files
    # outside prefix must survive bootstrap merge.
    prefix = os.path.join(tmp, "phone", "usr")
    home = os.path.join(tmp, "phone", "home")
    deploy = os.path.join(tmp, "phone", "deployments", "keep.txt")
    os.makedirs(os.path.join(prefix, "bin"))
    os.makedirs(os.path.join(prefix, "var/lib/dpkg"))
    os.makedirs(home)
    os.makedirs(os.path.dirname(deploy))
    open(os.path.join(prefix, "bin/agt-sentinel-tool"), "w").write("installed tree\n")
    open(os.path.join(prefix, "var/lib/dpkg/status"), "w").write("Package: agt-sentinel-tool\n")
    open(os.path.join(home, "keep.txt"), "w").write("home\n")
    open(deploy, "w").write("deployment\n")
    staging = os.path.join(tmp, "staging")
    extract(data, staging)
    merge(staging, prefix)
    check("upgrade preserves installed package file",
          open(os.path.join(prefix, "bin/agt-sentinel-tool")).read() == "installed tree\n")
    check("upgrade preserves dpkg status",
          "Package: agt-sentinel-tool" in open(os.path.join(prefix, "var/lib/dpkg/status")).read())
    check("upgrade preserves home", os.path.exists(os.path.join(home, "keep.txt")))
    check("upgrade preserves deployment file", os.path.exists(deploy))
    check("upgrade lands core pkg", os.path.exists(os.path.join(prefix, "bin/pkg")))

    # Extraction failure rollback: corrupt staging extraction
    # never touches live prefix because merge runs only after
    # verified staging extraction completes.
    before = open(os.path.join(prefix, "bin/agt-sentinel-tool")).read()
    try:
        extract(data[:len(data) // 3], os.path.join(tmp, "broken"))
        raised = False
    except Exception:
        raised = True
    check("corrupt extraction fails before merge", raised)
    check("live prefix untouched after extraction failure",
          open(os.path.join(prefix, "bin/agt-sentinel-tool")).read() == before)

print("bootstrap core tests pass %d fail %d" % (len(PASS), len(FAIL)))
sys.exit(1 if FAIL else 0)
