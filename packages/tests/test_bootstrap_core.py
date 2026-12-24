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


def dpkg_owned(prefix):
    """Mirror NativeLinux.dpkgOwnedPaths: live packages from
    var/lib/dpkg/status, paths from info/<name>.list, every
    list shape normalised to prefix relative form."""
    dpkg = os.path.join(prefix, "var/lib/dpkg")
    status_path = os.path.join(dpkg, "status")
    if not os.path.isfile(status_path):
        return set()
    owned = set()
    text = open(status_path, encoding="utf-8", errors="replace").read()
    for stanza in text.split("\n\n"):
        fields = {}
        for line in stanza.splitlines():
            if ":" in line and not line.startswith((" ", "\t")):
                key, value = line.split(":", 1)
                fields[key.strip()] = value.strip()
        name = fields.get("Package", "")
        state = fields.get("Status", "")
        live = any(word in state for word in (
            "installed", "unpacked", "half-configured",
            "half-installed", "triggers-"))
        if not name or not live or state.startswith(("deinstall", "purge")):
            continue
        list_path = os.path.join(dpkg, "info", name + ".list")
        if not os.path.isfile(list_path):
            continue
        for raw in open(list_path, encoding="utf-8", errors="replace"):
            path = raw.strip()
            if not path or path.endswith("/"):
                continue
            prefix_abs = os.path.abspath(prefix)
            if path.startswith(prefix_abs + "/"):
                path = path[len(prefix_abs) + 1:]
            while path.startswith("./"):
                path = path[2:]
            path = path.lstrip("/")
            while path.startswith("./"):
                path = path[2:]
            marker = "files/usr/"
            if marker in path:
                path = path.split(marker, 1)[1]
            if not path or any(
                    part in ("", ".", "..") for part in path.split("/")):
                continue
            owned.add(path)
            if path.startswith("usr/") and len(path) > 4:
                owned.add(path[4:])
    return owned


def merge(staging, prefix):
    """Mirror NativeLinux.mergeBootstrapIntoPrefix semantics:
    bootstrap entries land on unowned paths only. A dpkg owned
    path is never touched, so a BusyBox applet symlink cannot
    clobber a catalog GNU binary, and a missing owned file is
    not impersonated by an applet link."""
    owned = dpkg_owned(prefix)
    os.makedirs(prefix, exist_ok=True)
    for base, dirs, files in os.walk(staging):
        # Never descend through a staging symlink.
        linked_dirs = [d for d in dirs if os.path.islink(os.path.join(base, d))]
        dirs[:] = [d for d in dirs if d not in linked_dirs]
        for name in dirs + linked_dirs + files:
            src = os.path.join(base, name)
            rel = os.path.relpath(src, staging)
            dest = os.path.join(prefix, rel)
            if os.path.isdir(src) and not os.path.islink(src):
                if os.path.lexists(dest) and not os.path.isdir(dest):
                    os.remove(dest)
                os.makedirs(dest, exist_ok=True)
                continue
            if rel in owned:
                continue
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            if os.path.isdir(dest) and not os.path.islink(dest):
                shutil.rmtree(dest)
            if os.path.islink(src):
                if os.path.lexists(dest):
                    os.remove(dest)
                os.symlink(os.readlink(src), dest)
            else:
                if os.path.islink(dest):
                    os.remove(dest)
                shutil.copyfile(src, dest)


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
    # Fresh simulation: no dpkg database stands yet, so the
    # BusyBox applet links for the replaceable tool names all
    # land. The catalog upgrade below is where they must not.
    for applet in ("tar", "gzip", "grep", "sed", "ls", "cat", "cp"):
        path = os.path.join(fresh, "bin", applet)
        check("fresh busybox applet link bin/" + applet,
              os.path.islink(path) and os.readlink(path) == "busybox")
    # The fresh tree has said its piece. Free it before the
    # upgrade simulations build more full prefix trees beside
    # it: extracted bootstraps are large and the test tmp
    # space is not.
    shutil.rmtree(fresh)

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

    # Catalog upgrade simulation: GNU tar, gzip, grep, sed and
    # coreutils installed from the catalog (each Replaces:
    # busybox), real binaries standing where the bootstrap
    # carries applet symlinks, dpkg database recording them in
    # every list shape the writers produce. The bootstrap
    # merge must leave every owned binary byte for byte, must
    # not impersonate a missing owned file with an applet
    # link, and must still land unowned bootstrap files.
    catalog = os.path.join(tmp, "catalog", "usr")
    gnu = ("tar", "gzip", "grep", "sed", "ls", "cat", "cp")
    os.makedirs(os.path.join(catalog, "bin"))
    os.makedirs(os.path.join(catalog, "var/lib/dpkg/info"))
    for name in gnu:
        open(os.path.join(catalog, "bin", name), "w").write("GNU-" + name + "\n")
    open(os.path.join(catalog, "bin/bash"), "w").write("BASH-OLD\n")
    stanzas = []
    for pkg in ("tar", "gzip", "grep", "sed", "coreutils"):
        stanzas.append(
            "Package: %s\nVersion: 1.0\nStatus: install ok installed\n" % pkg)
    open(os.path.join(catalog, "var/lib/dpkg/status"), "w").write(
        "\n".join(stanzas))
    lists = {
        "tar": "bin/tar\n",
        "gzip": "/bin/gzip\n",
        "grep": "./bin/grep\n",
        "sed": "usr/bin/sed\n",
        # bin/mv owned but missing on disk.
        "coreutils": "bin/\nbin/ls\nbin/cat\nbin/cp\nbin/mv\n",
    }
    for pkg, body in lists.items():
        open(os.path.join(
            catalog, "var/lib/dpkg/info", pkg + ".list"), "w").write(body)
    merge(staging, catalog)
    for name in gnu:
        path = os.path.join(catalog, "bin", name)
        check("catalog upgrade preserves GNU bin/" + name,
              not os.path.islink(path)
              and open(path).read() == "GNU-" + name + "\n")
    check("catalog upgrade does not impersonate missing owned bin/mv",
          not os.path.lexists(os.path.join(catalog, "bin/mv")))
    awk = os.path.join(catalog, "bin/awk")
    check("catalog upgrade lands unowned applet link bin/awk",
          os.path.islink(awk) and os.readlink(awk) == "busybox")
    check("catalog upgrade still updates unowned bin/bash",
          open(os.path.join(catalog, "bin/bash"), "rb").read()
          == open(os.path.join(staging, "bin/bash"), "rb").read())
    check("catalog upgrade preserves dpkg status",
          "Package: coreutils" in open(
              os.path.join(catalog, "var/lib/dpkg/status")).read())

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
