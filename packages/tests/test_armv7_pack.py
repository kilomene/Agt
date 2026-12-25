#!/usr/bin/env python3
"""armv7 bootstrap pack checks.

Run: python3 packages/tests/test_armv7_pack.py [pack.zip]

Inspects /tmp/agt-armv7-pack/bootstrap-armv7.zip by default, or
the path given as first argument. When no pack exists the test
skips with a message and exits zero, because the pack is a build
output under /tmp, not a tracked repo file. Build it with
tools/packages/build_armv7_pack.py.
"""
import os
import re
import sys
import zipfile

DEFAULT_PACK = "/tmp/agt-armv7-pack/bootstrap-armv7.zip"
PREFIX = "/data/data/com.novainc.agt/files/usr"
PASS = []
FAIL = []


def check(name, ok, detail=""):
    (PASS if ok else FAIL).append(name)
    print(("PASS " if ok else "FAIL ") + name +
          ((" " + str(detail)[:200]) if detail and not ok else ""))


def elf_class_machine(data):
    if len(data) < 20 or data[:4] != b"\x7fELF":
        return None
    return data[4], int.from_bytes(data[18:20], "little")


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_PACK
    if not os.path.isfile(path):
        print("SKIP armv7 pack not present at " + path +
              ", build it with tools/packages/build_armv7_pack.py")
        return 0
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        name_set = set(names)

        check("entries sorted and unique",
              names == sorted(names) and len(names) == len(name_set))
        check("fixed entry date",
              all(info.date_time == (2026, 12, 24, 0, 0, 0)
                  for info in archive.infolist()))

        required = [
            "bin/bash", "bin/sh", "bin/python3", "bin/python",
            "bin/pip", "bin/pip3", "bin/node", "bin/npm", "bin/curl",
            "bin/git", "bin/jq", "bin/nano", "bin/apt", "bin/apt-get",
            "bin/dpkg", "bin/busybox", "bin/pkg", "bin/agt-distro",
            "bin/agt-shell-setup",
            "usr/bin/bash", "usr/bin/python3.12", "usr/bin/node",
            "usr/bin/git", "usr/bin/curl", "usr/bin/jq",
            "usr/bin/nano", "usr/bin/apt", "usr/bin/apt-get",
            "usr/bin/dpkg", "usr/bin/busybox",
            "lib/ld-musl-armhf.so.1", "lib/libagtaccessfix.so",
            "libexec/agt-pkg/engine.py",
            "libexec/agt-distro/engine.py",
            "libexec/agt-shell/setup.py",
            "etc/profile", "etc/agt-shell/armv7-env.sh",
            "etc/agt-shell/agt-profile.sh",
            "etc/agt-pkg/trusted.pub", "etc/agt-pkg/channel",
            "etc/agt-pkg/sources.list", "etc/tls/cert.pem",
            "share/agt-armv7/packages.txt",
            "share/agt-armv7/build-info.json",
            "share/agt-armv7/README.md",
            "SYMLINKS.txt", "tmp/",
        ]
        for entry in required:
            check("pack has " + entry, entry in name_set)
        check("no proot binary in pack",
              "bin/proot" not in name_set
              and "usr/bin/proot" not in name_set)

        # Shim shape: system shell, explicit musl loader, library
        # path covering prefix lib and usr/lib, real binary path.
        shim_expect = {
            "bin/bash": "usr/bin/bash",
            "bin/sh": "usr/bin/bash",
            "bin/python3": "usr/bin/python3.12",
            "bin/node": "usr/bin/node",
            "bin/git": "usr/bin/git",
            "bin/curl": "usr/bin/curl",
            "bin/jq": "usr/bin/jq",
            "bin/nano": "usr/bin/nano",
            "bin/apt": "usr/bin/apt",
            "bin/apt-get": "usr/bin/apt-get",
            "bin/dpkg": "usr/bin/dpkg",
            "bin/busybox": "usr/bin/busybox",
        }
        for shim, real in sorted(shim_expect.items()):
            text = archive.read(shim).decode()
            check(shim + " is a loader shim for " + real,
                  text.startswith("#!/system/bin/sh\n")
                  and 'PREFIX="${PREFIX:-%s}"' % PREFIX in text
                  and 'exec "$PREFIX/lib/ld-musl-armhf.so.1" '
                      '--library-path "$PREFIX/lib:$PREFIX/usr/lib" '
                      '--preload "$PREFIX/lib/libagtaccessfix.so" '
                      '"$PREFIX/%s" "$@"' % real in text
                  and "LD_PRELOAD" not in text)
        python_shim = archive.read("bin/python3").decode()
        check("python shim sets PYTHONHOME and PYTHONEXECUTABLE",
              'PYTHONHOME="${PYTHONHOME:-$PREFIX/usr}"' in python_shim
              and "PYTHONEXECUTABLE" in python_shim
              and "$PREFIX/bin/python3" in python_shim)
        git_shim = archive.read("bin/git").decode()
        check("git shim sets exec path and template dir",
              "GIT_EXEC_PATH" in git_shim
              and "usr/libexec/git-core" in git_shim
              and "GIT_TEMPLATE_DIR" in git_shim)
        pip_shim = archive.read("bin/pip").decode()
        check("pip shim runs python module pip",
              'exec "$PREFIX/bin/python3" -m pip "$@"' in pip_shim)
        npm_shim = archive.read("bin/npm").decode()
        check("npm shim runs npm cli through node shim",
              "usr/lib/node_modules/npm/bin/npm-cli.js" in npm_shim
              and "$PREFIX/bin/node" in npm_shim)
        for wrapper in ("bin/pkg", "bin/agt-distro",
                        "bin/agt-shell-setup"):
            first = archive.read(wrapper).split(b"\n", 1)[0].decode()
            check(wrapper + " shebang is the python3 shim",
                  first == "#!" + PREFIX + "/bin/python3", first)
        check("busybox applet shim passes applet name",
              "bin/ash" in name_set
              and "usr/bin/busybox\" 'ash' " in
              archive.read("bin/ash").decode())
        check("coreutils command shim present",
              "bin/cat" in name_set and "bin/cp" in name_set)

        # No Termux strings anywhere in the shim and profile layer.
        termux_free = True
        for name in names:
            if name.startswith("bin/") or name in (
                    "etc/profile", "etc/agt-shell/armv7-env.sh",
                    "etc/agt-shell/agt-profile.sh",
                    "etc/agt-shell/etc-profile.sh"):
                if b"com.termux" in archive.read(name):
                    termux_free = False
                    print("com.termux found in " + name)
        check("no com.termux in shims or profile", termux_free)

        profile = archive.read("etc/profile").decode()
        check("profile sources armv7 env",
              "etc/agt-shell/armv7-env.sh" in profile
              and "$PREFIX/bin:$HOME/.local/bin" in profile)
        env = archive.read("etc/agt-shell/armv7-env.sh").decode()
        check("armv7 env carries python git and tls paths",
              "PYTHONHOME" in env and "GIT_EXEC_PATH" in env
              and "etc/tls/cert.pem" in env
              and "$PREFIX/usr/bin" in env)
        check("sources list points at repo packages repo",
              archive.read("etc/agt-pkg/sources.list").decode().strip()
              .endswith("packages/repo"))
        check("channel is stable",
              archive.read("etc/agt-pkg/channel") == b"stable\n")
        check("trusted key present and nonempty",
              len(archive.read("etc/agt-pkg/trusted.pub")) > 20)
        cert = archive.read("etc/tls/cert.pem")
        check("tls bundle holds many certificates",
              cert.count(b"BEGIN CERTIFICATE") > 50,
              cert.count(b"BEGIN CERTIFICATE"))

        # SYMLINKS.txt parses, links are not zip entries, targets
        # stay inside the pack.
        links = {}
        parse_ok = True
        for line in archive.read("SYMLINKS.txt").decode().splitlines():
            if "←" not in line:
                parse_ok = False
                continue
            target, link_path = line.split("←", 1)
            if not target or not link_path or target.startswith("/"):
                parse_ok = False
            links[link_path] = target
        check("SYMLINKS.txt parses, relative targets", parse_ok)
        check("links are not zip entries",
              not set(links) & name_set)
        check("python3 link or shim resolves in tree",
              links.get("usr/bin/python3") == "python3.12"
              or "usr/bin/python3" in name_set)
        accessfix = archive.read("lib/libagtaccessfix.so")
        check("accessfix is ELF 32 bit ARM machine 40",
              elf_class_machine(accessfix[:64]) == (1, 40),
              elf_class_machine(accessfix[:64]))
        check("accessfix exports the access family",
              all(name in accessfix for name in
                  (b"faccessat", b"euidaccess", b"eaccess",
                   b"__errno_location")))
        check("libc link points at loader",
              links.get("lib/libc.musl-armhf.so.1")
              == "ld-musl-armhf.so.1")
        check("compat lib apt link",
              links.get("lib/apt") == "../usr/lib/apt")
        check("git core helper is shimmed in place",
              "usr/libexec/git-core/git-remote-https" in name_set
              and b"ld-musl-armhf.so.1" in archive.read(
                  "usr/libexec/git-core/git-remote-https")
              and "usr/libexec/git-core/.agt-real/git-remote-https"
              in links)
        check("apt https method is shimmed in place",
              "usr/lib/apt/methods/https" in name_set
              and b"ld-musl-armhf.so.1" in archive.read(
                  "usr/lib/apt/methods/https"))

        # Real binaries are 32 bit ARM ELF, machine 40.
        for binary in ("usr/bin/bash", "usr/bin/python3.12",
                       "usr/bin/node", "usr/bin/git",
                       "usr/bin/busybox", "lib/ld-musl-armhf.so.1"):
            with archive.open(binary) as handle:
                head = handle.read(64)
            check(binary + " is ELF 32 bit ARM machine 40",
                  elf_class_machine(head) == (1, 40),
                  elf_class_machine(head))
        elf_checked = 0
        elf_bad = []
        for name in names:
            if not (name.startswith("usr/bin/")
                    or name.startswith("usr/sbin/")):
                continue
            if "/" in name.split("/", 2)[-1]:
                continue
            with archive.open(name) as handle:
                head = handle.read(64)
            shape = elf_class_machine(head)
            if shape is None:
                continue
            elf_checked += 1
            if shape != (1, 40):
                elf_bad.append(name)
        check("every usr bin ELF is 32 bit ARM (%d checked)"
              % elf_checked, elf_checked > 50 and not elf_bad,
              elf_bad[:5])

        packages = archive.read(
            "share/agt-armv7/packages.txt").decode()
        for wanted in ("bash", "coreutils", "python3", "py3-pip",
                       "curl", "git", "jq", "nano", "nodejs", "npm",
                       "dpkg", "apt", "ca-certificates", "busybox",
                       "musl"):
            check("packages.txt lists " + wanted,
                  re.search(r"^%s \S+ (main|community)$" % wanted,
                            packages, re.M) is not None)
        check("packages.txt has no proot",
              re.search(r"^proot ", packages, re.M) is None)

    print("armv7 pack tests pass %d fail %d" % (len(PASS), len(FAIL)))
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
