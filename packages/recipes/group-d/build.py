#!/usr/bin/env python3
"""Group D native AGT packages: bzip2 xz lua pcre2 nginx redis ripgrep fd bat eza.

Cross builds official upstream tarballs with the NDK aarch64 Android API 26
clang for prefix /data/data/com.novainc.agt/files/usr and stages payloads
into packages/stage/<name>/usr (the defs payloadRoot convention).

Usage: build.py [pkg ...]   (default: all)
Scratch (sources, build trees, logs) lives in ~/workspace/agt-termux-scale/group-d
so the repo only gains this recipe, the defs and the staged payloads.
"""
import hashlib, json, os, re, shutil, subprocess, sys, tarfile

HOME = os.path.expanduser("~")
PREFIX = "/data/data/com.novainc.agt/files/usr"
NDK = f"{HOME}/workspace/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC = f"{NDK}/aarch64-linux-android26-clang"
CXX = f"{NDK}/aarch64-linux-android26-clang++"
STAGE1 = f"{HOME}/workspace/Agt-tools/native-build/stage/usr"      # openssl zlib ncurses iconv sqlite ffi expat
DEPS = f"{HOME}/workspace/agt-package-native/deps/usr"             # bz2 lzma zstd lz4 onig md xxhash
WORK = f"{HOME}/workspace/agt-termux-scale/group-d"
REPO = f"{HOME}/workspace/Agt-featurehost/packages"
SRC, BUILD, LOGS = f"{WORK}/src", f"{WORK}/build", f"{WORK}/logs"

# name: version, tarball, official url, sha256 (pinned after first verified
# download; upstream published checksums cross checked where provided),
# depends (catalog names), proof, proofExpect, description
PKGS = {
 "bzip2": dict(ver="1.0.8", file="bzip2-1.0.8.tar.gz",
   url="https://sourceware.org/pub/bzip2/bzip2-1.0.8.tar.gz",
   sha256="ab5a03176ee106d3f0fa90e381da478ddae405918153cca248e682cd0c4a2269",
   depends="libbz2", proof="bzip2 --help", expect="bzip2, a block-sorting file compressor.  Version 1.0.8",
   desc="bzip2 block sorting compressor native AGT package"),
 "xz": dict(ver="5.6.3", file="xz-5.6.3.tar.gz",
   url="https://github.com/tukaani-project/xz/releases/download/v5.6.3/xz-5.6.3.tar.gz",
   sha256="b1d45295d3f71f25a4c9101bd7c8d16cb56348bbef3bbc738da0351e17c73317",
   depends="liblzma", proof="xz --version", expect="xz (XZ Utils) 5.6.3",
   desc="XZ Utils compression tools native AGT package"),
 "lua": dict(ver="5.4.7", file="lua-5.4.7.tar.gz",
   url="https://www.lua.org/ftp/lua-5.4.7.tar.gz",
   sha256="9fbf5e28ef86c69858f6d3d34eccc32e911c1a28b4120ff3e84aaa70cfbf1e30",
   depends="", proof="lua -v", expect="Lua 5.4.7",
   desc="Lua 5.4 interpreter and shared library native AGT package"),
 "pcre2": dict(ver="10.45", file="pcre2-10.45.tar.gz",
   url="https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.45/pcre2-10.45.tar.gz",
   sha256="0e138387df7835d7403b8351e2226c1377da804e0737db0e071b48f07c9d12ee",
   depends="libz, libbz2", proof="pcre2grep --version", expect="pcre2grep version 10.45",
   desc="PCRE2 regular expression library and tools native AGT package"),
 "nginx": dict(ver="1.28.0", file="nginx-1.28.0.tar.gz",
   url="https://nginx.org/download/nginx-1.28.0.tar.gz",
   sha256="c6b5c6b086c0df9d3ca3ff5e084c1d0ef909e6038279c71c1c3e985f576ff76a",
   depends="libssl, libcrypto, libz", proof="nginx -v", expect="nginx/1.28.0",
   desc="nginx web server with TLS and HTTP/2 native AGT package"),
 "redis": dict(ver="7.4.2", file="redis-7.4.2.tar.gz",
   url="https://download.redis.io/releases/redis-7.4.2.tar.gz",
   sha256="4ddebbf09061cbb589011786febdb34f29767dd7f89dbe712d2b68e808af6a1f",
   depends="libssl, libcrypto", proof="redis-server --version", expect="Redis server v=7.4.2",
   desc="Redis in memory data store server and CLI native AGT package"),
 "ripgrep": dict(ver="14.1.1", file="14.1.1.tar.gz",
   url="https://github.com/BurntSushi/ripgrep/archive/refs/tags/14.1.1.tar.gz",
   sha256="4dad02a2f9c8c3c8d89434e47337aa654cb0e2aa50e806589132f186bf5c2b66",
   depends="", proof="rg --version", expect="ripgrep 14.1.1",
   desc="ripgrep recursive regex search native AGT package"),
 "fd": dict(ver="10.2.0", file="v10.2.0.tar.gz",
   url="https://github.com/sharkdp/fd/archive/refs/tags/v10.2.0.tar.gz",
   sha256="73329fe24c53f0ca47cd0939256ca5c4644742cb7c14cf4114c8c9871336d342",
   depends="", proof="fd --version", expect="fd 10.2.0",
   desc="fd fast file finder native AGT package"),
 "bat": dict(ver="0.27.0", file="bat-v0.27.0.tar.gz",
   url="https://github.com/sharkdp/bat/archive/refs/tags/v0.27.0.tar.gz",
   sha256="e7da57c30a7bf3c731bbc95d0be29ef14bab9e26ef8f0871df8ccaee241678dc",
   depends="", proof="bat --version", expect="bat 0.27.0",
   desc="bat cat clone with syntax highlighting native AGT package"),
 "eza": dict(ver="0.23.5", file="eza-v0.23.5.tar.gz",
   url="https://github.com/eza-community/eza/archive/refs/tags/v0.23.5.tar.gz",
   sha256="bbf179f2611c904014431740b559e8055276c12fcf978a7e31c271663548337f",
   depends="", proof="eza --version", expect="v0.23.5 [-git]",
   desc="eza modern ls replacement native AGT package"),
 "bind-tools": dict(ver="9.20.32", file="bind-9.20.32.tar.xz",
   url="https://downloads.isc.org/isc/bind9/9.20.32/bind-9.20.32.tar.xz",
   sha256="309b1acdd82cf7da0d43c2d4b6d995a41f8764dec9df7f214acdd741199bbf3c",
   depends="libssl, libcrypto", proof="dig -v", expect="DiG 9.20.32",
   desc="BIND dig host nslookup delv DNS tools native AGT package"),
 "cmake": dict(ver="3.31.12", file="cmake-3.31.12.tar.gz",
   url="https://cmake.org/files/v3.31/cmake-3.31.12.tar.gz",
   sha256="5f3fd5a54dfa65602bdbed64f981a72673cc19f2d304cc2955cf0dfa0cfd8272",
   depends="libz, libexpat, libbz2, liblzma, libzstd, libssl, libcrypto",
   proof="cmake --version", expect="cmake version 3.31.12",
   desc="CMake build system generator native AGT package"),
 "golang": dict(ver="1.27.5", file="go1.27.5.src.tar.gz",
   url="https://go.dev/dl/go1.27.5.src.tar.gz",
   sha256="72b8bac669666b1a72706f0703babf8936f316183afd4cdc479adb2a59b34779",
   depends="", proof="go version", expect="go version go1.27.5 android/arm64",
   desc="Go toolchain native AGT package"),
 "perl": dict(ver="5.42.3", file="perl-5.42.3.tar.gz",
   url="https://www.cpan.org/src/5.0/perl-5.42.3.tar.gz",
   sha256="1137740985837b5cdf15f0cfab932279dcb4352f912fed6fc144e8b4f0823627",
   depends="libz, libbz2", proof="perl -v", expect="This is perl 5, version 42, subversion 3",
   desc="Perl 5 interpreter and core modules native AGT package"),
 "clang": dict(ver="23.1.8", file="llvm-project-23.1.8.src.tar.xz",
   url="https://github.com/llvm/llvm-project/releases/download/llvmorg-23.1.8/llvm-project-23.1.8.src.tar.xz",
   sha256="3c29e3e3f31b01df916fabbbf3590bb1901e6e88f96daa1891f9722a33916433",
   depends="", proof="clang --version", expect="clang version 23.1.8",
   desc="Clang C and C++ compiler with lld native AGT package"),
}

# Auxiliary upstream sources built static into scratch only, never staged
# as catalog packages of their own in this batch.
AUX = {
 "libuv": dict(file="libuv-v1.53.0.tar.gz",
   url="https://dist.libuv.org/dist/v1.53.0/libuv-v1.53.0.tar.gz",
   sha256="cb0d6dd2128d5a95bd242c6cc982a24fe608fa93da57b6b4ec763b0018c53e64"),
 "liburcu": dict(file="userspace-rcu-0.15.7.tar.bz2",
   url="https://lttng.org/files/urcu/userspace-rcu-0.15.7.tar.bz2",
   sha256="2556b83adc0f9b3ac8024e613e17d014d04c4c49110604ce55fcb14eae32edd3"),
 "go-host": dict(file="go1.27.5.linux-amd64.tar.gz",
   url="https://go.dev/dl/go1.27.5.linux-amd64.tar.gz",
   sha256="174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91"),
}

def env(extra=None):
    e = dict(os.environ)
    e.update(
        CC=CC, CXX=CXX, AR=f"{NDK}/llvm-ar", RANLIB=f"{NDK}/llvm-ranlib",
        STRIP=f"{NDK}/llvm-strip", LD=f"{NDK}/ld.lld", NM=f"{NDK}/llvm-nm",
        CFLAGS=f"-O2 -fPIC -I{STAGE1}/include -I{DEPS}/include -ffile-prefix-map={WORK}=. -Wno-unused-command-line-argument",
        CXXFLAGS=f"-O2 -fPIC -I{STAGE1}/include -I{DEPS}/include -ffile-prefix-map={WORK}=. -Wno-unused-command-line-argument",
        CPPFLAGS=f"-I{STAGE1}/include -I{DEPS}/include",
        LDFLAGS=f"-L{STAGE1}/lib -L{DEPS}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
        PKG_CONFIG_LIBDIR=f"{STAGE1}/lib/pkgconfig:{DEPS}/lib/pkgconfig",
        PKG_CONFIG_PATH=f"{STAGE1}/lib/pkgconfig:{DEPS}/lib/pkgconfig",
        SHELL=f"{PREFIX}/bin/bash",
    )
    if extra: e.update(extra)
    return e

def run(cmd, cwd, logname, extra_env=None):
    print("+", " ".join(cmd), flush=True)
    with open(f"{LOGS}/{logname}.log", "ab") as lf:
        lf.write(("\n$ " + " ".join(cmd) + f"  (cwd={cwd})\n").encode())
        p = subprocess.run(cmd, cwd=cwd, env=env(extra_env), stdout=lf, stderr=subprocess.STDOUT)
    if p.returncode != 0:
        tail = open(f"{LOGS}/{logname}.log", "rb").read()[-4000:].decode(errors="replace")
        raise SystemExit(f"FAILED {logname}: {' '.join(cmd)}\n{tail}")
    return p

def fetch(name):
    p = PKGS[name]; path = f"{SRC}/{p['file']}"
    if not os.path.exists(path):
        run(["curl", "-fsSL", "--retry", "3", "-o", path, p["url"]], SRC, name)
    h = hashlib.sha256(open(path, "rb").read()).hexdigest()
    if p["sha256"] and len(p["sha256"]) == 64 and h != p["sha256"]:
        raise SystemExit(f"{name} sha256 mismatch: got {h} want {p['sha256']}")
    print(f"{name} sha256 {h}")
    return path, h

def extract(name):
    path, h = fetch(name)
    dest = f"{BUILD}/{name}-src"
    if os.path.exists(dest): shutil.rmtree(dest)
    os.makedirs(dest)
    with tarfile.open(path) as t:
        members = t.getmembers()
        top = members[0].name.split("/")[0]
        t.extractall(BUILD, filter="data")
    extracted = f"{BUILD}/{top}"
    if extracted != dest:
        if os.path.exists(dest): shutil.rmtree(dest)
        os.rename(extracted, dest)
    return dest, h

def extract_aux(name):
    p = AUX[name]; path = f"{SRC}/{p['file']}"
    if not os.path.exists(path):
        run(["curl", "-fsSL", "--retry", "3", "-o", path, p["url"]], SRC, name)
    h = hashlib.sha256(open(path, "rb").read()).hexdigest()
    if h != p["sha256"]:
        raise SystemExit(f"{name} sha256 mismatch: got {h} want {p['sha256']}")
    print(f"{name} sha256 {h}")
    dest = f"{BUILD}/{name}-src"
    if os.path.exists(dest): shutil.rmtree(dest)
    os.makedirs(dest)
    with tarfile.open(path) as t:
        members = t.getmembers()
        top = members[0].name.split("/")[0]
        t.extractall(BUILD, filter="data")
    extracted = f"{BUILD}/{top}"
    if extracted != dest:
        if os.path.exists(dest): shutil.rmtree(dest)
        os.rename(extracted, dest)
    return dest

def stage_root(name):
    root = f"{REPO}/stage/{name}/usr"
    if os.path.exists(f"{REPO}/stage/{name}"): shutil.rmtree(f"{REPO}/stage/{name}")
    os.makedirs(root)
    return root

def install_tree(name, destdir):
    """Move DESTDIR+PREFIX tree into stage/<name>/usr."""
    src = destdir + PREFIX
    root = stage_root(name)
    shutil.rmtree(root)
    shutil.copytree(src, root, symlinks=True)
    return root

def put(root, rel, srcfile, mode=None):
    dst = os.path.join(root, rel)
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    shutil.copy2(srcfile, dst)
    if mode: os.chmod(dst, mode)
    return dst

def link(root, rel, target):
    dst = os.path.join(root, rel)
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if os.path.lexists(dst): os.remove(dst)
    os.symlink(target, dst)

def doc(root, name, srcdir, files):
    for f in files:
        s = os.path.join(srcdir, f)
        if os.path.isfile(s):
            put(root, f"share/doc/{name}/{os.path.basename(f)}", s)
        else:
            print(f"WARN license/doc missing {s}")

def finalize(name, root):
    # drop libtool archives and info dir index
    for dp, dn, fn in os.walk(root):
        for f in fn:
            if f.endswith(".la"): os.remove(os.path.join(dp, f))
    d = os.path.join(root, "share/info/dir")
    if os.path.exists(d): os.remove(d)
    # rewrite host shebangs to the prefix shell, scrub build paths in text files
    for dp, dn, fn in os.walk(root):
        for f in fn:
            fp = os.path.join(dp, f)
            if os.path.islink(fp): continue
            data = open(fp, "rb").read()
            if data[:4] == b"\x7fELF":
                # libtool sometimes appends its own rpath to ours; dedupe the
                # doubled RUNPATH string in place (same length, NUL padded)
                p = f"{PREFIX}/lib".encode()
                dup = p + b":" + p + b"\x00"
                if dup in data:
                    data = data.replace(dup, p + b"\x00" + b"\x00" * (len(p) + 1))
                # scrub host build paths baked into display strings such as
                # nginx configure arguments; same length, space padded
                for bad in (STAGE1, DEPS, WORK, NDK, HOME):
                    b = bad.encode()
                    if b in data:
                        data = data.replace(b, b"/usr" + b" " * (len(b) - 4))
                open(fp, "wb").write(data)
                subprocess.run([f"{NDK}/llvm-strip", fp], check=False)
                continue
            orig = data
            data = re.sub(rb"^#!\s*/bin/(?:ba)?sh\b", f"#!{PREFIX}/bin/bash".encode(), data, flags=re.M)
            data = re.sub(rb"^#!\s*/usr/bin/env\s+(?:ba)?sh\b", f"#!{PREFIX}/bin/bash".encode(), data, flags=re.M)
            data = re.sub(rb"^#!\s*/usr/bin/perl\b", f"#!{PREFIX}/bin/perl".encode(), data, flags=re.M)
            for bad in (STAGE1.encode(), DEPS.encode(), WORK.encode()):
                data = data.replace(bad, PREFIX.encode())
            if data != orig:
                open(fp, "wb").write(data)
    verify(name, root)

def verify(name, root):
    readelf = f"{NDK}/llvm-readelf"
    total = 0; elfs = []
    for dp, dn, fn in os.walk(root):
        for f in fn:
            fp = os.path.join(dp, f)
            if os.path.islink(fp): continue
            data = open(fp, "rb").read()
            total += len(data)
            if b"com.termux" in data:
                raise SystemExit(f"{name}: com.termux string in {fp}")
            if b"/home/hatch" in data:
                raise SystemExit(f"{name}: build path string in {fp}")
            if data[:4] == b"\x7fELF":
                out = subprocess.run([readelf, "-h", "-l", "-d", fp],
                                     capture_output=True, text=True).stdout
                rel = os.path.relpath(fp, root)
                machine = re.search(r"Machine:\s*(.+)", out).group(1).strip()
                interp = re.search(r"interpreter: ([^\]]+)\]", out)
                needed = re.findall(r"Shared library: \[([^\]]+)\]", out)
                runpath = re.search(r"Library runpath: \[([^\]]*)\]", out)
                elfs.append((rel, machine, interp.group(1) if interp else "-",
                             ",".join(needed), runpath.group(1) if runpath else "-"))
                if "AArch64" not in machine:
                    raise SystemExit(f"{name}: {rel} machine {machine}")
                if interp and interp.group(1) != "/system/bin/linker64":
                    raise SystemExit(f"{name}: {rel} interp {interp.group(1)}")
                if runpath and runpath.group(1) != f"{PREFIX}/lib":
                    raise SystemExit(f"{name}: {rel} runpath {runpath.group(1)}")
    print(f"== {name} stage bytes={total} files={sum(len(fn) for _,_,fn in os.walk(root))}")
    for e in elfs: print("   ELF", *e)
    return total

def write_def(name):
    p = PKGS[name]
    d = {"arch": "arm64", "depends": p["depends"], "description": p["desc"],
         "name": name, "payloadRoot": f"../stage/{name}/usr",
         "proof": p["proof"], "proofExpect": p["expect"], "version": p["ver"]}
    if name in ("bzip2", "xz"):
        d["replaces"] = "busybox"
    with open(f"{REPO}/defs/{name}.json", "w") as f:
        json.dump(d, f, indent=2, sort_keys=True); f.write("\n")
    print(f"def written {name} {p['ver']} proof={p['proof']!r} expect={p['expect']!r}")

# ---------------------------------------------------------------- builders
def build_bzip2():
    src, _ = extract("bzip2")
    run(["make", "-f", "Makefile-libbz2_so", f"CC={CC}",
         "CFLAGS=-O2 -fPIC -D_FILE_OFFSET_BITS=64"], src, "bzip2")
    # link the tool against the just built shared lib; catalog libbz2 ships
    # the same soname libbz2.so.1.0, so the library itself is not staged.
    run([CC, "-O2", "-D_FILE_OFFSET_BITS=64", "-o", "bzip2", "bzip2.c",
         "./libbz2.so.1.0.8", f"-Wl,-rpath,{PREFIX}/lib", "-Wl,--enable-new-dtags"], src, "bzip2")
    run([CC, "-O2", "-D_FILE_OFFSET_BITS=64", "-o", "bzip2recover", "bzip2recover.c"], src, "bzip2")
    root = stage_root("bzip2")
    put(root, "bin/bzip2", f"{src}/bzip2", 0o755)
    put(root, "bin/bzip2recover", f"{src}/bzip2recover", 0o755)
    for a in ("bunzip2", "bzcat"): link(root, f"bin/{a}", "bzip2")
    for s in ("bzgrep", "bzmore", "bzdiff"):
        put(root, f"bin/{s}", f"{src}/{s}", 0o755)
    link(root, "bin/bzegrep", "bzgrep"); link(root, "bin/bzfgrep", "bzgrep")
    link(root, "bin/bzless", "bzmore"); link(root, "bin/bzcmp", "bzdiff")
    put(root, "include/bzlib.h", f"{src}/bzlib.h")
    for m in os.listdir(src):
        if m.endswith(".1"): put(root, f"share/man/man1/{m}", f"{src}/{m}")
    doc(root, "bzip2", src, ["LICENSE", "README"])
    finalize("bzip2", root); write_def("bzip2")

def autotools(name, args, cache=None):
    src, _ = extract(name)
    run(["./configure", "--host=aarch64-linux-android", f"--prefix={PREFIX}"]
        + args + (cache or []), src, name)
    run(["make", "-j4"], src, name)
    destdir = f"{BUILD}/{name}-install"
    if os.path.exists(destdir): shutil.rmtree(destdir)
    run(["make", "install", f"DESTDIR={destdir}"], src, name)
    return src, install_tree(name, destdir)

def build_xz():
    # Sandbox must stay off: Landlock syscalls are killed by the
    # Android app seccomp filter, so xz --version died silently.
    src, root = autotools("xz", ["--disable-nls", "--disable-doc",
                                 "--enable-sandbox=no",
                                 "--enable-shared", "--disable-static"])
    # liblzma itself is the existing catalog package; keep tools, headers, pc.
    for f in os.listdir(f"{root}/lib"):
        if f.startswith("liblzma.so"): os.remove(f"{root}/lib/{f}")
    doc(root, "xz", src, ["COPYING", "COPYING.0BSD", "README", "AUTHORS"])
    finalize("xz", root); write_def("xz")

def build_pcre2():
    src, root = autotools("pcre2", [
        "--disable-jit", "--enable-unicode", "--enable-pcre2-16",
        "--enable-pcre2-32", "--enable-pcre2grep-libz",
        "--enable-pcre2grep-libbz2", "--disable-static"])
    doc(root, "pcre2", src, ["LICENCE.md", "COPYING", "README", "AUTHORS.md"])
    finalize("pcre2", root); write_def("pcre2")

def build_lua():
    src, _ = extract("lua"); s = f"{src}/src"
    core = "lapi lcode lctype ldebug ldo ldump lfunc lgc llex lmem lobject lopcodes lparser lstate lstring ltable ltm lundump lvm lzio".split()
    lib = "lauxlib lbaselib lcorolib ldblib liolib lmathlib loadlib loslib lstrlib ltablib lutf8lib linit".split()
    defs = ["-DLUA_USE_POSIX", "-DLUA_USE_DLOPEN",
            f'-DLUA_ROOT="{PREFIX}/"',
            f'-DLUA_LDIR="{PREFIX}/share/lua/5.4/"',
            f'-DLUA_CDIR="{PREFIX}/lib/lua/5.4/"']
    objs = []
    for m in core + lib:
        o = f"{s}/{m}.o"; objs.append(o)
        run([CC, "-O2", "-fPIC", "-std=gnu99", *defs, "-c", f"{s}/{m}.c", "-o", o], s, "lua")
    run([CC, "-shared", "-o", f"{s}/liblua.so", *objs,
         "-Wl,-soname,liblua.so", f"-Wl,-rpath,{PREFIX}/lib",
         "-Wl,--enable-new-dtags", "-lm", "-ldl"], s, "lua")
    run([f"{NDK}/llvm-ar", "rcs", f"{s}/liblua.a", *objs], s, "lua")
    run([CC, "-O2", *defs, "-o", f"{s}/lua", f"{s}/lua.c",
         f"-L{s}", "-llua", f"-Wl,-rpath,{PREFIX}/lib",
         "-Wl,--enable-new-dtags", "-lm", "-ldl"], s, "lua")
    run([CC, "-O2", *defs, "-o", f"{s}/luac", f"{s}/luac.c", *objs, "-lm", "-ldl"], s, "lua")
    root = stage_root("lua")
    put(root, "bin/lua", f"{s}/lua", 0o755)
    put(root, "bin/luac", f"{s}/luac", 0o755)
    put(root, "lib/liblua.so", f"{s}/liblua.so", 0o755)
    put(root, "lib/liblua.a", f"{s}/liblua.a")
    for h in ("lua.h", "luaconf.h", "lualib.h", "lauxlib.h", "lua.hpp"):
        put(root, f"include/{h}", f"{s}/{h}")
    put(root, "share/man/man1/lua.1", f"{src}/doc/lua.1")
    put(root, "share/man/man1/luac.1", f"{src}/doc/luac.1")
    doc(root, "lua", src, ["README", "doc/readme.html"])
    finalize("lua", root); write_def("lua")

def build_nginx():
    src, _ = extract("nginx")
    pcre_src, _ = extract("pcre2")   # static pcre2 inside nginx, no extra dep
    args = ["./configure",
        f"--prefix={PREFIX}/share/nginx",
        f"--sbin-path={PREFIX}/bin/nginx",
        f"--conf-path={PREFIX}/etc/nginx/nginx.conf",
        f"--pid-path={PREFIX}/var/run/nginx.pid",
        f"--lock-path={PREFIX}/var/run/nginx.lock",
        f"--error-log-path={PREFIX}/var/log/nginx/error.log",
        f"--http-log-path={PREFIX}/var/log/nginx/access.log",
        f"--http-client-body-temp-path={PREFIX}/var/tmp/nginx/client_body",
        f"--http-proxy-temp-path={PREFIX}/var/tmp/nginx/proxy",
        f"--http-fastcgi-temp-path={PREFIX}/var/tmp/nginx/fastcgi",
        f"--http-uwsgi-temp-path={PREFIX}/var/tmp/nginx/uwsgi",
        f"--http-scgi-temp-path={PREFIX}/var/tmp/nginx/scgi",
        f"--modules-path={PREFIX}/lib/nginx/modules",
        "--crossbuild=Linux::aarch64",
        f"--with-cc={CC}", f"--with-cpp={CXX} -E",
        f"--with-cc-opt=-O2 -I{STAGE1}/include -Wno-unused-command-line-argument",
        f"--with-ld-opt=-L{STAGE1}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
        f"--with-pcre={pcre_src}",
        "--with-http_ssl_module", "--with-http_v2_module",
        "--with-http_gzip_static_module", "--with-http_stub_status_module",
        "--with-http_realip_module", "--with-http_auth_request_module",
        "--with-http_slice_module", "--with-http_dav_module",
        "--with-stream", "--with-stream_ssl_module",
        "--with-stream_realip_module", "--without-mail_pop3_module",
        "--without-mail_imap_module", "--without-mail_smtp_module",
    ]
    # Cross compile patches: nginx configure otherwise runs target test
    # programs (Exec format error on the x86_64 host). Compile only tests
    # plus known aarch64 LP64 type sizes. Bionic has no sys_nerr (nginx
    # falls back to scanning strerror) and its shmget is a stub, so the
    # SysV shm define is dropped after configure and shared zones use
    # mmap MAP_ANON instead.
    for rel in ("auto/cc/name", "auto/cc/conf", "auto/os/linux",
                "auto/unix", "auto/lib/libatomic/conf"):
        p = os.path.join(src, rel); s = open(p).read()
        s = s.replace("ngx_feature_run=yes", "ngx_feature_run=no")
        s = s.replace("ngx_feature_run=value", "ngx_feature_run=no")
        open(p, "w").write(s)
    p = os.path.join(src, "auto/lib/pcre/make"); s = open(p).read()
    s = s.replace("./configure --disable-shared",
                  "./configure --host=aarch64-linux-android --disable-shared --disable-jit")
    open(p, "w").write(s)
    p = os.path.join(src, "auto/types/sizeof"); s = open(p).read()
    s = s.replace('ngx_size=`$NGX_AUTOTEST`',
                  'case $ngx_type in int) ngx_size=4;; *) ngx_size=8;; esac')
    open(p, "w").write(s)
    # bionic glob()/globfree() arrived in API 28; we target API 26, so
    # weak link them: wildcard include works on API 28+ and errors cleanly
    # on older devices instead of failing to load.
    p = os.path.join(src, "src/os/unix/ngx_files.c"); s = open(p).read()
    s = s.replace("#include <ngx_config.h>\n#include <ngx_core.h>\n",
        "#include <ngx_config.h>\n#include <ngx_core.h>\n\n"
        "#if defined(__ANDROID__)\n"
        "int glob(const char *, int, int (*)(const char *, int), glob_t *)\n"
        "    __attribute__((weak));\n"
        "void globfree(glob_t *) __attribute__((weak));\n"
        "#endif\n")
    s = s.replace("    n = glob((char *) gl->pattern, 0, NULL, &gl->pglob);",
        "#if defined(__ANDROID__)\n    if (glob == NULL) {\n        return NGX_ERROR;\n    }\n#endif\n"
        "    n = glob((char *) gl->pattern, 0, NULL, &gl->pglob);")
    s = s.replace("    globfree(&gl->pglob);",
        "#if defined(__ANDROID__)\n    if (globfree != NULL)\n#endif\n"
        "    globfree(&gl->pglob);")
    open(p, "w").write(s)
    # bionic defines EPOLLIN/EPOLLOUT with a (__poll_t) cast, which is not
    # valid in nginx's preprocessor comparisons. With epoll, NGX_READ_EVENT
    # is (EPOLLIN|EPOLLRDHUP) and NGX_WRITE_EVENT is EPOLLOUT by
    # construction, so both guarded assignments are dead.
    p = os.path.join(src, "src/event/modules/ngx_epoll_module.c"); s = open(p).read()
    s = s.replace("#if (NGX_READ_EVENT != EPOLLIN|EPOLLRDHUP)", "#if 0 /* bionic EPOLLIN cast */")
    s = s.replace("#if (NGX_WRITE_EVENT != EPOLLOUT)", "#if 0 /* bionic EPOLLOUT cast */")
    open(p, "w").write(s)
    clean = dict(CFLAGS="", CXXFLAGS="", CPPFLAGS="", LDFLAGS="")
    run(args, src, "nginx", clean)
    p = os.path.join(src, "objs/ngx_auto_config.h"); s = open(p).read()
    s = s.replace("#define NGX_HAVE_SYSVSHM  1", "/* NGX_HAVE_SYSVSHM disabled: bionic shmget stub */")
    open(p, "w").write(s)
    run(["make", "-j4"], src, "nginx", clean)
    destdir = f"{BUILD}/nginx-install"
    if os.path.exists(destdir): shutil.rmtree(destdir)
    run(["make", "install", f"DESTDIR={destdir}"], src, "nginx")
    root = install_tree("nginx", destdir)
    # staged config with absolute prefix paths, unprivileged friendly
    conf = f"""# nginx for the AGT native prefix. Run: nginx -t && nginx
worker_processes  1;
pid               {PREFIX}/var/run/nginx.pid;
error_log         {PREFIX}/var/log/nginx/error.log warn;
events {{
    worker_connections  256;
}}
http {{
    include       {PREFIX}/etc/nginx/mime.types;
    default_type  application/octet-stream;
    access_log    {PREFIX}/var/log/nginx/access.log;
    sendfile      on;
    keepalive_timeout  65;
    client_body_temp_path {PREFIX}/var/tmp/nginx/client_body;
    proxy_temp_path       {PREFIX}/var/tmp/nginx/proxy;
    fastcgi_temp_path     {PREFIX}/var/tmp/nginx/fastcgi;
    uwsgi_temp_path       {PREFIX}/var/tmp/nginx/uwsgi;
    scgi_temp_path        {PREFIX}/var/tmp/nginx/scgi;
    server {{
        listen       8080;
        server_name  localhost;
        location / {{
            root   {PREFIX}/share/nginx/html;
            index  index.html index.htm;
        }}
        error_page   500 502 503 504  /50x.html;
        location = /50x.html {{
            root   {PREFIX}/share/nginx/html;
        }}
    }}
}}
"""
    os.makedirs(f"{root}/etc/nginx", exist_ok=True)
    open(f"{root}/etc/nginx/nginx.conf", "w").write(conf)
    for d in ("var/log/nginx", "var/run", "var/tmp/nginx"):
        os.makedirs(f"{root}/{d}", exist_ok=True)
        open(f"{root}/{d}/.keep", "w").write("")
    doc(root, "nginx", src, ["LICENSE", "README"])
    finalize("nginx", root); write_def("nginx")

def build_redis():
    src, _ = extract("redis")
    # bionic has no pthread_cancel/setcancelstate. Redis only uses them on
    # crash report kill paths (debug.c killIOThreads/killBioThreads), never
    # in normal operation or shutdown, so a stub that reports failure and
    # skips the join is safe there.
    p = os.path.join(src, "src/server.h"); s = open(p).read()
    s = s.replace("#include <pthread.h>\n",
        "#include <pthread.h>\n#ifdef __ANDROID__\n"
        "static inline int pthread_cancel(pthread_t thread) "
        "{ (void)thread; return 1; }\n#endif\n", 1)
    open(p, "w").write(s)
    p = os.path.join(src, "src/server.c"); s = open(p).read()
    s = s.replace("void makeThreadKillable(void) {\n"
                  "    pthread_setcancelstate(PTHREAD_CANCEL_ENABLE, NULL);\n"
                  "    pthread_setcanceltype(PTHREAD_CANCEL_ASYNCHRONOUS, NULL);\n}",
        "void makeThreadKillable(void) {\n#ifndef __ANDROID__\n"
        "    pthread_setcancelstate(PTHREAD_CANCEL_ENABLE, NULL);\n"
        "    pthread_setcanceltype(PTHREAD_CANCEL_ASYNCHRONOUS, NULL);\n#endif\n}")
    open(p, "w").write(s)
    # bionic glob()/globfree() arrived in API 28; we target API 26, so
    # weak link them like nginx above: wildcard config include works
    # where the platform provides glob and is skipped cleanly where it
    # does not, instead of failing to load. The declarations in
    # glob.h are guarded to API 28+, so declare the weak forms here.
    p = os.path.join(src, "src/config.c"); s = open(p).read()
    s = s.replace("#include <glob.h>\n",
        "#include <glob.h>\n#ifdef __ANDROID__\n"
        "int glob(const char *, int, int (*)(const char *, int), glob_t *)\n"
        "    __attribute__((weak));\n"
        "void globfree(glob_t *) __attribute__((weak));\n"
        "#endif\n", 1)
    s = s.replace("if (glob(filename, 0, NULL, &globbuf) == 0) {",
        "if (glob != NULL && glob(filename, 0, NULL, &globbuf) == 0) {", 1)
    s = s.replace("                globfree(&globbuf);",
        "                if (globfree != NULL) globfree(&globbuf);", 1)
    open(p, "w").write(s)
    # program_invocation_name/short_name are glibc only; bionic has
    # neither. The argv/environ title rewrite still works without
    # repointing those two glibc globals.
    p = os.path.join(src, "src/setproctitle.c"); s = open(p).read()
    s = s.replace("#if __linux__\n\tif (!(tmp = strdup(program_invocation_name)))",
                  "#if defined(__linux__) && !defined(__ANDROID__)\n"
                  "\tif (!(tmp = strdup(program_invocation_name)))", 1)
    open(p, "w").write(s)
    # bionic has no librt; the realtime functions live in libc.
    p = os.path.join(src, "src/Makefile"); s = open(p).read()
    s = s.replace("FINAL_LIBS+=-ldl -pthread -lrt",
                  "FINAL_LIBS+=-ldl -pthread", 1)
    open(p, "w").write(s)
    extra = dict(OPENSSL_PREFIX=PREFIX)
    run(["make", "-j4", f"CC={CC}", f"CXX={CXX}", f"AR={NDK}/llvm-ar",
         f"RANLIB={NDK}/llvm-ranlib", "MALLOC=libc", "BUILD_TLS=yes",
         f"OPENSSL_PREFIX={PREFIX}", "USE_SYSTEMD=no"], src, "redis", extra)
    root = stage_root("redis")
    for b in ("redis-server", "redis-cli", "redis-benchmark"):
        put(root, f"bin/{b}", f"{src}/src/{b}", 0o755)
    for a in ("redis-sentinel", "redis-check-rdb", "redis-check-aof"):
        link(root, f"bin/{a}", "redis-server")
    conf = open(f"{src}/redis.conf").read()
    conf = re.sub(r"(?m)^dir .*$", f"dir {PREFIX}/var/lib/redis", conf)
    conf = re.sub(r"(?m)^pidfile .*$", f"pidfile {PREFIX}/var/run/redis/redis.pid", conf)
    conf = re.sub(r"(?m)^logfile .*$", 'logfile ""', conf)
    conf = re.sub(r"(?m)^daemonize .*$", "daemonize no", conf)
    os.makedirs(f"{root}/etc/redis", exist_ok=True)
    open(f"{root}/etc/redis/redis.conf", "w").write(conf)
    for d in ("var/lib/redis", "var/run/redis", "var/log/redis"):
        os.makedirs(f"{root}/{d}", exist_ok=True)
        open(f"{root}/{d}/.keep", "w").write("")
    doc(root, "redis", src, ["LICENSE.txt", "COPYING", "README.md"])
    finalize("redis", root); write_def("redis")

def build_rust(name, binname, man, completions, licenses, cargo_args=None):
    src, _ = extract(name)
    cargo = f"{HOME}/.cargo/bin/cargo"
    extra = {
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER": CC,
        "CC_aarch64_linux_android": CC, "CXX_aarch64_linux_android": CXX,
        "AR_aarch64_linux_android": f"{NDK}/llvm-ar",
        "RUSTFLAGS": f"-C link-arg=-Wl,-rpath,{PREFIX}/lib -C link-arg=-Wl,--enable-new-dtags",
        "CARGO_TERM_COLOR": "never",
        # Upstream rust-toolchain pins (eza pins 1.90) auto install a
        # toolchain without the aarch64-linux-android target. The host
        # stable toolchain carries the target, so pin to it.
        "RUSTUP_TOOLCHAIN": "stable",
    }
    run([cargo, "build", "--release", "--locked", "--target", "aarch64-linux-android"]
        + (cargo_args or []), src, name, extra)
    root = stage_root(name)
    put(root, f"bin/{binname}",
        f"{src}/target/aarch64-linux-android/release/{binname}", 0o755)
    if man and os.path.isfile(f"{src}/{man}"):
        put(root, f"share/man/man1/{binname}.1", f"{src}/{man}")
    for rel, dst in completions:
        if os.path.isfile(f"{src}/{rel}"): put(root, dst, f"{src}/{rel}")
    doc(root, name, src, licenses)
    finalize(name, root); write_def(name)

def toolchain_file(path):
    sysroot = (f"{HOME}/workspace/android-sdk/ndk/28.2.13676358/toolchains/"
               "llvm/prebuilt/linux-x86_64/sysroot")
    open(path, "w").write(f"""
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR aarch64)
set(CMAKE_C_COMPILER {CC})
set(CMAKE_CXX_COMPILER {CXX})
set(CMAKE_SYSROOT {sysroot})
set(CMAKE_FIND_ROOT_PATH {STAGE1} {DEPS} {sysroot})
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE ONLY)
""")
    return path

def build_bind_tools():
    # libuv and liburcu are hard BIND requirements and are not catalog
    # packages, so build them static into scratch and link them into
    # libisc. Only the DNS tools and the BIND shared libraries stage.
    deps = f"{WORK}/bind-deps/usr"
    if os.path.exists(f"{WORK}/bind-deps"): shutil.rmtree(f"{WORK}/bind-deps")
    os.makedirs(f"{deps}/lib/pkgconfig")
    tc = toolchain_file(f"{BUILD}/agt-toolchain.cmake")
    uv = extract_aux("libuv")
    # libuv disables posix_spawn at runtime on Android but still
    # compiles the calls, and bionic only declares them from API 28.
    # Weak declare them so API 26 links and loads; the fork path runs.
    p = os.path.join(uv, "src/unix/process.c"); s = open(p).read()
    s = s.replace("#include <spawn.h>\n",
        "#include <spawn.h>\n#ifdef __ANDROID__\n"
        "int posix_spawn(pid_t *, const char *, const posix_spawn_file_actions_t *,\n"
        "                const posix_spawnattr_t *, char *const *, char *const *)\n"
        "    __attribute__((weak));\n"
        "int posix_spawnattr_init(posix_spawnattr_t *) __attribute__((weak));\n"
        "int posix_spawnattr_destroy(posix_spawnattr_t *) __attribute__((weak));\n"
        "int posix_spawnattr_setflags(posix_spawnattr_t *, short) __attribute__((weak));\n"
        "int posix_spawnattr_setsigdefault(posix_spawnattr_t *, const sigset_t *)\n"
        "    __attribute__((weak));\n"
        "int posix_spawnattr_setsigmask(posix_spawnattr_t *, const sigset_t *)\n"
        "    __attribute__((weak));\n"
        "int posix_spawn_file_actions_init(posix_spawn_file_actions_t *)\n"
        "    __attribute__((weak));\n"
        "int posix_spawn_file_actions_destroy(posix_spawn_file_actions_t *)\n"
        "    __attribute__((weak));\n"
        "int posix_spawn_file_actions_adddup2(posix_spawn_file_actions_t *, int, int)\n"
        "    __attribute__((weak));\n"
        "int posix_spawn_file_actions_addopen(posix_spawn_file_actions_t *, int,\n"
        "                                     const char *, int, mode_t)\n"
        "    __attribute__((weak));\n"
        "int posix_spawn_file_actions_addclose(posix_spawn_file_actions_t *, int)\n"
        "    __attribute__((weak));\n"
        "#endif\n", 1)
    open(p, "w").write(s)
    if os.path.exists(f"{BUILD}/libuv-build"):
        shutil.rmtree(f"{BUILD}/libuv-build")
    run(["cmake", "-S", uv, "-B", f"{BUILD}/libuv-build",
         f"-DCMAKE_TOOLCHAIN_FILE={tc}", "-DCMAKE_BUILD_TYPE=Release",
         f"-DCMAKE_INSTALL_PREFIX={deps}", "-DBUILD_TESTING=OFF",
         "-DLIBUV_BUILD_SHARED=OFF"], BUILD, "bind-tools")
    run(["cmake", "--build", f"{BUILD}/libuv-build", "-j4"], BUILD, "bind-tools")
    run(["cmake", "--install", f"{BUILD}/libuv-build"], BUILD, "bind-tools")
    urcu = extract_aux("liburcu")
    run(["./configure", "--host=aarch64-linux-android", f"--prefix={deps}",
         "--disable-shared", "--enable-static"], urcu, "bind-tools")
    run(["make", "-j4"], urcu, "bind-tools")
    run(["make", "install"], urcu, "bind-tools")
    src, _ = extract("bind-tools")
    # BIND configure hard requires libcap for every *-linux* host.
    # Android bionic has no libcap and the staged tools (dig, host,
    # nslookup, delv, nsupdate) never drop capabilities; only named
    # uses it, and named is not staged. Skip the libcap check for
    # the android triplet by narrowing that one case pattern.
    p = os.path.join(src, "configure"); s = open(p).read()
    s = s.replace("*-linux*) :\n\npkg_failed=no",
                  "*-linux-gnu*|*-linux-musl*) :\n\npkg_failed=no", 1)
    open(p, "w").write(s)
    # bionic declares glob and globfree only from API 28. Weak declare
    # them and fall back to a small local expansion for config include
    # patterns on API 26: literal paths and one wildcard basename.
    p = os.path.join(src, "lib/isccfg/parser.c"); s = open(p).read()
    s = s.replace("#include <isccfg/log.h>\n",
        "#include <isccfg/log.h>\n"
        "#ifdef __ANDROID__\n"
        "#include <dirent.h>\n#include <fnmatch.h>\n#include <sys/stat.h>\n"
        "int glob(const char *, int, int (*)(const char *, int), glob_t *)\n"
        "    __attribute__((weak));\n"
        "void globfree(glob_t *) __attribute__((weak));\n"
        "static char *agt_dup(const char *a, const char *b) {\n"
        "    size_t la = strlen(a), lb = b ? strlen(b) : 0;\n"
        "    char *r = malloc(la + lb + 2);\n"
        "    if (r == NULL) return NULL;\n"
        "    memcpy(r, a, la);\n"
        "    if (b != NULL) { r[la] = '/'; memcpy(r + la + 1, b, lb + 1); }\n"
        "    else r[la] = '\\0';\n"
        "    return r;\n"
        "}\n"
        "static int agt_cmp(const void *a, const void *b) {\n"
        "    return strcmp(*(char *const *)a, *(char *const *)b);\n"
        "}\n"
        "static void agt_globfree_fallback(glob_t *g) {\n"
        "    if (g->gl_pathv != NULL) {\n"
        "        for (size_t i = 0; i < g->gl_pathc; i++) free(g->gl_pathv[i]);\n"
        "        free(g->gl_pathv);\n"
        "    }\n"
        "    g->gl_pathv = NULL; g->gl_pathc = 0;\n"
        "}\n"
        "static int agt_glob_fallback(const char *pattern, glob_t *g) {\n"
        "    memset(g, 0, sizeof(*g));\n"
        "    if (strpbrk(pattern, \"*?[\") == NULL) {\n"
        "        struct stat st;\n"
        "        if (stat(pattern, &st) != 0) return GLOB_NOMATCH;\n"
        "        g->gl_pathv = calloc(2, sizeof(char *));\n"
        "        if (g->gl_pathv == NULL) return GLOB_NOSPACE;\n"
        "        g->gl_pathv[0] = agt_dup(pattern, NULL);\n"
        "        if (g->gl_pathv[0] == NULL) return GLOB_NOSPACE;\n"
        "        g->gl_pathc = 1;\n"
        "        return 0;\n"
        "    }\n"
        "    const char *slash = strrchr(pattern, '/');\n"
        "    char dir[4096];\n"
        "    const char *base = pattern;\n"
        "    if (slash != NULL) {\n"
        "        size_t dl = (size_t)(slash - pattern);\n"
        "        if (dl == 0) dl = 1;\n"
        "        if (dl >= sizeof(dir)) return GLOB_NOMATCH;\n"
        "        memcpy(dir, pattern, dl); dir[dl] = '\\0';\n"
        "        if (strpbrk(dir, \"*?[\") != NULL) return GLOB_NOMATCH;\n"
        "        base = slash + 1;\n"
        "    } else {\n"
        "        strcpy(dir, \".\");\n"
        "    }\n"
        "    DIR *d = opendir(dir);\n"
        "    if (d == NULL) return GLOB_NOMATCH;\n"
        "    size_t cap = 0;\n"
        "    struct dirent *e;\n"
        "    while ((e = readdir(d)) != NULL) {\n"
        "        if (fnmatch(base, e->d_name, 0) != 0) continue;\n"
        "        if (g->gl_pathc + 2 > cap) {\n"
        "            cap = cap ? cap * 2 : 16;\n"
        "            char **nv = realloc(g->gl_pathv, cap * sizeof(char *));\n"
        "            if (nv == NULL) { closedir(d); return GLOB_NOSPACE; }\n"
        "            g->gl_pathv = nv;\n"
        "        }\n"
        "        g->gl_pathv[g->gl_pathc] = (slash != NULL)\n"
        "            ? agt_dup(dir, e->d_name) : agt_dup(e->d_name, NULL);\n"
        "        if (g->gl_pathv[g->gl_pathc] == NULL) {\n"
        "            closedir(d); return GLOB_NOSPACE;\n"
        "        }\n"
        "        g->gl_pathc++;\n"
        "        g->gl_pathv[g->gl_pathc] = NULL;\n"
        "    }\n"
        "    closedir(d);\n"
        "    if (g->gl_pathc == 0) return GLOB_NOMATCH;\n"
        "    qsort(g->gl_pathv, g->gl_pathc, sizeof(char *), agt_cmp);\n"
        "    return 0;\n"
        "}\n"
        "#endif\n", 1)
    s = s.replace(
        "\t\t\trc = glob(cfg_obj_asstring(includename), GLOB_ERR, NULL,\n"
        "\t\t\t\t  &g);",
        "#ifdef __ANDROID__\n"
        "\t\t\trc = (glob != NULL)\n"
        "\t\t\t\t? glob(cfg_obj_asstring(includename), GLOB_ERR,\n"
        "\t\t\t\t       NULL, &g)\n"
        "\t\t\t\t: agt_glob_fallback(cfg_obj_asstring(includename),\n"
        "\t\t\t\t\t\t    &g);\n"
        "#else\n"
        "\t\t\trc = glob(cfg_obj_asstring(includename), GLOB_ERR, NULL,\n"
        "\t\t\t\t  &g);\n"
        "#endif", 1)
    s = s.replace("\t\t\tglobfree(&g);",
        "#ifdef __ANDROID__\n"
        "\t\t\tif (globfree != NULL) globfree(&g);\n"
        "\t\t\telse agt_globfree_fallback(&g);\n"
        "#else\n"
        "\t\t\tglobfree(&g);\n"
        "#endif", 1)
    open(p, "w").write(s)
    extra = dict(
        CFLAGS=f"-O2 -fPIC -I{deps}/include -I{STAGE1}/include -I{DEPS}/include -Wno-unused-command-line-argument",
        CPPFLAGS=f"-I{deps}/include -I{STAGE1}/include -I{DEPS}/include",
        LDFLAGS=f"-L{deps}/lib -L{STAGE1}/lib -L{DEPS}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
        PKG_CONFIG_LIBDIR=f"{deps}/lib/pkgconfig:{STAGE1}/lib/pkgconfig:{DEPS}/lib/pkgconfig",
        PKG_CONFIG_PATH=f"{deps}/lib/pkgconfig:{STAGE1}/lib/pkgconfig:{DEPS}/lib/pkgconfig",
        PKG_CONFIG_SYSROOT_DIR="",
        # libuv cmake installs only libuv-static.pc whose Libs line
        # carries -lrt, absent on bionic. Name the static archive and
        # the real bionic libs directly. Same for liburcu static.
        LIBUV_CFLAGS=f"-I{deps}/include",
        LIBUV_LIBS=f"-L{deps}/lib -l:libuv.a -ldl -lm",
        LIBURCU_CFLAGS=f"-I{deps}/include",
        LIBURCU_LIBS=(f"-L{deps}/lib -l:liburcu.a -l:liburcu-cds.a "
                      f"-l:liburcu-common.a -ldl"),
    )
    run(["./configure", "--host=aarch64-linux-android", f"--prefix={PREFIX}",
         f"--sysconfdir={PREFIX}/etc/bind", f"--localstatedir={PREFIX}/var",
         f"--with-openssl={STAGE1}", "--without-zlib",
         "--disable-doh", "--disable-geoip",
         "--without-libxml2", "--without-json-c", "--without-lmdb",
         "--without-libidn2", "--without-readline", "--without-jemalloc",
         "--without-gssapi", "--enable-year2038",
         "--disable-developer"], src, "bind-tools", extra)
    run(["make", "-j4"], src, "bind-tools", extra)
    destdir = f"{BUILD}/bind-tools-install"
    if os.path.exists(destdir): shutil.rmtree(destdir)
    run(["make", "install", f"DESTDIR={destdir}"], src, "bind-tools", extra)
    installed = destdir + PREFIX
    root = stage_root("bind-tools")
    for b in ("dig", "host", "nslookup", "delv", "nsupdate"):
        put(root, f"bin/{b}", f"{installed}/bin/{b}", 0o755)
        man = f"{installed}/share/man/man1/{b}.1"
        if os.path.isfile(man):
            put(root, f"share/man/man1/{b}.1", man)
    for f in sorted(os.listdir(f"{installed}/lib")):
        if f.startswith("lib") and ".so" in f and not f.startswith("libnamed"):
            srcf = f"{installed}/lib/{f}"
            if os.path.islink(srcf):
                link(root, f"lib/{f}", os.readlink(srcf))
            else:
                put(root, f"lib/{f}", srcf, 0o755)
    doc(root, "bind-tools", src, ["COPYRIGHT", "LICENSE", "README.md"])
    finalize("bind-tools", root); write_def("bind-tools")

def build_cmake():
    src, _ = extract("cmake")
    # Bundled libarchive includes android_lf.h on Android but CMake
    # does not ship that header. Bionic API 26 already has 64 bit
    # off_t and the large file calls, so the shim is not needed.
    p = os.path.join(src, "Utilities/cmlibarchive/libarchive/archive.h")
    s = open(p).read()
    s = s.replace("#if defined(__LIBARCHIVE_BUILD) && defined(__ANDROID__)\n"
                  "#include \"android_lf.h\"",
                  "#if 0 /* android_lf.h not shipped, bionic API 26 is LFS */\n"
                  "#include \"android_lf.h\"", 1)
    open(p, "w").write(s)
    # archive_entry.h includes it unguarded on Android. Provide the
    # header as a plain large file include set; bionic API 26 needs
    # no symbol remapping.
    with open(os.path.join(src, "Utilities/cmlibarchive/libarchive",
                           "android_lf.h"), "w") as f:
        f.write("#ifndef AGT_ANDROID_LF_H\n#define AGT_ANDROID_LF_H\n"
                "#include <sys/types.h>\n#include <unistd.h>\n"
                "#include <fcntl.h>\n#endif\n")
    # Bundled libuv calls pthread_setaffinity_np on Linux; bionic has
    # sched_setaffinity instead.
    p = os.path.join(src, "Utilities/cmlibuv/src/unix/process.c")
    s = open(p).read()
    s = s.replace(
        "    r = -pthread_setaffinity_np(pthread_self(), sizeof(cpuset), &cpuset);",
        "#ifdef __ANDROID__\n"
        "    r = sched_setaffinity(0, sizeof(cpuset), &cpuset) ? -errno : 0;\n"
        "#else\n"
        "    r = -pthread_setaffinity_np(pthread_self(), sizeof(cpuset), &cpuset);\n"
        "#endif", 1)
    open(p, "w").write(s)
    # Same affinity gap in CMake own processor detection.
    p = os.path.join(src, "Source/cmAffinity.cxx"); s = open(p).read()
    s = s.replace(
        "    if (pthread_getaffinity_np(pthread_self(), sizeof(cpuset), &cpuset) == 0) {",
        "#    ifdef __ANDROID__\n"
        "    if (sched_getaffinity(0, sizeof(cpuset), &cpuset) == 0) {\n"
        "#    else\n"
        "    if (pthread_getaffinity_np(pthread_self(), sizeof(cpuset), &cpuset) == 0) {\n"
        "#    endif", 1)
    open(p, "w").write(s)
    # Bundled libuv Linux branch links rt; bionic keeps the realtime
    # calls in libc and ships no librt.
    p = os.path.join(src, "Utilities/cmlibuv/CMakeLists.txt")
    s = open(p).read()
    s = s.replace("list(APPEND uv_libraries dl rt)",
                  "list(APPEND uv_libraries dl) # bionic: no librt", 1)
    # internal.h redirects pthread_sigmask to uv__pthread_sigmask on
    # Android, but the file defining it is in no source list here.
    s = s.replace("    src/unix/linux-syscalls.h\n"
                  "    src/unix/procfs-exepath.c\n",
                  "    src/unix/linux-syscalls.h\n"
                  "    src/unix/procfs-exepath.c\n"
                  "    src/unix/pthread-fixes.c\n", 1)
    open(p, "w").write(s)
    tc = toolchain_file(f"{BUILD}/agt-toolchain.cmake")
    build = f"{BUILD}/cmake-build"
    if os.path.exists(build): shutil.rmtree(build)
    extra = dict(
        CFLAGS=f"-O2 -fPIC -I{STAGE1}/include -I{DEPS}/include",
        CXXFLAGS=f"-O2 -fPIC -I{STAGE1}/include -I{DEPS}/include",
        LDFLAGS=f"-L{STAGE1}/lib -L{DEPS}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
    )
    run(["cmake", "-S", src, "-B", build, f"-DCMAKE_TOOLCHAIN_FILE={tc}",
         "-DCMAKE_BUILD_TYPE=Release", f"-DCMAKE_INSTALL_PREFIX={PREFIX}",
         "-DBUILD_TESTING=OFF", "-DBUILD_CursesDialog=OFF",
         "-DCMAKE_USE_SYSTEM_ZLIB=ON", "-DCMAKE_USE_SYSTEM_EXPAT=ON",
         "-DCMAKE_USE_SYSTEM_BZIP2=ON", "-DCMAKE_USE_SYSTEM_LIBLZMA=ON",
         "-DCMAKE_USE_SYSTEM_ZSTD=ON",
         f"-DZLIB_INCLUDE_DIR={STAGE1}/include", "-DZLIB_LIBRARY=-lz",  # stage libz has no SONAME; an absolute
         # path here would embed that path in DT_NEEDED
         f"-DEXPAT_INCLUDE_DIR={STAGE1}/include", f"-DEXPAT_LIBRARY={STAGE1}/lib/libexpat.so",
         f"-DBZIP2_INCLUDE_DIR={DEPS}/include", f"-DBZIP2_LIBRARIES={DEPS}/lib/libbz2.so",
         f"-DLIBLZMA_INCLUDE_DIR={DEPS}/include", f"-DLIBLZMA_LIBRARY={DEPS}/lib/liblzma.so",
         f"-DZSTD_INCLUDE_DIR={DEPS}/include", f"-DZSTD_LIBRARY={DEPS}/lib/libzstd.so",
         f"-DOPENSSL_ROOT_DIR={STAGE1}", f"-DOPENSSL_INCLUDE_DIR={STAGE1}/include",
         f"-DOPENSSL_SSL_LIBRARY={STAGE1}/lib/libssl.so",
         f"-DOPENSSL_CRYPTO_LIBRARY={STAGE1}/lib/libcrypto.so",
         "-DCMAKE_SYSTEM_NAME=Linux",
         # No libc++_shared in the catalog; link the C++ runtime in.
         f"-DCMAKE_EXE_LINKER_FLAGS=-static-libstdc++ "
         f"-L{STAGE1}/lib -L{DEPS}/lib "
         f"-Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags"],
        BUILD, "cmake", extra)
    run(["cmake", "--build", build, "-j2"], BUILD, "cmake", extra)
    destdir = f"{BUILD}/cmake-install"
    if os.path.exists(destdir): shutil.rmtree(destdir)
    run(["cmake", "--install", build], BUILD, "cmake",
        dict(extra, DESTDIR=destdir))
    root = install_tree("cmake", destdir)
    doc(root, "cmake", src, ["Copyright.txt", "README.rst"])
    finalize("cmake", root); write_def("cmake")

def build_golang():
    host = extract_aux("go-host")          # BUILD/go-host-src, host toolchain
    src, _ = extract("golang")             # BUILD/golang-src, target source
    boot = f"{BUILD}/go-android-arm64-bootstrap"
    if os.path.exists(boot): shutil.rmtree(boot)
    tbz = f"{BUILD}/go-android-arm64-bootstrap.tbz"
    if os.path.exists(tbz): os.remove(tbz)
    extra = dict(
        GOROOT_BOOTSTRAP=host, GOOS="android", GOARCH="arm64",
        CGO_ENABLED="0", CC=CC, GOROOT_FINAL=f"{PREFIX}/lib/go",
        GOCACHE=f"{WORK}/go-cache", GOPATH=f"{WORK}/go-path",
        GOFLAGS="-buildvcs=false", GOTOOLCHAIN="local",
    )
    # bootstrap.bash copies the source tree to ../../go-android-arm64-
    # bootstrap relative to src/, which lands in BUILD, then cross
    # builds the toolchain there with the host Go as bootstrap.
    run(["bash", "./bootstrap.bash"], f"{src}/src", "golang", extra)
    root = stage_root("golang")
    goroot = f"{root}/lib/go"
    os.makedirs(goroot)
    for item in ("bin", "pkg", "src", "lib", "api", "VERSION", "go.env",
                 "LICENSE", "PATENTS", "README.md", "SECURITY.md"):
        s = os.path.join(boot, item)
        if not os.path.exists(s):
            print(f"WARN golang tree missing {item}")
            continue
        d = os.path.join(goroot, item)
        if os.path.isdir(s):
            shutil.copytree(s, d, symlinks=True)
        else:
            shutil.copy2(s, d)
    # Trim test fixtures and tests: the toolchain stays fully able to
    # build and run programs, the package stays phone sized. Foreign
    # prebuilt syso objects for other architectures go too; they are
    # not AArch64 ELF and no android/arm64 build can link them.
    for dp, dn, fn in os.walk(goroot):
        if "testdata" in dn:
            shutil.rmtree(os.path.join(dp, "testdata"))
            dn.remove("testdata")
        for f in fn:
            if f.endswith("_test.go"):
                os.remove(os.path.join(dp, f))
            elif f.endswith(".syso") and "arm64" not in f:
                os.remove(os.path.join(dp, f))
    # Phone size trim: optional vet, fix, cover and preprofile tool
    # binaries, the api check files, and race and boring syso
    # objects that android/arm64 cannot use. Compile, link, asm,
    # cgo, go and gofmt stay, and src/cmd stays so go test can
    # build its helper. This also keeps the deb under the GitHub
    # blob API size limit for the signed index road.
    for tool in ("vet", "fix", "cover", "preprofile"):
        p = f"{goroot}/pkg/tool/android_arm64/{tool}"
        if os.path.exists(p): os.remove(p)
    if os.path.isdir(f"{goroot}/api"): shutil.rmtree(f"{goroot}/api")
    for dp, dn, fn in os.walk(goroot):
        for f in fn:
            if f.endswith(".syso"):
                os.remove(os.path.join(dp, f))
    # dist bakes the build host compiler path into the generated
    # default CC files. Rewrite to the bare compiler names so cgo
    # looks the compiler up on PATH on the phone, and no host path
    # ships in the package.
    for dp, dn, fn in os.walk(f"{goroot}/src/cmd"):
        for f in fn:
            if f == "zdefaultcc.go":
                p = os.path.join(dp, f); s = open(p).read()
                s = s.replace(CC + "++", "aarch64-linux-android26-clang++")
                s = s.replace(CC, "aarch64-linux-android26-clang")
                open(p, "w").write(s)
    link(root, "bin/go", "../lib/go/bin/go")
    link(root, "bin/gofmt", "../lib/go/bin/gofmt")
    doc(root, "golang", boot, ["LICENSE", "README.md"])
    finalize("golang", root); write_def("golang")

def build_perl():
    # Canned config road. Configure cross mode wants a target execution
    # channel (ssh or adb) to run its try programs, and this host has no
    # qemu aarch64 that can run bionic binaries, so: build a host
    # miniperl and generate_uudmap from the same source, take the host
    # config.sh as the canned base, rewrite every value that differs
    # for aarch64 Android bionic API 26, regenerate config.h and the
    # Makefile with Configure -S, then make with the host tools driving
    # the build steps and the NDK clang compiling every target object.
    src, _ = extract("perl")
    hostsrc = f"{BUILD}/perl-host-src"
    if os.path.exists(hostsrc): shutil.rmtree(hostsrc)
    shutil.copytree(src, hostsrc, symlinks=True)
    hostenv = dict(CC="/usr/bin/cc", CXX="/usr/bin/c++", AR="/usr/bin/ar",
                   RANLIB="/usr/bin/ranlib", STRIP="/usr/bin/strip",
                   LD="/usr/bin/ld", NM="/usr/bin/nm", CFLAGS="-O2",
                   CXXFLAGS="-O2", CPPFLAGS="", LDFLAGS="",
                   SHELL="/bin/sh", PKG_CONFIG_LIBDIR="", PKG_CONFIG_PATH="")
    run(["sh", "Configure", "-des", "-Dusethreads", "-Dusedl",
         f"-Dprefix={WORK}/perl-host"], hostsrc, "perl", hostenv)
    run(["make", "-j4", "miniperl", "generate_uudmap"], hostsrc, "perl", hostenv)
    hostperl = f"{hostsrc}/miniperl"
    hostgenerate = f"{hostsrc}/generate_uudmap"

    config = open(f"{hostsrc}/config.sh").read()
    ver = PKGS["perl"]["ver"]
    privlib = f"{PREFIX}/lib/perl5/{ver}"
    archlib = f"{privlib}/aarch64-linux-android"
    edits = {
        "archname": "aarch64-linux-android",
        "myarchname": "aarch64-linux-android",
        "osname": "android", "osvers": "26",
        "myuname": "android aarch64",
        "cc": "aarch64-linux-android26-clang",
        "ld": "aarch64-linux-android26-clang",
        "cpp": "aarch64-linux-android26-clang -E",
        "cppminus": "-",
        "cpprun": "aarch64-linux-android26-clang -E",
        "cppstdin": "aarch64-linux-android26-clang -E",
        "cppflags": (f"-D_REENTRANT -D_GNU_SOURCE "
                     f"-fno-strict-aliasing -pipe -I{PREFIX}/include"),
        "cppsymbols": "",
        "ccflags": (f"-O2 -fPIC -D_REENTRANT -D_GNU_SOURCE "
                    f"-fno-strict-aliasing -pipe -I{PREFIX}/include"),
        "ldflags": f"-L{PREFIX}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
        "lddlflags": f"-shared -L{PREFIX}/lib -Wl,-rpath,{PREFIX}/lib",
        "cccdlflags": "-fPIC",
        "libs": "-ldl -lm", "perllibs": "-ldl -lm",
        "libpth": f"{PREFIX}/lib /system/lib64",
        "loclibpth": f"{PREFIX}/lib", "glibpth": f"/system/lib64 {PREFIX}/lib",
        "incpth": f"{PREFIX}/include", "usrinc": f"{PREFIX}/include",
        "locincpth": f"{PREFIX}/include",
        "prefix": PREFIX, "prefixexp": PREFIX,
        "installprefix": PREFIX, "installprefixexp": PREFIX,
        "bin": f"{PREFIX}/bin", "binexp": f"{PREFIX}/bin",
        "installbin": f"{PREFIX}/bin", "installbinexp": f"{PREFIX}/bin",
        "scriptdir": f"{PREFIX}/bin", "scriptdirexp": f"{PREFIX}/bin",
        "installscript": f"{PREFIX}/bin", "installscriptexp": f"{PREFIX}/bin",
        "privlib": privlib, "privlibexp": privlib,
        "installprivlib": privlib, "installprivlibexp": privlib,
        "archlib": archlib, "archlibexp": archlib,
        "installarchlib": archlib, "installarchlibexp": archlib,
        "sitelib": f"{PREFIX}/lib/perl5/site_perl/{ver}",
        "sitelibexp": f"{PREFIX}/lib/perl5/site_perl/{ver}",
        "installsitelib": f"{PREFIX}/lib/perl5/site_perl/{ver}",
        "installsitelibexp": f"{PREFIX}/lib/perl5/site_perl/{ver}",
        "sitearch": f"{PREFIX}/lib/perl5/site_perl/{ver}/aarch64-linux-android",
        "sitearchexp": f"{PREFIX}/lib/perl5/site_perl/{ver}/aarch64-linux-android",
        "installsitearch": f"{PREFIX}/lib/perl5/site_perl/{ver}/aarch64-linux-android",
        "installsitearchexp": f"{PREFIX}/lib/perl5/site_perl/{ver}/aarch64-linux-android",
        "vendorlib": f"{PREFIX}/lib/perl5/vendor_perl/{ver}",
        "vendorlibexp": f"{PREFIX}/lib/perl5/vendor_perl/{ver}",
        "installvendorlib": f"{PREFIX}/lib/perl5/vendor_perl/{ver}",
        "installvendorlibexp": f"{PREFIX}/lib/perl5/vendor_perl/{ver}",
        "vendorarch": f"{PREFIX}/lib/perl5/vendor_perl/{ver}/aarch64-linux-android",
        "vendorarchexp": f"{PREFIX}/lib/perl5/vendor_perl/{ver}/aarch64-linux-android",
        "installvendorarch": f"{PREFIX}/lib/perl5/vendor_perl/{ver}/aarch64-linux-android",
        "installvendorarchexp": f"{PREFIX}/lib/perl5/vendor_perl/{ver}/aarch64-linux-android",
        "man1dir": f"{PREFIX}/share/man/man1",
        "man1direxp": f"{PREFIX}/share/man/man1",
        "installman1dir": f"{PREFIX}/share/man/man1",
        "installman1direxp": f"{PREFIX}/share/man/man1",
        "man3dir": f"{PREFIX}/share/man/man3",
        "man3direxp": f"{PREFIX}/share/man/man3",
        "installman3dir": f"{PREFIX}/share/man/man3",
        "installman3direxp": f"{PREFIX}/share/man/man3",
        "perlpath": f"{PREFIX}/bin/perl",
        "startperl": f"#!{PREFIX}/bin/perl",
        "startsh": f"#!{PREFIX}/bin/bash",
        "sh": f"{PREFIX}/bin/bash", "full_sh": f"{PREFIX}/bin/bash",
        "hostperl": hostperl, "hostgenerate": hostgenerate,
        "usecrosscompile": "define",
        "targetarch": "aarch64-linux-android",
        "fpossize": "8",
        "d_crypt": "undef", "d_crypt_r": "undef", "i_crypt": "undef",
        "i_shadow": "undef", "d_getspnam": "undef", "d_getspnam_r": "undef",
        "d_getgrent_r": "undef", "d_getpwent_r": "undef",
        "d_gethostent_r": "undef", "d_sethostent_r": "undef",
        "d_endhostent_r": "undef", "d_getnetent_r": "undef",
        "d_getprotoent_r": "undef", "d_getservent_r": "undef",
        "d_querylocale": "undef",
        "d_ustat": "undef", "i_ustat": "undef",
        "d_union_semun": "define",
        # bionic API 26 netdb and unistd gaps the host config assumes
        "d_eaccess": "undef", "d_getlogin_r": "undef",
        "d_getnetbyaddr_r": "undef", "d_getnetbyname_r": "undef",
        "d_getprotobyname_r": "undef", "d_getprotobynumber_r": "undef",
        "d_getservbyname_r": "undef", "d_getservbyport_r": "undef",
        "d_getnent": "undef", "d_getpent": "undef",
        "d_sethent": "undef", "d_setnent": "undef", "d_setpent": "undef",
        "d_endhent": "undef", "d_endnent": "undef", "d_endpent": "undef",
        "d_sockatmark": "undef", "d_sockatmarkproto": "undef",
        "d_cuserid": "undef",
        "d_arc4random": "define", "d_getentropy": "define",
        "d_getrandom": "define", "d_nl_langinfo": "define",
        "i_langinfo": "define", "d_getmntent": "define",
        "d_setmntent": "define", "i_mntent": "define",
    }
    dynamic_ext = (
        "attributes B Compress/Raw/Bzip2 Compress/Raw/Zlib Cwd "
        "Data/Dumper Devel/Peek Digest/MD5 Digest/SHA Encode Fcntl "
        "File/Glob Filter/Util/Call Hash/Util Hash/Util/FieldHash "
        "I18N/Langinfo IO IPC/SysV List/Util MIME/Base64 "
        "Math/BigInt/FastCalc mro Opcode POSIX PerlIO/encoding "
        "PerlIO/mmap PerlIO/scalar PerlIO/via re SDBM_File Socket "
        "Storable Sys/Hostname Sys/Syslog threads threads/shared "
        "Tie/Hash/NamedCapture Time/HiRes Time/Piece "
        "Unicode/Collate Unicode/Normalize")
    edits["dynamic_ext"] = dynamic_ext
    edits["static_ext"] = " "
    for key, value in edits.items():
        pattern = re.compile(rf"^{re.escape(key)}=.*$", re.M)
        line = f"{key}='{value}'"
        if pattern.search(config):
            config = pattern.sub(line, config, count=1)
        else:
            config += line + "\n"
    # known_extensions is dynamic plus the nonxs list from the host run
    m = re.search(r"^nonxs_ext='([^']*)'", config, re.M)
    nonxs = m.group(1) if m else ""
    config = re.sub(r"^known_extensions=.*$",
                    f"known_extensions='{dynamic_ext} {nonxs}'",
                    config, count=1, flags=re.M)
    open(f"{src}/config.sh", "w").write(config)
    targetenv = dict(
        CFLAGS=f"-O2 -fPIC -I{STAGE1}/include -I{DEPS}/include",
        CXXFLAGS=f"-O2 -fPIC -I{STAGE1}/include -I{DEPS}/include",
        CPPFLAGS=f"-I{STAGE1}/include -I{DEPS}/include",
        LDFLAGS=f"-L{STAGE1}/lib -L{DEPS}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
        # Build time header and library search for the XS extensions
        # that link catalog libraries, kept out of Config.pm itself.
        # cflags emits the bare compiler name from config.sh.
        PATH=f"{NDK}:" + os.environ.get("PATH", ""),
        C_INCLUDE_PATH=f"{DEPS}/include:{STAGE1}/include",
        LIBRARY_PATH=f"{DEPS}/lib:{STAGE1}/lib",
    )
    run(["sh", "Configure", "-S"], src, "perl", targetenv)
    makevars = [f"CC={CC}", f"LD={CC}", f"AR={NDK}/llvm-ar",
                f"RANLIB={NDK}/llvm-ranlib", f"NM={NDK}/llvm-nm",
                f"HOST_PERL={hostperl}", f"HOST_GENERATE={hostgenerate}",
                f"HOST_EXE_EXT=", "SHELL=/bin/sh"]
    # Serial: the cross Makefile races two submakes on the
    # generate_uudmap symlink under parallel make.
    run(["make", "-j1"] + makevars, src, "perl", targetenv)
    destdir = f"{BUILD}/perl-install"
    if os.path.exists(destdir): shutil.rmtree(destdir)
    run(["make", "install", f"DESTDIR={destdir}"] + makevars,
        src, "perl", targetenv)
    root = install_tree("perl", destdir)
    # Config carries the build host tool paths used for the
    # cross build. Point them at the phone perl instead so no
    # host path ships.
    for dp, dn, fn in os.walk(root):
        for f in fn:
            if f.startswith("Config") and f.endswith((".pm", ".pl")):
                p = os.path.join(dp, f); s = open(p).read()
                s = s.replace(hostperl, f"{PREFIX}/bin/perl")
                s = s.replace(hostgenerate, "")
                open(p, "w").write(s)
    # man3 is hundreds of pod pages; man1 plus perldoc pod stays.
    man3 = f"{root}/share/man/man3"
    if os.path.isdir(man3): shutil.rmtree(man3)
    for dp, dn, fn in os.walk(root):
        for f in fn:
            if f in (".packlist", "perllocal.pod"):
                os.remove(os.path.join(dp, f))
    doc(root, "perl", src, ["README", "Artistic", "Copying"])
    finalize("perl", root); write_def("perl")

def build_clang():
    # Full LLVM cross build. The NDK clang binaries are x86_64 host
    # tools and cannot stage as an aarch64 package, and no Termux deb
    # is lifted, so clang plus lld compile from the official LLVM
    # source: native tablegen tools first, then the aarch64 Android
    # build with only the AArch64 target, MinSizeRel, shared LLVM and
    # clang libraries to keep link memory inside this VM, and every
    # optional host library off. Resource headers stage with the
    # compiler; there is no libc sysroot package in the catalog yet,
    # so linking a full program still needs headers and crt files
    # from a sysroot the user supplies.
    src, _ = extract("clang")
    native = f"{BUILD}/llvm-native"
    if not os.path.exists(f"{native}/bin/clang-tblgen"):
        if os.path.exists(native): shutil.rmtree(native)
        hostenv = dict(CC="/usr/bin/clang", CXX="/usr/bin/clang++",
                       CFLAGS="-O1", CXXFLAGS="-O1", CPPFLAGS="",
                       LDFLAGS="", SHELL="/bin/sh")
        run(["cmake", "-S", f"{src}/llvm", "-B", native,
             "-DCMAKE_BUILD_TYPE=Release",
             "-DLLVM_ENABLE_PROJECTS=clang",
             "-DLLVM_TARGETS_TO_BUILD=AArch64",
             "-DLLVM_INCLUDE_TESTS=OFF", "-DLLVM_INCLUDE_BENCHMARKS=OFF",
             "-DLLVM_INCLUDE_EXAMPLES=OFF", "-DLLVM_ENABLE_ZLIB=OFF",
             "-DLLVM_ENABLE_ZSTD=OFF", "-DLLVM_ENABLE_LIBXML2=OFF",
             "-DLLVM_ENABLE_TERMINFO=OFF"], BUILD, "clang", hostenv)
        run(["cmake", "--build", native, "-j4",
             "--target", "llvm-tblgen", "clang-tblgen"],
            BUILD, "clang", hostenv)
    tc = toolchain_file(f"{BUILD}/agt-toolchain.cmake")
    build = f"{BUILD}/llvm-cross"
    if os.path.exists(build): shutil.rmtree(build)
    run(["cmake", "-S", f"{src}/llvm", "-B", build,
         f"-DCMAKE_TOOLCHAIN_FILE={tc}",
         "-DCMAKE_BUILD_TYPE=MinSizeRel",
         f"-DCMAKE_INSTALL_PREFIX={PREFIX}",
         "-DLLVM_ENABLE_PROJECTS=clang;lld",
         "-DLLVM_TARGETS_TO_BUILD=AArch64",
         "-DLLVM_DEFAULT_TARGET_TRIPLE=aarch64-linux-android26",
         "-DLLVM_HOST_TRIPLE=aarch64-linux-android26",
         f"-DLLVM_TABLEGEN={native}/bin/llvm-tblgen",
         f"-DCLANG_TABLEGEN={native}/bin/clang-tblgen",
         "-DLLVM_LINK_LLVM_DYLIB=ON", "-DCLANG_LINK_CLANG_DYLIB=ON",
         "-DLLVM_INCLUDE_TESTS=OFF", "-DLLVM_INCLUDE_BENCHMARKS=OFF",
         "-DLLVM_INCLUDE_EXAMPLES=OFF", "-DLLVM_INCLUDE_DOCS=OFF",
         "-DCLANG_ENABLE_ARCMT=OFF", "-DCLANG_ENABLE_STATIC_ANALYZER=OFF",
         "-DLLVM_ENABLE_ASSERTIONS=OFF", "-DLLVM_ENABLE_ZLIB=OFF",
         "-DLLVM_ENABLE_ZSTD=OFF", "-DLLVM_ENABLE_LIBXML2=OFF",
         "-DLLVM_ENABLE_TERMINFO=OFF", "-DLLVM_ENABLE_LIBEDIT=OFF",
         "-DLLVM_ENABLE_BINDINGS=OFF", "-DLLVM_PARALLEL_LINK_JOBS=1",
         "-DCLANG_DEFAULT_LINKER=lld",
         f"-DDEFAULT_SYSROOT={PREFIX}"], BUILD, "clang")
    run(["cmake", "--build", build, "-j2"], BUILD, "clang")
    destdir = f"{BUILD}/clang-install"
    if os.path.exists(destdir): shutil.rmtree(destdir)
    run(["cmake", "--install", build], BUILD, "clang",
        dict(DESTDIR=destdir))
    installed = destdir + PREFIX
    root = stage_root("clang")
    for b in sorted(os.listdir(f"{installed}/bin")):
        if b.startswith(("clang", "lld", "ld.lld", "llvm-")):
            srcf = f"{installed}/bin/{b}"
            if os.path.islink(srcf):
                link(root, f"bin/{b}", os.readlink(srcf))
            elif b in ("clang", "clang++", "clang-cl", "clang-cpp",
                       "lld", "ld.lld", "wasm-ld"):
                put(root, f"bin/{b}", srcf, 0o755)
    for f in sorted(os.listdir(f"{installed}/lib")):
        if f.startswith(("libLLVM", "libclang", "liblld")) and ".so" in f:
            srcf = f"{installed}/lib/{f}"
            if os.path.islink(srcf):
                link(root, f"lib/{f}", os.readlink(srcf))
            else:
                put(root, f"lib/{f}", srcf, 0o755)
    res = f"{installed}/lib/clang"
    if os.path.isdir(res):
        shutil.copytree(res, f"{root}/lib/clang", symlinks=True)
    doc(root, "clang", src, ["LICENSE.TXT", "README.md"])
    finalize("clang", root); write_def("clang")

BUILDERS = {
 "bzip2": build_bzip2, "xz": build_xz, "lua": build_lua, "pcre2": build_pcre2,
 "nginx": build_nginx, "redis": build_redis,
 "ripgrep": lambda: build_rust("ripgrep", "rg", "doc/rg.1",
    [("complete/rg.bash", "share/bash-completion/completions/rg"),
     ("complete/_rg", "share/zsh/site-functions/_rg"),
     ("complete/rg.fish", "share/fish/vendor_completions.d/rg.fish")],
    ["LICENSE-MIT", "UNLICENSE", "README.md"]),
 "fd": lambda: build_rust("fd", "fd", "doc/fd.1",
    [("contrib/completion/_fd", "share/zsh/site-functions/_fd"),
     ("contrib/completion/fd.bash", "share/bash-completion/completions/fd"),
     ("contrib/completion/fd.fish", "share/fish/vendor_completions.d/fd.fish")],
    ["LICENSE-MIT", "LICENSE-APACHE", "README.md"]),
 # bat default features: application plus git through pure Rust gix.
 # The build script also generates the man page and completions into
 # target/aarch64-linux-android/release/build/*/out, which the generic
 # rust stager does not collect, so only the binary and docs stage here.
 "bat": lambda: build_rust("bat", "bat", None, [],
    ["LICENSE-MIT", "LICENSE-APACHE", "README.md"]),
 # eza git support pulls libgit2 through git2, which is not in the
 # catalog and does not cross build cleanly for bionic API 26, so the
 # package builds with default features off. Core listing, tree, icons
 # and long format all stay.
 "eza": lambda: build_rust("eza", "eza", None,
    [("completions/zsh/_eza", "share/zsh/site-functions/_eza"),
     ("completions/bash/eza", "share/bash-completion/completions/eza"),
     ("completions/fish/eza.fish", "share/fish/vendor_completions.d/eza.fish")],
    ["LICENSE.txt", "README.md"],
    cargo_args=["--no-default-features"]),
 "bind-tools": build_bind_tools,
 "cmake": build_cmake,
 "golang": build_golang,
 "perl": build_perl,
 "clang": build_clang,
}

if __name__ == "__main__":
    for d in (SRC, BUILD, LOGS): os.makedirs(d, exist_ok=True)
    names = sys.argv[1:] or list(BUILDERS)
    for n in names:
        print(f"##### {n}", flush=True)
        BUILDERS[n]()
    print("ALL DONE", names)
