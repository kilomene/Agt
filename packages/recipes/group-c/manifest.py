#!/usr/bin/env python3
import os, json, hashlib, subprocess, re
HOME=os.path.expanduser("~"); WORK=f"{HOME}/workspace/agt-termux-scale/group-c"
PREFIX="/data/data/com.novainc.agt/files/usr"
READELF=f"{HOME}/workspace/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
# name: version, source_url, tarball, checksum_verification, proof, proof_expect, main_bin, blocker_note
META={
 "file":("5.46","https://astron.com/pub/file/file-5.46.tar.gz","file-5.46.tar.gz",
   "upstream .asc signature exists at astron.com/pub/file/file-5.46.tar.gz.asc; not GPG verified (signer key not fetched); sha256 recorded from official tarball",
   f"{PREFIX}/bin/file --version","prints 'file-5.46' and exits 0","bin/file",""),
 "pkg-config":("0.29.2","https://pkgconfig.freedesktop.org/releases/pkg-config-0.29.2.tar.gz","pkg-config-0.29.2.tar.gz",
   "upstream .asc signature exists at pkgconfig.freedesktop.org/releases/pkg-config-0.29.2.tar.gz.asc; not GPG verified (signer key not fetched); sha256 recorded; built with --with-internal-glib",
   f"{PREFIX}/bin/pkg-config --version","prints '0.29.2' and exits 0","bin/pkg-config",""),
 "procps":("4.0.4","https://deb.debian.org/debian/pool/main/p/procps/procps_4.0.4.orig.tar.xz","procps-ng-4.0.4.tar.xz",
   "sha256 verified against Debian procps_4.0.4-9.dsc Checksums-Sha256 (22870d6f...); SourceForge official tarball repeatedly truncated via proxy, Debian orig is the same upstream release tarball; bionic shims in scripts/procps.sh (FLT_MIN undef, funopen, qsort_r, glob, hsearch_r, strverscmp)",
   f"{PREFIX}/bin/ps --version","prints 'ps from procps-ng 4.0.4' and exits 0","bin/ps",""),
 "netcat-openbsd":("1.226","https://salsa.debian.org/debian/netcat-openbsd/-/archive/debian/1.226-1/netcat-openbsd-debian-1.226-1.tar.gz","netcat-openbsd-1.226.tar.gz",
   "no upstream checksum for salsa archive; sha256 recorded; Debian patch series applied incl build-without-TLS-support (libtls not in stage, so no -c TLS), minimal libbsd shim headers in scripts/netcat-openbsd.sh",
   f"echo hi | {PREFIX}/bin/nc -l -p 18099 & sleep 1; echo yo | {PREFIX}/bin/nc -w 2 127.0.0.1 18099; wait","listener prints 'yo', client exits 0 (or nc -h prints usage, exit 1)","bin/nc",""),
 "coreutils":("9.7","https://ftp.gnu.org/gnu/coreutils/coreutils-9.7.tar.xz","coreutils-9.7.tar.xz",
   "GPG good signature verified against official GNU keyring (ftp.gnu.org/gnu/gnu-keyring.gpg), signer Padraig Brady",
   f"{PREFIX}/bin/ls --version","prints 'ls (GNU coreutils) 9.7' and exits 0","bin/ls",""),
 "vim":("9.1.1500","https://github.com/vim/vim/archive/refs/tags/v9.1.1500.tar.gz","vim-9.1.1500.tar.gz",
   "official vim/vim GitHub tag archive; no upstream checksum for generated archive; sha256 recorded",
   f"{PREFIX}/bin/vim --version","prints 'VIM - Vi IMproved 9.1' with patches 1-1500 and exits 0","bin/vim",""),
 "perl":("5.40.2","https://www.cpan.org/src/5.0/perl-5.40.2.tar.xz","perl-5.40.2.tar.xz",
   "sha256 verified against https://www.cpan.org/src/5.0/perl-5.40.2.tar.xz.sha256.txt (0551c717...)",
   f"{PREFIX}/bin/perl -e 'print 6*7'","prints '42', exit 0","bin/perl",""),
 "ruby":("3.4.5","https://cache.ruby-lang.org/pub/ruby/3.4/ruby-3.4.5.tar.gz","ruby-3.4.5.tar.gz",
   "no .sha256 file at cache.ruby-lang.org for this release; sha256 recorded from official tarball",
   f"{PREFIX}/bin/ruby -e 'puts 6*7'","prints '42', exit 0","bin/ruby",""),
 "fish":("4.0.2","https://github.com/fish-shell/fish-shell/releases/download/4.0.2/fish-4.0.2.tar.xz","fish-4.0.2.tar.xz",
   "official GitHub release asset; sha256 recorded",
   f"{PREFIX}/bin/fish -c 'math 6*7'","prints '42', exit 0","bin/fish",
   "not attempted yet at manifest time; known blocker risk: fish requires PCRE2 and gettext, neither in stage libs (stage has ncurses/iconv/zlib/openssl/sqlite/ffi/expat; deps has bz2/lzma/zstd/lz4/onig/gcrypt/md/xxhash)"),
 "iputils":("20240905","https://github.com/iputils/iputils/releases/download/20240905/iputils-20240905.tar.xz","iputils-20240905.tar.xz",
   "official GitHub release asset; sha256 recorded",
   f"{PREFIX}/bin/ping -c1 127.0.0.1","prints 1 packet transmitted/received, exit 0 (may need ping_group_range sysctl or cap on device)","bin/ping",
   "not attempted yet at manifest time; known blocker risk: iputils builds with meson, host has no meson/ninja/autotools; manual compile of ping.c subset would be needed"),
}
LIBDEP={"libc.so":"bionic (system)","libm.so":"bionic (system)","libdl.so":"bionic (system)","liblog.so":"bionic (system)",
 "libncurses.so.6":"ncurses","libform.so.6":"ncurses","libpanel.so.6":"ncurses","libmenu.so.6":"ncurses",
 "libiconv.so":"libiconv","libcharset.so":"libiconv","libz.so":"zlib","libz.so.1":"zlib",
 "libssl.so":"openssl","libcrypto.so":"openssl","libsqlite3.so":"sqlite","libffi.so":"libffi","libexpat.so":"expat",
 "libbz2.so.1.0":"bzip2","liblzma.so.5":"xz","libzstd.so.1":"zstd","liblz4.so.1":"lz4","libonig.so":"oniguruma"}
SELF={"file":{"libmagic.so"},"procps":{"libproc2.so"}}
out={"prefix":PREFIX,"arch":"aarch64","api":26,"compiler":"aarch64-linux-android26-clang (NDK 28.2.13676358)",
 "notes":["Group C only. Built from official upstream tarballs; ~/workspace/agt-termux-scale/termux-packages not used.",
          "No OpenSSH/SSH anywhere. Binaries stripped, RUNPATH set to prefix/lib, licenses in share/doc/<name>.",
          "Proof commands are for on-device run; host is x86_64, ELF checks below are host-side proof.",
          "Stage libs used: ~/workspace/Agt-tools/native-build/stage/usr and ~/workspace/agt-package-native/deps/usr."],
 "packages":[]}
for name,(ver,url,tarball,verify,proof,expect,mainbin,blocker) in META.items():
    stage=f"{WORK}/stage/{name}/usr"; sha=""
    p=f"{WORK}/src/{tarball}"
    if os.path.exists(p): sha=hashlib.sha256(open(p,'rb').read()).hexdigest()
    files=[]; total=0; needed=set(); elf=[]; bad=[]
    if os.path.isdir(stage):
        for root,dirs,fs in os.walk(stage):
            dirs.sort()
            for f in sorted(fs):
                fp=os.path.join(root,f); rel="usr/"+os.path.relpath(fp,stage)
                if os.path.islink(fp):
                    files.append({"path":rel,"symlink_to":os.readlink(fp)}); continue
                size=os.path.getsize(fp); total+=size
                files.append({"path":rel,"bytes":size})
                data=open(fp,'rb').read()
                for needle in (b"com.termux",b"/home/hatch",b"agt-termux-scale",b"native-build/stage",b"agt-package-native"):
                    if needle in data: bad.append({"file":rel,"needle":needle.decode()})
                if data[:4]==b"\x7fELF":
                    r=subprocess.run([READELF,"-h","-l","-d",fp],capture_output=True,text=True).stdout
                    machine=re.search(r"Machine:\s*(.+)",r)
                    interp=re.search(r"Requesting program interpreter:\s*([^\]]+)\]",r)
                    runpath=re.search(r"\((?:RUNPATH|RPATH)\)\s+Library (?:runpath|rpath): \[([^\]]*)\]",r)
                    needs=re.findall(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]",r)
                    needed.update(needs)
                    elf.append({"file":rel,"machine":machine.group(1).strip() if machine else None,
                                "interpreter":interp.group(1).strip() if interp else None,
                                "runpath":runpath.group(1) if runpath else None,"needed":needs})
    log=""; lp=f"{WORK}/logs/{name}.log"
    if os.path.exists(lp): log=open(lp,errors="ignore").read()
    done = os.path.isfile(os.path.join(stage,mainbin)) and bool(elf)
    errors=[]
    if not done:
        for line in log.splitlines():
            if re.search(r"(error:|undefined reference|undefined symbol|configure: error|fatal error|CMake Error)",line):
                errors.append(line.strip())
        errors=errors[-20:]
        if blocker: errors.append(blocker)
        if not log and not blocker: errors.append("not attempted")
        elif log and not errors: errors.append("build in progress or incomplete at manifest time; see log tail")
    depends=sorted({LIBDEP.get(n,n) for n in needed if n not in SELF.get(name,set())})
    out["packages"].append({
      "name":name,"version":ver,"source":url,"sha256":sha,"checksum_verification":verify,
      "depends":depends,"proof":proof,"proofExpect":expect,
      "status":"done" if done else ("failed" if log else "not_attempted"),
      "stage":f"stage/{name}/usr","stage_bytes":total,"files":files,
      "needed_libs":sorted(needed),"elf_checks":elf,
      "forbidden_strings_found":bad,
      "build_script":f"scripts/{name}.sh" if os.path.exists(f"{WORK}/scripts/{name}.sh") else None,
      "log":f"logs/{name}.log" if log else None,
      "failures":[] if done else errors})
with open(f"{WORK}/manifest.json","w") as f: json.dump(out,f,indent=2)
for p in out["packages"]:
    print(p["name"],p["status"],p["stage_bytes"],"bytes",len(p["files"]),"files","needed",p["needed_libs"],"badstrings",len(p["forbidden_strings_found"]))
    for e in p["elf_checks"]:
        if e["machine"]!="AArch64" or (e["interpreter"] not in (None,"/system/bin/linker64")) or e["runpath"]!=f"{PREFIX}/lib":
            print("  ELF WARN",e)
    if p["status"]!="done": print("  failures:",p["failures"][-3:])
