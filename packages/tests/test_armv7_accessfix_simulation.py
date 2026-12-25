#!/usr/bin/env python3
"""armv7 external command death and fix simulation.

The measured 1.7.44 Infinix shape: bash prompt up, builtin
probe AGT_LINUX_OK answered, owner typed ls, transcript got
shell could not start read failed EIO and a fresh prompt.
Root chain, from the shipped pack binaries: bash imports
faccessat and PATH lookup passes AT_EACCESS; Alpine musl
faccessat with a flag set probes faccessat2 (arm syscall
439) first and falls back only on an ENOSYS return; Android
app seccomp refuses faccessat2 with SIGSYS, so bash dies in
PATH lookup before fork, the pty slave closes, and the
keeper master read fails EIO.

This simulation models that syscall chain and pins the fix
shape in the real builder and interposer: every loader shim
preloads libagtaccessfix.so through the musl loader, never
through LD_PRELOAD, and the interposer issues only the
plain faccessat syscall (arm 334) Android allows. It is a
model plus source and binary checks, not a phone proof;
the phone proof is the diagnose probe external ls leg and
the owner typing ls in the console.

Run: python3 packages/tests/test_armv7_accessfix_simulation.py
"""
import importlib.util
import os
import sys

ROOT = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", ".."))
PASS = []
FAIL = []

AT_EACCESS = 0x200
SYS_FACCESSAT = 334
SYS_FACCESSAT2 = 439
# Android app seccomp road for the two calls on this policy.
SECCOMP_ALLOWED = {SYS_FACCESSAT}


def check(name, ok, detail=""):
    (PASS if ok else FAIL).append(name)
    print(("PASS " if ok else "FAIL ") + name +
          ((" " + str(detail)[:200]) if detail and not ok else ""))


class SigsysDeath(Exception):
    pass


def kernel_syscall(number):
    if number not in SECCOMP_ALLOWED:
        raise SigsysDeath(number)
    return 0


def musl_faccessat(flags, preload):
    """Alpine musl faccessat, with and without the preload."""
    if preload:
        return kernel_syscall(SYS_FACCESSAT)
    if flags:
        # Probe first, fall back only on ENOSYS return. The
        # seccomp trap never returns, so no fallback runs.
        return kernel_syscall(SYS_FACCESSAT2)
    return kernel_syscall(SYS_FACCESSAT)


def bash_runs_external(preload):
    """One owner ls: PATH lookup, then fork and exec."""
    try:
        musl_faccessat(AT_EACCESS, preload)
    except SigsysDeath:
        return "shell dead in PATH lookup, pty read EIO, keeper restart"
    return "ls ran, prompt returned in the same shell"


def bash_runs_builtin(preload):
    # pwd and echo never search PATH, the false healthy probe.
    return "builtin answered"


def load_builder():
    path = os.path.join(
        ROOT, "tools", "packages", "build_armv7_pack.py")
    spec = importlib.util.spec_from_file_location(
        "build_armv7_pack", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def main():
    check("old road builtin answers, probe looked healthy",
          bash_runs_builtin(preload=False) == "builtin answered")
    check("old road external ls kills the shell",
          "shell dead" in bash_runs_external(preload=False),
          bash_runs_external(preload=False))
    check("preload road external ls survives in same shell",
          bash_runs_external(preload=True) ==
          "ls ran, prompt returned in the same shell",
          bash_runs_external(preload=True))
    check("preload road builtin still answers",
          bash_runs_builtin(preload=True) == "builtin answered")

    builder = load_builder()
    for real in ("usr/bin/bash", "usr/bin/ls"):
        shim = builder.generic_shim(real).decode()
        check(real + " shim preloads accessfix through loader",
              shim.startswith("#!/system/bin/sh\n")
              and 'exec "$PREFIX/lib/ld-musl-armhf.so.1" '
                  '--library-path "$PREFIX/lib:$PREFIX/usr/lib" '
                  '--preload "$PREFIX/lib/libagtaccessfix.so" '
                  '"$PREFIX/%s" "$@"' % real in shim,
              shim)
        check(real + " shim never sets LD_PRELOAD for bionic",
              "LD_PRELOAD" not in shim)

    interposer_path = os.path.join(
        ROOT, "native-binaries",
        "libagtaccessfix-armeabi-v7a.so")
    with open(interposer_path, "rb") as handle:
        interposer = handle.read()
    check("interposer is ELF 32 bit ARM machine 40",
          interposer[:4] == b"\x7fELF" and interposer[4] == 1
          and int.from_bytes(interposer[18:20], "little") == 40)
    check("interposer exports the access family",
          all(name in interposer for name in
              (b"faccessat", b"euidaccess", b"eaccess",
               b"__errno_location")))
    # movw r7, #334 is the only syscall number load in the
    # file, four times, one per exported function. The
    # faccessat2 number load must never appear.
    check("interposer issues faccessat 334 only",
          interposer.count(bytes.fromhex("4e7100e3")) == 4
          and interposer.count(bytes.fromhex("b70100e3")) == 0,
          (interposer.count(bytes.fromhex("4e7100e3")),
           interposer.count(bytes.fromhex("b70100e3"))))

    # The armhf lite catalog shims replace bin/bash when pkg
    # installs bash, so they must carry the same preload road
    # or the death returns through the catalog door. Guarded
    # by file presence so an older pack still runs.
    lite_spec = importlib.util.spec_from_file_location(
        "build_armhf_index",
        os.path.join(ROOT, "tools", "packages",
                     "build_armhf_index.py"))
    lite = importlib.util.module_from_spec(lite_spec)
    lite_spec.loader.exec_module(lite)
    lite_shim = lite.shim_text("bash", "bash", "bash", "elf")
    check("lite bash shim preloads accessfix when present",
          'if [ -f "$PREFIX/lib/libagtaccessfix.so" ]; then'
          in lite_shim
          and 'exec "$loader" --preload '
              '"$PREFIX/lib/libagtaccessfix.so" "$cand" "$@"'
              in lite_shim
          and "LD_PRELOAD" not in lite_shim,
          lite_shim)
    lite_postinst = lite.postinst_text("bash", "bash")
    check("lite postinst apk road preloads accessfix",
          '"$loader" --preload '
          '"$PREFIX/lib/libagtaccessfix.so" "$1"' in lite_postinst,
          lite_postinst)

    with open(os.path.join(
            ROOT, "native-binaries", "src",
            "agtaccessfix.c")) as handle:
        source = handle.read()
    check("interposer source pins syscall 334",
          "#define AGT_SYS_FACCESSAT 334" in source)

    with open(os.path.join(
            ROOT, "app", "src", "main", "java", "com",
            "novainc", "agt", "linux",
            "NativeLinux.kt")) as handle:
        native_linux = handle.read()
    check("diagnose probe runs external ls, not builtins only",
          "ls >/dev/null && echo AGT_EXTERNAL_OK" in native_linux
          and "externalOk" in native_linux)
    check("armv7 required paths carry the preload library",
          native_linux.count('"lib/libagtaccessfix.so"') >= 2)

    print("armv7 accessfix simulation pass %d fail %d"
          % (len(PASS), len(FAIL)))
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
