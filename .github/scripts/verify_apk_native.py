#!/usr/bin/env python3
"""Fresh install proof for a built AGT APK.

Reads the APK as a zip and proves the native payload a fresh
phone install depends on is really inside it, byte for byte
against the same sha256 pins the Gradle staging task verifies:

  lib/arm64-v8a/libcloudflared.so   the tunnel binary
  lib/arm64-v8a/libproot.so         the tunnel resolver road
  lib/arm64-v8a/libagtpty.so        the shell PTY library
  assets/bootstrap-aarch64.zip      the built in Linux
  assets/desk.bundle                the PocketBase desk

It also proves no other ABI directory rides along (the build
declares arm64-v8a only, because every native binary in the
tree is an arm64 build) and that each native library is really
an AArch64 ELF. Socket free and read only: run it on any APK
from any build road before that APK reaches a phone.

Usage: verify_apk_native.py <apk>
Exit 0 with a proof line per entry, exit 1 naming every fault.
"""
import hashlib
import sys
import zipfile

EXPECTED = {
    "lib/arm64-v8a/libcloudflared.so":
        "abe54a006acf9faf2d19ee9d953cb0d0804e92f59c5382a162e57b84d086f56f",
    "lib/arm64-v8a/libproot.so":
        "fa10b1a7818c2f5b1dcb5834450570c368c9ecf66d31521509621b95c4538a45",
    "lib/arm64-v8a/libagtpty.so":
        "06aabdf71b7fbcd49e4a858f78f0ccd5d2b7c02777132a9ab81f80b9c8258152",
    "assets/bootstrap-aarch64.zip":
        "b1efb4dd1277e58e068a470b1234f90507e0c921af9d45cc7356aee2e4be535e",
    "assets/desk.bundle":
        "ce593931a2cf596ab210b046ee1d380955518bb2c8305c53d468f0b31310fdbd",
}

ELF_MACHINE_AARCH64 = 183


def elf_machine(data):
    if len(data) < 20 or data[:4] != b"\x7fELF":
        return None
    lo, hi = data[18], data[19]
    if data[5] == 1:
        return lo | (hi << 8)
    if data[5] == 2:
        return hi | (lo << 8)
    return None


def verify(apk_path):
    faults = []
    proofs = []
    with zipfile.ZipFile(apk_path) as apk:
        names = set(apk.namelist())
        for entry, pin in EXPECTED.items():
            if entry not in names:
                faults.append("missing from APK: " + entry)
                continue
            data = apk.read(entry)
            got = hashlib.sha256(data).hexdigest()
            if got != pin:
                faults.append(
                    "checksum mismatch: %s (got %s)" % (entry, got))
                continue
            if entry.startswith("lib/"):
                machine = elf_machine(data)
                if machine != ELF_MACHINE_AARCH64:
                    faults.append(
                        "not an AArch64 ELF: %s (ELF machine %s)"
                        % (entry, machine))
                    continue
            proofs.append("present and pinned: %s (%d bytes)"
                          % (entry, len(data)))
        for name in sorted(names):
            if name.startswith("lib/") and not name.startswith(
                    "lib/arm64-v8a/"):
                faults.append(
                    "unexpected ABI entry in an arm64 only APK: " + name)
    return proofs, faults


def main(argv):
    if len(argv) != 2:
        print("usage: verify_apk_native.py <apk>", file=sys.stderr)
        return 2
    proofs, faults = verify(argv[1])
    for line in proofs:
        print(line)
    for line in faults:
        print("FAULT: " + line, file=sys.stderr)
    if faults:
        print("APK native proof FAILED: %d fault(s)" % len(faults),
              file=sys.stderr)
        return 1
    print("APK native proof OK: cloudflared, proot, libagtpty, "
          "bootstrap and desk bundle all present and pinned")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
