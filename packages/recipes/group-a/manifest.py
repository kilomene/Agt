#!/usr/bin/env python3
import os, json, hashlib, subprocess, re
HOME=os.path.expanduser("~"); WORK=f"{HOME}/workspace/agt-termux-scale/group-a"
PREFIX="/data/data/com.novainc.agt/files/usr"
READELF=f"{HOME}/workspace/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
META={
 "tree":("2.2.1","https://oldmanprogrammer.net/tar/tree/tree-2.2.1.tgz","tree-2.2.1.tgz","no upstream signature/checksum file found on official site; sha256 recorded from official tarball",
   f"{PREFIX}/bin/tree --version","prints 'tree v2.2.1' (approx) and exits 0"),
 "less":("668","https://www.greenwoodsoftware.com/less/less-668.tar.gz","less-668.tar.gz","no upstream signature/checksum file found on official site; sha256 recorded from official tarball",
   f"{PREFIX}/bin/less --version","prints 'less 668' and exits 0"),
 "nano":("8.4","https://www.nano-editor.org/dist/v8/nano-8.4.tar.xz","nano-8.4.tar.xz","GPG good signature (Benno Schulenberg) verified against official GNU keyring from ftp.gnu.org",
   f"{PREFIX}/bin/nano --version","prints 'GNU nano, version 8.4' and exits 0"),
 "grep":("3.11","https://ftp.gnu.org/gnu/grep/grep-3.11.tar.xz","grep-3.11.tar.xz","GPG good signature verified against official GNU keyring (ftp.gnu.org/gnu/gnu-keyring.gpg)",
   f"echo hello | {PREFIX}/bin/grep -o hell","prints 'hell', exit 0"),
 "sed":("4.9","https://ftp.gnu.org/gnu/sed/sed-4.9.tar.xz","sed-4.9.tar.xz","GPG good signature verified against official GNU keyring (ftp.gnu.org/gnu/gnu-keyring.gpg)",
   f"echo hello | {PREFIX}/bin/sed 's/l/L/g'","prints 'heLLo', exit 0"),
 "gawk":("5.3.2","https://ftp.gnu.org/gnu/gawk/gawk-5.3.2.tar.xz","gawk-5.3.2.tar.xz","GPG good signature verified against official GNU keyring (ftp.gnu.org/gnu/gnu-keyring.gpg)",
   f"{PREFIX}/bin/gawk 'BEGIN{{print 6*7}}'","prints '42', exit 0"),
 "diffutils":("3.12","https://ftp.gnu.org/gnu/diffutils/diffutils-3.12.tar.xz","diffutils-3.12.tar.xz","GPG good signature verified against official GNU keyring (ftp.gnu.org/gnu/gnu-keyring.gpg)",
   f"{PREFIX}/bin/diff --version","prints 'diff (GNU diffutils) 3.12' and exits 0"),
 "findutils":("4.10.0","https://ftp.gnu.org/gnu/findutils/findutils-4.10.0.tar.xz","findutils-4.10.0.tar.xz","GPG good signature verified against official GNU keyring (ftp.gnu.org/gnu/gnu-keyring.gpg)",
   f"{PREFIX}/bin/find {PREFIX}/share/doc/findutils -maxdepth 1 -name COPYING",f"prints '{PREFIX}/share/doc/findutils/COPYING', exit 0"),
 "which":("2.23","https://ftp.gnu.org/gnu/which/which-2.23.tar.gz","which-2.23.tar.gz","GPG good signature verified against official GNU keyring (ftp.gnu.org/gnu/gnu-keyring.gpg)",
   f"PATH={PREFIX}/bin:$PATH {PREFIX}/bin/which grep",f"prints '{PREFIX}/bin/grep', exit 0"),
}
LIBDEP={"libc.so":"bionic (system)","libm.so":"bionic (system)","libdl.so":"bionic (system)","liblog.so":"bionic (system)",
 "libncurses.so.6":"ncurses","libncursesw.so.6":"ncursesw 6.5 (bundled in nano stage usr/lib; stage ncurses is narrow, no wget_wch)","libform.so.6":"ncurses","libpanel.so.6":"ncurses","libmenu.so.6":"ncurses",
 "libiconv.so":"libiconv","libiconv.so.2":"libiconv","libcharset.so":"libiconv","libcharset.so.1":"libiconv",
 "libz.so.1":"zlib","libbz2.so.1.0":"bzip2","liblzma.so.5":"xz","libzstd.so.1":"zstd"}
out={"prefix":PREFIX,"arch":"aarch64","api":26,"compiler":"aarch64-linux-android26-clang (NDK 28.2.13676358)",
     "notes":["Built from official upstream tarballs only; ~/workspace/agt-termux-scale/termux-packages not used.",
              "No OpenSSH/SSH. Binaries stripped, RUNPATH set to prefix/lib.",
              "Proof commands are for on-device run; host is x86_64 with no qemu-aarch64, so ELF checks below are host-side proof."],
     "packages":[]}
for name,(ver,url,tarball,verify,proof,expect) in META.items():
    stage=f"{WORK}/stage/{name}/usr"
    sha=""
    p=f"{WORK}/src/{tarball}"
    if os.path.exists(p): sha=hashlib.sha256(open(p,'rb').read()).hexdigest()
    files=[]; total=0; needed=set(); elf=[]
    bad_strings=[]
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
                    if needle in data: bad_strings.append({"file":rel,"needle":needle.decode()})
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
    log=""
    lp=f"{WORK}/logs/{name}.log"
    if os.path.exists(lp): log=open(lp,errors="ignore").read()
    result=re.findall(rf"RESULT {name} rc=(\d+)",log)
    ok = bool(result and result[-1]=="0" and elf)
    errors=[]
    if not ok:
        for line in log.splitlines():
            if re.search(r"(error:|undefined reference|configure: error|EXCEPTION|fatal error)",line):
                errors.append(line.strip())
        errors=errors[-20:]
    depends=sorted({LIBDEP.get(n,n) for n in needed})
    out["packages"].append({
      "name":name,"version":ver,"source_url":url,"sha256":sha,"checksum_verification":verify,
      "depends":depends,"proof_command":proof,"proof_expect":expect,
      "status":"done" if ok else "failed",
      "stage":f"stage/{name}/usr","stage_bytes":total,"file_list":files,
      "needed_libs":sorted(needed),"elf_checks":elf,
      "forbidden_strings_found":bad_strings,
      "log":f"logs/{name}.log","failures":errors if not ok else [],
      "notes":({"nano":"UTF-8 build against ncurses 6.5 wide built from official GNU tarball (sha256 136d91bc269a9a5785e5f9e980bc76ab57428f604ce3e5a5a90cebc767971cc6, GPG good sig vs GNU keyring, log logs/ncursesw.log) because given stage ncurses is narrow. libncursesw.so.6 bundled in this stage, license at usr/share/doc/ncursesw/COPYING, terminfo database expected from ncurses package at prefix/share/terminfo (fallbacks compiled in).",
                "findutils":"gnulib needs tzalloc/localtime_rz/mktime_z/tzfree (bionic API 35, target 26): own compat shim patches/tzcompat.c linked statically, declarations appended to generated gl/lib/time.h post-configure (see log). NULL tz=UTC, tzalloc(NULL)=wall clock, TZ-env switching, not thread safe (same caveat as gnulib time_rz). locate default db prefix/var/locatedb, var dir not in stage, integration must create prefix/var before updatedb.",
                "gawk":"gawkbug CC/CFLAGS scrubbed to cc/-O2, shebang prefix/bin/sh, triple duplicate RUNPATH collapsed to single prefix/lib. Extensions disabled (--disable-extensions), no readline/mpfr. spawn.h cached off: bionic spawn.h chain breaks in linux/sched.h via gawk headers, posix_spawn use is macOS-only block.",
                "sed":"_FORTIFY_SOURCE=0 predefined: sed 4.9 gnulib config.h defines _FORTIFY_SOURCE 2 which breaks bionic fortify headers (__USE_FORTIFY_LEVEL undeclared).",
                "grep":"perl regexp disabled (no pcre2 in given deps); GNU included regex used. iconv.m4 added host stage rpath, collapsed in .dynstr to AGT prefix lib only (build.py strip step, logged). egrep/fgrep shebang prefix/bin/bash.",
                "less":"editor path compiled as prefix/bin/vi; termcap via narrow ncurses."}.get(name,""))})
with open(f"{WORK}/manifest.json","w") as f: json.dump(out,f,indent=2)
for p in out["packages"]:
    print(p["name"],p["status"],p["stage_bytes"],"bytes",len(p["file_list"]),"files","needed",p["needed_libs"],
          "badstrings",len(p["forbidden_strings_found"]))
    for e in p["elf_checks"]:
        if e["machine"]!="AArch64" or (e["interpreter"] not in (None,"/system/bin/linker64")) or e["runpath"]!=f"{PREFIX}/lib":
            print("  ELF WARN",e)
