#!/usr/bin/env python3
"""Fresh install proof for a built AGT APK.

Reads the APK as a zip and proves the native payload a fresh
phone install depends on is really inside it, byte for byte
against the same sha256 pins the Gradle staging task verifies:

  lib/arm64-v8a/libcloudflared.so   the tunnel binary
  lib/arm64-v8a/libproot.so         the tunnel resolver road
  lib/arm64-v8a/libagtpty.so        the shell PTY library
  lib/armeabi-v7a/libagtpty.so      PTY library, core shell CPU
  lib/x86_64/libagtpty.so           PTY library, core shell CPU
  assets/bootstrap-aarch64.zip      the built in Linux, arm64
  assets/desk.bundle                the NovaBase desk, arm64

It also proves no ABI directory beyond arm64-v8a,
armeabi-v7a and x86_64 rides along, that each native library
is an ELF for its own folder CPU, and that no bootstrap
asset for a CPU whose bootstrap is not built yet is faked
into the APK. Socket free and read only: run it on any APK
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
    "lib/armeabi-v7a/libagtpty.so":
        "31af31407903e45e714fe2e432639154c26bb639f8da397b6af3cf89f6294caa",
    "lib/x86_64/libagtpty.so":
        "3aa68514dbbb580c9e6af10b69797688442c5c5b2309eea82a2777e212e5b192",
    "assets/bootstrap-aarch64.zip":
        "b3ec7218caf34d6234879f4d493b0a4eb766f9f6e568c7f2d0b2f81689864cd4",
    "assets/desk.bundle":
        "2afcbf290a3f95509052f3b6980f8a7bd43baf70284b45a1a349bf5464cd739f",
}

ELF_MACHINE_BY_ABI = {
    "arm64-v8a": 183,
    "armeabi-v7a": 40,
    "x86_64": 62,
}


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
                abi = entry.split("/")[1]
                machine = elf_machine(data)
                if machine != ELF_MACHINE_BY_ABI.get(abi):
                    faults.append(
                        "ELF machine does not match its ABI "
                        "folder: %s (ELF machine %s)"
                        % (entry, machine))
                    continue
            proofs.append("present and pinned: %s (%d bytes)"
                          % (entry, len(data)))
        for name in sorted(names):
            if name.startswith("lib/"):
                abi = name.split("/")[1] if "/" in name[4:] else ""
                if abi not in ELF_MACHINE_BY_ABI:
                    faults.append(
                        "unexpected ABI entry in the universal "
                        "APK: " + name)
                elif name not in EXPECTED:
                    # A library from a dependency AAR is fine
                    # only when its ELF matches its folder.
                    machine = elf_machine(apk.read(name))
                    if machine != ELF_MACHINE_BY_ABI[abi]:
                        faults.append(
                            "dependency library ELF machine does "
                            "not match its ABI folder: %s "
                            "(ELF machine %s)" % (name, machine))
            if name in ("assets/bootstrap-armv7.zip",
                        "assets/bootstrap-x86_64.zip"):
                faults.append(
                    "bootstrap asset present for a CPU whose "
                    "bootstrap pin is not landed yet: " + name)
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
    print("APK native proof OK: arm64 payload pinned, "
          "libagtpty present for arm64-v8a, armeabi-v7a and "
          "x86_64, bootstrap and desk bundle present")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
