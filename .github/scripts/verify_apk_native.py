#!/usr/bin/env python3
"""Fresh install proof for a built AGT APK.

Reads the APK as a zip and proves the native payload a fresh
phone install depends on is really inside it, byte for byte
against the same sha256 pins the Gradle staging task verifies:

  lib/arm64-v8a/libcloudflared.so   the tunnel binary, arm64
  lib/arm64-v8a/libproot.so         proot, arm64
  lib/arm64-v8a/libagtpty.so        the shell PTY library
  assets/bootstrap-aarch64.zip      the built in Linux, arm64
  assets/desk.bundle                the NovaBase desk, arm64

Universal adds the other phones payload:

  lib/armeabi-v7a/libcloudflared.so  tunnel binary, armv7,
                                     pinned to the official
                                     cloudflared linux-arm
                                     2026.12.2 release bytes
  lib/armeabi-v7a/libproot.so        proot built in CI from
                                     the pinned recipe, ELF
                                     machine 40, sha printed
  lib/armeabi-v7a/libprootloader32.so the 32 bit proot
                                     loader, ELF machine 40,
                                     sha printed
  lib/armeabi-v7a/libagtpty.so       PTY library, armv7
  lib/x86_64/libagtpty.so            PTY library, x86_64
  assets/desk-armv7.bundle           NovaBase desk, armv7,
                                     present and sized, sha
                                     printed for the pin

The armv7 Linux bootstrap is NOT in the APK. It rides the
signed download road (packages/packs/bootstrap-manifest.json)
so the universal APK stays installable on small phones.
assets/bootstrap-armv7.zip inside either APK is a fault,
and so is assets/bootstrap-x86_64.zip.

Two builds, never mixed. The flavor argument decides the
proof: redmi10c must carry arm64-v8a folders only, exactly
the owner phone road, with no desk-armv7.bundle and no
armv7 library. universal must carry arm64-v8a, armeabi-v7a
and x86_64 with the full armv7 payload above. A folder or
asset from the other build in either APK is a fault.

Proot and desk armv7 pins land after the first CI build
prints their sha256 here. Until then this proof checks
presence, size and ELF machine for those entries and
prints the sha256, never a guessed pin. Cloudflared armv7
is pinned now because its official release bytes are known.

Socket free and read only: run it on any APK from any
build road before that APK reaches a phone.

Usage: verify_apk_native.py <apk> [redmi10c|universal]
Default flavor is universal, the older proof shape.
Exit 0 with a proof line per entry, exit 1 naming every fault.
"""
import hashlib
import sys
import zipfile

EXPECTED_ARM64 = {
    "lib/arm64-v8a/libcloudflared.so":
        "abe54a006acf9faf2d19ee9d953cb0d0804e92f59c5382a162e57b84d086f56f",
    "lib/arm64-v8a/libproot.so":
        "fa10b1a7818c2f5b1dcb5834450570c368c9ecf66d31521509621b95c4538a45",
    "lib/arm64-v8a/libagtpty.so":
        "06aabdf71b7fbcd49e4a858f78f0ccd5d2b7c02777132a9ab81f80b9c8258152",
    "assets/bootstrap-aarch64.zip":
        "b3ec7218caf34d6234879f4d493b0a4eb766f9f6e568c7f2d0b2f81689864cd4",
    "assets/desk.bundle":
        "2afcbf290a3f95509052f3b6980f8a7bd43baf70284b45a1a349bf5464cd739f",
}

EXPECTED_UNIVERSAL_PINNED = {
    # Official cloudflared 2026.12.2 linux-arm release bytes.
    "lib/armeabi-v7a/libcloudflared.so":
        "e175a36a85d351d0eb2078bd1f7b7b1ce65330644ab85ce30849244f4eb60010",
    "lib/armeabi-v7a/libagtpty.so":
        "31af31407903e45e714fe2e432639154c26bb639f8da397b6af3cf89f6294caa",
    "lib/x86_64/libagtpty.so":
        "3aa68514dbbb580c9e6af10b69797688442c5c5b2309eea82a2777e212e5b192",
}

# Present, sized and ELF checked, sha256 printed for the pin
# that lands after the first CI build. No guessed pins.
EXPECTED_UNIVERSAL_UNPINNED_ELF = {
    "lib/armeabi-v7a/libproot.so": 40,
    "lib/armeabi-v7a/libprootloader32.so": 40,
}

EXPECTED_UNIVERSAL_UNPINNED_ASSETS = {
    "assets/desk-armv7.bundle",
}

# Assets that must never ride inside either APK. The armv7
# bootstrap downloads through the signed manifest road.
FORBIDDEN_ASSETS = {
    "assets/bootstrap-armv7.zip":
        "armv7 bootstrap must ride the signed download road, "
        "not the APK",
    "assets/bootstrap-x86_64.zip":
        "x86_64 bootstrap is not built yet and must not be "
        "faked into the APK",
}

FLAVOR_ABIS = {
    "redmi10c": {"arm64-v8a"},
    "universal": {"arm64-v8a", "armeabi-v7a", "x86_64"},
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


def pinned_for(flavor):
    expected = dict(EXPECTED_ARM64)
    if flavor == "universal":
        expected.update(EXPECTED_UNIVERSAL_PINNED)
    return expected


def known_entries(flavor):
    known = set(pinned_for(flavor))
    if flavor == "universal":
        known.update(EXPECTED_UNIVERSAL_UNPINNED_ELF)
        known.update(EXPECTED_UNIVERSAL_UNPINNED_ASSETS)
    return known


def verify(apk_path, flavor="universal"):
    faults = []
    proofs = []
    with zipfile.ZipFile(apk_path) as apk:
        names = set(apk.namelist())
        expected = pinned_for(flavor)
        known = known_entries(flavor)
        for entry, pin in sorted(expected.items()):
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
        if flavor == "universal":
            for entry, machine_wanted in sorted(
                    EXPECTED_UNIVERSAL_UNPINNED_ELF.items()):
                if entry not in names:
                    faults.append("missing from APK: " + entry)
                    continue
                data = apk.read(entry)
                if not data:
                    faults.append("empty in APK: " + entry)
                    continue
                machine = elf_machine(data)
                if machine != machine_wanted:
                    faults.append(
                        "ELF machine does not match its ABI "
                        "folder: %s (ELF machine %s, wanted %s)"
                        % (entry, machine, machine_wanted))
                    continue
                proofs.append(
                    "present, ELF machine %d, pin pending CI: "
                    "%s (%d bytes) sha256 %s"
                    % (machine, entry, len(data),
                       hashlib.sha256(data).hexdigest()))
            for entry in sorted(EXPECTED_UNIVERSAL_UNPINNED_ASSETS):
                if entry not in names:
                    faults.append("missing from APK: " + entry)
                    continue
                data = apk.read(entry)
                if not data:
                    faults.append("empty in APK: " + entry)
                    continue
                proofs.append(
                    "present, pin pending CI: %s (%d bytes) "
                    "sha256 %s"
                    % (entry, len(data),
                       hashlib.sha256(data).hexdigest()))
        for name in sorted(names):
            if name in FORBIDDEN_ASSETS:
                faults.append(
                    "forbidden asset in APK: %s (%s)"
                    % (name, FORBIDDEN_ASSETS[name]))
            if flavor == "redmi10c" and \
                    name == "assets/desk-armv7.bundle":
                faults.append(
                    "armv7 desk bundle does not belong in the "
                    "redmi10c APK: " + name)
            if name.startswith("lib/"):
                abi = name.split("/")[1] if "/" in name[4:] else ""
                if abi not in FLAVOR_ABIS[flavor]:
                    faults.append(
                        "ABI entry does not belong in the "
                        + flavor + " APK: " + name)
                elif name not in known:
                    # A library from a dependency AAR is fine
                    # only when its ELF matches its folder.
                    machine = elf_machine(apk.read(name))
                    if machine != ELF_MACHINE_BY_ABI[abi]:
                        faults.append(
                            "dependency library ELF machine does "
                            "not match its ABI folder: %s "
                            "(ELF machine %s)" % (name, machine))
    return proofs, faults


def main(argv):
    if len(argv) not in (2, 3):
        print("usage: verify_apk_native.py <apk> "
              "[redmi10c|universal]", file=sys.stderr)
        return 2
    flavor = argv[2] if len(argv) == 3 else "universal"
    if flavor not in FLAVOR_ABIS:
        print("unknown flavor: " + flavor, file=sys.stderr)
        return 2
    proofs, faults = verify(argv[1], flavor)
    for line in proofs:
        print(line)
    for line in faults:
        print("FAULT: " + line, file=sys.stderr)
    if faults:
        print("APK native proof FAILED: %d fault(s)" % len(faults),
              file=sys.stderr)
        return 1
    print("APK native proof OK for " + flavor +
          ": native payload pinned for " +
          ", ".join(sorted(FLAVOR_ABIS[flavor])) +
          ", bootstrap and desk bundle present")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
