#!/usr/bin/env python3
"""Arch mapping tests for AGT pkg.

Run: python3 packages/tests/test_pkg_arch.py
Loads packages/pkg as a module without running its main.
"""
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

    print("%d passed, %d failed" % (len(PASS), len(FAIL)))
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
