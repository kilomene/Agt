#!/usr/bin/env python3
"""AGT armhf lite package index builder.

32 bit ARMv7 phones get a lite native catalog, not faked
arm64 binaries. Each lite package is a small real .deb:

  payload   a shim in prefix bin, plain words in share/doc
  postinst  installs the real program through the Alpine
            apk road inside the prefix (usr/bin/apk via the
            bootstrap musl shim, bin/apk shim, or the Alpine
            distro road through agt-distro as last resort)

The shim finds the apk installed program under prefix
usr/bin and hands over, through the musl loader when the
bootstrap carries one. Stanzas are marked X-Agt-Road: apk
and name the Alpine package, so search and install say
exactly which road a package rides.

Three packages carry real payload instead of a shim,
because their payload is architecture free Python and
shell: agt-pkg, agt-distro and agt-shell ship the same
engine files the arm64 catalog ships. pkg is a plain
metapackage that depends on agt-pkg. proot has no Alpine
armhf package, so its postinst checks the native road
(libproot.so inside the universal APK) and fails in plain
words when that road is absent, never a fake proot.

The signed Release names both indexes. The arm64 Packages
bytes are read, hashed and left untouched; this builder
refuses to finish if they changed. Signing seed stays
outside the repo in a mode 600 file and is never printed.

Usage:
  build_armhf_index.py --seed PATH [--repo DIR] [--channel stable]
"""
import argparse
import base64
import hashlib
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_repo  # noqa: E402

ROOT = os.path.abspath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", ".."))
# agtarmhf2 carries the libagtaccessfix preload road in every
# lite shim; the bump makes pkg replace agtarmhf1 shims that
# would otherwise keep killing musl bash on external commands.
LITE_VERSION = "1.0.0+agtarmhf2"
PREFIX = "/data/data/com.novainc.agt/files/usr"

# name, alpine package, commands, depends, replaces, proof,
# proof expect, description. Commands are (command, kind)
# where kind is elf (musl loader road), python-module, node
# script path, or apt/dpkg option injection. Alpine names
# verified against the v3.22 armhf APKINDEX main and
# community on 2026-12-24. proot is absent there on purpose.
COREUTILS_COMMANDS = [
    "basename", "cat", "chmod", "chown", "cp", "cut", "date",
    "dirname", "echo", "env", "false", "head", "hostname",
    "id", "ln", "ls", "mkdir", "mktemp", "mv", "printf",
    "pwd", "readlink", "realpath", "rm", "rmdir", "sort",
    "stat", "tail", "tee", "test", "touch", "tr", "true",
    "uniq", "wc", "whoami",
]

LITE = [
    {
        "name": "bash", "alpine": "bash",
        "commands": [("bash", "elf")],
        "depends": "busybox", "replaces": "",
        "proof": "bash --version", "expect": "GNU bash",
        "description": "GNU Bash shell, armhf lite road through Alpine apk",
    },
    {
        "name": "coreutils", "alpine": "coreutils",
        "commands": [(name, "elf") for name in COREUTILS_COMMANDS],
        "depends": "busybox", "replaces": "busybox",
        "proof": "ls --version", "expect": "ls",
        "description": "GNU core utilities, armhf lite road through Alpine apk",
    },
    {
        "name": "python", "alpine": "python3",
        "commands": [("python3", "python"), ("python", "python")],
        "depends": "ca-certificates", "replaces": "",
        "proof": "python3 --version", "expect": "Python 3",
        "description": "Python 3.12, armhf lite road through Alpine apk python3",
    },
    {
        "name": "pip", "alpine": "py3-pip",
        "commands": [("pip3", "pip"), ("pip", "pip")],
        "depends": "python", "replaces": "",
        "proof": "pip3 --version", "expect": "pip",
        "description": "pip Python package installer, armhf lite road through Alpine apk py3-pip",
    },
    {
        "name": "curl", "alpine": "curl",
        "commands": [("curl", "elf")],
        "depends": "ca-certificates", "replaces": "",
        "proof": "curl --version", "expect": "curl",
        "description": "Command line transfer tool with HTTPS, armhf lite road through Alpine apk",
    },
    {
        "name": "git", "alpine": "git",
        "commands": [("git", "git")],
        "depends": "ca-certificates", "replaces": "",
        "proof": "git --version", "expect": "git version",
        "description": "Git version control, armhf lite road through Alpine apk",
    },
    {
        "name": "jq", "alpine": "jq",
        "commands": [("jq", "elf")],
        "depends": "", "replaces": "",
        "proof": "jq --version", "expect": "jq-",
        "description": "Command line JSON processor, armhf lite road through Alpine apk",
    },
    {
        "name": "nano", "alpine": "nano",
        "commands": [("nano", "nano")],
        "depends": "", "replaces": "",
        "proof": "nano --version", "expect": "GNU nano",
        "description": "GNU nano editor, armhf lite road through Alpine apk",
    },
    {
        "name": "nodejs", "alpine": "nodejs",
        "commands": [("node", "elf"), ("npm", "npm"), ("npx", "npx")],
        "depends": "ca-certificates", "replaces": "",
        "proof": "node --version", "expect": "v",
        "description": "Node.js runtime with npm, armhf lite road through Alpine apk",
    },
    {
        "name": "dpkg", "alpine": "dpkg",
        "commands": [("dpkg", "dpkg")],
        "depends": "", "replaces": "",
        "proof": "dpkg --version", "expect": "dpkg",
        "description": "Debian package manager, armhf lite road through Alpine apk. pkg internal engine stays the install road",
    },
    {
        "name": "apt", "alpine": "apt",
        "commands": [("apt", "apt"), ("apt-get", "apt"),
                     ("apt-cache", "apt")],
        "depends": "dpkg, ca-certificates", "replaces": "",
        "proof": "apt-get --version", "expect": "apt",
        "description": "APT package tool, armhf lite road through Alpine apk community. pkg stays the signed install road",
    },
    {
        "name": "busybox", "alpine": "busybox",
        "commands": [],
        "depends": "", "replaces": "",
        "proof": "busybox", "expect": "BusyBox",
        "description": "BusyBox multi call binary, armhf lite road through Alpine apk. Bootstrap busybox stays the prefix sh",
    },
    {
        "name": "ca-certificates", "alpine": "ca-certificates",
        "commands": [],
        "depends": "", "replaces": "",
        "proof": "", "expect": "",
        "description": "CA certificate bundle for TLS verification, armhf lite road through Alpine apk",
    },
]


def shim_text(package, alpine, command, kind):
    """Prefix bin shim for one command. Derives the prefix
    from its own path so it works from any shell, finds the
    apk installed program, and says plain words when the
    real program is not installed yet."""
    head = (
        "#!/bin/sh\n"
        "# agt armhf lite shim: " + command + "\n"
        "# Package " + package + " rides the Alpine apk road on\n"
        "# this armv7 phone (Alpine package " + alpine + "). This\n"
        "# shim finds the real program apk installed in the\n"
        "# prefix and hands over with every argument unchanged.\n"
        "SELF=$0\n"
        # Pure shell prefix derivation, no dirname call: the
        # coreutils dirname shim must never recurse into
        # itself while its own postinst is still installing
        # the real coreutils through apk.
        "case \"$SELF\" in\n"
        "  */*) PREFIX=${SELF%/*}/.. ;;\n"
        "  *) PREFIX=${PREFIX:-" + PREFIX + "} ;;\n"
        "esac\n"
    )
    if kind == "pip":
        return head + (
            "exec \"$PREFIX/bin/python3\" -m pip \"$@\"\n"
        )
    if kind in ("npm", "npx"):
        script = "npm-cli.js" if kind == "npm" else "npx-cli.js"
        return head + (
            "for cand in \"$PREFIX/usr/lib/node_modules/npm/bin/"
            + script + "\" \"$PREFIX/lib/node_modules/npm/bin/"
            + script + "\"; do\n"
            "  if [ -f \"$cand\" ]; then\n"
            "    exec \"$PREFIX/bin/node\" \"$cand\" \"$@\"\n"
            "  fi\n"
            "done\n"
            "echo \"" + command + " is not installed yet on this "
            "armv7 phone. Run: pkg install nodejs\" >&2\n"
            "exit 127\n"
        )
    extra_env = ""
    extra_args = ""
    if kind == "python":
        # Through the musl loader, CPython cannot find its
        # prefix from the loader path. PYTHONHOME names the
        # Alpine usr tree apk installed into the prefix.
        extra_env = (
            "if [ -d \"$PREFIX/usr/lib\" ]; then\n"
            "  PYTHONHOME=${PYTHONHOME:-$PREFIX/usr}\n"
            "  export PYTHONHOME\n"
            "fi\n"
        )
        # python and python3 both land on usr/bin/python3.
        command = "python3"
    elif kind == "git":
        extra_env = (
            "if [ -d \"$PREFIX/usr/libexec/git-core\" ]; then\n"
            "  GIT_EXEC_PATH=${GIT_EXEC_PATH:-$PREFIX/usr/libexec/git-core}\n"
            "  export GIT_EXEC_PATH\n"
            "fi\n"
        )
    elif kind == "nano":
        extra_env = (
            "TERMINFO_DIRS=${TERMINFO_DIRS:-$PREFIX/usr/share/terminfo:$PREFIX/share/terminfo}\n"
            "export TERMINFO_DIRS\n"
        )
    elif kind == "apt":
        extra_args = (
            " -o Dir::Bin::methods=\"$PREFIX/usr/lib/apt/methods\""
            " -o Dir::State=\"$PREFIX/var/lib/apt\""
            " -o Dir::Cache=\"$PREFIX/var/cache/apt\""
            " -o Dir::Etc=\"$PREFIX/etc/apt\""
            " -o Dir::State::status=\"$PREFIX/var/lib/dpkg/status\""
        )
    elif kind == "dpkg":
        extra_args = " --root=\"$PREFIX\""
    return head + extra_env + (
        "export LD_LIBRARY_PATH=\"$PREFIX/lib:$PREFIX/usr/lib"
        "${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\"\n"
        "for cand in \"$PREFIX/usr/bin/" + command + "\" "
        "\"$PREFIX/usr/sbin/" + command + "\" "
        "\"$PREFIX/sbin/" + command + "\"; do\n"
        "  [ -x \"$cand\" ] || continue\n"
        "  [ \"$cand\" = \"$SELF\" ] && continue\n"
        "  for loader in \"$PREFIX/lib/ld-musl-armhf.so.1\" "
        "\"$PREFIX/usr/lib/ld-musl-armhf.so.1\" "
        "\"$PREFIX/lib/ld-musl-arm.so.1\"; do\n"
        "    if [ -x \"$loader\" ]; then\n"
        # Preload the faccessat road when the bootstrap
        # carries it: musl faccessat AT_EACCESS probes
        # faccessat2 and Android app seccomp SIGSYS kills
        # bash on first external command without it. The
        # guard keeps lite shims working on an older pack
        # that has no libagtaccessfix.so yet. LD_PRELOAD
        # stays unset so bionic children stay clean.
        "      if [ -f \"$PREFIX/lib/libagtaccessfix.so\" ]; then\n"
        "        exec \"$loader\" --preload "
        "\"$PREFIX/lib/libagtaccessfix.so\" \"$cand\""
        + extra_args + " \"$@\"\n"
        "      fi\n"
        "      exec \"$loader\" \"$cand\"" + extra_args + " \"$@\"\n"
        "    fi\n"
        "  done\n"
        "  exec \"$cand\"" + extra_args + " \"$@\"\n"
        "done\n"
        "if [ -x \"$PREFIX/bin/agt-distro\" ]; then\n"
        "  exec \"$PREFIX/bin/agt-distro\" exec alpine -- "
        + command + " \"$@\"\n"
        "fi\n"
        "echo \"" + command + " is not installed yet on this "
        "armv7 phone. Run: pkg install " + package + "\" >&2\n"
        "exit 127\n"
    )


def postinst_text(package, alpine):
    """Install the real program through apk, plain words at
    every step, plain failure when no apk road stands."""
    extra = ""
    if package == "ca-certificates":
        extra = (
            "# Point the prefix TLS bundle at the Alpine bundle\n"
            "# when the bootstrap bundle is not already a file.\n"
            "for bundle in \"$PREFIX/etc/ssl/certs/ca-certificates.crt\" "
            "\"$PREFIX/usr/share/ca-certificates/ca-certificates.crt\"; do\n"
            "  if [ -f \"$bundle\" ]; then\n"
            "    if [ -x \"$PREFIX/bin/busybox\" ]; then\n"
            "      \"$PREFIX/bin/busybox\" mkdir -p \"$PREFIX/etc/tls\"\n"
            "    else\n"
            "      mkdir -p \"$PREFIX/etc/tls\"\n"
            "    fi\n"
            "    if [ ! -f \"$PREFIX/etc/tls/cert.pem\" ] || "
            "[ -L \"$PREFIX/etc/tls/cert.pem\" ]; then\n"
            "      if [ -x \"$PREFIX/bin/busybox\" ]; then\n"
            "        \"$PREFIX/bin/busybox\" ln -sf \"$bundle\" "
            "\"$PREFIX/etc/tls/cert.pem\"\n"
            "      else\n"
            "        ln -sf \"$bundle\" \"$PREFIX/etc/tls/cert.pem\"\n"
            "      fi\n"
            "    fi\n"
            "    break\n"
            "  fi\n"
            "done\n"
        )
    return (
        "#!/bin/sh\n"
        "set -e\n"
        "# agt armhf lite postinst: " + package + "\n"
        "# The real program comes from Alpine apk (package "
        + alpine + ")\n"
        "# inside this prefix. This script runs apk and says\n"
        "# plainly which road it took or why it could not.\n"
        "PREFIX=${PREFIX:-" + PREFIX + "}\n"
        "echo \"Installing " + package + " on this armv7 phone "
        "through the Alpine apk road (" + alpine + ").\"\n"
        "run_apk_add() {\n"
        "  # $1 is the apk command. A bin/apk shim knows its own\n"
        "  # root. A direct usr/bin/apk binary gets the prefix\n"
        "  # as root, through the musl loader when present.\n"
        "  case \"$1\" in\n"
        "    \"$PREFIX/bin/apk\") \"$1\" add --no-cache " + alpine + " ;;\n"
        "    *)\n"
        "      flags=\"--root $PREFIX --initdb --no-cache\"\n"
        "      if [ -f \"$PREFIX/etc/apk/repositories\" ]; then\n"
        "        flags=\"$flags --repositories-file "
        "$PREFIX/etc/apk/repositories\"\n"
        "      fi\n"
        "      if [ -d \"$PREFIX/etc/apk/keys\" ]; then\n"
        "        flags=\"$flags --keys-dir $PREFIX/etc/apk/keys\"\n"
        "      fi\n"
        "      for loader in \"$PREFIX/lib/ld-musl-armhf.so.1\" "
        "\"$PREFIX/usr/lib/ld-musl-armhf.so.1\"; do\n"
        "        if [ -x \"$loader\" ]; then\n"
        "          if [ -f \"$PREFIX/lib/libagtaccessfix.so\" ]; then\n"
        "            \"$loader\" --preload "
        "\"$PREFIX/lib/libagtaccessfix.so\" \"$1\" $flags add "
        + alpine + "\n"
        "          else\n"
        "            \"$loader\" \"$1\" $flags add " + alpine + "\n"
        "          fi\n"
        "          return\n"
        "        fi\n"
        "      done\n"
        "      \"$1\" $flags add " + alpine + "\n"
        "      ;;\n"
        "  esac\n"
        "}\n"
        "APK=\"\"\n"
        "for cand in \"$PREFIX/bin/apk\" \"$PREFIX/usr/bin/apk\" "
        "\"$PREFIX/sbin/apk\"; do\n"
        "  if [ -x \"$cand\" ]; then APK=\"$cand\"; break; fi\n"
        "done\n"
        "if [ -z \"$APK\" ] && command -v apk >/dev/null 2>&1; then\n"
        "  APK=$(command -v apk)\n"
        "fi\n"
        "if [ -n \"$APK\" ]; then\n"
        "  if ! run_apk_add \"$APK\"; then\n"
        "    echo \"apk could not install " + alpine + ". Check the "
        "network, then run: pkg install " + package + "\" >&2\n"
        "    exit 1\n"
        "  fi\n"
        "elif [ -x \"$PREFIX/bin/agt-distro\" ]; then\n"
        "  echo \"No apk stands in the prefix yet, using the "
        "Alpine distro road.\"\n"
        "  if ! \"$PREFIX/bin/agt-distro\" exec alpine -- "
        "apk add --no-cache " + alpine + "; then\n"
        "    echo \"The Alpine distro road could not install "
        + alpine + ". Run: agt-distro install alpine, then "
        "pkg install " + package + "\" >&2\n"
        "    exit 1\n"
        "  fi\n"
        "else\n"
        "  echo \"Cannot install " + package + " yet: no apk road "
        "stands in this prefix and agt-distro is missing. "
        "Update the Linux bootstrap pack, then run: "
        "pkg install " + package + "\" >&2\n"
        "  exit 1\n"
        "fi\n"
        + extra +
        "echo \"" + package + " installed through Alpine apk ("
        + alpine + ").\"\n"
    )


def proot_shim_text():
    return (
        "#!" + PREFIX + "/bin/sh\n"
        "# agt armhf lite shim: proot\n"
        "# Alpine publishes no proot for armhf. The real proot\n"
        "# for this phone ships inside the universal APK as\n"
        "# libproot.so, with its 32 bit loader beside it. This\n"
        "# shim finds that native road and hands over.\n"
        "SELF=$0\n"
        # Pure shell prefix derivation, no dirname call: the
        # coreutils dirname shim must never recurse into
        # itself while its own postinst is still installing
        # the real coreutils through apk.
        "case \"$SELF\" in\n"
        "  */*) PREFIX=${SELF%/*}/.. ;;\n"
        "  *) PREFIX=${PREFIX:-" + PREFIX + "} ;;\n"
        "esac\n"
        "for loader in \"$PREFIX/lib/proot-loader32\" "
        "\"$PREFIX/lib/proot-loader\" "
        "\"${AGT_NATIVE_LIB_DIR:-/nonexistent}/libprootloader32.so\" "
        "\"/data/data/com.novainc.agt/lib/libprootloader32.so\"; do\n"
        "  if [ -x \"$loader\" ]; then\n"
        "    PROOT_LOADER=${PROOT_LOADER:-$loader}\n"
        "    PROOT_LOADER_32=${PROOT_LOADER_32:-$loader}\n"
        "    export PROOT_LOADER PROOT_LOADER_32\n"
        "    break\n"
        "  fi\n"
        "done\n"
        "for cand in \"$PREFIX/bin/proot.real\" "
        "\"${AGT_NATIVE_LIB_DIR:-/nonexistent}/libproot.so\" "
        "\"/data/data/com.novainc.agt/lib/libproot.so\"; do\n"
        "  if [ -x \"$cand\" ] && [ \"$cand\" != \"$SELF\" ]; then\n"
        "    exec \"$cand\" \"$@\"\n"
        "  fi\n"
        "done\n"
        "echo \"proot is not on this phone yet. It ships inside "
        "the universal AGT build as libproot.so. Update AGT, "
        "then run: pkg install proot\" >&2\n"
        "exit 127\n"
    )


def proot_postinst_text():
    return (
        "#!" + PREFIX + "/bin/sh\n"
        "set -e\n"
        "# agt armhf lite postinst: proot\n"
        "# No Alpine armhf proot exists. The native road is\n"
        "# libproot.so inside the universal APK. Prove it\n"
        "# stands before calling proot installed.\n"
        "PREFIX=${PREFIX:-" + PREFIX + "}\n"
        "for cand in \"$PREFIX/bin/proot.real\" "
        "\"${AGT_NATIVE_LIB_DIR:-/nonexistent}/libproot.so\" "
        "\"/data/data/com.novainc.agt/lib/libproot.so\"; do\n"
        "  if [ -x \"$cand\" ]; then\n"
        "    echo \"proot native road found: $cand\"\n"
        "    exit 0\n"
        "  fi\n"
        "done\n"
        "echo \"Cannot install proot yet: libproot.so is not in "
        "this AGT build. Install the universal AGT build for "
        "armv7 phones, then run: pkg install proot\" >&2\n"
        "exit 1\n"
    )


def readme_text(package, road_line):
    return (
        package + " on armhf phones\n"
        "\n"
        + road_line + "\n"
        "\n"
        "This package is part of the armhf lite catalog. The\n"
        "signed stanza that delivered it is marked\n"
        "X-Agt-Road so the road is never hidden. Removing it\n"
        "with pkg remove removes the shim and this note. A\n"
        "program apk installed into the prefix stays until\n"
        "apk removes it inside the prefix or the Alpine\n"
        "distro, in plain words: apk del inside Alpine.\n"
    )


def read_repo_file(relative):
    with open(os.path.join(ROOT, relative), "rb") as handle:
        return handle.read()


def lite_packages():
    """Every armhf stanza spec: control fields, payload
    entries, maintainer scripts. Deterministic order."""
    specs = []
    for item in LITE:
        files = []
        for command, kind in item["commands"]:
            files.append((
                "bin/" + command, "file",
                shim_text(item["name"], item["alpine"],
                          command, kind).encode("utf-8"),
                0o755,
            ))
        files.append((
            "share/doc/" + item["name"] + "/README.agt-armhf",
            "file",
            readme_text(
                item["name"],
                "Real program: Alpine apk package "
                + item["alpine"] + ", installed by postinst "
                "through the apk road inside the prefix, "
                "reached through the prefix bin shim.",
            ).encode("utf-8"),
            0o644,
        ))
        specs.append({
            "name": item["name"], "version": LITE_VERSION,
            "depends": item["depends"], "replaces": item["replaces"],
            "proof": item["proof"], "expect": item["expect"],
            "description": item["description"],
            "road": "apk", "alpine": item["alpine"],
            "files": files,
            "scripts": {
                "postinst": postinst_text(
                    item["name"], item["alpine"]).encode("utf-8"),
            },
        })
    # proot: native road only, no Alpine package exists.
    specs.append({
        "name": "proot", "version": LITE_VERSION,
        "depends": "busybox", "replaces": "",
        "proof": "proot --version", "expect": "5.1.107",
        "description": "PRoot user space chroot, armhf native road through libproot.so in the universal APK. No Alpine armhf proot exists",
        "road": "native", "alpine": "",
        "files": [
            ("bin/proot", "file",
             proot_shim_text().encode("utf-8"), 0o755),
            ("share/doc/proot/README.agt-armhf", "file",
             readme_text(
                 "proot",
                 "Real program: libproot.so inside the "
                 "universal APK armeabi-v7a native library "
                 "folder, reached through the prefix bin "
                 "shim, loader proot-loader32.",
             ).encode("utf-8"), 0o644),
        ],
        "scripts": {"postinst": proot_postinst_text().encode("utf-8")},
    })
    # Real payload packages. Python and shell engines are
    # architecture free, so armhf ships the same files the
    # arm64 catalog ships, at the current source version.
    specs.append({
        "name": "agt-distro", "version": "1.0.10",
        "depends": "proot, python, ca-certificates, busybox",
        "replaces": "",
        "proof": "agt-distro --version",
        "expect": "agt-distro 1.0.10",
        "description": "AGT core distro manager for Alpine Ubuntu Debian through proot, arm64 and armhf rootfs roads, apt-distro and proot-distro aliases included",
        "road": "native", "alpine": "",
        "files": [
            ("bin/agt-distro", "file",
             read_repo_file("packages/bin/agt-distro"), 0o755),
            ("bin/agtdistro", "link", "agt-distro", 0o777),
            ("bin/apt-distro", "link", "agt-distro", 0o777),
            ("bin/aptdistro", "link", "agt-distro", 0o777),
            ("bin/proot-distro", "link", "agt-distro", 0o777),
            ("libexec/agt-distro/engine.py", "file",
             read_repo_file("packages/agt-distro"), 0o755),
        ],
        "scripts": {},
    })
    specs.append({
        "name": "agt-pkg", "version": "1.1.5",
        "depends": "python, ca-certificates, agt-distro",
        "replaces": "",
        "proof": "pkg version", "expect": "agt-pkg 1.1.5",
        "description": "AGT core pkg signed package manager with armhf lite catalog and universal Alpine Ubuntu Debian PyPI npm roads per CPU",
        "road": "native", "alpine": "",
        "files": [
            ("bin/pkg", "file",
             read_repo_file("packages/bin/pkg"), 0o755),
            ("etc/agt-pkg/trusted.pub", "file",
             read_repo_file("packages/repo/trusted.pub"), 0o644),
            ("etc/agt-pkg/channel", "file", b"stable\n", 0o644),
            ("etc/agt-pkg/sources.list", "file",
             b"https://raw.githubusercontent.com/kilomene/Agt/"
             b"feature/deploy-platform/packages/repo\n", 0o644),
            ("libexec/agt-pkg/engine.py", "file",
             read_repo_file("packages/pkg"), 0o755),
        ],
        "scripts": {},
    })
    specs.append({
        "name": "pkg", "version": "1.1.5",
        "depends": "agt-pkg", "replaces": "",
        "proof": "pkg version", "expect": "agt-pkg 1.1.5",
        "description": "AGT pkg command metapackage, the signed package manager itself ships as agt-pkg",
        "road": "native", "alpine": "",
        "files": [
            ("share/doc/pkg/README.agt-armhf", "file",
             readme_text(
                 "pkg",
                 "Metapackage only. The pkg command and its "
                 "engine ship in the agt-pkg package.",
             ).encode("utf-8"), 0o644),
        ],
        "scripts": {},
    })
    specs.append({
        "name": "agt-shell", "version": "1.0.4",
        "depends": "bash, python", "replaces": "",
        "proof": "agt-shell-setup --version",
        "expect": "agt-shell 1.0.4",
        "description": "AGT core shell profile completion history prompt aliases setup and login PATH parity",
        "road": "native", "alpine": "",
        "files": [
            ("bin/agt-shell-setup", "file",
             read_repo_file("packages/bin/agt-shell-setup"), 0o755),
            ("etc/agt-shell/agt-profile.sh", "file",
             read_repo_file("packages/shell/agt-profile.sh"), 0o644),
            ("etc/agt-shell/etc-profile.sh", "file",
             read_repo_file("packages/shell/etc-profile.sh"), 0o644),
            ("etc/profile", "file",
             read_repo_file("packages/shell/etc-profile.sh"), 0o644),
            ("libexec/agt-shell/setup.py", "file",
             read_repo_file("packages/shell/agt-shell-setup"), 0o755),
        ],
        "scripts": {},
    })
    return specs


def build_armhf(repo_dir, seed, channel="stable"):
    pool = os.path.join(repo_dir, "pool", "main")
    arm64_index = os.path.join(
        repo_dir, "dists", channel, "main",
        "binary-arm64", "Packages")
    armhf_dir = os.path.join(
        repo_dir, "dists", channel, "main", "binary-armhf")
    os.makedirs(pool, exist_ok=True)
    os.makedirs(armhf_dir, exist_ok=True)
    with open(arm64_index, "rb") as handle:
        arm64_before = handle.read()
    trusted_path = os.path.join(repo_dir, "trusted.pub")
    with open(trusted_path, encoding="utf-8") as handle:
        trusted_before = handle.read()
    pub = base64.b64encode(build_repo.public_key(seed)).decode("ascii")
    if trusted_before.strip() != pub:
        raise SystemExit(
            "signing seed does not match repo trusted.pub, "
            "refusing to sign a Release phones cannot verify")

    stanzas = []
    built = []
    for spec in sorted(lite_packages(), key=lambda item: item["name"]):
        installed_kb = max(1, sum(
            len(data) for _n, kind, data, _m in spec["files"]
            if kind == "file") // 1024)
        control = {
            "Package": spec["name"],
            "Version": spec["version"],
            "Architecture": "armhf",
            "Maintainer": "Nova Inc",
            "Depends": spec["depends"],
            "Replaces": spec["replaces"],
            "Installed-Size": str(installed_kb),
            "X-Agt-Proof": spec["proof"],
            "X-Agt-Proof-Expect": spec["expect"],
            "X-Agt-Maintainer-Scripts": ", ".join(
                sorted(spec["scripts"].keys())),
            "X-Agt-Road": spec["road"],
            "X-Agt-Alpine-Package": spec["alpine"],
            "Description": spec["description"],
        }
        deb = build_repo.build_deb(control, spec["files"], spec["scripts"])
        filename = "%s_%s_armhf.deb" % (spec["name"], spec["version"])
        with open(os.path.join(pool, filename), "wb") as handle:
            handle.write(deb)
        stanza = dict(control)
        stanza["Filename"] = "pool/main/" + filename
        stanza["Size"] = str(len(deb))
        stanza["SHA256"] = hashlib.sha256(deb).hexdigest()
        stanzas.append(stanza)
        built.append((spec["name"], spec["version"], len(deb),
                      stanza["SHA256"]))

    # Drop stale armhf debs from earlier lite builds so the
    # pool never carries an armhf file the index disowns.
    current = {os.path.basename(s["Filename"]) for s in stanzas}
    for name in sorted(os.listdir(pool)):
        if name.endswith("_armhf.deb") and name not in current:
            os.remove(os.path.join(pool, name))
            print("removed stale pool file " + name)

    order = [
        "Package", "Version", "Architecture", "Maintainer",
        "Depends", "Replaces", "Installed-Size", "Filename",
        "Size", "SHA256", "X-Agt-Road", "X-Agt-Alpine-Package",
        "X-Agt-Proof", "X-Agt-Proof-Expect",
        "X-Agt-Maintainer-Scripts", "Description",
    ]
    packages_text = ""
    for stanza in stanzas:
        for key in order:
            if stanza.get(key):
                packages_text += "%s: %s\n" % (key, stanza[key])
        packages_text += "\n"
    packages_bytes = packages_text.encode("utf-8")
    with open(os.path.join(armhf_dir, "Packages"), "wb") as handle:
        handle.write(packages_bytes)

    with open(arm64_index, "rb") as handle:
        arm64_after = handle.read()
    if arm64_after != arm64_before:
        raise SystemExit("arm64 Packages changed during armhf build")
    release = (
        "Origin: Nova Inc\n"
        "Label: AGT Packages\n"
        "Suite: %s\n"
        "Codename: %s\n"
        "Architectures: arm64 armhf\n"
        "Components: main\n"
        "Description: Signed AGT package index for the native prefix\n"
        "SHA256:\n"
        " %s %d main/binary-arm64/Packages\n"
        " %s %d main/binary-armhf/Packages\n"
        % (
            channel, channel,
            hashlib.sha256(arm64_before).hexdigest(),
            len(arm64_before),
            hashlib.sha256(packages_bytes).hexdigest(),
            len(packages_bytes),
        )
    ).encode("utf-8")
    release_path = os.path.join(repo_dir, "dists", channel, "Release")
    with open(release_path, "wb") as handle:
        handle.write(release)
    signature = base64.b64encode(
        build_repo.sign(seed, release)).decode("ascii")
    with open(release_path + ".sig", "w", encoding="utf-8") as handle:
        handle.write(signature + "\n")
    with open(trusted_path, encoding="utf-8") as handle:
        if handle.read() != trusted_before:
            raise SystemExit("trusted.pub changed during armhf build")
    return built, packages_bytes, arm64_before


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--seed", required=True)
    parser.add_argument(
        "--repo", default=os.path.join(ROOT, "packages", "repo"))
    parser.add_argument("--channel", default="stable")
    args = parser.parse_args()
    with open(args.seed, "rb") as handle:
        seed = handle.read()
    if len(seed) != 32:
        print("seed must be 32 bytes")
        return 1
    built, packages_bytes, arm64_bytes = build_armhf(
        args.repo, seed, args.channel)
    for name, version, size, digest in built:
        print("built %s %s %d bytes sha256 %s"
              % (name, version, size, digest))
    print("armhf Packages %d bytes sha256 %s" % (
        len(packages_bytes),
        hashlib.sha256(packages_bytes).hexdigest()))
    print("arm64 Packages unchanged %d bytes sha256 %s" % (
        len(arm64_bytes),
        hashlib.sha256(arm64_bytes).hexdigest()))
    print("signed Release names binary-arm64 and binary-armhf")
    return 0


if __name__ == "__main__":
    sys.exit(main())
