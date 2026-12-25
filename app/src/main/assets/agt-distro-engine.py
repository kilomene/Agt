#!/data/data/com.novainc.agt/files/usr/bin/python3.12
"""AGT distro manager: Alpine, Ubuntu and Debian through proot.

Native AGT stays the Termux style layer. This manager adds the
proot-distro style layer: official rootfs archives for this
phone CPU, arm64 on 64 bit ARM and armhf on 32 bit ARMv7,
pinned checksums, isolated storage under AGT home, fake root
through proot, explicit home bind, DNS, clean exit back to
AGT bash. No Android root required. No SSH package road is
provided.
"""
import argparse
import contextlib
import difflib
import hashlib
import json
import os
import platform
import resource
import shlex
import shutil
import ssl
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.request

VERSION = "1.0.10"
PREFIX = "/data/data/com.novainc.agt/files/usr"
DISTROS = {
    "alpine": {
        "label": "Alpine Linux 3.25.1",
        "version": "3.25.1",
        "url": "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/alpine-minirootfs-3.25.1-aarch64.tar.gz",
        "sha256": "ec3045bc27d4fdb0a6f4405f7f8a71058477832225c03f853f062e949d442964",
        "download_bytes": 4048131,
        "expanded_estimate": 64 * 1024 * 1024,
        "shell": "/bin/sh",
        "proof": [
            "cat /etc/alpine-release",
            "apk update",
            "apk add --no-cache python3 py3-pip git curl jq ca-certificates",
            "python3 --version",
            "pip3 --version || pip --version",
            "git --version",
            "curl --version | head -1",
            "echo '{\"answer\":42}' | jq .answer",
            "getent hosts dl-cdn.alpinelinux.org || nslookup dl-cdn.alpinelinux.org || ping -c1 -W2 1.1.1.1",
            "wget -qO- https://dl-cdn.alpinelinux.org/alpine/MIRRORS.txt | head -1 || curl -fsSI https://dl-cdn.alpinelinux.org/ | head -1",
        ],
    },
    "ubuntu": {
        "label": "Ubuntu Base 24.04.5 LTS",
        "version": "24.04.5",
        "url": "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
        "sha256": "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
        "download_bytes": 29936675,
        "expanded_estimate": 512 * 1024 * 1024,
        "shell": "/bin/bash",
        "proof": [
            "cat /etc/os-release | head -3",
            "apt-get update",
            "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ca-certificates python3 python3-pip git curl jq",
            "python3 --version",
            "pip3 --version",
            "git --version",
            "curl --version | head -1",
            "echo '{\"answer\":42}' | jq .answer",
            "getent hosts ports.ubuntu.com",
            "curl -fsSI https://ports.ubuntu.com/ | head -1",
        ],
    },
    "debian": {
        "label": "Debian 13 trixie arm64",
        "version": "13 trixie 20261220_02:05",
        "url": "https://images.linuxcontainers.org/images/debian/trixie/arm64/default/20261220_02%3A05/rootfs.tar.xz",
        "sha256": "51899c2f18699287e9631347931d60dbd20bda541e58975f3f833f944f0bd8dd",
        "download_bytes": 90402532,
        "expanded_estimate": 900 * 1024 * 1024,
        "shell": "/bin/bash",
        "proof": [
            "cat /etc/os-release | head -3",
            "apt-get update",
            "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ca-certificates python3 python3-pip git curl jq",
            "python3 --version",
            "pip3 --version",
            "git --version",
            "curl --version | head -1",
            "echo '{\"answer\":42}' | jq .answer",
            "getent hosts deb.debian.org",
            "curl -fsSI https://deb.debian.org/ | head -1",
        ],
    },
}


# 32 bit ARMv7 rootfs road. Same distros, same proof road,
# armhf archives. Pins read from the official checksum files
# on 2026-12-24: Alpine alpine-minirootfs-3.25.1-armhf.tar.gz
# .sha256 beside the archive, Ubuntu SHA256SUMS in the 24.04
# release directory, Debian SHA256SUMS in the linuxcontainers
# build directory. Sizes are the official Content-Length.
DISTROS_ARMV7 = {
    "alpine": dict(
        DISTROS["alpine"],
        label="Alpine Linux 3.25.1 armhf",
        url="https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/armhf/alpine-minirootfs-3.25.1-armhf.tar.gz",
        sha256="f121bcc576fe79dbf215102fbf329b199cc3e82d05e21de1e09618adff80ae30",
        download_bytes=3455281,
    ),
    "ubuntu": dict(
        DISTROS["ubuntu"],
        label="Ubuntu Base 24.04.5 LTS armhf",
        url="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-armhf.tar.gz",
        sha256="4fcee4d278f1c5232e085a021a85e4c6cef3853557a88d98ff380b5e5d5841bb",
        download_bytes=27120839,
    ),
    "debian": dict(
        DISTROS["debian"],
        label="Debian 13 trixie armhf",
        version="13 trixie 20261224_05:55",
        url="https://images.linuxcontainers.org/images/debian/trixie/armhf/default/20261224_05%3A55/rootfs.tar.xz",
        sha256="4ba250a60045231267737c0c7183522176ff3a497b196b6e0a8b89e65a366122",
        download_bytes=83672420,
    ),
}

DISTROS_BY_ARCH = {"arm64": DISTROS, "armhf": DISTROS_ARMV7}
MACHINE_TO_ARCH = {
    "aarch64": "arm64", "arm64": "arm64",
    "armv7l": "armhf", "armv8l": "armhf", "armhf": "armhf",
}


class DistroError(Exception):
    pass


def detect_arch(machine=None, environ=None):
    """This phone rootfs architecture, arm64 or armhf.

    AGT_DISTRO_ARCH wins when set, which is how tests pick a
    road on a build host. An unknown CPU is a plain refusal,
    never a silent arm64 rootfs that cannot run.
    """
    environ = os.environ if environ is None else environ
    override = (environ.get("AGT_DISTRO_ARCH") or "").strip().lower()
    if override:
        if override in DISTROS_BY_ARCH:
            return override
        raise DistroError(
            "AGT_DISTRO_ARCH names an unknown architecture: " + override
            + " (known: arm64, armhf)")
    name = (machine or platform.machine() or "").strip().lower()
    arch = MACHINE_TO_ARCH.get(name)
    if arch is None:
        raise DistroError(
            "no distro rootfs road for this CPU (" + (name or "unknown")
            + ") yet. Alpine, Ubuntu and Debian rootfs archives "
            "ship for arm64 and armhf phones.")
    return arch


def distro_info(name, arch=None):
    """Rootfs record for one distro on this phone CPU."""
    name = normalize_distro_name(name)
    table = DISTROS_BY_ARCH[arch or detect_arch()]
    if name not in table:
        raise DistroError(
            "unknown distro: " + name
            + " (choose alpine, ubuntu or debian)")
    return table[name]


def _shell_for(name):
    # Shell path is the same on both arch roads. Configure
    # also runs on build hosts in tests, where CPU detection
    # rightly refuses, so fall back to the arm64 record for
    # the shell name only, never for a rootfs download.
    try:
        return distro_info(name)["shell"]
    except DistroError:
        return DISTROS[normalize_distro_name(name)]["shell"]


DISTRO_ALIASES = {
    "aphin": "alpine",
    "aphine": "alpine",
    "alphine": "alpine",
    "alpin": "alpine",
    "ubantu": "ubuntu",
    "ubunto": "ubuntu",
    "debain": "debian",
    "debian13": "debian",
}


def normalize_distro_name(name):
    cleaned = str(name).strip().lower().replace(" ", "").replace("-", "").replace("_", "")
    return DISTRO_ALIASES.get(cleaned, cleaned)


def closest_distro_name(name):
    cleaned = normalize_distro_name(name)
    if cleaned in DISTROS:
        return cleaned
    candidates = list(DISTROS) + list(DISTRO_ALIASES)
    matches = difflib.get_close_matches(cleaned, candidates, n=1, cutoff=0.45)
    if not matches:
        return None
    return DISTRO_ALIASES.get(matches[0], matches[0])


def unknown_distro_message(name, command="login"):
    closest = closest_distro_name(name)
    lines = ["agt-distro: I do not know distro '%s'." % name]
    if closest:
        lines.append("Closest match: %s" % closest)
        lines.append("Try: agt-distro %s %s" % (command, closest))
    lines.append("Choose one: alpine, ubuntu, debian")
    return "\n".join(lines)


def normalize_argv(argv):
    argv = list(argv or [])
    commands = {"install", "login", "remove", "backup", "proof", "repair", "run", "restore", "exec", "doctor"}
    if len(argv) >= 2 and argv[0] in commands and not argv[1].startswith("-"):
        argv[1] = normalize_distro_name(argv[1])
    return argv


class PlainArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        raise ValueError(message)


def home_dir():
    # Anchor to the owner home beside the prefix, never to the
    # caller HOME. Agent job shells run with a per agent HOME while
    # app console and dashboard terminal run with the owner HOME,
    # and distro state must be the same from every road. Explicit
    # AGT_OWNER_HOME or AGT_DISTRO_HOME still override for tests.
    override = os.environ.get("AGT_OWNER_HOME")
    if override:
        return os.path.abspath(override)
    return os.path.join(os.path.dirname(PREFIX), "home")


def data_root():
    return os.path.abspath(
        os.environ.get("AGT_DISTRO_HOME")
        or os.path.join(home_dir(), ".local", "share", "agt-distro")
    )


def distro_dir(name):
    name = normalize_distro_name(name)
    if name not in DISTROS:
        raise DistroError("unknown distro: " + name + " (choose alpine, ubuntu or debian)")
    return os.path.join(data_root(), name)


def rootfs_dir(name):
    return os.path.join(distro_dir(name), "rootfs")


def meta_path(name):
    return os.path.join(distro_dir(name), "meta.json")


def human(size):
    value = float(size)
    for unit in ("B", "KB", "MB", "GB"):
        if value < 1024 or unit == "GB":
            return ("%.0f %s" if unit == "B" else "%.1f %s") % (value, unit)
        value /= 1024.0
    return str(size)


def tree_size(path):
    total = 0
    for base, dirs, files in os.walk(path):
        dirs[:] = [d for d in dirs if not os.path.islink(os.path.join(base, d))]
        for name in files:
            try:
                total += os.lstat(os.path.join(base, name)).st_size
            except OSError:
                pass
    return total


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_checksum(path, expected):
    actual = sha256_file(path)
    if actual != expected:
        raise DistroError(
            "rootfs checksum refusal: expected %s got %s" % (expected, actual)
        )
    return actual


def disk_guard(needed):
    root = data_root()
    os.makedirs(root, exist_ok=True)
    free = shutil.disk_usage(root).free
    reserve = 512 * 1024 * 1024
    if free < needed + reserve:
        raise DistroError(
            "not enough disk space: need %s plus %s reserve, free %s"
            % (human(needed), human(reserve), human(free))
        )
    return free


def download(url, dest):
    context = None
    cert = os.path.join(PREFIX, "etc/tls/cert.pem")
    if url.startswith("https://") and os.path.exists(cert):
        context = ssl.create_default_context(cafile=cert)
    tmp = dest + ".tmp"
    last_error = None
    for attempt in range(1, 5):
        offset = os.path.getsize(tmp) if os.path.exists(tmp) else 0
        headers = {"User-Agent": "AGT-distro/" + VERSION}
        if offset:
            headers["Range"] = "bytes=%d-" % offset
            print("Resuming rootfs download at %s, attempt %d" % (human(offset), attempt))
        request = urllib.request.Request(url, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=120, context=context) as response:
                status = getattr(response, "status", 200)
                mode = "ab" if offset and status == 206 else "wb"
                if offset and status != 206:
                    offset = 0
                    print("Server ignored resume range, restarting rootfs download")
                written = offset
                next_report = written + 10 * 1024 * 1024
                with open(tmp, mode) as handle:
                    while True:
                        chunk = response.read(1024 * 1024)
                        if not chunk:
                            break
                        handle.write(chunk)
                        written += len(chunk)
                        if written >= next_report:
                            print("Downloaded %s" % human(written))
                            next_report = written + 10 * 1024 * 1024
                    handle.flush()
                    os.fsync(handle.fileno())
            os.replace(tmp, dest)
            return
        except (urllib.error.URLError, OSError) as exc:
            last_error = exc
            kept = os.path.getsize(tmp) if os.path.exists(tmp) else 0
            print("Download attempt %d failed: %s. Kept %s for resume." % (
                attempt, exc, human(kept)))
            if attempt < 4:
                time.sleep(min(2 * attempt, 8))
    raise DistroError(
        "network download failed for %s after 4 attempts: %s. "
        "Partial file kept for resume at %s" % (url, last_error, tmp)
    )


def safe_member_path(root, name):
    clean = name.lstrip("/")
    if clean in ("", "."):
        return root
    parts = []
    for part in clean.split("/"):
        if part in ("", "."):
            continue
        if part == "..":
            raise DistroError("unsafe rootfs path: " + name)
        parts.append(part)
    target = os.path.join(root, *parts)
    if os.path.commonpath([root, target]) != root:
        raise DistroError("unsafe rootfs path: " + name)
    return target


@contextlib.contextmanager
def open_rootfs_archive(archive):
    """Open tar, tar.gz, tar.bz2 or tar.xz rootfs archives.

    Native AGT Python currently lacks _bz2 and _lzma modules, so
    Debian tar.xz cannot rely on tarfile compression support.
    Use BusyBox unxz or bunzip2, or xz or bzip2 binaries when
    present, and stream the plain tar into the same safe extractor.
    """
    with open(archive, "rb") as handle:
        magic = handle.read(6)
    kind = None
    if magic.startswith(b"\xfd7zXZ\x00"):
        kind = "xz"
    elif magic.startswith(b"BZh"):
        kind = "bz2"
    elif magic.startswith(b"\x1f\x8b"):
        kind = "gz"
    if kind in ("xz", "bz2"):
        applet = "unxz" if kind == "xz" else "bunzip2"
        tool = "xz" if kind == "xz" else "bzip2"
        candidates = []
        for busybox in (os.path.join(PREFIX, "bin/busybox"), shutil.which("busybox")):
            if busybox:
                candidates.append([busybox, applet, "-c", archive])
        for binary in (os.path.join(PREFIX, "bin", applet),
                       os.path.join(PREFIX, "bin", tool),
                       shutil.which(applet), shutil.which(tool)):
            if binary:
                flag = "-dc" if os.path.basename(binary) in ("xz", "bzip2") else "-c"
                candidates.append([binary, flag, archive])
        seen = set()
        for argv in candidates:
            key = tuple(argv)
            if key in seen or not os.path.isfile(argv[0]) or not os.access(argv[0], os.X_OK):
                continue
            seen.add(key)
            proc = subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            try:
                with tarfile.open(fileobj=proc.stdout, mode="r|") as tar:
                    yield tar
                stderr = proc.stderr.read().decode("utf-8", "replace") if proc.stderr else ""
                if proc.wait() != 0:
                    raise DistroError(
                        "rootfs %s decompression failed with %s: %s" % (kind, argv[0], stderr.strip()))
                return
            except tarfile.TarError:
                try:
                    proc.kill()
                except OSError:
                    pass
                proc.wait()
                continue
        raise DistroError(
            "rootfs is %s compressed and native Python has no %s module, "
            "install busybox or %s first with pkg install busybox" % (kind, kind, tool))
    with tarfile.open(archive, "r:*") as tar:
        yield tar


def extract_rootfs(archive, root):
    os.makedirs(root, exist_ok=True)
    skipped = []
    hardlinks = []
    with open_rootfs_archive(archive) as tar:
        for member in tar:
            target = safe_member_path(root, member.name)
            if member.isdir():
                os.makedirs(target, exist_ok=True)
                try:
                    os.chmod(target, (member.mode & 0o777) or 0o755)
                except OSError:
                    pass
            elif member.isreg():
                os.makedirs(os.path.dirname(target), exist_ok=True)
                source = tar.extractfile(member)
                if source is None:
                    skipped.append(member.name)
                    continue
                if os.path.islink(target) or os.path.exists(target):
                    os.remove(target)
                with open(target, "wb") as handle:
                    shutil.copyfileobj(source, handle, 1024 * 1024)
                try:
                    os.chmod(target, (member.mode & 0o777) or 0o644)
                except OSError:
                    pass
            elif member.issym():
                os.makedirs(os.path.dirname(target), exist_ok=True)
                if os.path.lexists(target):
                    os.remove(target)
                os.symlink(member.linkname, target)
            elif member.islnk():
                hardlinks.append((member.name, member.linkname))
            else:
                skipped.append(member.name)
    for name, linkname in hardlinks:
        target = safe_member_path(root, name)
        source = safe_member_path(root, linkname)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        if os.path.lexists(target):
            os.remove(target)
        try:
            os.link(source, target)
        except OSError:
            if os.path.isfile(source):
                shutil.copy2(source, target)
            else:
                skipped.append(name)
    return skipped


def write_text(path, text, mode=0o644):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    if os.path.islink(path):
        os.remove(path)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)
    try:
        os.chmod(path, mode)
    except OSError:
        pass


GUEST_ACCESSFIX = "usr/lib/agt/libagtaccessfix.so"


def ensure_guest_accessfix(root):
    """Copy the armv7 faccessat fix into the guest rootfs.

    Native musl programs get the fix through the loader preload
    in every prefix shim. Guest programs never see that road:
    Alpine musl and Ubuntu or Debian glibc probe faccessat2
    inside proot, Android seccomp answers SIGSYS, and the guest
    shell dies on its first external command. The same small
    library inside the rootfs, named by guest LD_PRELOAD,
    answers faccessat with the plain syscall Android allows.
    Only the armv7 pack carries the library in prefix lib, so
    arm64 guests stay untouched. Returns the guest path or
    None when no library stands in the prefix."""
    source = os.path.join(PREFIX, "lib", "libagtaccessfix.so")
    if not os.path.isfile(source):
        return None
    dest = os.path.join(root, GUEST_ACCESSFIX)
    try:
        if not os.path.isfile(dest) or sha256_file(dest) != sha256_file(source):
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            shutil.copyfile(source, dest)
            os.chmod(dest, 0o755)
    except OSError:
        return None
    return "/" + GUEST_ACCESSFIX


def configure(name, root):
    name = normalize_distro_name(name)
    ensure_guest_accessfix(root)
    write_text(os.path.join(root, "etc/resolv.conf"),
               "nameserver 1.1.1.1\nnameserver 8.8.8.8\noptions timeout:2 attempts:2\n")
    write_text(os.path.join(root, "etc/hosts"),
               "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
    write_text(os.path.join(root, "etc/hostname"), "agt-" + name + "\n")
    for path in ("tmp", "var/tmp", "root", "home/agt", "proc", "sys", "dev"):
        os.makedirs(os.path.join(root, path), exist_ok=True)
    for path in ("tmp", "var/tmp"):
        try:
            os.chmod(os.path.join(root, path), 0o1777)
        except OSError:
            pass
    profile = (
        "export HOME=/root USER=root LOGNAME=root SHELL=%s\n"
        "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n"
        "export TERM=${TERM:-xterm-256color} LANG=C.UTF-8 LC_ALL=C.UTF-8\n"
        "export AGT_DISTRO=%s\n"
        "alias ll='ls -alF' la='ls -A' grep='grep --color=auto'\n"
        "PS1='[agt:%s] \\w \\$ '\n"
    ) % (_shell_for(name), name, name)
    write_text(os.path.join(root, "etc/profile.d/agt-distro.sh"), profile)
    write_text(os.path.join(root, "root/.bashrc"), profile)
    write_text(os.path.join(root, "root/.profile"), profile)
    if name == "alpine":
        write_text(os.path.join(root, "etc/apk/repositories"),
                   "https://dl-cdn.alpinelinux.org/alpine/v3.25/main\n"
                   "https://dl-cdn.alpinelinux.org/alpine/v3.25/community\n")
    if name in ("ubuntu", "debian"):
        write_text(os.path.join(root, "usr/sbin/policy-rc.d"),
                   "#!/bin/sh\nexit 101\n", 0o755)
        apt_conf = (
            'APT::Sandbox::User "root";\n'
            'Acquire::Retries "3";\n'
            'Acquire::https::Timeout "30";\n'
            'Acquire::http::Timeout "30";\n'
            'DPkg::Options:: "--force-confdef";\n'
            'DPkg::Options:: "--force-confold";\n'
            'Binary::apt::APT::Keep-Downloaded-Packages "false";\n'
        )
        write_text(os.path.join(root, "etc/apt/apt.conf.d/99agt-distro"), apt_conf)
        for path in ("var/lib/apt/lists/partial", "var/cache/apt/archives/partial",
                     "etc/apt/preferences.d", "etc/apt/sources.list.d"):
            os.makedirs(os.path.join(root, path), exist_ok=True)
    # One source shape only. Ubuntu and Debian rootfs images ship
    # deb822 files under sources.list.d that duplicate the manager
    # sources.list below, and apt warns about every duplicated
    # target. Remove only the known image files, never user added
    # source files with other names.
    for dup in ("ubuntu.sources", "debian.sources"):
        dup_path = os.path.join(root, "etc/apt/sources.list.d", dup)
        try:
            if os.path.isfile(dup_path):
                os.remove(dup_path)
        except OSError:
            pass
    if name == "ubuntu":
        write_text(os.path.join(root, "etc/apt/sources.list"),
                   "deb http://ports.ubuntu.com/ubuntu-ports noble main restricted universe multiverse\n"
                   "deb http://ports.ubuntu.com/ubuntu-ports noble-updates main restricted universe multiverse\n"
                   "deb http://ports.ubuntu.com/ubuntu-ports noble-security main restricted universe multiverse\n")
    if name == "debian":
        write_text(os.path.join(root, "etc/apt/sources.list"),
                   "deb http://deb.debian.org/debian trixie main contrib non-free non-free-firmware\n"
                   "deb http://deb.debian.org/debian trixie-updates main contrib non-free non-free-firmware\n"
                   "deb http://deb.debian.org/debian-security trixie-security main contrib non-free non-free-firmware\n")


def save_meta(name, extra=None):
    name = normalize_distro_name(name)
    info = distro_info(name)
    meta = {
        "name": name,
        "arch": detect_arch(),
        "label": info["label"],
        "version": info["version"],
        "url": info["url"],
        "sha256": info["sha256"],
        "installedAt": int(time.time()),
        "rootfs": rootfs_dir(name),
    }
    if extra:
        meta.update(extra)
    write_text(meta_path(name), json.dumps(meta, indent=2, sort_keys=True) + "\n")
    return meta


def installed(name):
    name = normalize_distro_name(name)
    return os.path.isdir(rootfs_dir(name)) and os.path.exists(meta_path(name))


def install(name, force=False, archive_override=None, sha_override=None):
    name = normalize_distro_name(name)
    info = distro_info(name)
    if installed(name) and not force:
        print("%s already installed at %s (%s)" % (name, rootfs_dir(name), human(tree_size(rootfs_dir(name)))))
        return 0
    disk_guard(info["download_bytes"] + info["expanded_estimate"])
    base = distro_dir(name)
    cache = os.path.join(data_root(), "cache")
    os.makedirs(cache, exist_ok=True)
    archive = archive_override or os.path.join(cache, os.path.basename(info["url"].split("?")[0]))
    expected = sha_override or info["sha256"]
    if archive_override:
        verify_checksum(archive, expected)
    elif os.path.exists(archive):
        try:
            verify_checksum(archive, expected)
            print("Using verified cached rootfs " + archive)
        except DistroError:
            os.remove(archive)
            print("Cached rootfs checksum failed, downloading fresh")
            download(info["url"], archive)
            try:
                verify_checksum(archive, expected)
            except DistroError:
                for bad in (archive, archive + ".tmp"):
                    try:
                        os.remove(bad)
                    except OSError:
                        pass
                raise
    else:
        print("Downloading %s rootfs %s" % (info["label"], human(info["download_bytes"])))
        download(info["url"], archive)
        try:
            verify_checksum(archive, expected)
        except DistroError:
            for bad in (archive, archive + ".tmp"):
                try:
                    os.remove(bad)
                except OSError:
                    pass
            raise
    print("Checksum verified " + expected)
    staging = os.path.join(base, "rootfs.staging")
    if os.path.exists(staging):
        shutil.rmtree(staging)
    os.makedirs(staging)
    try:
        skipped = extract_rootfs(archive, staging)
        configure(name, staging)
        if not os.path.exists(os.path.join(staging, "bin/sh")) and not os.path.islink(os.path.join(staging, "bin/sh")):
            raise DistroError("rootfs extract missing /bin/sh")
        old = os.path.join(base, "rootfs.old")
        if os.path.exists(old):
            shutil.rmtree(old)
        if os.path.exists(rootfs_dir(name)):
            os.replace(rootfs_dir(name), old)
        os.replace(staging, rootfs_dir(name))
        if os.path.exists(old):
            shutil.rmtree(old)
    except BaseException:
        if os.path.exists(staging):
            shutil.rmtree(staging, ignore_errors=True)
        raise
    meta = save_meta(name, {"archiveBytes": os.path.getsize(archive),
                            "installedBytes": tree_size(rootfs_dir(name)),
                            "skippedSpecialFiles": len(skipped)})
    print("Installed %s at %s" % (info["label"], rootfs_dir(name)))
    print("Download %s, installed %s, skipped special files %d" % (
        human(meta["archiveBytes"]), human(meta["installedBytes"]), len(skipped)))
    print("Login: agt-distro login " + name)
    return 0


def _is_elf(path):
    try:
        with open(path, "rb") as handle:
            return handle.read(4) == b"\x7fELF"
    except OSError:
        return False


def find_proot():
    # The APK native library road wins over prefix bin. On
    # armv7 the lite catalog installs bin/proot as a shell
    # shim whose interpreter line names a host shell path
    # Android does not carry, so exec of the shim dies with
    # ENOENT before proot ever starts, while libproot.so in
    # the native library dir is the real binary. A prefix
    # proot only counts when it is a real ELF binary, which
    # is the arm64 catalog shape.
    native_lib = os.environ.get("AGT_NATIVE_LIB_DIR") or ""
    candidates = [
        os.environ.get("AGT_PROOT"),
        os.path.join(native_lib, "libproot.so") if native_lib else None,
        "/data/data/com.novainc.agt/lib/libproot.so",
        os.path.join(PREFIX, "bin/proot"),
        "/data/user/0/com.novainc.agt/files/addons/bin/proot",
        shutil.which("proot"),
    ]
    for path in candidates:
        if path and os.path.isfile(path) and os.access(path, os.X_OK) \
                and _is_elf(path):
            return path
    raise DistroError(
        "proot binary not found on this phone. It ships inside "
        "the AGT app. Update AGT, then run agt-distro doctor")


def proot_command(name, command=None):
    name = normalize_distro_name(name)
    if not installed(name):
        info = distro_info(name)
        print("%s is not installed yet. Installing %s now, "
              "download %s. This happens once." % (
                  name, info["label"], human(info["download_bytes"])),
              flush=True)
        install(name)
    root = rootfs_dir(name)
    size = tree_size(root)
    quota = int(os.environ.get("AGT_DISTRO_QUOTA_BYTES") or (8 * 1024 * 1024 * 1024))
    if size > quota:
        print("Warning: %s uses %s, quota warning at %s" % (name, human(size), human(quota)), file=sys.stderr)
    tmp = os.path.join(data_root(), "tmp")
    os.makedirs(tmp, exist_ok=True)
    argv = [
        find_proot(), "--link2symlink", "--kill-on-exit", "-0",
        "-r", root,
        "-b", "/dev", "-b", "/proc", "-b", "/sys",
        "-b", home_dir() + ":/home/agt",
        "-w", "/root",
    ]
    shell = distro_info(name)["shell"]
    if command:
        argv += [shell, "-lc", command]
    else:
        argv += [shell, "-l"]
    env = {
        "HOME": "/root", "USER": "root", "LOGNAME": "root", "SHELL": shell,
        "TERM": os.environ.get("TERM") or "xterm-256color",
        "PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8",
        "AGT_DISTRO": name, "AGT_HOME_BIND": "/home/agt",
        # Do not set PROOT_NO_SECCOMP. On this Android build,
        # disabling proot seccomp acceleration made guest shell
        # builtins work while external commands such as id and
        # ls exited 255. Seccomp enabled proof passed Alpine id.
        "PROOT_TMP_DIR": tmp,
        "TMPDIR": "/tmp",
    }
    env.update(loader_env())
    guest_fix = ensure_guest_accessfix(root)
    if guest_fix:
        # Guest only. The host env stays clean, so no musl
        # shaped library ever reaches a bionic child.
        env["LD_PRELOAD"] = guest_fix
    return argv, env


def loader_env(arch=None, prefix=None):
    """PROOT_LOADER road per host CPU.

    Arm64 host: proot-loader serves 64 bit guests and
    proot-loader32 serves 32 bit guests, both in prefix lib.
    Armv7 host: the only loader is the 32 bit one built with
    the armeabi-v7a proot. It stands in prefix lib as
    proot-loader32 from the bootstrap pack, or in the app
    native library dir as libprootloader32.so from the APK.
    Both loader variables point at that one file, because a
    32 bit proot has no 64 bit guest road to serve.
    """
    arch = arch or detect_arch()
    prefix = prefix or PREFIX
    env = {}
    if arch == "armhf":
        native_lib = os.environ.get("AGT_NATIVE_LIB_DIR") or ""
        candidates = [
            os.path.join(prefix, "lib", "proot-loader32"),
            os.path.join(prefix, "lib", "proot-loader"),
            os.path.join(native_lib, "libprootloader32.so")
            if native_lib else None,
            "/data/data/com.novainc.agt/lib/libprootloader32.so",
        ]
        for loader in candidates:
            if loader and os.path.isfile(loader) \
                    and os.access(loader, os.X_OK):
                env["PROOT_LOADER"] = loader
                env["PROOT_LOADER_32"] = loader
                break
        return env
    for key, filename in (("PROOT_LOADER", "proot-loader"),
                          ("PROOT_LOADER_32", "proot-loader32")):
        loader = os.path.join(prefix, "lib", filename)
        if os.path.isfile(loader) and os.access(loader, os.X_OK):
            env[key] = loader
    return env


def run_distro(name, command=None):
    name = normalize_distro_name(name)
    argv, env = proot_command(name, command)
    try:
        os.nice(5)
    except OSError:
        pass
    cpu_seconds = os.environ.get("AGT_DISTRO_CPU_SECONDS")
    if cpu_seconds:
        try:
            limit = int(cpu_seconds)
            resource.setrlimit(resource.RLIMIT_CPU, (limit, limit + 5))
        except (ValueError, OSError):
            pass
    print("Entering %s through proot. Exit returns to AGT bash." % distro_info(name)["label"], flush=True)
    started = int(time.time())
    try:
        if command:
            result = subprocess.run(argv, env=env, stdin=subprocess.DEVNULL)
        else:
            result = subprocess.run(argv, env=env)
        code = result.returncode
    except OSError as exc:
        code = 127
        print("agt-distro: proot could not start: %s" % exc, file=sys.stderr)
    log_path = write_last_log(name, argv, env, code, started)
    if code < 0:
        print("Exited %s killed by signal %d. Back in AGT bash. "
              "Details: %s" % (name, -code, log_path))
    elif code != 0:
        print("Exited %s with code %d. Back in AGT bash. "
              "Details: %s" % (name, code, log_path))
    else:
        print("Exited %s with code 0. Back in AGT bash." % name)
    return code if code >= 0 else 128 - code


def write_last_log(name, argv, env, code, started):
    """One plain log the owner can screenshot or cat. Paths,
    loader road, guest fix road and exit shape only. No
    secrets ever ride this file."""
    logs = os.path.join(data_root(), "logs")
    path = os.path.join(logs, name + "-last.log")
    try:
        os.makedirs(logs, exist_ok=True)
        lines = [
            "agt-distro " + VERSION + " " + name,
            "started " + str(started),
            "arch " + detect_arch(),
            "rootfs " + rootfs_dir(name),
            "proot " + argv[0],
            "loader " + env.get("PROOT_LOADER", "none"),
            "loader32 " + env.get("PROOT_LOADER_32", "none"),
            "guest accessfix " + env.get("LD_PRELOAD", "none"),
            "command " + " ".join(argv[1:]),
            "exit " + str(code),
        ]
        if code < 0:
            lines.append("signal " + str(-code))
            lines.append(
                "plain words: the guest was killed by a signal. "
                "Run agt-distro doctor, then agt-distro repair "
                + name + ", then login again.")
        elif code != 0:
            lines.append(
                "plain words: the guest exited with an error. "
                "Run agt-distro doctor, then agt-distro repair "
                + name + ", then login again.")
        write_text(path, "\n".join(lines) + "\n")
    except Exception:
        pass
    return path


def exec_command_text(argv, cwd=None, owner_home=None):
    """Shell text for one clean exec. Working directory inside the
    owner home maps to the home bind, anywhere else starts in the
    distro root home. Args stay quoted one by one, stdin, stdout,
    stderr and the exit code pass straight through, no banner."""
    command = "exec " + " ".join(shlex.quote(str(part)) for part in argv)
    cwd = os.path.abspath(cwd or os.getcwd())
    owner_home = os.path.abspath(owner_home or home_dir())
    if cwd == owner_home:
        return "cd /home/agt && " + command
    if cwd.startswith(owner_home + os.sep):
        rel = os.path.relpath(cwd, owner_home)
        return "cd " + shlex.quote("/home/agt/" + rel) + " && " + command
    return command


def exec_distro(name, argv):
    if not argv:
        raise DistroError("exec needs a command")
    proot_argv, env = proot_command(name, exec_command_text(argv))
    try:
        os.nice(5)
    except OSError:
        pass
    result = subprocess.run(proot_argv, env=env)
    return result.returncode


def list_distros():
    for name in ("alpine", "ubuntu", "debian"):
        info = distro_info(name)
        if installed(name):
            print("%s\t%s\tinstalled\t%s\t%s" % (
                name, info["version"], human(tree_size(rootfs_dir(name))), rootfs_dir(name)))
        else:
            print("%s\t%s\tnot installed\tdownload %s" % (
                name, info["version"], human(info["download_bytes"])))
    return 0


def remove(name, assume_yes=False):
    name = normalize_distro_name(name)
    if not installed(name):
        print(name + " is not installed")
        return 0
    size = tree_size(rootfs_dir(name))
    if not assume_yes:
        answer = input("Remove %s rootfs %s? [y/N] " % (name, human(size))).strip().lower()
        if answer not in ("y", "yes"):
            print("Aborted, nothing removed")
            return 0
    shutil.rmtree(distro_dir(name))
    print("Removed %s, freed about %s" % (name, human(size)))
    return 0


def backup(name, output=None):
    name = normalize_distro_name(name)
    if not installed(name):
        raise DistroError(name + " is not installed")
    output = output or os.path.join(data_root(), "backups", "%s-%d.tar.gz" % (name, int(time.time())))
    os.makedirs(os.path.dirname(os.path.abspath(output)), exist_ok=True)
    disk_guard(tree_size(rootfs_dir(name)) // 2)
    with tarfile.open(output, "w:gz") as tar:
        tar.add(rootfs_dir(name), arcname="rootfs", recursive=True)
        if os.path.exists(meta_path(name)):
            tar.add(meta_path(name), arcname="meta.json")
    digest = sha256_file(output)
    write_text(output + ".sha256", digest + "  " + os.path.basename(output) + "\n")
    print("Backup %s %s sha256 %s" % (output, human(os.path.getsize(output)), digest))
    return 0


def restore(name, archive):
    name = normalize_distro_name(name)
    if not os.path.isfile(archive):
        raise DistroError("backup archive not found: " + archive)
    sidecar = archive + ".sha256"
    if os.path.exists(sidecar):
        expected = open(sidecar, encoding="utf-8").read().split()[0]
        verify_checksum(archive, expected)
        print("Backup checksum verified")
    disk_guard(distro_info(name)["expanded_estimate"])
    staging_base = os.path.join(data_root(), name + ".restore-staging")
    if os.path.exists(staging_base):
        shutil.rmtree(staging_base)
    os.makedirs(staging_base)
    try:
        extract_rootfs(archive, staging_base)
        restored = os.path.join(staging_base, "rootfs")
        if not os.path.isdir(restored):
            raise DistroError("backup archive missing rootfs directory")
        configure(name, restored)
        old = os.path.join(data_root(), name + ".old")
        if os.path.exists(old):
            shutil.rmtree(old)
        if os.path.exists(distro_dir(name)):
            os.replace(distro_dir(name), old)
        os.makedirs(distro_dir(name), exist_ok=True)
        os.replace(restored, rootfs_dir(name))
        save_meta(name, {"restoredFrom": os.path.abspath(archive),
                         "installedBytes": tree_size(rootfs_dir(name))})
        if os.path.exists(old):
            shutil.rmtree(old)
        shutil.rmtree(staging_base, ignore_errors=True)
    except BaseException:
        shutil.rmtree(staging_base, ignore_errors=True)
        raise
    print("Restored %s at %s (%s)" % (name, rootfs_dir(name), human(tree_size(rootfs_dir(name)))))
    return 0


def doctor(selected=None):
    print("agt-distro " + VERSION)
    print("data root " + data_root())
    try:
        print("arch " + detect_arch())
    except DistroError as exc:
        print("arch unknown: " + str(exc))
    try:
        proot = find_proot()
        print("proot " + proot + " elf " + str(_is_elf(proot)).lower())
    except DistroError as exc:
        print("proot missing: " + str(exc))
    try:
        loaders = loader_env()
        print("loader " + loaders.get("PROOT_LOADER", "none"))
        print("loader32 " + loaders.get("PROOT_LOADER_32", "none"))
    except DistroError:
        print("loader none")
    print("guest accessfix source " + (
        "present" if os.path.isfile(
            os.path.join(PREFIX, "lib", "libagtaccessfix.so"))
        else "absent"))
    disk_path = data_root()
    while not os.path.exists(disk_path) and os.path.dirname(disk_path) != disk_path:
        disk_path = os.path.dirname(disk_path)
    print("free disk " + human(shutil.disk_usage(disk_path).free))
    for name in ((selected,) if selected else ("alpine", "ubuntu", "debian")):
        if installed(name):
            root = rootfs_dir(name)
            shell = distro_info(name)["shell"].lstrip("/")
            print("%s shell %s guestfix %s log %s" % (
                name,
                "present" if os.path.lexists(os.path.join(root, shell))
                else "missing",
                "present" if os.path.isfile(
                    os.path.join(root, GUEST_ACCESSFIX)) else "absent",
                os.path.join(data_root(), "logs", name + "-last.log")))
    if selected:
        info = distro_info(selected)
        state = "installed" if installed(selected) else "not installed"
        print("%s\t%s\t%s" % (selected, info["version"], state))
        return 0
    return list_distros()


def main(argv=None):
    argv = normalize_argv(sys.argv[1:] if argv is None else argv)
    parser = PlainArgumentParser(prog="agt-distro")
    parser.add_argument("--version", action="store_true")
    sub = parser.add_subparsers(dest="command", parser_class=PlainArgumentParser)
    for command in ("install", "login", "remove", "backup", "proof", "repair"):
        item = sub.add_parser(command)
        item.add_argument("name")
        item.add_argument("--yes", action="store_true")
        item.add_argument("--force", action="store_true")
        item.add_argument("--output")
    run = sub.add_parser("run")
    run.add_argument("name")
    run.add_argument("args", nargs=argparse.REMAINDER)
    exec_parser = sub.add_parser("exec")
    exec_parser.add_argument("name")
    exec_parser.add_argument("args", nargs=argparse.REMAINDER)
    restore_parser = sub.add_parser("restore")
    restore_parser.add_argument("name")
    restore_parser.add_argument("archive")
    sub.add_parser("list")
    doctor_parser = sub.add_parser("doctor")
    doctor_parser.add_argument("name", nargs="?")
    try:
        args = parser.parse_args(argv)
    except ValueError as exc:
        print("agt-distro: %s" % exc, file=sys.stderr)
        print("Try: agt-distro login alpine", file=sys.stderr)
        print("Choose one: alpine, ubuntu, debian", file=sys.stderr)
        return 2
    if getattr(args, "name", None) and args.name not in DISTROS:
        print(unknown_distro_message(args.name, args.command or "login"), file=sys.stderr)
        return 2
    try:
        if args.version:
            print("agt-distro " + VERSION)
            return 0
        if args.command == "install":
            return install(args.name, force=args.force)
        if args.command == "login":
            return run_distro(args.name)
        if args.command == "run":
            command = " ".join(args.args).strip()
            if command.startswith("-- "):
                command = command[3:]
            if not command:
                raise DistroError("run needs a command")
            return run_distro(args.name, command)
        if args.command == "exec":
            command_args = list(args.args)
            if command_args and command_args[0] == "--":
                command_args = command_args[1:]
            return exec_distro(args.name, command_args)
        if args.command == "repair":
            if not installed(args.name):
                raise DistroError(args.name + " is not installed, run agt-distro install " + args.name)
            configure(args.name, rootfs_dir(args.name))
            print("%s repaired: DNS, profile, apt config and one source shape" % args.name)
            return 0
        if args.command == "proof":
            script = "set -e; " + "; ".join(distro_info(args.name)["proof"])
            return run_distro(args.name, script)
        if args.command == "remove":
            return remove(args.name, assume_yes=args.yes)
        if args.command == "backup":
            return backup(args.name, output=args.output)
        if args.command == "restore":
            return restore(args.name, args.archive)
        if args.command == "doctor":
            return doctor(args.name)
        return list_distros()
    except DistroError as exc:
        print("agt-distro: " + str(exc), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("Interrupted, back in AGT bash", file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
