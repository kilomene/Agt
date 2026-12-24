#!/usr/bin/env python3
"""AGT package repo builder.

Builds deterministic .deb files, a Packages index and a signed
Release for one channel. Signing is Ed25519 with the seed held
outside the repo in a mode 600 file. The public key is written
next to the repo as trusted.pub and also shipped inside the
agt-pkg package so a fresh prefix can verify the first update.

Usage:
  build_repo.py keygen --seed PATH
  build_repo.py build --defs DIR --repo DIR --seed PATH [--channel stable]
"""
import argparse
import base64
import gzip
import hashlib
import io
import json
import os
import sys
import tarfile
import zipfile

# ---- Ed25519 signing, RFC 8032 reference mathematics ----
_Q = 2 ** 255 - 19
_L = 2 ** 252 + 27742317777372353535851937790883648493
_D = (-121665 * pow(121666, _Q - 2, _Q)) % _Q
_I = pow(2, (_Q - 1) // 4, _Q)


def _xrecover(y):
    xx = (y * y - 1) * pow(_D * y * y + 1, _Q - 2, _Q)
    x = pow(xx, (_Q + 3) // 8, _Q)
    if (x * x - xx) % _Q != 0:
        x = (x * _I) % _Q
    if x % 2 != 0:
        x = _Q - x
    return x


_BY = (4 * pow(5, _Q - 2, _Q)) % _Q
_BX = _xrecover(_BY)
_B = (_BX % _Q, _BY % _Q)


def _edwards(p, q):
    x1, y1 = p
    x2, y2 = q
    denom = pow(1 + _D * x1 * x2 * y1 * y2, _Q - 2, _Q)
    x3 = (x1 * y2 + x2 * y1) * denom % _Q
    denom2 = pow(1 - _D * x1 * x2 * y1 * y2, _Q - 2, _Q)
    y3 = (y1 * y2 + x1 * x2) * denom2 % _Q
    return x3, y3


def _scalarmult(p, e):
    if e == 0:
        return 0, 1
    q = _scalarmult(p, e // 2)
    q = _edwards(q, q)
    if e & 1:
        q = _edwards(q, p)
    return q


def _encode_point(p):
    x, y = p
    bits = [(y >> i) & 1 for i in range(255)] + [x & 1]
    return bytes(
        sum(bits[i * 8 + j] << j for j in range(8)) for i in range(32)
    )


def _hint(data):
    digest = hashlib.sha512(data).digest()
    return sum(2 ** i * ((digest[i // 8] >> (i % 8)) & 1) for i in range(512))


def _secret_expand(seed):
    digest = hashlib.sha512(seed).digest()
    a = 2 ** 254 + sum(
        2 ** i * ((digest[i // 8] >> (i % 8)) & 1) for i in range(3, 254)
    )
    return a, digest[32:]


def public_key(seed):
    a, _prefix = _secret_expand(seed)
    return _encode_point(_scalarmult(_B, a))


def sign(seed, message):
    a, prefix = _secret_expand(seed)
    pub = _encode_point(_scalarmult(_B, a))
    r = _hint(prefix + message)
    point_r = _scalarmult(_B, r)
    encoded_r = _encode_point(point_r)
    s = (r + _hint(encoded_r + pub + message) * a) % _L
    return encoded_r + s.to_bytes(32, "little")


# ---- deterministic .deb construction ----

def _tar_gz(entries):
    """entries: list of (name, kind, data_or_link, mode).
    kind is file, dir or link. Deterministic bytes out."""
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode="w", format=tarfile.GNU_FORMAT) as tar:
        for name, kind, data, mode in sorted(entries):
            info = tarfile.TarInfo(name)
            info.mtime = 0
            info.uid = 0
            info.gid = 0
            info.uname = "root"
            info.gname = "root"
            info.mode = mode
            if kind == "dir":
                info.type = tarfile.DIRTYPE
                tar.addfile(info)
            elif kind == "link":
                info.type = tarfile.SYMTYPE
                info.linkname = data
                tar.addfile(info)
            else:
                info.type = tarfile.REGTYPE
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
    out = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=out, mtime=0) as gz:
        gz.write(raw.getvalue())
    return out.getvalue()


def _ar(members):
    out = io.BytesIO()
    out.write(b"!<arch>\n")
    for name, data in members:
        header = (
            "%-16s%-12d%-6d%-6d%-8o%-10d`\n"
            % (name + "/", 0, 0, 0, 0o100644, len(data))
        ).encode("ascii")
        out.write(header)
        out.write(data)
        if len(data) % 2:
            out.write(b"\n")
    return out.getvalue()


def build_deb(control, files, scripts=None):
    """control: dict of fields. files: list of tar entries with
    prefix relative names like bin/jq. Returns .deb bytes."""
    control_lines = []
    order = [
        "Package", "Version", "Architecture", "Maintainer", "Depends",
        "Conflicts", "Provides", "Replaces", "Installed-Size",
        "X-Agt-Proof", "X-Agt-Proof-Expect", "X-Agt-Maintainer-Scripts", "Description",
    ]
    for key in order:
        if control.get(key):
            value = str(control[key])
            lines = value.splitlines() or [""]
            control_lines.append("%s: %s" % (key, lines[0]))
            for extra in lines[1:]:
                control_lines.append(" " + (extra if extra else "."))
    for key in sorted(control):
        if key not in order and control.get(key):
            control_lines.append("%s: %s" % (key, control[key]))
    control_text = ("\n".join(control_lines) + "\n").encode("utf-8")
    control_entries = [("./control", "file", control_text, 0o644)]
    for name, data in sorted((scripts or {}).items()):
        control_entries.append(("./" + name, "file", data, 0o755))
    data_entries = []
    dirs = set()
    for name, kind, data, mode in files:
        parts = name.split("/")[:-1]
        for i in range(1, len(parts) + 1):
            dirs.add("/".join(parts[:i]))
        data_entries.append(("./" + name, kind, data, mode))
    for directory in sorted(dirs):
        data_entries.append(("./" + directory + "/", "dir", None, 0o755))
    return _ar([
        ("debian-binary", b"2.0\n"),
        ("control.tar.gz", _tar_gz(control_entries)),
        ("data.tar.gz", _tar_gz(data_entries)),
    ])


def collect_files(definition, defs_dir, repo_root):
    files = []
    payload_root = definition.get("payloadRoot")
    if payload_root:
        root = payload_root
        if not os.path.isabs(root):
            root = os.path.join(defs_dir, root)
        for base, dirnames, filenames in os.walk(root):
            dirnames.sort()
            for name in sorted(filenames):
                path = os.path.join(base, name)
                relative = os.path.relpath(path, root)
                if any(relative == ex or relative.startswith(ex.rstrip("/") + "/")
                       for ex in (definition.get("excludePrefixes") or [])):
                    continue
                if os.path.islink(path):
                    files.append((relative, "link", os.readlink(path), 0o777))
                else:
                    mode = os.stat(path).st_mode & 0o777
                    files.append((relative, "file", open(path, "rb").read(), mode))
    for dest, source in sorted((definition.get("filesFrom") or {}).items()):
        path = source
        if not os.path.isabs(path):
            path = os.path.join(repo_root, source)
        if os.path.islink(path):
            files.append((dest, "link", os.readlink(path), 0o777))
        else:
            mode = os.stat(path).st_mode & 0o777
            if dest.startswith("bin/"):
                mode = 0o755
            files.append((dest, "file", open(path, "rb").read(), mode))
    for dest, text in sorted((definition.get("filesText") or {}).items()):
        files.append((dest, "file", text.encode("utf-8"), 0o644))

    bootstrap_paths = definition.get("bootstrapPaths") or []
    if bootstrap_paths:
        part1 = os.path.join(repo_root, "native-bootstrap", "bootstrap-aarch64.zip.part1")
        part2 = os.path.join(repo_root, "native-bootstrap", "bootstrap-aarch64.zip.part2")
        blob = open(part1, "rb").read() + open(part2, "rb").read()
        archive = zipfile.ZipFile(io.BytesIO(blob))
        wanted = set()
        explicit = {dest for dest, _kind, _data, _mode in files}
        for info in archive.infolist():
            for prefix in bootstrap_paths:
                if info.filename == prefix or info.filename.startswith(prefix.rstrip("/") + "/"):
                    if not info.is_dir() and info.filename not in explicit:
                        mode = (info.external_attr >> 16) & 0o777 or 0o644
                        files.append((info.filename, "file", archive.read(info.filename), mode))
                        wanted.add(info.filename)
        try:
            links_text = archive.read("SYMLINKS.txt").decode("utf-8", "replace")
        except KeyError:
            links_text = ""
        for line in links_text.splitlines():
            if "\u2190" not in line:
                continue
            target, link_path = line.split("\u2190", 1)
            for prefix in bootstrap_paths:
                if (link_path == prefix or link_path.startswith(prefix.rstrip("/") + "/")) \
                        and link_path not in explicit:
                    files.append((link_path, "link", target, 0o777))
                    explicit.add(link_path)
    for dest, target in sorted((definition.get("links") or {}).items()):
        files.append((dest, "link", target, 0o777))
    return files


def build_repo(defs_dir, repo_dir, seed, channel="stable", strict_dependencies=True):
    repo_root = os.path.abspath(os.path.join(defs_dir, "..", ".."))
    pool = os.path.join(repo_dir, "pool", "main")
    index_dir = os.path.join(
        repo_dir, "dists", channel, "main", "binary-arm64"
    )
    os.makedirs(pool, exist_ok=True)
    os.makedirs(index_dir, exist_ok=True)
    stanzas = []
    built = []
    for name in sorted(os.listdir(defs_dir)):
        if not name.endswith(".json"):
            continue
        definition = json.load(open(os.path.join(defs_dir, name), encoding="utf-8"))
        files = collect_files(definition, defs_dir, repo_root)
        if not files:
            raise SystemExit("definition %s has no payload files" % name)
        seen = set()
        for dest, kind, data, _mode in files:
            if dest in seen:
                raise SystemExit("definition %s duplicates payload path %s" % (name, dest))
            seen.add(dest)
            if kind == "file" and b"com.termux" in data:
                raise SystemExit("definition %s payload %s carries wrong Termux prefix" % (name, dest))
            if kind == "link" and "com.termux" in str(data):
                raise SystemExit("definition %s link %s carries wrong Termux prefix" % (name, dest))
        installed_kb = max(
            1,
            sum(len(data) for _n, kind, data, _m in files if kind == "file")
            // 1024,
        )
        control = {
            "Package": definition["name"],
            "Version": definition["version"],
            "Architecture": definition.get("arch", "arm64"),
            "Maintainer": "Nova Inc",
            "Depends": definition.get("depends", ""),
            "Conflicts": definition.get("conflicts", ""),
            "Provides": definition.get("provides", ""),
            "Installed-Size": str(installed_kb),
            "X-Agt-Proof": definition.get("proof", ""),
            "X-Agt-Proof-Expect": definition.get("proofExpect", ""),
            "X-Agt-Maintainer-Scripts": ", ".join(sorted((definition.get("scripts") or {}).keys())),
            "Description": definition.get("description", definition["name"]),
        }
        scripts = {
            key: value.encode("utf-8")
            for key, value in (definition.get("scripts") or {}).items()
        }
        deb = build_deb(control, files, scripts)
        filename = "%s_%s_%s.deb" % (
            definition["name"], definition["version"], control["Architecture"]
        )
        with open(os.path.join(pool, filename), "wb") as handle:
            handle.write(deb)
        stanza = dict(control)
        stanza["Filename"] = "pool/main/" + filename
        stanza["Size"] = str(len(deb))
        stanza["SHA256"] = hashlib.sha256(deb).hexdigest()
        stanzas.append(stanza)
        built.append((definition["name"], definition["version"], len(deb)))
    known = {stanza["Package"] for stanza in stanzas}
    provides = set()
    for stanza in stanzas:
        for item in (stanza.get("Provides") or "").split(","):
            item = item.strip().split(" ")[0]
            if item:
                provides.add(item)
    for stanza in stanzas:
        for group in (stanza.get("Depends") or "").split(","):
            options = [part.strip().split(" ")[0] for part in group.split("|") if part.strip()]
            if strict_dependencies and options and not any(option in known or option in provides for option in options):
                raise SystemExit(
                    "package %s depends on missing %s" % (stanza["Package"], " | ".join(options))
                )
    packages_text = ""
    for stanza in sorted(stanzas, key=lambda s: s["Package"]):
        order = [
            "Package", "Version", "Architecture", "Maintainer", "Depends",
            "Conflicts", "Provides", "Installed-Size", "Filename",
            "Size", "SHA256", "X-Agt-Proof", "X-Agt-Proof-Expect", "X-Agt-Maintainer-Scripts",
            "Description",
        ]
        for key in order:
            if stanza.get(key):
                packages_text += "%s: %s\n" % (key, stanza[key])
        packages_text += "\n"
    packages_bytes = packages_text.encode("utf-8")
    with open(os.path.join(index_dir, "Packages"), "wb") as handle:
        handle.write(packages_bytes)
    # The armhf lite index lives beside this one and is
    # built by build_armhf_index.py. When it stands in the
    # repo, the signed Release must keep naming it, or an
    # arm64 rebuild would silently cut every armv7 phone
    # off from its catalog.
    armhf_index = os.path.join(
        repo_dir, "dists", channel, "main",
        "binary-armhf", "Packages")
    architectures = "arm64"
    sha_lines = " %s %d main/binary-arm64/Packages\n" % (
        hashlib.sha256(packages_bytes).hexdigest(),
        len(packages_bytes))
    if os.path.isfile(armhf_index):
        with open(armhf_index, "rb") as handle:
            armhf_bytes = handle.read()
        architectures = "arm64 armhf"
        sha_lines += " %s %d main/binary-armhf/Packages\n" % (
            hashlib.sha256(armhf_bytes).hexdigest(),
            len(armhf_bytes))
    release = (
        "Origin: Nova Inc\n"
        "Label: AGT Packages\n"
        "Suite: %s\n"
        "Codename: %s\n"
        "Architectures: %s\n"
        "Components: main\n"
        "Description: Signed AGT package index for the native prefix\n"
        "SHA256:\n"
        "%s"
        % (channel, channel, architectures, sha_lines)
    ).encode("utf-8")
    release_path = os.path.join(repo_dir, "dists", channel, "Release")
    with open(release_path, "wb") as handle:
        handle.write(release)
    signature = base64.b64encode(sign(seed, release)).decode("ascii")
    with open(release_path + ".sig", "w", encoding="utf-8") as handle:
        handle.write(signature + "\n")
    pub = base64.b64encode(public_key(seed)).decode("ascii")
    with open(os.path.join(repo_dir, "trusted.pub"), "w", encoding="utf-8") as handle:
        handle.write(pub + "\n")
    return built, pub


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    keygen = sub.add_parser("keygen")
    keygen.add_argument("--seed", required=True)
    build = sub.add_parser("build")
    build.add_argument("--defs", required=True)
    build.add_argument("--repo", required=True)
    build.add_argument("--seed", required=True)
    build.add_argument("--channel", default="stable")
    args = parser.parse_args()
    if args.command == "keygen":
        if os.path.exists(args.seed):
            print("seed already exists, refusing to overwrite")
            return 1
        os.makedirs(os.path.dirname(os.path.abspath(args.seed)), exist_ok=True)
        seed = os.urandom(32)
        fd = os.open(args.seed, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(seed)
        print("seed written mode 600 outside repo")
        print("public key " + base64.b64encode(public_key(seed)).decode("ascii"))
        return 0
    seed = open(args.seed, "rb").read()
    if len(seed) != 32:
        print("seed must be 32 bytes")
        return 1
    built, pub = build_repo(args.defs, args.repo, seed, args.channel)
    for name, version, size in built:
        print("built %s %s %d bytes" % (name, version, size))
    print("public key " + pub)
    return 0


if __name__ == "__main__":
    sys.exit(main())
