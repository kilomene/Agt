#!/usr/bin/env python3
"""Group D native AGT packages: bzip2 xz lua pcre2 nginx redis ripgrep fd.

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
    conf = re.sub(r"(?m)^pidfile .*$", f"pidfile {PREFIX}/var/run/redis.pid", conf)
    conf = re.sub(r"(?m)^logfile .*$", 'logfile ""', conf)
    conf = re.sub(r"(?m)^daemonize .*$", "daemonize no", conf)
    os.makedirs(f"{root}/etc/redis", exist_ok=True)
    open(f"{root}/etc/redis/redis.conf", "w").write(conf)
    for d in ("var/lib/redis", "var/run", "var/log/redis"):
        os.makedirs(f"{root}/{d}", exist_ok=True)
        open(f"{root}/{d}/.keep", "w").write("")
    doc(root, "redis", src, ["LICENSE.txt", "COPYING", "README.md"])
    finalize("redis", root); write_def("redis")

def build_rust(name, binname, man, completions, licenses):
    src, _ = extract(name)
    cargo = f"{HOME}/.cargo/bin/cargo"
    extra = {
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER": CC,
        "CC_aarch64_linux_android": CC, "CXX_aarch64_linux_android": CXX,
        "AR_aarch64_linux_android": f"{NDK}/llvm-ar",
        "RUSTFLAGS": f"-C link-arg=-Wl,-rpath,{PREFIX}/lib -C link-arg=-Wl,--enable-new-dtags",
        "CARGO_TERM_COLOR": "never",
    }
    run([cargo, "build", "--release", "--locked", "--target", "aarch64-linux-android"],
        src, name, extra)
    root = stage_root(name)
    put(root, f"bin/{binname}",
        f"{src}/target/aarch64-linux-android/release/{binname}", 0o755)
    if man and os.path.isfile(f"{src}/{man}"):
        put(root, f"share/man/man1/{binname}.1", f"{src}/{man}")
    for rel, dst in completions:
        if os.path.isfile(f"{src}/{rel}"): put(root, dst, f"{src}/{rel}")
    doc(root, name, src, licenses)
    finalize(name, root); write_def(name)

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
}

if __name__ == "__main__":
    for d in (SRC, BUILD, LOGS): os.makedirs(d, exist_ok=True)
    names = sys.argv[1:] or list(BUILDERS)
    for n in names:
        print(f"##### {n}", flush=True)
        BUILDERS[n]()
    print("ALL DONE", names)
