#!/usr/bin/env python3
"""Arch mapping tests for AGT pkg.

Run: python3 packages/tests/test_pkg_arch.py
Loads packages/pkg as a module without running its main.
"""
import base64
import hashlib
import importlib.machinery
import importlib.util
import os
import sys
import tempfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
loader = importlib.machinery.SourceFileLoader(
    "agt_pkg", os.path.join(ROOT, "packages", "pkg")
)
spec = importlib.util.spec_from_loader("agt_pkg", loader)
pkg = importlib.util.module_from_spec(spec)
loader.exec_module(pkg)

PASS = []
FAIL = []


def check(name, condition, detail=""):
    if condition:
        PASS.append(name)
        print("PASS " + name)
    else:
        FAIL.append(name)
        print("FAIL " + name + " " + str(detail)[:300])


def raises(fn, needle):
    try:
        fn()
    except pkg.PkgError as exc:
        return needle in str(exc)
    return False


def main():
    check("aarch64 maps to arm64",
          pkg.detect_arch("aarch64", {}) == "arm64")
    check("armv7l maps to armhf",
          pkg.detect_arch("armv7l", {}) == "armhf")
    check("armv8l maps to armhf",
          pkg.detect_arch("armv8l", {}) == "armhf")
    check("x86_64 maps to amd64",
          pkg.detect_arch("x86_64", {}) == "amd64")
    check("env override wins over machine",
          pkg.detect_arch("x86_64", {"AGT_PKG_ARCH": "arm64"}) == "arm64")
    check("unknown override refused plainly",
          raises(lambda: pkg.detect_arch("x86_64", {"AGT_PKG_ARCH": "sparc"}),
                 "unknown architecture"))
    check("unknown cpu refused, no arm64 guess",
          raises(lambda: pkg.detect_arch("riscv64", {}),
                 "no architecture for this CPU"))

    tmp = tempfile.mkdtemp(prefix="agt-pkg-arch-")
    armhf = pkg.PackageManager(prefix=os.path.join(tmp, "usr"), arch="armhf")
    stanza = {
        "Package": "hello", "Version": "1.0", "Architecture": "armhf",
        "Filename": "pool/main/hello_1.0_armhf.deb",
        "SHA256": "0" * 64,
    }
    try:
        armhf.validate_index_stanza(stanza)
        check("armhf stanza validates on armhf", True)
    except pkg.PkgError as exc:
        check("armhf stanza validates on armhf", False, exc)
    wrong = dict(stanza, Architecture="arm64")
    check("arm64 stanza refused on armhf",
          raises(lambda: armhf.validate_index_stanza(wrong),
                 "wrong architecture for armhf"))
    allarch = dict(stanza, Architecture="all")
    try:
        armhf.validate_index_stanza(allarch)
        check("all stanza validates on armhf", True)
    except pkg.PkgError as exc:
        check("all stanza validates on armhf", False, exc)

    # Catalog not published yet: a repo with no binary-armhf
    # index answers in plain words, not a bare fetch error.
    repo = os.path.join(tmp, "repo")
    os.makedirs(os.path.join(repo, "dists", "stable"))
    pm = pkg.PackageManager(
        prefix=os.path.join(tmp, "usr2"),
        repo="file://" + repo, arch="amd64",
    )
    check("amd64 catalog missing is plain",
          raises(pm.update, "package catalog for amd64 is not published yet"))

    # Federated index roads follow the phone CPU. Arm64 URLs
    # stay byte exact, armhf asks Alpine armhf, Ubuntu ports
    # binary-armhf and Debian binary-armhf.
    check("alpine arm64 index urls unchanged",
          pkg.federated_index_urls("arm64", "alpine") == [
              ("main", "https://dl-cdn.alpinelinux.org/alpine/v3.22/main/aarch64/APKINDEX.tar.gz"),
              ("community", "https://dl-cdn.alpinelinux.org/alpine/v3.22/community/aarch64/APKINDEX.tar.gz"),
          ])
    check("alpine armhf index urls",
          pkg.federated_index_urls("armhf", "alpine") == [
              ("main", "https://dl-cdn.alpinelinux.org/alpine/v3.22/main/armhf/APKINDEX.tar.gz"),
              ("community", "https://dl-cdn.alpinelinux.org/alpine/v3.22/community/armhf/APKINDEX.tar.gz"),
          ])
    check("ubuntu armhf index urls on ports",
          pkg.federated_index_urls("armhf", "ubuntu") == [
              ("main", "https://ports.ubuntu.com/ubuntu-ports/dists/noble/main/binary-armhf/Packages.gz"),
              ("universe", "https://ports.ubuntu.com/ubuntu-ports/dists/noble/universe/binary-armhf/Packages.gz"),
          ])
    check("debian armhf index url",
          pkg.federated_index_urls("armhf", "debian") == [
              ("main", "https://deb.debian.org/debian/dists/trixie/main/binary-armhf/Packages.gz"),
          ])
    check("ubuntu arm64 index urls unchanged",
          pkg.federated_index_urls("arm64", "ubuntu")[0][1]
          == "https://ports.ubuntu.com/ubuntu-ports/dists/noble/main/binary-arm64/Packages.gz")
    check("federated cache name carries arch",
          "alpine-armhf.index" in pkg._index_cache_paths(armhf, "alpine")[0])

    # Maintainer scripts never run through the lite shim they
    # install. A bin/bash shim is skipped, bin/sh wins.
    shell_prefix = os.path.join(tmp, "shellprefix")
    os.makedirs(os.path.join(shell_prefix, "bin"))
    with open(os.path.join(shell_prefix, "bin", "bash"), "w") as handle:
        handle.write("#!/bin/sh\n# agt armhf lite shim: bash\n")
    os.chmod(os.path.join(shell_prefix, "bin", "bash"), 0o755)
    shell_pm = pkg.PackageManager(prefix=shell_prefix, arch="armhf")
    check("lite bash shim skipped as maintainer shell",
          shell_pm._maintainer_shell() is None)
    with open(os.path.join(shell_prefix, "bin", "sh"), "w") as handle:
        handle.write("#!/bin/sh\n")
    os.chmod(os.path.join(shell_prefix, "bin", "sh"), 0o755)
    check("prefix sh runs maintainer scripts",
          shell_pm._maintainer_shell()
          == os.path.join(shell_prefix, "bin", "sh"))

    # Signed armhf lite index in the repo: Release names both
    # arch indexes, signature verifies against trusted.pub,
    # every stanza validates on armhf, every pool file exists
    # with the stanza sha256, roads are marked honestly.
    repo_dir = os.path.join(ROOT, "packages", "repo")
    release = open(os.path.join(
        repo_dir, "dists", "stable", "Release"), "rb").read()
    signature = base64.b64decode(open(os.path.join(
        repo_dir, "dists", "stable", "Release.sig")).read().strip())
    trusted = base64.b64decode(open(os.path.join(
        repo_dir, "trusted.pub")).read().strip())
    check("signed Release verifies",
          pkg.ed25519_verify(trusted, release, signature))
    release_text = release.decode()
    check("Release names arm64 and armhf",
          "Architectures: arm64 armhf" in release_text
          and "main/binary-arm64/Packages" in release_text
          and "main/binary-armhf/Packages" in release_text)
    armhf_packages = open(os.path.join(
        repo_dir, "dists", "stable", "main",
        "binary-armhf", "Packages"), "rb").read()
    check("Release armhf Packages hash matches file",
          hashlib.sha256(armhf_packages).hexdigest() in release_text
          and (" %d main/binary-armhf/Packages" % len(armhf_packages))
          in release_text)
    arm64_packages = open(os.path.join(
        repo_dir, "dists", "stable", "main",
        "binary-arm64", "Packages"), "rb").read()
    check("Release arm64 Packages hash matches file",
          hashlib.sha256(arm64_packages).hexdigest() in release_text)
    stanzas = pkg.parse_stanzas(armhf_packages.decode())
    names = sorted(stanza["Package"] for stanza in stanzas)
    check("armhf lite catalog complete",
          names == sorted([
              "bash", "coreutils", "python", "pip", "curl",
              "git", "jq", "nano", "nodejs", "dpkg", "apt",
              "proot", "agt-distro", "pkg", "agt-pkg",
              "agt-shell", "busybox", "ca-certificates",
          ]), names)
    lite_pm = pkg.PackageManager(
        prefix=os.path.join(tmp, "liteprefix"), arch="armhf")
    stanza_faults = []
    for stanza in stanzas:
        try:
            lite_pm.validate_index_stanza(stanza)
        except pkg.PkgError as exc:
            stanza_faults.append(str(exc))
        pool_path = os.path.join(repo_dir, stanza["Filename"])
        if not os.path.isfile(pool_path):
            stanza_faults.append("missing pool file " + stanza["Filename"])
            continue
        data = open(pool_path, "rb").read()
        if hashlib.sha256(data).hexdigest() != stanza["SHA256"]:
            stanza_faults.append("pool sha mismatch " + stanza["Package"])
        if len(data) != int(stanza["Size"]):
            stanza_faults.append("pool size mismatch " + stanza["Package"])
        if stanza.get("X-Agt-Road") not in ("apk", "native"):
            stanza_faults.append("unmarked road " + stanza["Package"])
        if stanza.get("X-Agt-Road") == "apk" \
                and not stanza.get("X-Agt-Alpine-Package"):
            stanza_faults.append("apk road without alpine name "
                                 + stanza["Package"])
    check("armhf stanzas and pool files honest",
          not stanza_faults, stanza_faults)
    by_name = {stanza["Package"]: stanza for stanza in stanzas}
    check("proot rides native road, no fake apk proot",
          by_name["proot"].get("X-Agt-Road") == "native")
    check("bash rides apk road as Alpine bash",
          by_name["bash"].get("X-Agt-Road") == "apk"
          and by_name["bash"].get("X-Agt-Alpine-Package") == "bash")
    check("python rides apk road as Alpine python3",
          by_name["python"].get("X-Agt-Alpine-Package") == "python3")

    print("%d passed, %d failed" % (len(PASS), len(FAIL)))
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
