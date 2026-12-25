#!/usr/bin/env python3
"""Bootstrap gate and repair simulation.

Models the 1.7.41 Infinix failure without a phone: Console
spawned a shell while bootstrap was still installing, home did
not exist, bin/bash did not exist, keeper looped chdir and
exec ENOENT. The fixed road creates base dirs first, gates
shell spawn on required paths, verifies staging before marker,
and repair reextracts while preserving identity, pairing,
home, deployments and settings outside the prefix.
"""
import os
import shutil
import tempfile
import zipfile

REQUIRED = [
    "bin/bash", "bin/sh", "bin/pkg", "bin/agt-distro",
    "usr/bin/bash", "usr/bin/python3.12", "usr/bin/node",
    "lib/ld-musl-armhf.so.1", "lib/libagtaccessfix.so",
    "etc/profile",
    "etc/agt-shell/armv7-env.sh", "etc/tls/cert.pem", "tmp",
]
PASS = []
FAIL = []


def check(name, ok, detail=""):
    (PASS if ok else FAIL).append(name)
    print(("PASS " if ok else "FAIL ") + name +
          ((" " + str(detail)) if detail and not ok else ""))


def make_pack(path, omit=()):
    with zipfile.ZipFile(path, "w") as archive:
        for rel in REQUIRED:
            if rel in omit:
                continue
            if rel == "tmp":
                archive.writestr("tmp/", "")
            elif rel == "bin/bash":
                archive.writestr(
                    rel,
                    "#!/system/bin/sh\n"
                    "exec \"$PREFIX/lib/ld-musl-armhf.so.1\" "
                    "--preload \"$PREFIX/lib/libagtaccessfix.so\" "
                    "\"$PREFIX/usr/bin/bash\" \"$@\"\n",
                )
            else:
                archive.writestr(rel, "fixture " + rel + "\n")
        archive.writestr("SYMLINKS.txt", "bash←usr/bin/sh\n")


def extract(pack, staging):
    links = []
    with zipfile.ZipFile(pack) as archive:
        names = archive.namelist()
        check("pack root entries are prefix relative",
              all(not n.startswith("/") and ".." not in n.split("/")
                  for n in names), names[:5])
        for name in names:
            if name == "SYMLINKS.txt":
                for line in archive.read(name).decode().splitlines():
                    target, link = line.split("←", 1)
                    links.append((target, link))
            elif name.endswith("/"):
                os.makedirs(os.path.join(staging, name), exist_ok=True)
            else:
                dest = os.path.join(staging, name)
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                with open(dest, "wb") as out:
                    out.write(archive.read(name))
    for target, link in links:
        dest = os.path.join(staging, link)
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        if os.path.lexists(dest):
            os.remove(dest)
        os.symlink(target, dest)
    for rel in REQUIRED:
        path = os.path.join(staging, rel)
        if os.path.isfile(path) and (
                rel.startswith("bin/") or rel.startswith("usr/bin/")
                or rel.startswith("lib/")):
            os.chmod(path, 0o755)


def missing(root):
    out = []
    for rel in REQUIRED:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            out.append(rel)
        elif rel == "tmp" and not os.path.isdir(path):
            out.append(rel)
        elif (rel.startswith("bin/") or rel == "usr/bin/bash"
              or rel == "lib/ld-musl-armhf.so.1"
              or rel == "lib/libagtaccessfix.so") \
                and not os.access(path, os.X_OK):
            out.append(rel)
    return out


def merge(staging, prefix):
    for base, dirs, files in os.walk(staging):
        for name in dirs + files:
            src = os.path.join(base, name)
            rel = os.path.relpath(src, staging)
            dest = os.path.join(prefix, rel)
            if os.path.islink(src):
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                if os.path.lexists(dest):
                    os.remove(dest)
                os.symlink(os.readlink(src), dest)
            elif os.path.isdir(src):
                os.makedirs(dest, exist_ok=True)
            else:
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                shutil.copyfile(src, dest)
                shutil.copymode(src, dest)


with tempfile.TemporaryDirectory() as tmp:
    files = os.path.join(tmp, "files")
    home = os.path.join(files, "home")
    prefix = os.path.join(files, "usr")
    staging = os.path.join(files, "usr-staging")
    pack = os.path.join(tmp, "bootstrap-armv7.zip")
    make_pack(pack)

    # Fresh road: base dirs exist before shell spawn, gate
    # names every missing path, no shell spawn is attempted.
    for path in (home, os.path.join(home, ".local/bin"),
                 os.path.join(home, "bin"), prefix,
                 os.path.join(prefix, "bin"),
                 os.path.join(prefix, "lib"),
                 os.path.join(prefix, "tmp")):
        os.makedirs(path, exist_ok=True)
    check("fresh home exists before shell spawn", os.path.isdir(home))
    check("fresh gate names missing bash and loader",
          "bin/bash" in missing(prefix)
          and "lib/ld-musl-armhf.so.1" in missing(prefix),
          missing(prefix))

    extract(pack, staging)
    check("staging verifies ready before marker",
          missing(staging) == [], missing(staging))
    check("symlink extracted inside staging",
          os.path.islink(os.path.join(staging, "usr/bin/sh")))
    with open(os.path.join(staging, ".agt-bootstrap"), "w") as out:
        out.write("agt-bootstrap-v7\n")
    merge(staging, prefix)
    check("fresh install ready after merge",
          missing(prefix) == [], missing(prefix))
    check("bash shim names loader and real bash",
          "ld-musl-armhf.so.1" in open(
              os.path.join(prefix, "bin/bash")).read()
          and "usr/bin/bash" in open(
              os.path.join(prefix, "bin/bash")).read())

    # Broken partial 1.7.41 state: marker claims installed,
    # loader and real bash gone, home data and identity stand.
    identity = os.path.join(files, "identity.json")
    pairing = os.path.join(files, "family-pairing.json")
    deployment = os.path.join(files, "deployments/app/keep.txt")
    settings = os.path.join(files, "settings.json")
    for path, text in ((identity, "node identity\n"),
                       (pairing, "pairing\n"),
                       (deployment, "deployment\n"),
                       (settings, "settings\n"),
                       (os.path.join(home, "keep.txt"), "home\n")):
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as out:
            out.write(text)
    os.remove(os.path.join(prefix, "lib/ld-musl-armhf.so.1"))
    os.remove(os.path.join(prefix, "usr/bin/bash"))
    shutil.rmtree(home)
    check("broken partial gate names loader real bash",
          set(missing(prefix)) >= {
              "lib/ld-musl-armhf.so.1", "usr/bin/bash"},
          missing(prefix))

    # Repair road: base dirs recreated, marker withdrawn,
    # signed pack reextracted and merged, outside data kept.
    os.makedirs(home, exist_ok=True)
    os.makedirs(os.path.join(prefix, "tmp"), exist_ok=True)
    marker = os.path.join(prefix, ".agt-bootstrap")
    if os.path.exists(marker):
        os.remove(marker)
    shutil.rmtree(staging, ignore_errors=True)
    extract(pack, staging)
    check("repair staging verifies ready",
          missing(staging) == [], missing(staging))
    merge(staging, prefix)
    check("repair restores loader and real bash",
          missing(prefix) == [], missing(prefix))
    check("repair preserves identity pairing deployment settings",
          open(identity).read() == "node identity\n"
          and open(pairing).read() == "pairing\n"
          and open(deployment).read() == "deployment\n"
          and open(settings).read() == "settings\n")
    check("repair recreates home before shell spawn",
          os.path.isdir(home))

    # Incomplete pack must fail staging verification exact.
    bad_pack = os.path.join(tmp, "bad.zip")
    make_pack(bad_pack, omit=("lib/ld-musl-armhf.so.1", "bin/bash"))
    bad_staging = os.path.join(tmp, "bad-staging")
    extract(bad_pack, bad_staging)
    check("incomplete pack staging missing exact",
          set(missing(bad_staging)) >= {
              "bin/bash", "lib/ld-musl-armhf.so.1"},
          missing(bad_staging))

print("bootstrap repair simulation pass %d fail %d"
      % (len(PASS), len(FAIL)))
raise SystemExit(1 if FAIL else 0)
