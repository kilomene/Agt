#!/usr/bin/env python3
"""Full armv7 pack extraction and merge simulation.

Mirrors the production NativeLinux algorithm after the
1.7.44 fix: staging extraction from the zip plus
SYMLINKS.txt, then merge into the live prefix walking
real directories only, never descending a symlinked
directory, creating parent directories through symlink
ancestors by healing their targets.

The 1.7.43 Infinix failure shape is the regression:
compat links lib/apt, lib/python3.12 and
lib/node_modules point into usr/lib. The old walk
followed them, walked 2896 usr entries a second time
under lib paths, and died creating
lib/apt/.agt-real/apt-extracttemplates.agt-new through
a dangling symlink at 92 percent, identically on every
retry.

Run: python3 packages/tests/test_armv7_merge_simulation.py [pack.zip]
Skips clean when the pack is absent, same as the pack test.
"""
import os
import re
import shutil
import sys
import tempfile
import zipfile

DEFAULT_PACK = "/tmp/agt-armv7-pack/bootstrap-armv7.zip"
PASS = []
FAIL = []

REQUIRED = [
    "bin/bash", "bin/sh", "bin/pkg", "bin/agt-distro",
    "usr/bin/bash", "usr/bin/python3.12", "usr/bin/node",
    "lib/ld-musl-armhf.so.1", "lib/libagtaccessfix.so",
    "etc/profile",
    "etc/agt-shell/armv7-env.sh", "etc/tls/cert.pem", "tmp",
]
EXEC_PREFIXES = (
    "bin/", "lib/", "libexec/", "usr/bin/", "usr/sbin/",
    "usr/libexec/", "usr/lib/apt/methods/",
)


def check(name, ok, detail=""):
    (PASS if ok else FAIL).append(name)
    print(("PASS " if ok else "FAIL ") + name +
          ((" " + str(detail)[:300]) if detail and not ok else ""))


def extract_staging(pack_path, staging):
    os.makedirs(staging)
    with zipfile.ZipFile(pack_path) as archive:
        names = archive.namelist()
        for info in archive.infolist():
            if info.filename == "SYMLINKS.txt":
                continue
            target = os.path.join(staging, info.filename)
            if info.is_dir():
                os.makedirs(target, exist_ok=True)
            else:
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with archive.open(info) as src, \
                        open(target, "wb") as out:
                    shutil.copyfileobj(src, out)
        links = {}
        for line in archive.read("SYMLINKS.txt").decode().splitlines():
            target, link_path = line.split("←", 1)
            links[link_path] = target
            link = os.path.join(staging, link_path)
            os.makedirs(os.path.dirname(link), exist_ok=True)
            if os.path.lexists(link):
                os.remove(link)
            os.symlink(target, link)
    return names, links


def tree_entries(root):
    """Production bootstrapTreeEntries: sorted, real
    directories only, symlinked directory is one entry."""
    out = []

    def visit(directory):
        for name in sorted(os.listdir(directory)):
            child = os.path.join(directory, name)
            out.append(child)
            if os.path.isdir(child) and not os.path.islink(child):
                visit(child)

    visit(root)
    return out


def ensure_directory(directory, boundary, depth=0):
    """Production ensureDirectory: heal symlink ancestors
    by creating their in-boundary targets, replace a
    dangling link or regular file standing where a
    directory belongs."""
    chain = []
    cursor = directory
    stop = os.path.abspath(boundary)
    while cursor and os.path.abspath(cursor) != stop and \
            os.path.abspath(cursor).startswith(stop):
        chain.append(cursor)
        cursor = os.path.dirname(cursor)
    if cursor:
        chain.append(cursor)
    for part in reversed(chain):
        if os.path.isdir(part):
            continue
        if os.path.islink(part):
            raw = os.readlink(part)
            target = raw if os.path.isabs(raw) else os.path.normpath(
                os.path.join(os.path.dirname(part), raw))
            if depth < 8 and os.path.abspath(target).startswith(stop) \
                    and os.path.abspath(target) != os.path.abspath(part):
                ensure_directory(target, boundary, depth + 1)
            if os.path.isdir(part):
                continue
            os.remove(part)
        elif os.path.lexists(part):
            os.remove(part)
        os.mkdir(part)
        assert os.path.isdir(part), part


def merge(staging, prefix):
    ensure_directory(prefix, os.path.dirname(prefix) or prefix)
    merged = 0
    for src in tree_entries(staging):
        rel = os.path.relpath(src, staging)
        dest = os.path.join(prefix, rel)
        is_link = os.path.islink(src)
        if os.path.isdir(src) and not is_link:
            ensure_directory(dest, prefix)
            continue
        ensure_directory(os.path.dirname(dest), prefix)
        if os.path.isdir(dest) and not os.path.islink(dest):
            shutil.rmtree(dest)
        tmp = os.path.join(os.path.dirname(dest),
                           os.path.basename(dest) + ".agt-new")
        if os.path.lexists(tmp):
            os.remove(tmp)
        if is_link:
            os.symlink(os.readlink(src), tmp)
        else:
            shutil.copyfile(src, tmp)
            if rel.startswith(EXEC_PREFIXES):
                os.chmod(tmp, 0o755)
        if os.path.lexists(dest):
            os.remove(dest)
        os.rename(tmp, dest)
        merged += 1
    # Production ensureBaseDirs creates the git template
    # directory the pack closure does not ship.
    ensure_directory(
        os.path.join(prefix, "usr/share/git-core/templates"),
        prefix)
    return merged


def verify_prefix(prefix, label):
    missing = [rel for rel in REQUIRED
               if not os.path.lexists(os.path.join(prefix, rel))]
    check(label + " required paths present", not missing, missing)
    for link_path, target in (
            ("lib/apt", "../usr/lib/apt"),
            ("lib/python3.12", "../usr/lib/python3.12"),
            ("lib/node_modules", "../usr/lib/node_modules")):
        path = os.path.join(prefix, link_path)
        check(label + " compat link " + link_path,
              os.path.islink(path) and os.readlink(path) == target
              and os.path.isdir(path))
    check(label + " apt extracttemplates real file",
          os.path.isfile(os.path.join(
              prefix,
              "usr/lib/apt/.agt-real/apt-extracttemplates")))
    check(label + " apt extracttemplates shim",
          os.path.isfile(os.path.join(
              prefix, "usr/lib/apt/apt-extracttemplates")))
    # Every apt method shim has its .agt-real file or link,
    # every git dashed helper likewise.
    for helper_dir in ("usr/lib/apt/methods",
                       "usr/lib/apt",
                       "usr/libexec/git-core"):
        real_dir = os.path.join(prefix, helper_dir, ".agt-real")
        if not os.path.isdir(real_dir):
            continue
        broken = []
        for name in sorted(os.listdir(real_dir)):
            real = os.path.join(real_dir, name)
            shim = os.path.join(prefix, helper_dir, name)
            if not os.path.lexists(shim):
                broken.append(name + " shim missing")
            if os.path.islink(real) and not os.path.exists(real):
                broken.append(name + " real link dangling")
        check(label + " helpers complete " + helper_dir,
              not broken, broken[:6])
    # Bin shims name a $PREFIX target that exists, and
    # executable paths carry the exec bit.
    shim_bad = []
    exec_bad = []
    bin_dir = os.path.join(prefix, "bin")
    for name in sorted(os.listdir(bin_dir)):
        path = os.path.join(bin_dir, name)
        if os.path.islink(path) or not os.path.isfile(path):
            continue
        if not os.access(path, os.X_OK):
            exec_bad.append(name)
        with open(path, "rb") as handle:
            head = handle.read(4096).decode("utf-8", "replace")
        for target in re.findall(r'\$PREFIX/([A-Za-z0-9_./-]+)', head):
            target = target.rstrip('")')
            if target in ("lib/ld-musl-armhf.so.1",):
                continue
            if not os.path.lexists(os.path.join(prefix, target)):
                shim_bad.append(name + " -> " + target)
                break
    check(label + " bin exec bits", not exec_bad, exec_bad[:6])
    check(label + " bin shim targets exist", not shim_bad,
          shim_bad[:6])
    # No stale .agt-new anywhere in the merged prefix.
    stale = []
    for src in tree_entries(prefix):
        if src.endswith(".agt-new"):
            stale.append(os.path.relpath(src, prefix))
    check(label + " no stale agt-new files", not stale, stale[:6])


def main():
    pack_path = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_PACK
    if not os.path.isfile(pack_path):
        print("SKIP armv7 pack not present at " + pack_path)
        return 0
    root = tempfile.mkdtemp(prefix="agt-armv7-merge-")
    try:
        staging = os.path.join(root, "staging")
        names, links = extract_staging(pack_path, staging)
        print("pack entries %d links %d" % (len(names), len(links)))
        walked = [os.path.relpath(p, staging)
                  for p in tree_entries(staging)]
        for compat in ("lib/apt", "lib/python3.12",
                       "lib/node_modules"):
            check("walk never descends " + compat,
                  compat in walked and not any(
                      w.startswith(compat + "/") for w in walked))
        # Empty prefix, the fresh Infinix shape.
        prefix = os.path.join(root, "fresh", "usr")
        merged = merge(staging, prefix)
        print("fresh merged files and links", merged)
        verify_prefix(prefix, "fresh")
        # Idempotent second merge over the finished prefix.
        merge(staging, prefix)
        verify_prefix(prefix, "fresh again")
        # Partial 92 percent prefix: compat links landed,
        # usr tree missing, stale .agt-new present, home
        # sibling untouched by construction.
        partial = os.path.join(root, "partial", "usr")
        os.makedirs(os.path.join(partial, "lib"))
        os.symlink("../usr/lib/apt",
                   os.path.join(partial, "lib", "apt"))
        os.symlink("../usr/lib/python3.12",
                   os.path.join(partial, "lib", "python3.12"))
        os.makedirs(os.path.join(
            partial, "usr", "lib", "apt", ".agt-real"))
        with open(os.path.join(
                partial, "usr", "lib", "apt", ".agt-real",
                "apt-extracttemplates.agt-new"), "w") as handle:
            handle.write("STALE\n")
        merge(staging, partial)
        verify_prefix(partial, "partial healed")
        merge(staging, partial)
        verify_prefix(partial, "partial again")
    finally:
        shutil.rmtree(root, ignore_errors=True)
    print("armv7 merge simulation pass %d fail %d"
          % (len(PASS), len(FAIL)))
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
