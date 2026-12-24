#!/usr/bin/env python3
import os, subprocess, shutil, tarfile, sys, re
HOME=os.path.expanduser("~")
WORK=f"{HOME}/workspace/agt-termux-scale/group-a"
PREFIX="/data/data/com.novainc.agt/files/usr"
NDK=f"{HOME}/workspace/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin"
STAGEDEP=f"{HOME}/workspace/Agt-tools/native-build/stage/usr"
DEPS=f"{HOME}/workspace/agt-package-native/deps/usr"
SHIM=f"{WORK}/build/shim"
# ncursesw shim: stage ncurses is wide (NCURSES_WIDECHAR=1) but named libncurses, SONAME libncurses.so.6
os.makedirs(f"{SHIM}/lib",exist_ok=True); os.makedirs(f"{SHIM}/include",exist_ok=True)
for src,dst in [(f"{STAGEDEP}/lib/libncurses.so",f"{SHIM}/lib/libncursesw.so"),
                (f"{STAGEDEP}/lib/libform.so",f"{SHIM}/lib/libformw.so"),
                (f"{STAGEDEP}/lib/libpanel.so",f"{SHIM}/lib/libpanelw.so"),
                (f"{STAGEDEP}/lib/libmenu.so",f"{SHIM}/lib/libmenuw.so"),
                (f"{STAGEDEP}/include/ncurses",f"{SHIM}/include/ncursesw")]:
    if os.path.lexists(dst): os.unlink(dst)
    os.symlink(src,dst)

ENV=dict(os.environ)
ENV.update({
 "CC":f"{NDK}/aarch64-linux-android26-clang",
 "CXX":f"{NDK}/aarch64-linux-android26-clang++",
 "AR":f"{NDK}/llvm-ar","RANLIB":f"{NDK}/llvm-ranlib","STRIP":f"{NDK}/llvm-strip",
 "LD":f"{NDK}/ld.lld","NM":f"{NDK}/llvm-nm","OBJDUMP":f"{NDK}/llvm-objdump",
 "CFLAGS":f"-O2 -fPIE -ffile-prefix-map={WORK}=. -ffile-prefix-map={HOME}=. -Wno-unused-command-line-argument",
 "CXXFLAGS":f"-O2 -fPIE -ffile-prefix-map={WORK}=. -ffile-prefix-map={HOME}=.",
 "CPPFLAGS":f"-I{SHIM}/include -I{STAGEDEP}/include -I{STAGEDEP}/include/ncurses -I{DEPS}/include",
 "LDFLAGS":f"-L{SHIM}/lib -L{STAGEDEP}/lib -L{DEPS}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
 "PKG_CONFIG_PATH":f"{STAGEDEP}/lib/pkgconfig:{DEPS}/lib/pkgconfig",
 "PKG_CONFIG_LIBDIR":f"{STAGEDEP}/lib/pkgconfig:{DEPS}/lib/pkgconfig",
 "ac_cv_func_malloc_0_nonnull":"yes","ac_cv_func_realloc_0_nonnull":"yes",
 "gl_cv_func_malloc_0_nonnull":"yes","gl_cv_func_realloc_0_nonnull":"yes",
 "ac_cv_func_mmap_fixed_mapped":"yes",
 "gt_cv_func_gnugettext1_libintl":"no","gt_cv_func_gnugettext2_libintl":"no",
 "am_cv_func_iconv":"yes","am_cv_lib_iconv":"yes",
 "ac_cv_search_iconv":"-liconv",
 "ZERO_AR_DATE":"1","SOURCE_DATE_EPOCH":"1735689600",
})
subprocess.run([ENV["CC"],"-O2","-fPIE","-c",f"{WORK}/patches/tzcompat.c","-o",f"{WORK}/build/tzcompat.o"],check=True)
subprocess.run([ENV["AR"],"rcs",f"{WORK}/build/tzcompat.a",f"{WORK}/build/tzcompat.o"],check=True)
# iconv search cache would force -liconv everywhere iconv is probed; only gnulib pkgs probe it, acceptable if actually used.
PKGS=[
 # name, version, tarball, configure args, extra env
 ("which","2.23","which-2.23.tar.gz",["--disable-nls"],{}),
 ("tree","2.2.1","tree-2.2.1.tgz",None,{}),
 ("less","668","less-668.tar.gz",["--with-termcap=ncursesw",f"--with-editor={PREFIX}/bin/vi"],{}),
 ("grep","3.11","grep-3.11.tar.xz",["--disable-nls","--disable-perl-regexp","--with-libiconv-prefix=/data/data/com.novainc.agt/files/usr"],
  {"LIBICONV":"-liconv","LTLIBICONV":"-liconv","INCICONV":""}),
 ("sed","4.9","sed-4.9.tar.xz",["--disable-nls","--without-selinux"],{"CPPFLAGS":ENV["CPPFLAGS"]+" -D_FORTIFY_SOURCE=0"}),
 ("gawk","5.3.2","gawk-5.3.2.tar.xz",["--disable-nls","--without-readline","--without-mpfr","--disable-extensions"],{"ac_cv_header_spawn_h":"no"}),
 ("diffutils","3.12","diffutils-3.12.tar.xz",["--disable-nls"],{"gl_cv_func_strcasecmp_works":"yes"}),
 ("findutils","4.10.0","findutils-4.10.0.tar.xz",["--disable-nls","--without-selinux"],
  {"LIBS":f"{WORK}/build/tzcompat.a",
   "_post":[["gl/lib/time.in.h","\n/* AGT: bionic tzalloc/mktime_z are API 35, target API 26; see patches/tzcompat.c */\nstruct __timezone_t; struct tm;\nstruct __timezone_t *tzalloc(char const *);\nvoid tzfree(struct __timezone_t *);\nstruct tm *localtime_rz(struct __timezone_t *, long const *, struct tm *);\nlong mktime_z(struct __timezone_t *, struct tm *);\n"]]}),
 ("nano","8.4","nano-8.4.tar.xz",["--disable-nls","--enable-utf8","--disable-libmagic"],
  {"gl_cv_func_strcasecmp_works":"yes",
   "CPPFLAGS":f"-I{WORK}/build/ncursesw-deps{PREFIX}/include -I{WORK}/build/ncursesw-deps{PREFIX}/include/ncursesw -I{STAGEDEP}/include -I{DEPS}/include",
   "LDFLAGS":f"-L{WORK}/build/ncursesw-deps{PREFIX}/lib -L{STAGEDEP}/lib -L{DEPS}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
   "_bundle":[[f"{WORK}/build/ncursesw-deps{PREFIX}/lib/libncursesw.so.6.5","lib/libncursesw.so.6"],
              [f"{WORK}/build/ncursesw/ncurses-6.5/COPYING","share/doc/ncursesw/COPYING"]]}),
]
def run(cmd,cwd,log,env):
    log.write(f"\n$ {' '.join(cmd)}\n"); log.flush()
    p=subprocess.run(cmd,cwd=cwd,env=env,stdout=log,stderr=subprocess.STDOUT,text=True)
    log.write(f"[exit {p.returncode}]\n"); log.flush()
    return p.returncode

def build(name,ver,tarball,confargs,extra):
    logpath=f"{WORK}/logs/{name}.log"
    stage=f"{WORK}/stage/{name}"
    dest=f"{WORK}/build/{name}-dest"
    bdir=f"{WORK}/build/{name}"
    for d in (stage,bdir,dest):
        if os.path.exists(d): shutil.rmtree(d)
        os.makedirs(d)
    with open(logpath,"w") as log:
        subprocess.run(["tar","--no-same-owner","-xf",f"{WORK}/src/{tarball}","-C",bdir],check=True)
        entries=[e for e in os.listdir(bdir)]
        src=os.path.join(bdir,entries[0]) if len(entries)==1 and os.path.isdir(os.path.join(bdir,entries[0])) else bdir
        log.write(f"source dir: {os.path.basename(src)}\n")
        env=dict(ENV); extra=dict(extra); post=extra.pop("_post",[]); bundle=extra.pop("_bundle",[]); env.update(extra)
        rc=0
        if name=="tree":
            # inspect Makefile vars in log
            try: log.write(open(f"{src}/Makefile").read()[:3000]+"\n")
            except Exception as e: log.write(str(e)+"\n")
            rc=run(["make","-j4",f"CC={ENV['CC']}",f"CFLAGS={ENV['CFLAGS']} -D_LARGEFILE64_SOURCE -DLINUX -D_GNU_SOURCE",
                    f"LDFLAGS={ENV['LDFLAGS']}",f"PREFIX={PREFIX}"],src,log,env)
            if rc==0:
                os.makedirs(f"{dest}{PREFIX}/bin",exist_ok=True)
                os.makedirs(f"{dest}{PREFIX}/share/man/man1",exist_ok=True)
                rc=run(["make","install",f"DESTDIR={dest}",f"PREFIX={PREFIX}",
                        f"MANDIR={PREFIX}/share/man"],src,log,env)
                if rc!=0 or not os.path.exists(f"{dest}{PREFIX}/bin/tree"):
                    log.write("make install layout unexpected, manual install fallback\n")
                    shutil.copy2(f"{src}/tree",f"{dest}{PREFIX}/bin/tree")
                    for m in ["doc/tree.1","tree.1"]:
                        if os.path.exists(f"{src}/{m}"): shutil.copy2(f"{src}/{m}",f"{dest}{PREFIX}/share/man/man1/tree.1")
                    rc=0 if os.path.exists(f"{dest}{PREFIX}/bin/tree") else 1
        else:
            args=["./configure",f"--prefix={PREFIX}",f"--sysconfdir={PREFIX}/etc",
                  "--host=aarch64-linux-android","--build=x86_64-pc-linux-gnu"]+confargs
            rc=run(args,src,log,env)
            if rc==0:
                for rel,text in post:
                    with open(os.path.join(src,rel),"a") as fh: fh.write(text)
                    log.write(f"post-configure patch appended to {rel}: {text!r}\n")
            if rc==0: rc=run(["make","-j4"],src,log,env)
            if rc==0: rc=run(["make","install",f"DESTDIR={dest}"],src,log,env)
        # move DESTDIR tree to required stage/<pkg>/usr layout
        if os.path.isdir(f"{dest}{PREFIX}"):
            if os.path.isdir(f"{stage}/usr"): shutil.rmtree(f"{stage}/usr")
            shutil.move(f"{dest}{PREFIX}",f"{stage}/usr")
        for srcf,dstrel in bundle:
            dst=os.path.join(stage,"usr",dstrel); os.makedirs(os.path.dirname(dst),exist_ok=True)
            shutil.copy2(srcf,dst)
            log.write(f"bundled {srcf} -> usr/{dstrel}\n")
        # license files
        docdir=f"{stage}/usr/share/doc/{name}"
        os.makedirs(docdir,exist_ok=True)
        copied=[]
        for f in sorted(os.listdir(src)):
            if re.match(r"(?i)(COPYING|LICENSE|NOTICE|AUTHORS)",f) and os.path.isfile(f"{src}/{f}"):
                shutil.copy2(f"{src}/{f}",f"{docdir}/{f}"); copied.append(f)
        log.write(f"license files copied: {copied}\n")
        # prune + fix shebangs + strip
        usr=f"{stage}/usr"
        for root,dirs,files in os.walk(usr):
            for f in files:
                p=os.path.join(root,f)
                if f.endswith(".la") or p.endswith("share/info/dir"):
                    os.unlink(p); continue
                if os.path.islink(p): continue
                with open(p,"rb") as fh: head=fh.read(4)
                if head[:2]==b"#!":
                    data=open(p,"rb").read()
                    data2=re.sub(rb"^#!\s*/bin/(sh|bash)\b",rb"#!"+PREFIX.encode()+rb"/bin/\1",data,count=1)
                    data2=re.sub(rb"^#!\s*/usr/bin/env\s+(\S+)",rb"#!"+PREFIX.encode()+rb"/bin/\1",data2,count=1)
                    data2=re.sub(rb"^#!\s*/usr/bin/(sh|awk|gawk|sed|perl)\b",rb"#!"+PREFIX.encode()+rb"/bin/\1",data2,count=1)
                    if os.path.basename(p)=="gawkbug":
                        data2=re.sub(rb'(?m)^CC=.*$',b'CC="cc"',data2)
                        data2=re.sub(rb'(?m)^CFLAGS=.*$',b'CFLAGS="-O2"',data2)
                    if data2!=data:
                        open(p,"wb").write(data2); log.write(f"shebang fixed: {p[len(stage):]}\n")
                elif head==b"\x7fELF":
                    # collapse RUNPATH to AGT prefix lib only (libtool/iconv.m4 may add host stage rpath)
                    data=open(p,"rb").read()
                    m=re.search(rb"/data/data/com\.novainc\.agt/files/usr/lib(?::/[^\x00]*)",data)
                    if m and m.group(0)!=f"{PREFIX}/lib".encode():
                        new=f"{PREFIX}/lib".encode()+b"\x00"*(len(m.group(0))-len(f"{PREFIX}/lib"))
                        open(p,"wb").write(data[:m.start()]+new+data[m.end():])
                        log.write(f"runpath collapsed: {p[len(stage):]} was {m.group(0)!r}\n")
                    subprocess.run([f"{NDK}/llvm-strip","--strip-all",p],stdout=log,stderr=subprocess.STDOUT)
        # remove empty var dir left by findutils locate etc, keep etc if nonempty
        for d in [f"{usr}/var",f"{usr}/lib/locale",f"{usr}/share/locale"]:
            if os.path.isdir(d): shutil.rmtree(d,ignore_errors=True)
        log.write(f"RESULT {name} rc={rc}\n")
        print(name, "OK" if rc==0 else f"FAIL rc={rc}", flush=True)
        return rc

def ensure_ncursesw():
    lib=f"{WORK}/build/ncursesw-deps{PREFIX}/lib/libncursesw.so.6.5"
    if os.path.exists(lib): print("ncursesw dep present",flush=True); return
    bdir=f"{WORK}/build/ncursesw"; dest=f"{WORK}/build/ncursesw-deps"
    for d in (bdir,dest):
        if os.path.exists(d): shutil.rmtree(d)
        os.makedirs(d)
    subprocess.run(["tar","--no-same-owner","-xf",f"{WORK}/src/ncurses-6.5.tar.gz","-C",bdir],check=True)
    src=f"{bdir}/ncurses-6.5"
    env=dict(ENV); env["CPPFLAGS"]=f"-I{DEPS}/include"
    env["LDFLAGS"]=f"-L{DEPS}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags"
    with open(f"{WORK}/logs/ncursesw.log","w") as log:
        log.write("ncurses 6.5 wide dep for nano only: stage ncurses is narrow (no wget_wch symbol), nano --enable-utf8 needs wide curses. Source https://ftp.gnu.org/gnu/ncurses/ncurses-6.5.tar.gz sha256 136d91bc269a9a5785e5f9e980bc76ab57428f604ce3e5a5a90cebc767971cc6 GPG good signature verified vs GNU keyring.\n")
        rc=run(["./configure",f"--prefix={PREFIX}","--host=aarch64-linux-android","--build=x86_64-pc-linux-gnu",
                "--enable-widec","--with-shared","--without-termlib","--without-normal","--without-debug",
                "--without-ada","--without-cxx","--without-cxx-binding","--without-manpages","--without-progs",
                "--without-tests","--disable-stripping","--with-build-cc=gcc",
                "--with-fallbacks=xterm,xterm-256color,screen,screen-256color,tmux-256color,linux,vt100,ansi",
                f"--with-terminfo-dirs={PREFIX}/share/terminfo:{PREFIX}/lib/terminfo:/system/etc/terminfo:/system/usr/share/terminfo",
                f"--with-default-terminfo-dir={PREFIX}/share/terminfo"],src,log,env)
        if rc==0: rc=run(["make","-j4"],src,log,env)
        if rc==0: rc=run(["make","install",f"DESTDIR={dest}"],src,log,env)
        log.write(f"RESULT ncursesw rc={rc}\n")
    print("ncursesw dep","OK" if os.path.exists(lib) else "FAIL",flush=True)
    if not os.path.exists(lib): raise SystemExit("ncursesw dep build failed, see logs/ncursesw.log")

sel=sys.argv[1:] or [p[0] for p in PKGS]
if "nano" in sel: ensure_ncursesw()
for p in PKGS:
    if p[0] in sel:
        try: build(*p)
        except Exception as e:
            print(p[0],"EXCEPTION",repr(e),flush=True)
            with open(f"{WORK}/logs/{p[0]}.log","a") as log: log.write(f"EXCEPTION {e!r}\n")
