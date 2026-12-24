#!/usr/bin/env python3
import os, sys, shutil, subprocess, hashlib, json, re, glob
HOME=os.path.expanduser("~")
ROOT=f"{HOME}/workspace/agt-termux-scale/group-b"
PREFIX="/data/data/com.novainc.agt/files/usr"
NDK=f"{HOME}/workspace/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin"
STAGE1=f"{HOME}/workspace/Agt-tools/native-build/stage/usr"
DEPS=f"{HOME}/workspace/agt-package-native/deps/usr"
OVERLAY=f"{ROOT}/overlay/usr"

PKGS={
 "tar": dict(ver="1.35", file="tar-1.35.tar.xz", src="tar-1.35",
   url="https://ftp.gnu.org/gnu/tar/tar-1.35.tar.xz",
   args=["--disable-nls","--without-selinux","--disable-acl","--disable-xattr"],
   proof=f"{PREFIX}/bin/tar --version", expect="tar (GNU tar) 1.35", depends=["libiconv"]),
 "gzip": dict(ver="1.13", file="gzip-1.13.tar.xz", src="gzip-1.13",
   url="https://ftp.gnu.org/gnu/gzip/gzip-1.13.tar.xz",
   args=["--disable-nls"],
   proof=f"{PREFIX}/bin/gzip --version", expect="gzip 1.13", depends=[]),
 "make": dict(ver="4.4.1", file="make-4.4.1.tar.gz", src="make-4.4.1",
   url="https://ftp.gnu.org/gnu/make/make-4.4.1.tar.gz",
   args=["--disable-nls","--without-guile"],
   proof=f"{PREFIX}/bin/make --version", expect="GNU Make 4.4.1", depends=[]),
 "wget": dict(ver="1.25.0", file="wget-1.25.0.tar.gz", src="wget-1.25.0",
   url="https://ftp.gnu.org/gnu/wget/wget-1.25.0.tar.gz",
   args=["--with-ssl=openssl","--without-libpsl","--without-libidn2","--without-libuuid",
         "--disable-nls","--disable-iri","--with-libssl-prefix="+OVERLAY],
   proof=f"{PREFIX}/bin/wget --version", expect="GNU Wget 1.25.0", depends=["openssl","zlib","libiconv"]),
 "libevent": dict(ver="2.1.12-stable", file="libevent-2.1.12-stable.tar.gz", src="libevent-2.1.12-stable",
   url="https://github.com/libevent/libevent/releases/download/release-2.1.12-stable/libevent-2.1.12-stable.tar.gz",
   args=["--disable-samples","--disable-regress","--disable-debug-mode","--enable-openssl"],
   proof=f"ls {PREFIX}/lib/libevent_core.so {PREFIX}/lib/libevent_extra.so {PREFIX}/lib/libevent_openssl.so",
   expect="libevent_core.so", depends=["openssl"]),
 "tmux": dict(ver="3.5a", file="tmux-3.5a.tar.gz", src="tmux-3.5a",
   url="https://github.com/tmux/tmux/releases/download/3.5a/tmux-3.5a.tar.gz",
   args=["--disable-utf8proc","--disable-dependency-tracking"],
   proof=f"{PREFIX}/bin/tmux -V", expect="tmux 3.5a", depends=["ncurses"]),
 "htop": dict(ver="3.4.1", file="htop-3.4.1.tar.xz", src="htop-3.4.1",
   url="https://github.com/htop-dev/htop/releases/download/3.4.1/htop-3.4.1.tar.xz",
   args=["--disable-capabilities","--disable-sensors","--disable-hwloc","--disable-vserver","--disable-unicode"],
   proof=f"{PREFIX}/bin/htop --version", expect="htop 3.4.1", depends=["ncurses"]),
 "rsync": dict(ver="3.3.0", file="rsync-3.3.0.tar.gz", src="rsync-3.3.0",
   url="https://download.samba.org/pub/rsync/src/rsync-3.3.0.tar.gz",
   args=["--disable-xxhash","--disable-zstd","--disable-lz4","--disable-openssl",
         "--disable-acl-support","--disable-xattr-support","--disable-iconv",
         "--with-included-popt","--disable-simd","--disable-md5-asm"],
   proof=f"{PREFIX}/bin/rsync --version", expect="rsync  version 3.3.0", depends=["libiconv"]),
 "zsh": dict(ver="5.9", file="zsh-5.9.tar.xz", src="zsh-5.9",
   url="https://sourceforge.net/projects/zsh/files/zsh/5.9/zsh-5.9.tar.xz/download",
   args=["--disable-pcre","--disable-cap","--enable-multibyte","--with-tcsetpgrp","--enable-etcdir=/data/data/com.novainc.agt/files/usr/etc",
         "--enable-function-subdirs",
         f"--enable-site-fndir={PREFIX}/share/zsh/site-functions",
         f"--enable-fndir={PREFIX}/share/zsh/5.9/functions",
         f"--enable-scriptdir={PREFIX}/share/zsh/5.9/scripts",
         f"--enable-site-scriptdir={PREFIX}/share/zsh/site-scripts"],
   proof=f"{PREFIX}/bin/zsh --version", expect="zsh 5.9", depends=["ncurses","libiconv"]),
 "zip": dict(ver="3.0", file="zip30.tar.gz", src="zip30",
   url="https://downloads.sourceforge.net/project/infozip/Zip%203.x%20%28latest%29/3.0/zip30.tar.gz",
   proof=f"{PREFIX}/bin/zip -v", expect="Zip 3.0", depends=["libbz2"]),
 "unzip": dict(ver="6.0", file="unzip60.tar.gz", src="unzip60",
   url="https://downloads.sourceforge.net/project/infozip/UnZip%206.x%20%28latest%29/UnZip%206.0/unzip60.tar.gz",
   proof=f"{PREFIX}/bin/unzip -v", expect="UnZip 6.00", depends=["libbz2"]),
}
# cache vars that help gnulib / zsh cross
CACHE={
 "zsh": ["zsh_cv_sys_dynamic_clash_ok=yes","zsh_cv_sys_dynamic_rtld_global=yes",
         "zsh_cv_sys_dynamic_execsyms=yes","zsh_cv_sys_dynamic_strip_exe=yes",
         "zsh_cv_sys_dynamic_strip_lib=yes","zsh_cv_sys_elf=yes",
         "zsh_cv_sys_tigetent=yes","ac_cv_func_setpgrp_void=yes",
         "zsh_cv_func_getpgrp_void=yes","ac_cv_func_getpgrp_void=yes",
         "zsh_cv_sys_path_max=yes"],
 "tar": ["ac_cv_type_timezone_t=no","gl_cv_func_getcwd_abort_bug=no","ac_cv_func_malloc_0_nonnull=yes",
         "ac_cv_func_realloc_0_nonnull=yes","gl_cv_func_malloc_posix=yes",
         "gl_cv_func_realloc_posix=yes"],
 "gzip": ["gl_cv_func_getcwd_abort_bug=no","ac_cv_func_malloc_0_nonnull=yes"],
 "wget": ["ac_cv_type_timezone_t=no","gl_cv_func_getcwd_abort_bug=no","ac_cv_func_malloc_0_nonnull=yes"],
 "make": ["ac_cv_func_setvbuf_reversed=no"],
 "rsync": ["ac_cv_func_utimensat=yes"],
 "htop": ["ac_cv_header_execinfo_h=no"],
}

def env():
    e=dict(os.environ)
    e.update(
      CC=f"{NDK}/aarch64-linux-android26-clang",
      CXX=f"{NDK}/aarch64-linux-android26-clang++",
      AR=f"{NDK}/llvm-ar", RANLIB=f"{NDK}/llvm-ranlib", STRIP=f"{NDK}/llvm-strip",
      NM=f"{NDK}/llvm-nm", OBJDUMP=f"{NDK}/llvm-objdump", READELF=f"{NDK}/llvm-readelf",
      LD=f"{NDK}/ld.lld",
      CPPFLAGS=f"-I{OVERLAY}/include",
      CFLAGS=f"-O2 -fPIC -ffile-prefix-map={ROOT}=. -ffile-prefix-map={HOME}=.",
      CXXFLAGS=f"-O2 -fPIC -ffile-prefix-map={ROOT}=. -ffile-prefix-map={HOME}=.",
      LDFLAGS=f"-L{OVERLAY}/lib -Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
      PKG_CONFIG_PATH=f"{OVERLAY}/lib/pkgconfig",
      PKG_CONFIG_LIBDIR=f"{OVERLAY}/lib/pkgconfig",
      FORCE_UNSAFE_CONFIGURE="1",
      LIBEVENT_CFLAGS=f"-I{OVERLAY}/include",
      LIBEVENT_LIBS=f"-L{OVERLAY}/lib -levent",
      LIBNCURSES_CFLAGS=f"-I{OVERLAY}/include",
      LIBNCURSES_LIBS=f"-L{OVERLAY}/lib -lncurses",
      LIBS="",
    )
    e.pop("PKG_CONFIG_SYSROOT_DIR",None)
    return e

EXTRA_ENV={"tmux":{"YACC":"true","LEX":"true"}}
def run(cmd, cwd, log, e=None, check=True):
    with open(log,"a") as lf:
        lf.write("\n$ "+" ".join(cmd)+f"  (cwd={cwd})\n"); lf.flush()
        r=subprocess.run(cmd,cwd=cwd,env=e or env(),stdout=lf,stderr=subprocess.STDOUT)
    if check and r.returncode!=0:
        raise RuntimeError(f"command failed {r.returncode}: {' '.join(cmd)} see {log}")
    return r.returncode

def setup_overlay():
    if os.path.exists(f"{ROOT}/overlay"): shutil.rmtree(f"{ROOT}/overlay")
    os.makedirs(f"{OVERLAY}/include"); os.makedirs(f"{OVERLAY}/lib/pkgconfig")
    for base in (STAGE1,DEPS):
        for p in glob.glob(base+"/include/*"):
            dst=f"{OVERLAY}/include/"+os.path.basename(p)
            if not os.path.lexists(dst): os.symlink(p,dst)
        for p in glob.glob(base+"/lib/*"):
            if os.path.isdir(p) and not os.path.islink(p): continue
            dst=f"{OVERLAY}/lib/"+os.path.basename(p)
            if not os.path.lexists(dst): os.symlink(p,dst)
        for p in glob.glob(base+"/lib/pkgconfig/*.pc"):
            dst=f"{OVERLAY}/lib/pkgconfig/"+os.path.basename(p)
            if not os.path.lexists(dst): os.symlink(p,dst)
    # ncurses top level headers + wide/tinfo aliases (SONAME stays libncurses.so.6)
    for h in ("curses.h","ncurses.h","term.h","panel.h","form.h","menu.h","termcap.h","unctrl.h"):
        src=f"{OVERLAY}/include/ncurses/{h}"; dst=f"{OVERLAY}/include/{h}"
        if os.path.exists(src) and not os.path.lexists(dst): os.symlink(src,dst)
    for alias in ("libncursesw.so","libtinfo.so","libtermcap.so"):
        dst=f"{OVERLAY}/lib/{alias}"
        if not os.path.lexists(dst): os.symlink(f"{STAGE1}/lib/libncurses.so",dst)
    for name in ("ncurses","ncursesw","tinfo"):
        with open(f"{OVERLAY}/lib/pkgconfig/{name}.pc","w") as f:
            f.write(f"prefix={OVERLAY}\nexec_prefix=${{prefix}}\nlibdir=${{exec_prefix}}/lib\nincludedir=${{prefix}}/include\n\nName: {name}\nDescription: ncurses (AGT stage)\nVersion: 6.4\nLibs: -L${{libdir}} -lncurses\nCflags: -I${{includedir}}\n")
    # libevent from our stage if built
    le=f"{ROOT}/stage/libevent/usr"
    if os.path.isdir(le):
        for p in glob.glob(le+"/include/*"):
            dst=f"{OVERLAY}/include/"+os.path.basename(p)
            if os.path.lexists(dst): os.remove(dst)
            os.symlink(p,dst)
        for p in glob.glob(le+"/lib/*"):
            if os.path.isdir(p) and not os.path.islink(p): continue
            dst=f"{OVERLAY}/lib/"+os.path.basename(p)
            if os.path.lexists(dst): os.remove(dst)
            os.symlink(p,dst)
        for p in glob.glob(le+"/lib/pkgconfig/*.pc"):
            txt=open(p).read().replace(f"prefix={PREFIX}",f"prefix={le}")
            txt=re.sub(r"^prefix=.*$",f"prefix={le}",txt,flags=re.M)
            open(f"{OVERLAY}/lib/pkgconfig/"+os.path.basename(p),"w").write(txt)

def extract(name):
    p=PKGS[name]; srcdir=f"{ROOT}/src/{p['src']}"
    if os.path.exists(srcdir): shutil.rmtree(srcdir)
    os.makedirs(f"{ROOT}/src",exist_ok=True)
    subprocess.run(["tar","xf",f"{ROOT}/dl/{p['file']}","-C",f"{ROOT}/src"],check=True)
    return srcdir

def finish_stage(name, srcdir):
    """DESTDIR tree at ROOT/dest/<name><PREFIX> -> stage/<name>/usr ; licenses; strip; shebangs"""
    dest=f"{ROOT}/dest/{name}"; staged=f"{dest}{PREFIX}"
    stage=f"{ROOT}/stage/{name}/usr"
    if os.path.exists(f"{ROOT}/stage/{name}"): shutil.rmtree(f"{ROOT}/stage/{name}")
    os.makedirs(os.path.dirname(stage),exist_ok=True)
    shutil.move(staged,stage)
    shutil.rmtree(dest,ignore_errors=True)
    # licenses
    doc=f"{stage}/share/doc/{name}"; os.makedirs(doc,exist_ok=True)
    pats=["LICENSE*","LICENCE*","COPYING*","NOTICE*","README*","AUTHORS*","INSTALL*","ChangeLog*","HISTORY*","WHERE","Contents"]
    copied=[]
    for pat in pats:
        for p in glob.glob(os.path.join(srcdir,pat)):
            if os.path.isfile(p):
                shutil.copy2(p,doc+"/"+os.path.basename(p)); copied.append(os.path.basename(p))
    # shebang + script path fixes, strip ELF
    for dirpath,_,files in os.walk(stage):
        for fn in files:
            fp=os.path.join(dirpath,fn)
            if os.path.islink(fp): continue
            with open(fp,"rb") as fh: magic=fh.read(4)
            if magic==b"\x7fELF":
                subprocess.run([f"{NDK}/llvm-strip","--strip-unneeded","--remove-section=.comment",fp],check=False)
            elif fn.endswith(".a"):
                subprocess.run([f"{NDK}/llvm-strip","--strip-debug",fp],check=False)
            else:
                try:
                    data=open(fp,"rb").read()
                    if b"\x00" in data[:4096] or len(data)>2_000_000: continue
                    txt=data.decode("utf-8",errors="strict")
                except Exception: continue
                orig=txt
                txt=re.sub(r"^#!\s*/bin/sh\b",f"#!{PREFIX}/bin/sh",txt,flags=re.M)
                txt=re.sub(r"^#!\s*/usr/bin/env\s+(\S+)",rf"#!{PREFIX}/bin/\1",txt,flags=re.M)
                txt=re.sub(r"^#!\s*/bin/(\S+)",rf"#!{PREFIX}/bin/\1",txt,flags=re.M)
                txt=re.sub(r"^#!\s*/usr/bin/(\S+)",rf"#!{PREFIX}/bin/\1",txt,flags=re.M)
                txt=re.sub(r"^#!\s*/usr/local/bin/(\S+)",rf"#!{PREFIX}/bin/\1",txt,flags=re.M)
                if "/bin/" in fp or txt.startswith("#!"):
                    txt=txt.replace("/tmp/",f"{PREFIX}/tmp/")
                if txt!=orig: open(fp,"w").write(txt)
    scrub_stage(stage)
    return stage,copied


GLOB_C = r"""
/* Minimal glob(3) for bionic API 26 (glob introduced in API 28).
   Supports *, ?, [...] per path component via fnmatch; no brace expansion,
   no tilde expansion (tmux passes absolute patterns). Written for AGT. */
#include <sys/stat.h>
#include <dirent.h>
#include <fnmatch.h>
#include <glob.h>
#include <stdlib.h>
#include <string.h>
static int cmpstr(const void *a, const void *b){ return strcmp(*(char *const *)a, *(char *const *)b); }
struct list { char **v; size_t n, cap; };
static int push(struct list *l, char *s){
  if(l->n==l->cap){ size_t nc=l->cap?l->cap*2:16; char **nv=realloc(l->v,nc*sizeof(char*)); if(!nv) return -1; l->v=nv; l->cap=nc; }
  l->v[l->n++]=s; return 0;
}
static void freelist(struct list *l){ for(size_t i=0;i<l->n;i++) free(l->v[i]); free(l->v); l->v=NULL; l->n=l->cap=0; }
static int has_magic(const char *s){ for(;*s;s++){ if(*s=='*'||*s=='?'||*s=='[') return 1; if(*s=='\\'&&s[1]) s++; } return 0; }
static char *joinpath(const char *dir, const char *name){
  if(!dir || !*dir) return strdup(name);
  size_t dl=strlen(dir); int slash = dl && dir[dl-1]!='/';
  char *r=malloc(dl+slash+strlen(name)+1); if(!r) return NULL;
  memcpy(r,dir,dl); if(slash) r[dl++]='/'; strcpy(r+dl,name); return r;
}
int glob(const char *pattern, int flags, int (*errfunc)(const char *, int), glob_t *pglob){
  (void)errfunc;
  pglob->gl_pathc=0; pglob->gl_pathv=NULL; pglob->gl_offs=0; pglob->gl_flags=flags;
  if(!pattern || !*pattern) return GLOB_NOMATCH;
  char *pat=strdup(pattern); if(!pat) return GLOB_NOSPACE;
  struct list cur={0}, next={0};
  int absolute = pat[0]=='/';
  if(push(&cur, strdup(absolute?"/":""))<0){ free(pat); return GLOB_NOSPACE; }
  char *save=NULL;
  for(char *comp=strtok_r(pat,"/",&save); comp; comp=strtok_r(NULL,"/",&save)){
    next.n=0;
    if(!has_magic(comp)){
      for(size_t i=0;i<cur.n;i++){ char *j=joinpath(cur.v[i],comp); if(!j||push(&next,j)<0){ free(j); goto nospace; } }
    } else {
      for(size_t i=0;i<cur.n;i++){
        const char *dir = cur.v[i][0]?cur.v[i]:".";
        DIR *d=opendir(dir); if(!d) continue;
        struct dirent *de;
        while((de=readdir(d))!=NULL){
          if(fnmatch(comp,de->d_name,FNM_PERIOD)==0){
            char *j=joinpath(cur.v[i],de->d_name); if(!j||push(&next,j)<0){ free(j); closedir(d); goto nospace; }
          }
        }
        closedir(d);
      }
      if(next.n && !(flags&GLOB_NOSORT)) qsort(next.v,next.n,sizeof(char*),cmpstr);
    }
    freelist(&cur); cur=next; next.v=NULL; next.n=next.cap=0;
    if(cur.n==0){ free(pat); freelist(&cur); if(flags&GLOB_NOCHECK){ char **a=malloc(2*sizeof(char*)); if(!a) return GLOB_NOSPACE; a[0]=strdup(pattern); a[1]=NULL; pglob->gl_pathc=1; pglob->gl_pathv=a; return 0; } return GLOB_NOMATCH; }
  }
  free(pat);
  /* keep only existing paths */
  struct list out={0};
  for(size_t i=0;i<cur.n;i++){
    struct stat st;
    if(lstat(cur.v[i],&st)==0){ if(push(&out,cur.v[i])<0){ cur.v[i]=NULL; freelist(&cur); freelist(&out); return GLOB_NOSPACE; } cur.v[i]=NULL; }
  }
  freelist(&cur);
  if(out.n==0){ freelist(&out); if(flags&GLOB_NOCHECK){ char **a=malloc(2*sizeof(char*)); if(!a) return GLOB_NOSPACE; a[0]=strdup(pattern); a[1]=NULL; pglob->gl_pathc=1; pglob->gl_pathv=a; return 0; } return GLOB_NOMATCH; }
  if(!(flags&GLOB_NOSORT)) qsort(out.v,out.n,sizeof(char*),cmpstr);
  /* dedupe */
  size_t w=1; for(size_t i=1;i<out.n;i++){ if(strcmp(out.v[i],out.v[w-1])==0) free(out.v[i]); else out.v[w++]=out.v[i]; }
  out.n=w;
  char **argv=malloc((out.n+1)*sizeof(char*)); if(!argv){ freelist(&out); return GLOB_NOSPACE; }
  memcpy(argv,out.v,out.n*sizeof(char*)); argv[out.n]=NULL; free(out.v);
  pglob->gl_pathc=out.n; pglob->gl_pathv=argv;
  return 0;
nospace:
  free(pat); freelist(&cur); freelist(&next); return GLOB_NOSPACE;
}
void globfree(glob_t *pglob){
  if(!pglob || !pglob->gl_pathv) return;
  for(size_t i=0;i<pglob->gl_pathc;i++) free(pglob->gl_pathv[i]);
  free(pglob->gl_pathv); pglob->gl_pathv=NULL; pglob->gl_pathc=0;
}
"""

def post_extract(name, srcdir):
    if name in ("tar","wget"):
        # bionic declares timezone_t (struct __timezone_t*) at API 26 but
        # tzalloc/mktime_z/localtime_rz only from API 35. Force gnulib
        # replacement (ac_cv_type_timezone_t=no) and rename its struct to
        # bionic's tag so the typedef does not clash.
        for sub in ("gnu","lib"):
            d=os.path.join(srcdir,sub)
            if not os.path.isdir(d): continue
            for fn in os.listdir(d):
                if not fn.endswith((".h",".c",".in.h")): continue
                fp=os.path.join(d,fn); txt=open(fp,errors="ignore").read(); orig=txt
                txt=txt.replace("typedef struct tm_zone *timezone_t;",
                                "/* timezone_t typedef provided by bionic time.h */")
                txt=txt.replace("struct tm_zone","struct __timezone_t")
                if txt!=orig: open(fp,"w").write(txt)
    if name in ("tar","wget"):
        for rel in ("lib/wordsplit.c","src/wordsplit.c"):
            fp=os.path.join(srcdir,rel)
            if os.path.exists(fp):
                txt=open(fp).read()
                if "int glob(const char" not in txt:
                    txt=txt.replace("#include <glob.h>",
                      "#include <glob.h>\nint glob(const char *, int, int (*)(const char *, int), glob_t *);\nvoid globfree(glob_t *);",1)
                    open(fp,"w").write(txt)
    if name=="tmux":
        open(os.path.join(srcdir,"compat/glob-agt.c"),"w").write(GLOB_C)
        for rel in ("cmd-source-file.c","compat/getdtablecount.c"):
            fp=os.path.join(srcdir,rel); txt=open(fp).read()
            txt=txt.replace("#include <glob.h>",
              "#include <glob.h>\nint glob(const char *, int, int (*)(const char *, int), glob_t *);\nvoid globfree(glob_t *);",1)
            open(fp,"w").write(txt)
        fp=os.path.join(srcdir,"Makefile.in"); txt=open(fp).read()
        txt=txt.replace("cmd-source-file.$(OBJEXT) \\",
                        "cmd-source-file.$(OBJEXT) compat/glob-agt.$(OBJEXT) \\",1)
        open(fp,"w").write(txt)



def scrub_stage(stage):
    # .la/.pc host paths -> device prefix; ELF embedded NDK compiler path -> prefix/bin
    for dp,_,fns in os.walk(stage):
        for fn in fns:
            fp=os.path.join(dp,fn)
            if os.path.islink(fp): continue
            if fn.endswith((".la",".pc")):
                txt=open(fp,errors="ignore").read(); orig=txt
                for host in (OVERLAY,STAGE1,DEPS,f"{ROOT}/stage/libevent/usr"):
                    txt=txt.replace(host,PREFIX)
                txt=txt.replace(f"-L{ROOT}/obj ","").replace("-lglobagt ","")
                if txt!=orig: open(fp,"w").write(txt)
            else:
                data=open(fp,'rb').read()
                if data[:4]!=b"\x7fELF": continue
                for hostlib in (OVERLAY+"/lib",STAGE1+"/lib",DEPS+"/lib"):
                    for pat in (":"+hostlib, hostlib+":"):
                        bpat=pat.encode()
                        if bpat in data:
                            data=data.replace(bpat, b"\x00"*len(bpat))
                            open(fp,'wb').write(data)
                # embedded build-info strings (wget Compile:/Link:) host paths
                for host in (OVERLAY,STAGE1,DEPS,ROOT,HOME):
                    hb=host.encode()
                    if hb in data:
                        repl=PREFIX.encode() if len(hb)>=len(PREFIX) else b"."
                        data=data.replace(hb, repl+b" "*(len(hb)-len(repl)))
                        open(fp,'wb').write(data)
                needle=(NDK+"/").encode(); repl=(PREFIX+"/bin/").encode()
                if needle in data:
                    # replace in place, pad with NULs to keep offsets
                    out=bytearray(data); i=0
                    while True:
                        i=out.find(needle,i)
                        if i<0: break
                        end=out.find(b"\x00",i); old=bytes(out[i:end])
                        new=repl+old[len(needle):]
                        out[i:end]=new+b"\x00"*(len(old)-len(new)); i=end
                    open(fp,'wb').write(bytes(out))
    # dev symlinks for libtool android naming: libfoo-2.1.so -> libfoo.so
    libdir=os.path.join(stage,"lib")
    if os.path.isdir(libdir):
        for fn in os.listdir(libdir):
            m=re.match(r"^(lib.+)-[0-9][0-9.]*\.so$",fn)
            if m:
                link=os.path.join(libdir,m.group(1)+".so")
                if not os.path.lexists(link): os.symlink(fn,link)


def build_autotools(name):
    p=PKGS[name]; log=f"{ROOT}/logs/{name}.log"
    open(log,"w").write(f"build {name} {p['ver']} from {p['url']}\n")
    srcdir=extract(name); post_extract(name,srcdir)
    dest=f"{ROOT}/dest/{name}"
    if os.path.exists(dest): shutil.rmtree(dest)
    cmd=["./configure",f"--prefix={PREFIX}",f"--sysconfdir={PREFIX}/etc",f"--localstatedir={PREFIX}/var","--host=aarch64-linux-android",
         "--build=x86_64-pc-linux-gnu"]+p.get("args",[])+CACHE.get(name,[])
    # zsh configure rejects unknown cache? cache vars are VAR=val args, fine. --build may confuse zsh? keep.
    e=env(); e.update(EXTRA_ENV.get(name,{}))
    if name in ("tar","wget"):
        os.makedirs(f"{ROOT}/obj",exist_ok=True)
        open(f"{ROOT}/obj/glob-agt.c","w").write(GLOB_C)
        subprocess.run([e["CC"],"-O2","-fPIC","-c",f"{ROOT}/obj/glob-agt.c","-o",f"{ROOT}/obj/glob-agt.o"],check=True)
        subprocess.run([e["AR"],"rcs",f"{ROOT}/obj/libglobagt.a",f"{ROOT}/obj/glob-agt.o"],check=True)
        e["LIBS"]=f"-L{ROOT}/obj -lglobagt -L{OVERLAY}/lib -liconv"
    run(cmd,srcdir,log,e)
    if name in ("tar","wget"):
        for rel in ("lib/wordsplit.c","src/wordsplit.c"):
            fp=os.path.join(srcdir,rel)
            if os.path.exists(fp):
                txt=open(fp).read()
                if "int glob(const char" not in txt:
                    txt=txt.replace("#include <glob.h>",
                      "#include <glob.h>\nint glob(const char *, int, int (*)(const char *, int), glob_t *);\nvoid globfree(glob_t *);",1)
                    open(fp,"w").write(txt)
    if name=="tmux":
        # pregenerated parser must stay newer than grammar so stub yacc never runs
        for f in ("cmd-parse.c",):
            p=os.path.join(srcdir,f)
            if os.path.exists(p): os.utime(p,None)
    run(["make",f"-j{os.cpu_count()}"],srcdir,log,e)
    run(["make","install",f"DESTDIR={dest}"],srcdir,log)
    stage,copied=finish_stage(name,srcdir)
    print(name,"OK stage",stage,"licenses",copied)

def build_zip():
    name="zip"; p=PKGS[name]; log=f"{ROOT}/logs/{name}.log"
    open(log,"w").write(f"build zip {p['ver']} from {p['url']}\n")
    srcdir=extract(name); e=env()
    dest=f"{ROOT}/dest/{name}"; staged=f"{dest}{PREFIX}"
    os.makedirs(staged+"/bin",exist_ok=True); os.makedirs(staged+"/share/man/man1",exist_ok=True)
    # unix/Makefile generic target; override CC/CFLAGS/LFLAGS
    # direct zips target: generic would run unix/configure probes with cross CC
    run(["make","-f","unix/Makefile","zips",
         f"CC={e['CC']}", f"CFLAGS=-O2 -fPIC -std=gnu89 -I. -I{OVERLAY}/include -DUNIX -DLARGE_FILE_SUPPORT -DUNICODE_SUPPORT -DUTF8_MAYBE_NATIVE -DHAVE_DIRENT_H -DSTDC_HEADERS -DHAVE_TERMIOS_H -DNO_LCHMOD -DBZIP2_SUPPORT",
         f"LFLAGS1=-Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
         f"LFLAGS2=-L{OVERLAY}/lib -lbz2",
         "LOCAL_ZIP=","IZ_BZIP2=","OCRCU8=crc32_.o","OCRCTB="],srcdir,log,e)
    for b in ("zip","zipnote","zipcloak","zipsplit"):
        shutil.copy2(f"{srcdir}/{b}",f"{staged}/bin/{b}")
    for m in glob.glob(srcdir+"/man/*.1"):
        shutil.copy2(m,staged+"/share/man/man1/"+os.path.basename(m))
    stage,copied=finish_stage(name,srcdir)
    print(name,"OK",stage,copied)

def build_unzip():
    name="unzip"; p=PKGS[name]; log=f"{ROOT}/logs/{name}.log"
    open(log,"w").write(f"build unzip {p['ver']} from {p['url']}\n")
    srcdir=extract(name); e=env()
    dest=f"{ROOT}/dest/{name}"; staged=f"{dest}{PREFIX}"
    os.makedirs(staged+"/bin",exist_ok=True); os.makedirs(staged+"/share/man/man1",exist_ok=True)
    # direct unzips target: generic would run unix/configure probes with cross CC
    bzlink=os.path.join(srcdir,"bz2link"); os.makedirs(bzlink,exist_ok=True)
    for src,dst in [(f"{OVERLAY}/include/bzlib.h","bzlib.h"),(f"{OVERLAY}/lib/libbz2.so","libbz2.so")]:
        d=os.path.join(bzlink,dst)
        if os.path.lexists(d): os.remove(d)
        os.symlink(src,d)
    run(["make","-f","unix/Makefile","unzips",
         f"CC={e['CC']}", f"LD={e['CC']}",
         "CF=-O2 -fPIC -std=gnu89 -I. -Ibz2link -DUNIX -DLARGE_FILE_SUPPORT -DUNICODE_SUPPORT -DUTF8_MAYBE_NATIVE -DNO_LCHMOD -DHAVE_DIRENT_H -DSTDC -DUSE_BZIP2",
         f"LFLAGS1=-Wl,-rpath,{PREFIX}/lib -Wl,--enable-new-dtags",
         "LF2=","SL2=","FL2=",
         "IZ_BZIP2=bz2link","D_USE_BZ2=-DUSE_BZIP2","L_BZ2=-lbz2","LIBBZ2=",
         "LOCAL_UNZIP="],srcdir,log,e)
    for b in ("unzip","funzip","unzipsfx","zipgrep","zipinfo"):
        src=f"{srcdir}/{b}"
        if os.path.exists(src): shutil.copy2(src,f"{staged}/bin/{b}")
    # zipinfo is usually symlink to unzip; keep copy if real file, else symlink
    for m in glob.glob(srcdir+"/man/*.1"):
        shutil.copy2(m,staged+"/share/man/man1/"+os.path.basename(m))
    zi=os.path.join(staged,"bin/zipinfo")
    if not os.path.lexists(zi): os.symlink("unzip",zi)
    zg=os.path.join(srcdir,"unix/zipgrep")
    if os.path.exists(zg):
        shutil.copy2(zg,staged+"/bin/zipgrep"); os.chmod(staged+"/bin/zipgrep",0o755)
    stage,copied=finish_stage(name,srcdir)
    print(name,"OK",stage,copied)

if __name__=="__main__":
    setup_overlay()
    for name in sys.argv[1:]:
        try:
            if name=="zip": build_zip()
            elif name=="unzip": build_unzip()
            else: build_autotools(name)
            if name=="libevent": setup_overlay()
        except Exception as ex:
            print(name,"FAILED",ex)
            # tail log
            try:
                lines=open(f"{ROOT}/logs/{name}.log").readlines()
                print("".join(lines[-40:]))
            except Exception: pass
