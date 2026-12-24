#!/usr/bin/env python3
import os, json, hashlib, subprocess, re, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from build import PKGS, ROOT, PREFIX, NDK
READELF=f"{NDK}/llvm-readelf"
CHECKSUM_NOTE={
 "htop":"verified against upstream htop-3.4.1.tar.xz.sha256 (match)",
 "tar":"upstream .sig exists at ftp.gnu.org; sha256 computed locally, signature not gpg-verified (no keyring on VM)",
 "gzip":"upstream .sig exists at ftp.gnu.org; sha256 computed locally, signature not gpg-verified",
 "wget":"upstream .sig exists at ftp.gnu.org; sha256 computed locally, signature not gpg-verified",
 "make":"upstream .sig exists at ftp.gnu.org; sha256 computed locally, signature not gpg-verified",
 "rsync":"upstream .asc exists at download.samba.org; sha256 computed locally, signature not gpg-verified",
}
def sha256(p):
    h=hashlib.sha256()
    with open(p,'rb') as f:
        for c in iter(lambda:f.read(1<<20),b''): h.update(c)
    return h.hexdigest()
def elf_info(path):
    out=subprocess.run([READELF,"-h","-l","-d",path],capture_output=True,text=True).stdout
    machine=re.search(r"Machine:\s*(.+)",out)
    interp=re.search(r"Requesting program interpreter: ([^\]]+)\]",out)
    needed=re.findall(r"\(NEEDED\).*\[([^\]]+)\]",out)
    runpath=re.findall(r"\((?:RUNPATH|RPATH)\).*\[([^\]]+)\]",out)
    symtab="(SYMTAB)" in out
    return dict(machine=machine.group(1).strip() if machine else None,
                interpreter=interp.group(1) if interp else None,
                needed=needed, runpath=runpath, has_symtab=symtab)
def main():
    pkgs=[]; failures=[]
    for name,p in PKGS.items():
        stage=f"{ROOT}/stage/{name}/usr"
        dl=f"{ROOT}/dl/{p['file']}"
        entry=dict(name=name,version=p["ver"],source_url=p["url"],
                   sha256=sha256(dl) if os.path.exists(dl) else None,
                   checksum_note=CHECKSUM_NOTE.get(name,"no upstream checksum file found; sha256 computed locally from official tarball"),
                   depends=p.get("depends",[]),
                   proof_command=p["proof"], proof_expect=p["expect"],
                   stage=f"stage/{name}/usr", prefix=PREFIX)
        if not os.path.isdir(stage):
            log=f"{ROOT}/logs/{name}.log"; errs=[]
            if os.path.exists(log):
                for line in open(log,errors="ignore"):
                    if "error:" in line or "configure: error" in line:
                        errs.append(line.strip())
            entry.update(status="failed",stage_bytes=0,files=[],needed_libs=[],
                         failure_exact_compiler_error=errs[-6:] or ["build in progress at manifest snapshot; stage not landed and not verified (no compiler error in log yet)"])
            failures.append(entry); pkgs.append(entry); continue
        files=[]; total=0; needed=set(); elf={}; bad=[]
        for dp,dns,fns in os.walk(stage):
            for fn in sorted(fns):
                fp=os.path.join(dp,fn); rel=os.path.relpath(fp,stage)
                if os.path.islink(fp):
                    files.append(rel+" -> "+os.readlink(fp)); continue
                sz=os.path.getsize(fp); total+=sz; files.append(rel)
                data=open(fp,'rb').read()
                if b"com.termux" in data: bad.append(rel+": contains com.termux")
                if data[:4]==b"\x7fELF":
                    info=elf_info(fp); elf[rel]=info; needed.update(info["needed"])
                    if info["machine"]!="AArch64": bad.append(rel+f": machine {info['machine']}")
                    if info["interpreter"] and info["interpreter"]!="/system/bin/linker64":
                        bad.append(rel+f": interpreter {info['interpreter']}")
                    if info["runpath"] != [f"{PREFIX}/lib"]:
                        bad.append(rel+f": RUNPATH {info['runpath']}")
                    if b"/home/hatch" in data: bad.append(rel+": contains host path /home/hatch")
                elif sz<2_000_000 and b"\x00" not in data[:4096]:
                    try: txt=data.decode()
                    except Exception: continue
                    if txt.startswith("#!") and not txt.startswith("#!"+PREFIX+"/"):
                        bad.append(rel+": shebang "+txt.splitlines()[0])
                    if "/home/hatch" in txt and "share/doc" not in rel and "share/man" not in rel and "share/info" not in rel:
                        bad.append(rel+": contains host path /home/hatch")
        entry.update(status="ok" if not bad else "built_with_issues",
                     stage_bytes=total, files=files, elf=elf,
                     needed_libs=sorted(needed), issues=bad,
                     license_dir=f"stage/{name}/usr/share/doc/{name}")
        pkgs.append(entry)
    manifest=dict(prefix=PREFIX, arch="aarch64", api=26,
                  toolchain="NDK 28.2.13676358 aarch64-linux-android26-clang",
                  runpath=f"{PREFIX}/lib",
                  notes=["Official upstream tarballs only; termux-packages not used.",
                         "No OpenSSH / no SSH package built. rsync (if built) bundles no ssh binary.",
                         "ELF stripped with llvm-strip --strip-unneeded; archives --strip-debug.",
                         "tmux links libevent statically in this stage (NEEDED has no libevent; libevent dev symlinks were added to libevent stage after tmux build, a tmux rebuild would link shared). tmux depends therefore lists ncurses only.",
                         "Proof commands are for on-device run under the AGT prefix; not executed on host (aarch64 bionic)."],
                  packages=pkgs)
    with open(f"{ROOT}/manifest.json","w") as f: json.dump(manifest,f,indent=2)
    for e in pkgs:
        print(e["name"], e["status"], e.get("stage_bytes"), "needed:", ",".join(e.get("needed_libs",[])),
              ("ISSUES: "+"; ".join(e.get("issues",[]))) if e.get("issues") else "",
              ("FAIL: "+str(e.get("failure_exact_compiler_error"))) if e["status"]=="failed" else "")
if __name__=="__main__": main()
