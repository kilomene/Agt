#!/usr/bin/env python3
"""Build the armv7 (armeabi-v7a, armhf) AGT bootstrap pack.

Target: Universal AGT on 32 bit ARM phones such as the Infinix
X6525D. The pack is one deterministic zip whose entries are
relative to the AGT prefix, the same convention as the existing
aarch64 bootstrap zip, with SYMLINKS.txt lines in target, arrow,
path form. No Termux debs are lifted. The native layer is built
from official Alpine Linux armhf packages only, plus AGT repo
sources for pkg, agt-distro, shell profile and trust material.

Layout decision, documented once here and in the pack README:

  Alpine /usr/...   -> prefix usr/...   real musl binaries and libs
  Alpine /bin/...   -> prefix usr/bin/...  merged usr, see below
  Alpine /sbin/...  -> prefix usr/sbin/...
  Alpine /lib/...   -> prefix lib/...   musl loader lives here
  Alpine /etc/...   -> prefix etc/...   AGT files win on conflict
  Alpine /var/...   -> prefix var/...
  prefix bin/...    -> AGT shims only, first on PATH

/bin merges into usr/bin instead of prefix bin because prefix bin
is the shim layer. A musl ELF cannot be execed directly on
Android: its PT_INTERP names /lib/ld-musl-armhf.so.1, which does
not exist on the phone. Every command a user or a script can
reach by name therefore gets a small /system/bin/sh shim in
prefix bin that execs the musl loader explicitly:

  exec "$PREFIX/lib/ld-musl-armhf.so.1" \
    --library-path "$PREFIX/lib:$PREFIX/usr/lib" \
    --preload "$PREFIX/lib/libagtaccessfix.so" \
    "$PREFIX/usr/bin/<real>" "$@"

The --preload road carries libagtaccessfix.so, built from
native-binaries/src/agtaccessfix.c. Without it the first
external command kills the shell: bash PATH lookup calls
faccessat with AT_EACCESS, Alpine musl answers that flag by
probing the faccessat2 syscall first, and Android app seccomp
refuses faccessat2 with SIGSYS instead of the ENOSYS return
musl falls back on, so bash dies before fork and the pty
master read fails EIO. The preload answers faccessat, access,
eaccess and euidaccess with the plain faccessat syscall
Android allows. LD_PRELOAD is never set, so the bionic
/system/bin/sh shim interpreter and other bionic children
stay clean.

That covers every ELF or script in usr/bin and usr/sbin, every
BusyBox applet name not already covered by a real command, and
the named core set bash, sh, python3, python, pip, pip3, node,
npm, npx, curl, git, jq, nano, apt, apt-get, dpkg, busybox, pkg,
agt-distro and agt-shell-setup. Helpers that other programs exec
by path instead of by PATH lookup (git-core dashed commands, apt
methods, dpkg and gnupg helpers, anything ELF with a PT_INTERP
under usr/libexec, usr/lib/apt, usr/lib/dpkg, usr/lib/gnupg) are
shimmed in place: the real file moves to a .agt-real sibling
directory and a shim script takes its name, so argv0 basename
dispatch still works through the .agt-real path. Scripts shipped
inside the Alpine tree get their shebang rewritten to the prefix
bin shim for their interpreter, because /bin/sh and /usr/bin/env
do not exist on Android.

Symlinks from Alpine are never zip entries. They are rewritten
to prefix relative targets and recorded in SYMLINKS.txt, exactly
like the aarch64 bootstrap. Hardlinks become symlinks the same
way. Compat links lib/apt, lib/python3.12 and lib/node_modules
point into usr so existing AGT engine paths keep working.

proot is not in Alpine v3.22 armhf main or community at all, and
a musl guest proot would still need Android host fixes, so the
pack carries no proot. agt-distro reports it missing until the
sibling native binary work lands one. Native side binaries such
as cloudflared are also out of scope here. This pack is the
bootstrap only.

Pruning, to keep the pack phone sized: man pages, info, doc,
locale, headers, static libraries, bash completion, gitweb,
python test, idle and turtledemo trees, python build config,
site-packages test trees, pycache and pyc files, npm man and
docs, and terminfo entries outside a common terminal allowlist.
Licenses under usr/share/licenses stay. Node alone is about
18 MB compressed of the roughly 57 MB pack, which matters on a
small tmpfs build box as much as on the phone.

Output defaults to /tmp/agt-armv7-pack/bootstrap-armv7.zip with
download cache and staging beside it. All three paths are flags
because /tmp on the build VM is a small tmpfs shared with other
work. The zip is deterministic: sorted entries, fixed date,
fixed compression level, modes from the apk with setuid and
setgid bits stripped.
"""
import argparse
import base64
import hashlib
import io
import json
import os
import posixpath
import re
import shutil
import sys
import tarfile
import urllib.request
import zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PREFIX = "/data/data/com.novainc.agt/files/usr"
ALPINE_BASE = "https://dl-cdn.alpinelinux.org/alpine"
REPOS = ("main", "community")
WANTED = [
    "bash", "coreutils", "python3", "py3-pip", "curl", "git", "jq",
    "nano", "nodejs", "npm", "dpkg", "apt", "ca-certificates",
    "busybox", "musl",
]
# Virtual providers chosen on purpose. Anything else with several
# providers resolves shortest name first and is printed.
VIRTUAL_PREFS = {
    "/bin/sh": "busybox-binsh",
    "icu-data": "icu-data-en",
    "so:libudev.so.1": "libudev-zero",
}
FIXED_DATE = (2026, 12, 24, 0, 0, 0)
SOURCES_LIST = (
    b"https://raw.githubusercontent.com/kilomene/Agt/"
    b"feature/deploy-platform/packages/repo\n"
)
PRUNE_PREFIXES = (
    "usr/share/man/", "usr/share/info/", "usr/share/doc/",
    "usr/share/locale/", "usr/share/gtk-doc/", "usr/include/",
    "usr/share/bash-completion/", "usr/share/gitweb/",
    "usr/lib/python3.12/test/", "usr/lib/python3.12/idlelib/",
    "usr/lib/python3.12/turtledemo/",
    "usr/lib/node_modules/npm/man/",
    "usr/lib/node_modules/npm/docs/",
)
TERMINFO_KEEP = (
    "xterm", "screen", "tmux", "linux", "vt100", "vt220", "ansi",
    "dumb", "rxvt", "alacritty", "foot", "kitty", "st", "sun",
    "cygwin", "eterm", "gnome", "konsole", "putty", "teraterm",
)
EMPTY_DIRS = (
    "tmp/", "var/tmp/", "var/log/apt/", "var/lib/apt/lists/partial/",
    "var/cache/apt/archives/partial/", "var/lib/dpkg/info/",
    "var/lib/dpkg/updates/", "var/lib/agt-pkg/",
    "etc/apt/sources.list.d/", "etc/apt/trusted.gpg.d/",
    "etc/apt/apt.conf.d/", "etc/apt/preferences.d/",
    "etc/dpkg/dpkg.cfg.d/",
)
SHIM_HEAD = """#!/system/bin/sh
# AGT armv7 shim. Real musl binary runs through the prefix loader.
PREFIX="${PREFIX:-/data/data/com.novainc.agt/files/usr}"
export PREFIX
SSL_CERT_FILE="${SSL_CERT_FILE:-$PREFIX/etc/tls/cert.pem}"
export SSL_CERT_FILE
case ":$PATH:" in
  *":$PREFIX/bin:"*) ;;
  *) PATH="$PREFIX/bin:$PREFIX/usr/bin:$PATH"; export PATH ;;
esac
"""
LOADER_EXEC = (
    'exec "$PREFIX/lib/ld-musl-armhf.so.1" '
    '--library-path "$PREFIX/lib:$PREFIX/usr/lib" '
    '--preload "$PREFIX/lib/libagtaccessfix.so" '
)


def log(message):
    print(message, flush=True)


def fetch(url, dest):
    if os.path.isfile(dest) and os.path.getsize(dest) > 0:
        return dest
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    tmp = dest + ".part"
    request = urllib.request.Request(
        url, headers={"User-Agent": "agt-armv7-pack-builder"})
    with urllib.request.urlopen(request, timeout=120) as response:
        with open(tmp, "wb") as handle:
            shutil.copyfileobj(response, handle, 1024 * 256)
    os.replace(tmp, dest)
    return dest


def parse_index(path, repo):
    packages = {}
    with tarfile.open(path, "r:gz") as archive:
        text = archive.extractfile("APKINDEX").read().decode("utf-8")
    for stanza in text.strip().split("\n\n"):
        fields = {}
        for line in stanza.splitlines():
            if ":" in line:
                key, value = line.split(":", 1)
                fields[key] = value
        if "P" in fields:
            fields["_repo"] = repo
            packages.setdefault(fields["P"], fields)
    return packages


def resolve(indexes):
    packages = {}
    providers = {}
    for repo in REPOS:
        for name, fields in indexes[repo].items():
            packages.setdefault(name, fields)
    for name, fields in packages.items():
        for provided in fields.get("p", "").split():
            key = re.split(r"[=<>~]", provided)[0]
            providers.setdefault(key, []).append(name)
    chosen = {}
    virtual_choices = {}
    stack = list(WANTED)
    while stack:
        raw = stack.pop()
        if raw.startswith("!"):
            continue
        name = re.split(r"[=<>~]", raw)[0]
        if name in chosen:
            continue
        fields = packages.get(name)
        if fields is None:
            candidates = sorted(set(providers.get(name, [])))
            if not candidates:
                raise SystemExit("unresolved dependency: " + raw)
            pick = VIRTUAL_PREFS.get(name)
            if pick not in candidates:
                pick = sorted(candidates, key=lambda c: (len(c), c))[0]
            if len(candidates) > 1:
                virtual_choices[name] = pick
            name = pick
            if name in chosen:
                continue
            fields = packages[name]
        chosen[name] = fields
        for dep in fields.get("D", "").split():
            stack.append(dep)
    return chosen, virtual_choices


def verify_apk(path, fields):
    size = int(fields.get("S", "0"))
    if size and os.path.getsize(path) != size:
        return False
    checksum = fields.get("C", "")
    if checksum.startswith("Q1"):
        # The index checksum covers the control stream only. An
        # apk is three concatenated gzip streams: signature,
        # control, data. Hash the second stream as stored.
        import zlib
        with open(path, "rb") as handle:
            data = handle.read()
        streams = []
        rest = data
        while rest and len(streams) < 2:
            splitter = zlib.decompressobj(31)
            splitter.decompress(rest)
            splitter.flush()
            consumed = len(rest) - len(splitter.unused_data)
            streams.append(rest[:consumed])
            rest = splitter.unused_data
        if len(streams) < 2:
            return False
        digest = hashlib.sha1(streams[1]).digest()
        expect = "Q1" + base64.b64encode(digest).decode()
        return expect == checksum
    return True


def map_alpine_path(path):
    """Alpine absolute-ish archive path to prefix relative path."""
    path = path.lstrip("/")
    if path.startswith("bin/"):
        return "usr/" + path
    if path.startswith("sbin/"):
        return "usr/" + path
    return path


def pruned(path):
    if path.startswith(PRUNE_PREFIXES):
        return True
    if "/__pycache__/" in "/" + path or path.endswith(".pyc"):
        return True
    if "/site-packages/" in path and (
            "/tests/" in path or "/test/" in path):
        return True
    if path.startswith("usr/lib/") and path.endswith(".a"):
        return True
    if re.match(r"usr/lib/python3\.12/config-", path):
        return True
    if path.startswith("usr/share/terminfo/"):
        base = os.path.basename(path)
        return not base.startswith(TERMINFO_KEEP)
    return False


class Pack:
    """Staging tree plus entry and symlink bookkeeping."""

    def __init__(self, stage_dir):
        self.stage = stage_dir
        self.entries = {}  # path -> mode, file lives under stage
        self.links = {}    # path -> relative target
        self.pruned_count = 0
        self.pruned_bytes = 0
        self.overwritten = []

    def stage_path(self, path):
        return os.path.join(self.stage, *path.split("/"))

    def add_bytes(self, path, data, mode=0o644):
        dest = self.stage_path(path)
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        if os.path.islink(dest) or os.path.isdir(dest):
            if os.path.isdir(dest) and not os.path.islink(dest):
                shutil.rmtree(dest)
            else:
                os.remove(dest)
        with open(dest, "wb") as handle:
            handle.write(data)
        os.chmod(dest, mode)
        if path in self.entries:
            self.overwritten.append(path)
        self.entries[path] = mode
        self.links.pop(path, None)

    def add_fileobj(self, path, source, mode):
        dest = self.stage_path(path)
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        if os.path.lexists(dest) and not os.path.isfile(dest):
            if os.path.isdir(dest) and not os.path.islink(dest):
                shutil.rmtree(dest)
            else:
                os.remove(dest)
        with open(dest, "wb") as handle:
            shutil.copyfileobj(source, handle, 1024 * 256)
        os.chmod(dest, mode)
        if path in self.entries:
            self.overwritten.append(path)
        self.entries[path] = mode
        self.links.pop(path, None)

    def add_link(self, path, target):
        if path in self.entries:
            return
        self.links[path] = target

    def read(self, path):
        with open(self.stage_path(path), "rb") as handle:
            return handle.read()

    def size(self, path):
        return os.path.getsize(self.stage_path(path))

    def resolve_link(self, path):
        """Follow pack symlinks, return final entry path or None."""
        seen = set()
        while path in self.links and path not in seen:
            seen.add(path)
            target = self.links[path]
            if target.startswith("/"):
                return None
            path = posixpath.normpath(
                posixpath.join(posixpath.dirname(path), target))
        return path if path in self.entries else None


def extract_apk(pack, apk_path):
    with tarfile.open(apk_path, "r:gz") as archive:
        for member in archive.getmembers():
            name = member.name
            while name.startswith("./"):
                name = name[2:]
            if not name or name.startswith("."):
                continue  # .PKGINFO, signatures, install scripts
            if ".." in name.split("/"):
                raise SystemExit("unsafe apk member " + name)
            if member.isdir():
                continue
            mapped = map_alpine_path(name)
            if pruned(mapped):
                pack.pruned_count += 1
                pack.pruned_bytes += member.size
                continue
            mode = member.mode & 0o777
            if member.issym() or member.islnk():
                if member.islnk():
                    target_abs = "/" + member.linkname.lstrip("/")
                elif member.linkname.startswith("/"):
                    target_abs = member.linkname
                else:
                    target_abs = posixpath.normpath(posixpath.join(
                        "/", posixpath.dirname(name), member.linkname))
                target_mapped = map_alpine_path(target_abs)
                if pruned(target_mapped):
                    pack.pruned_count += 1
                    continue
                rel = posixpath.relpath(
                    target_mapped, posixpath.dirname(mapped) or ".")
                pack.add_link(mapped, rel)
            elif member.isfile():
                source = archive.extractfile(member)
                if source is None:
                    continue
                pack.add_fileobj(mapped, source, mode or 0o644)
            # device, fifo and other special members are dropped


def elf_info(data):
    """Return (elf_class, machine, has_interp) or None."""
    if len(data) < 52 or data[:4] != b"\x7fELF":
        return None
    elf_class = data[4]
    machine = int.from_bytes(data[18:20], "little")
    has_interp = False
    if elf_class == 1:
        phoff = int.from_bytes(data[28:32], "little")
        phentsize = int.from_bytes(data[42:44], "little")
        phnum = int.from_bytes(data[44:46], "little")
        for index in range(min(phnum, 64)):
            off = phoff + index * phentsize
            if off + 4 <= len(data):
                if int.from_bytes(data[off:off + 4], "little") == 3:
                    has_interp = True
    return elf_class, machine, has_interp


def is_elf_entry(pack, path):
    final = pack.resolve_link(path)
    if final is None:
        return False
    with open(pack.stage_path(final), "rb") as handle:
        return elf_info(handle.read(4096)) is not None


SHEBANG_MAP = {
    "sh": "sh", "bash": "bash", "ash": "ash", "dash": "sh",
    "python": "python3", "python3": "python3",
    "python3.12": "python3", "node": "node", "perl": "perl",
    "ruby": "ruby", "php": "php", "lua": "lua",
}


def rewrite_shebangs(pack):
    changed = 0
    for path in sorted(pack.entries):
        if not path.startswith((
                "usr/bin/", "usr/sbin/", "usr/libexec/",
                "usr/lib/apt/", "usr/lib/dpkg/", "usr/lib/gnupg/")):
            continue
        if pack.size(path) > 4 * 1024 * 1024:
            continue
        data = pack.read(path)
        if not data.startswith(b"#!"):
            continue
        first, _, rest = data.partition(b"\n")
        line = first[2:].decode("utf-8", "replace").strip()
        if line.startswith(PREFIX + "/bin/") or \
                line.startswith("/system/bin/"):
            continue
        parts = line.split()
        if not parts:
            continue
        interp = os.path.basename(parts[0])
        args = parts[1:]
        if interp == "env":
            args = [a for a in args if not a.startswith("-")]
            if not args:
                continue
            interp = os.path.basename(args[0])
            args = args[1:]
        shim = SHEBANG_MAP.get(interp)
        if shim is None:
            continue
        new_first = "#!%s/bin/%s" % (PREFIX, shim)
        if args:
            new_first += " " + " ".join(args)
        pack.add_bytes(path, new_first.encode() + b"\n" + rest,
                       pack.entries[path])
        changed += 1
    return changed


HELPER_PREFIXES = (
    "usr/libexec/", "usr/lib/apt/", "usr/lib/dpkg/",
    "usr/lib/gnupg/", "usr/lib/git-core/",
)


def shim_helpers(pack):
    """Shim ELF helpers execed by path, real file to .agt-real.

    A symlink to a helper that was just shimmed, such as
    git-remote-https pointing at git-remote-http or the apt https
    method pointing at http, also gets its own shim plus a
    .agt-real link under its own name. Protocol dispatch in those
    helpers reads argv0, so collapsing the name would lose https.
    Passes repeat until no candidate changes, so link chains in
    any order settle.
    """
    made = []
    real_of = {}  # shimmed path -> .agt-real path it execs
    for _pass in range(8):
        changed = False
        candidates = sorted(
            [p for p in pack.entries
             if p.startswith(HELPER_PREFIXES)] +
            [p for p in pack.links if p.startswith(HELPER_PREFIXES)])
        for path in candidates:
            if "/.agt-real/" in path or path in real_of:
                continue
            final = pack.resolve_link(path)
            if final is None:
                continue
            directory = posixpath.dirname(path)
            real_path = posixpath.join(
                directory, ".agt-real", posixpath.basename(path))
            if final in real_of and path in pack.links:
                # Link to an already shimmed helper. Point the
                # .agt-real name at that helper real file so the
                # loader sees this name as argv0 basename.
                target_real = real_of[final]
                rel = posixpath.relpath(
                    target_real, posixpath.dirname(real_path))
                pack.links.pop(path)
                pack.add_link(real_path, rel)
            else:
                with open(pack.stage_path(final), "rb") as handle:
                    info = elf_info(handle.read(8192))
                if info is None or not info[2]:
                    continue  # script or shared library, leave it
                if path in pack.entries:
                    data = pack.read(path)
                    mode = pack.entries.pop(path)
                    os.remove(pack.stage_path(path))
                    pack.add_bytes(real_path, data, mode)
                else:
                    target = pack.links.pop(path)
                    rel = posixpath.relpath(
                        posixpath.normpath(
                            posixpath.join(directory, target)),
                        posixpath.dirname(real_path))
                    pack.add_link(real_path, rel)
            script = SHIM_HEAD + LOADER_EXEC + \
                '"$PREFIX/%s" "$@"\n' % real_path
            pack.add_bytes(path, script.encode(), 0o755)
            real_of[path] = real_path
            made.append(path)
            changed = True
        if not changed:
            break
    return made


def generic_shim(real_path, extra=""):
    return (SHIM_HEAD + extra + LOADER_EXEC +
            '"$PREFIX/%s" "$@"\n' % real_path).encode()


def busybox_applets():
    """Applet names from the aarch64 bootstrap SYMLINKS.txt.

    The arm64 pack links every applet name to busybox. Alpine
    busybox is the same upstream family, so the name set carries
    over. A name the Alpine build did not compile in fails only
    if invoked, and only names not covered by a real command get
    an applet shim at all.
    """
    parts = [
        os.path.join(ROOT, "native-bootstrap",
                     "bootstrap-aarch64.zip.part1"),
        os.path.join(ROOT, "native-bootstrap",
                     "bootstrap-aarch64.zip.part2"),
    ]
    if not all(os.path.isfile(part) for part in parts):
        return []
    blob = b"".join(open(part, "rb").read() for part in parts)
    names = []
    with zipfile.ZipFile(io.BytesIO(blob)) as archive:
        text = archive.read("SYMLINKS.txt").decode("utf-8")
    for line in text.splitlines():
        if "←" in line:
            target, path = line.split("←", 1)
            if target == "busybox" and path.startswith("bin/") \
                    and "/" not in path[4:]:
                names.append(path[4:])
    return sorted(set(names))


def repo_source(rel):
    with open(os.path.join(ROOT, rel), "rb") as handle:
        return handle.read()


def add_agt_layer(pack, chosen, virtual_choices):
    # Shell profile: repo profile plus one source line for the
    # armv7 environment file, inside this pack only.
    profile = repo_source("packages/shell/etc-profile.sh")
    profile += (
        b'\n# armv7 native layer paths, musl tree under usr.\n'
        b'[ -f "$PREFIX/etc/agt-shell/armv7-env.sh" ] && '
        b'. "$PREFIX/etc/agt-shell/armv7-env.sh"\n')
    pack.add_bytes("etc/profile", profile, 0o644)
    pack.add_bytes("etc/agt-shell/etc-profile.sh",
                   repo_source("packages/shell/etc-profile.sh"), 0o644)
    pack.add_bytes("etc/agt-shell/agt-profile.sh",
                   repo_source("packages/shell/agt-profile.sh"), 0o644)
    env = """# AGT armv7 native layer environment. Sourced from etc/profile.
# Real musl tree sits under $PREFIX/usr, shims in $PREFIX/bin.
case ":$PATH:" in
  *":$PREFIX/usr/bin:"*) ;;
  *) PATH="$PREFIX/bin:$PREFIX/usr/bin:$PREFIX/usr/sbin:$PATH" ;;
esac
export PATH
export PYTHONHOME="${PYTHONHOME:-$PREFIX/usr}"
export PYTHONEXECUTABLE="${PYTHONEXECUTABLE:-$PREFIX/bin/python3}"
export SSL_CERT_FILE="${SSL_CERT_FILE:-$PREFIX/etc/tls/cert.pem}"
export CURL_CA_BUNDLE="${CURL_CA_BUNDLE:-$PREFIX/etc/tls/cert.pem}"
export GIT_SSL_CAINFO="${GIT_SSL_CAINFO:-$PREFIX/etc/tls/cert.pem}"
export GIT_EXEC_PATH="${GIT_EXEC_PATH:-$PREFIX/usr/libexec/git-core}"
export GIT_TEMPLATE_DIR="${GIT_TEMPLATE_DIR:-$PREFIX/usr/share/git-core/templates}"
export TERMINFO="${TERMINFO:-$PREFIX/usr/share/terminfo}"
export TERMINFO_DIRS="${TERMINFO_DIRS:-$PREFIX/usr/share/terminfo:$PREFIX/etc/terminfo}"
export NPM_CONFIG_PREFIX="${NPM_CONFIG_PREFIX:-$PREFIX}"
export MANPATH="$PREFIX/usr/share/man:${MANPATH:-}"
export AGT_ARCH="${AGT_ARCH:-armhf}"
"""
    pack.add_bytes("etc/agt-shell/armv7-env.sh", env.encode(), 0o644)

    # pkg trust material, channel and sources. The armhf index
    # under packages/repo is added by sibling work.
    pack.add_bytes("etc/agt-pkg/trusted.pub",
                   repo_source("packages/repo/trusted.pub"), 0o644)
    pack.add_bytes("etc/agt-pkg/channel", b"stable\n", 0o644)
    pack.add_bytes("etc/agt-pkg/sources.list", SOURCES_LIST, 0o644)

    # CA bundle from the Alpine ca-certificates payload. The apk
    # ships individual Mozilla certs, the bundle is normally made
    # by a trigger that never runs here, so build it directly.
    certs = sorted(
        p for p in pack.entries
        if p.startswith("usr/share/ca-certificates/mozilla/")
        and p.endswith(".crt"))
    if not certs:
        raise SystemExit("ca-certificates payload missing")
    bundle = b"".join(
        pack.read(p) if pack.read(p).endswith(b"\n")
        else pack.read(p) + b"\n" for p in certs)
    pack.add_bytes("etc/tls/cert.pem", bundle, 0o644)
    # One bundle only. Alpine also ships the same bundle at the
    # ssl path, replace that copy with a link to the tls bundle.
    ssl_bundle = "etc/ssl/certs/ca-certificates.crt"
    if ssl_bundle in pack.entries:
        del pack.entries[ssl_bundle]
        os.remove(pack.stage_path(ssl_bundle))
    pack.links.pop(ssl_bundle, None)
    pack.add_link(ssl_bundle, "../../tls/cert.pem")

    # faccessat road for musl inside Android app seccomp, see
    # the layout note at the top and agtaccessfix.c. Every shim
    # preloads it through the loader, never through LD_PRELOAD,
    # so bionic children never see a musl shaped library.
    pack.add_bytes(
        "lib/libagtaccessfix.so",
        repo_source(
            "native-binaries/libagtaccessfix-armeabi-v7a.so"),
        0o755)

    # Loader path file for direct loader invocations that do not
    # pass a library path. Shims always pass one explicitly.
    pack.add_bytes(
        "etc/ld-musl-armhf.path",
        ("%s/lib\n%s/usr/lib\n" % (PREFIX, PREFIX)).encode(), 0o644)

    # nano include lines name /usr/share/nano, rewrite to prefix.
    if "etc/nanorc" in pack.entries:
        text = pack.read("etc/nanorc").decode("utf-8", "replace")
        text = text.replace("/usr/share/nano/",
                            PREFIX + "/usr/share/nano/")
        pack.add_bytes("etc/nanorc", text.encode(), 0o644)

    # Empty dpkg state so apt and dpkg start from a known shape.
    pack.add_bytes("var/lib/dpkg/status", b"", 0o644)
    pack.add_bytes("var/lib/dpkg/available", b"", 0o644)

    # Engines in libexec, wrappers in bin with the shebang moved
    # from the arm64 python path to the armv7 python3 shim.
    pack.add_bytes("libexec/agt-pkg/engine.py",
                   repo_source("packages/pkg"), 0o755)
    pack.add_bytes("libexec/agt-distro/engine.py",
                   repo_source("packages/agt-distro"), 0o755)
    pack.add_bytes("libexec/agt-shell/setup.py",
                   repo_source("packages/shell/agt-shell-setup"), 0o755)
    for name in ("pkg", "agt-distro", "agt-shell-setup"):
        data = repo_source("packages/bin/" + name)
        first, _, rest = data.partition(b"\n")
        assert first.startswith(b"#!"), name
        data = ("#!%s/bin/python3\n" % PREFIX).encode() + rest
        pack.add_bytes("bin/" + name, data, 0o755)

    # ensurepip wheel: Alpine python ships one, repo wheel is the
    # fallback so pip repair works either way.
    if not any("ensurepip/_bundled/pip-" in p for p in pack.entries):
        pack.add_bytes(
            "usr/lib/python3.12/ensurepip/_bundled/"
            "pip-25.0.1-py3-none-any.whl",
            repo_source(
                "packages/defs/payload/python/"
                "pip-25.0.1-py3-none-any.whl"), 0o644)

    # Distro command aliases as real links, never profile
    # aliases alone. A fresh shell whose profile did not
    # load still resolves every spelling through PATH.
    for alias in ("apt-distro", "proot-distro",
                  "aptdistro", "agtdistro"):
        pack.add_link("bin/" + alias, "agt-distro")

    # Compat links for engine paths written against the arm64
    # flat layout, notably Dir::Bin::methods at prefix/lib/apt.
    pack.add_link("lib/apt", "../usr/lib/apt")
    pack.add_link("lib/python3.12", "../usr/lib/python3.12")
    pack.add_link("lib/node_modules", "../usr/lib/node_modules")

    # Pack manifest and notes.
    lines = []
    for name in sorted(chosen):
        fields = chosen[name]
        lines.append("%s %s %s" % (name, fields["V"], fields["_repo"]))
    pack.add_bytes("share/agt-armv7/packages.txt",
                   ("\n".join(lines) + "\n").encode(), 0o644)
    info = {
        "arch": "armhf",
        "abi": "armeabi-v7a",
        "alpine": "v3.22",
        "prefix": PREFIX,
        "wanted": WANTED,
        "virtual_choices": virtual_choices,
        "packages": {
            name: chosen[name]["V"] for name in sorted(chosen)},
        "proot": "absent from Alpine v3.22 armhf main and "
                 "community, not included",
    }
    pack.add_bytes(
        "share/agt-armv7/build-info.json",
        (json.dumps(info, indent=2, sort_keys=True) + "\n").encode(),
        0o644)
    pack.add_bytes("share/agt-armv7/README.md",
                   PACK_README.encode(), 0o644)


PACK_README = """# AGT armv7 bootstrap pack

Native layer for armeabi-v7a phones, built from official Alpine
Linux v3.22 armhf packages. Entries are relative to the AGT
prefix. Real musl binaries and libraries sit under usr, the musl
loader at lib/ld-musl-armhf.so.1, and bin holds /system/bin/sh
shims that exec the loader explicitly with a library path of
prefix lib and prefix usr/lib. Every shim also preloads
lib/libagtaccessfix.so through the loader, never through
LD_PRELOAD: musl faccessat with AT_EACCESS probes the
faccessat2 syscall, Android app seccomp answers SIGSYS
instead of ENOSYS, and bash would die on its first external
command PATH lookup. The preload answers faccessat and its
kin with the plain faccessat syscall Android allows. PATH
order is bin first, then usr/bin, set by etc/profile and
etc/agt-shell/armv7-env.sh.

Helpers execed by path, such as git-core dashed commands and apt
methods, are shims in place with the real file under a .agt-real
sibling directory. Scripts inside the tree had their shebang
rewritten to the matching prefix bin shim.

proot is not included. Alpine v3.22 armhf main and community
carry no proot package, and a musl guest proot would still need
Android host work. agt-distro needs a native proot from sibling
work before distro login can run on armv7. Native side binaries
such as cloudflared are likewise not in this pack.

Known limits: apt and dpkg keep compiled Alpine paths, so they
only behave through the config pkg writes under etc/apt, or with
explicit Dir and admindir options. Node reports the loader path
as its executable path, so tools that respawn process.execPath
need the node shim instead. Python is pointed at the shim by
PYTHONEXECUTABLE and at usr by PYTHONHOME. Git ssh transport
needs an ssh binary, which this pack does not carry.
"""


def add_shims(pack):
    shims = {}

    def put(name, data):
        if name and "/" not in name:
            shims[name] = data

    # Every command in usr/bin and usr/sbin. ELF files run through
    # the loader, scripts run directly on their rewritten shebang.
    for directory in ("usr/bin", "usr/sbin"):
        names = sorted(
            {p[len(directory) + 1:] for p in
             list(pack.entries) + list(pack.links)
             if p.startswith(directory + "/")
             and "/" not in p[len(directory) + 1:]})
        for name in names:
            real = directory + "/" + name
            if is_elf_entry(pack, real):
                put(name, generic_shim(real))
            elif pack.resolve_link(real) is not None:
                script = SHIM_HEAD + 'exec "$PREFIX/%s" "$@"\n' % real
                put(name, script.encode())

    # Named core set, with the environment each tool needs.
    python_extra = (
        'PYTHONHOME="${PYTHONHOME:-$PREFIX/usr}"; export PYTHONHOME\n'
        'PYTHONEXECUTABLE="${PYTHONEXECUTABLE:-$PREFIX/bin/python3}"\n'
        'export PYTHONEXECUTABLE\n')
    node_extra = (
        'NODE_EXTRA_CA_CERTS="${NODE_EXTRA_CA_CERTS:-'
        '$PREFIX/etc/tls/cert.pem}"; export NODE_EXTRA_CA_CERTS\n')
    git_extra = (
        'GIT_EXEC_PATH="${GIT_EXEC_PATH:-'
        '$PREFIX/usr/libexec/git-core}"; export GIT_EXEC_PATH\n'
        'GIT_TEMPLATE_DIR="${GIT_TEMPLATE_DIR:-'
        '$PREFIX/usr/share/git-core/templates}"\n'
        'export GIT_TEMPLATE_DIR\n'
        'GIT_SSL_CAINFO="${GIT_SSL_CAINFO:-$PREFIX/etc/tls/cert.pem}"\n'
        'export GIT_SSL_CAINFO\n')
    put("bash", generic_shim("usr/bin/bash"))
    put("sh", generic_shim("usr/bin/bash"))
    put("busybox", generic_shim("usr/bin/busybox"))
    put("python3", generic_shim("usr/bin/python3.12", python_extra))
    put("python", generic_shim("usr/bin/python3.12", python_extra))
    put("python3.12", generic_shim("usr/bin/python3.12", python_extra))
    put("node", generic_shim("usr/bin/node", node_extra))
    put("git", generic_shim("usr/bin/git", git_extra))
    for name in ("curl", "jq", "nano", "apt", "apt-get", "dpkg"):
        put(name, generic_shim("usr/bin/" + name))
    pip_script = (SHIM_HEAD + python_extra +
                  'exec "$PREFIX/bin/python3" -m pip "$@"\n')
    put("pip", pip_script.encode())
    put("pip3", pip_script.encode())
    npm_cli = "usr/lib/node_modules/npm/bin/npm-cli.js"
    npx_cli = "usr/lib/node_modules/npm/bin/npx-cli.js"
    if npm_cli in pack.entries:
        put("npm", (SHIM_HEAD + node_extra +
                    'exec "$PREFIX/bin/node" "$PREFIX/%s" "$@"\n'
                    % npm_cli).encode())
    if npx_cli in pack.entries:
        put("npx", (SHIM_HEAD + node_extra +
                    'exec "$PREFIX/bin/node" "$PREFIX/%s" "$@"\n'
                    % npx_cli).encode())
    corepack = "usr/lib/node_modules/corepack/dist/corepack.js"
    if corepack in pack.entries:
        put("corepack", (SHIM_HEAD + node_extra +
                         'exec "$PREFIX/bin/node" "$PREFIX/%s" "$@"\n'
                         % corepack).encode())

    # BusyBox applets for every name not already covered. The
    # applet name is passed explicitly, argv0 dispatch is not
    # available through a shell shim.
    applets = 0
    for name in busybox_applets():
        if name in shims or name in ("sh", "bash", "busybox"):
            continue
        quoted = "'" + name.replace("'", "'\\''") + "'"
        script = (SHIM_HEAD + LOADER_EXEC +
                  '"$PREFIX/usr/bin/busybox" %s "$@"\n' % quoted)
        put(name, script.encode())
        applets += 1

    for name, data in sorted(shims.items()):
        if "bin/" + name in pack.entries:
            continue  # pkg, agt-distro, agt-shell-setup wrappers
        pack.add_bytes("bin/" + name, data, 0o755)
    return len(shims), applets


def write_zip(pack, out_path):
    os.makedirs(os.path.dirname(os.path.abspath(out_path)),
                exist_ok=True)
    symlinks_txt = "".join(
        "%s←%s\n" % (pack.links[path], path)
        for path in sorted(pack.links))
    names = sorted(list(pack.entries) + list(EMPTY_DIRS) +
                   ["SYMLINKS.txt"])
    tmp_path = out_path + ".part"
    with zipfile.ZipFile(tmp_path, "w", zipfile.ZIP_DEFLATED,
                         compresslevel=9) as archive:
        for name in names:
            info = zipfile.ZipInfo(name, date_time=FIXED_DATE)
            info.compress_type = zipfile.ZIP_DEFLATED
            if name.endswith("/"):
                info.external_attr = 0o40755 << 16
                archive.writestr(info, b"")
            elif name == "SYMLINKS.txt":
                info.external_attr = 0o100644 << 16
                archive.writestr(info, symlinks_txt.encode("utf-8"))
            else:
                mode = pack.entries[name]
                info.external_attr = (0o100000 | mode) << 16
                with open(pack.stage_path(name), "rb") as source:
                    with archive.open(info, "w",
                                      force_zip64=True) as dest:
                        shutil.copyfileobj(source, dest, 1024 * 256)
    os.replace(tmp_path, out_path)
    return names


def verify(pack, out_path):
    required = [
        "bin/bash", "bin/sh", "bin/python3", "bin/python", "bin/pip",
        "bin/pip3", "bin/node", "bin/npm", "bin/curl", "bin/git",
        "bin/jq", "bin/nano", "bin/apt", "bin/apt-get", "bin/dpkg",
        "bin/busybox", "bin/pkg", "bin/agt-distro",
        "bin/agt-shell-setup", "usr/bin/bash", "usr/bin/python3.12",
        "usr/bin/node", "usr/bin/git", "usr/bin/apt", "usr/bin/dpkg",
        "usr/bin/busybox", "lib/ld-musl-armhf.so.1",
        "lib/libagtaccessfix.so",
        "libexec/agt-pkg/engine.py", "libexec/agt-distro/engine.py",
        "libexec/agt-shell/setup.py", "etc/profile",
        "etc/agt-shell/armv7-env.sh", "etc/agt-shell/agt-profile.sh",
        "etc/agt-pkg/trusted.pub", "etc/agt-pkg/channel",
        "etc/agt-pkg/sources.list", "etc/tls/cert.pem",
        "share/agt-armv7/packages.txt",
        "share/agt-armv7/build-info.json",
        "share/agt-armv7/README.md", "SYMLINKS.txt",
    ]
    with zipfile.ZipFile(out_path) as archive:
        names = archive.namelist()
        assert names == sorted(names), "entries not sorted"
        for name in required:
            assert name in names, "missing " + name
        for shim in ("bin/bash", "bin/python3", "bin/node", "bin/git",
                     "bin/apt", "bin/dpkg", "bin/busybox"):
            text = archive.read(shim).decode()
            assert text.startswith("#!/system/bin/sh"), shim
            assert "ld-musl-armhf.so.1" in text, shim
            assert "--library-path" in text, shim
            # The faccessat road rides every loader exec, and
            # LD_PRELOAD stays unset for bionic children.
            assert '--preload "$PREFIX/lib/libagtaccessfix.so"' \
                in text, shim
            assert "LD_PRELOAD" not in text, shim
        for name in names:
            if name.startswith("bin/") or name in (
                    "etc/profile", "etc/agt-shell/armv7-env.sh",
                    "etc/agt-shell/agt-profile.sh"):
                assert b"com.termux" not in archive.read(name), name
        links = {}
        for line in archive.read("SYMLINKS.txt").decode().splitlines():
            target, path = line.split("←", 1)
            links[path] = target
        assert not set(links) & set(names), "link also a zip entry"
        # ELF check: every real binary in usr/bin and usr/sbin
        # that is ELF must be 32 bit ARM, machine 40.
        checked = 0
        scripts = 0
        for name in names:
            if not (name.startswith("usr/bin/") or
                    name.startswith("usr/sbin/")):
                continue
            if "/" in name.split("/", 2)[-1]:
                continue
            with archive.open(name) as handle:
                head = handle.read(8192)
            info = elf_info(head)
            if info is None:
                scripts += 1
                continue
            assert info[0] == 1, name + " not 32 bit"
            assert info[1] == 40, name + " machine " + str(info[1])
            checked += 1
        loader = archive.read("lib/ld-musl-armhf.so.1")[:20]
        loader_info = elf_info(loader + b"\0" * 64)
        assert loader_info and loader_info[0] == 1 \
            and loader_info[1] == 40, "loader ELF shape"
        sizes = sorted(
            ((archive.getinfo(n).file_size, n) for n in names),
            reverse=True)
    digest = hashlib.sha256()
    with open(out_path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 256), b""):
            digest.update(chunk)
    log("pack %s" % out_path)
    log("size %d sha256 %s" % (os.path.getsize(out_path),
                               digest.hexdigest()))
    log("entries %d links %d elf_binaries_checked %d "
        "usr_bin_scripts %d" % (len(names), len(links), checked,
                                scripts))
    log("top sizes:")
    for size, name in sizes[:15]:
        log("  %10d %s" % (size, name))
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--out", default="/tmp/agt-armv7-pack/bootstrap-armv7.zip")
    parser.add_argument("--cache-dir", default=None)
    parser.add_argument("--work-dir", default=None)
    parser.add_argument("--alpine", default="v3.22")
    parser.add_argument("--keep-work", action="store_true")
    args = parser.parse_args()
    out_dir = os.path.dirname(os.path.abspath(args.out))
    cache = args.cache_dir or os.path.join(out_dir, "cache")
    work = args.work_dir or os.path.join(out_dir, "work")
    stage = os.path.join(work, "stage")
    if os.path.isdir(stage):
        if "agt-armv7" not in os.path.abspath(stage):
            raise SystemExit("refusing to clear " + stage)
        shutil.rmtree(stage)
    os.makedirs(stage, exist_ok=True)
    os.makedirs(cache, exist_ok=True)

    indexes = {}
    for repo in REPOS:
        url = "%s/%s/%s/armhf/APKINDEX.tar.gz" % (
            ALPINE_BASE, args.alpine, repo)
        path = fetch(url, os.path.join(
            cache, "APKINDEX-%s-%s.tar.gz" % (args.alpine, repo)))
        indexes[repo] = parse_index(path, repo)
        log("index %s packages %d" % (repo, len(indexes[repo])))
    chosen, virtual_choices = resolve(indexes)
    log("resolved %d packages for %s" % (len(chosen), " ".join(WANTED)))
    for name in WANTED:
        fields = chosen[name]
        log("  wanted %s %s %s" % (name, fields["V"], fields["_repo"]))
    for name, pick in sorted(virtual_choices.items()):
        log("  virtual %s -> %s" % (name, pick))
    log("  proot absent from Alpine %s armhf, not included"
        % args.alpine)

    pack = Pack(stage)
    for name in sorted(chosen):
        fields = chosen[name]
        filename = "%s-%s.apk" % (name, fields["V"])
        url = "%s/%s/%s/armhf/%s" % (
            ALPINE_BASE, args.alpine, fields["_repo"], filename)
        path = os.path.join(cache, filename)
        fetch(url, path)
        if not verify_apk(path, fields):
            os.remove(path)
            fetch(url, path)
            if not verify_apk(path, fields):
                raise SystemExit("checksum mismatch " + filename)
        extract_apk(pack, path)
    log("extracted entries %d links %d pruned %d files %d bytes "
        "overwritten %d" % (len(pack.entries), len(pack.links),
                            pack.pruned_count, pack.pruned_bytes,
                            len(set(pack.overwritten))))

    changed = rewrite_shebangs(pack)
    helpers = shim_helpers(pack)
    log("shebangs rewritten %d helper shims %d" % (changed,
                                                   len(helpers)))
    add_agt_layer(pack, chosen, virtual_choices)
    shim_count, applets = add_shims(pack)
    log("bin shims %d of which busybox applets %d"
        % (shim_count, applets))

    # Drop links whose target was pruned or never landed, and
    # links shadowed by a real entry. Keep links to directories
    # and to paths outside the entry set only when the target
    # resolves inside the pack tree shape.
    dropped = []
    for path in sorted(pack.links):
        if path in pack.entries:
            dropped.append(path)
            continue
        target = posixpath.normpath(posixpath.join(
            posixpath.dirname(path), pack.links[path]))
        if target.startswith("../") or target == "..":
            dropped.append(path)
            continue
        if target not in pack.entries and target not in pack.links \
                and not any(p.startswith(target + "/")
                            for p in pack.entries):
            dropped.append(path)
    for path in dropped:
        del pack.links[path]
    log("dangling links dropped %d %s"
        % (len(dropped), " ".join(dropped[:10])))

    write_zip(pack, args.out)
    verify(pack, args.out)
    if not args.keep_work:
        shutil.rmtree(work, ignore_errors=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
