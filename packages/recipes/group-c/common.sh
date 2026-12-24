source $HOME/workspace/agt-termux-scale/group-c/env.sh
extract(){ # tarball dirname
  cd $WORK/build
  rm -rf "$2"; mkdir -p "$2"
  tar -xf $WORK/src/$1 -C "$2" --strip-components=1
  cd "$2"
}
finalize(){ # pkg srcdir licensefiles...
  local pkg=$1; shift; local srcdir=$1; shift
  local dest=$WORK/stage/$pkg
  rm -rf "$dest"; mkdir -p "$dest"
  if [ -d "$WORK/build/$pkg-install$PREFIX" ]; then mv "$WORK/build/$pkg-install$PREFIX" "$dest/usr"; rm -rf "$WORK/build/$pkg-install";
  else echo "finalize: no install tree for $pkg"; return 1; fi
  mkdir -p "$dest/usr/share/doc/$pkg"
  for f in "$@"; do [ -f "$srcdir/$f" ] && cp "$srcdir/$f" "$dest/usr/share/doc/$pkg/" && echo "license: $f"; done
  find "$dest/usr" -name '*.la' -delete
  rm -f "$dest/usr/share/info/dir"
  fix_runpath "$dest/usr"
  scrub_build_paths "$dest/usr"
  # strip ELF
  find "$dest/usr" -type f | while read -r f; do
    if head -c4 "$f" | grep -q "$(printf '\177ELF')"; then $STRIP "$f" 2>/dev/null || true; fi
  done
  echo "finalize $pkg bytes=$(du -sb "$dest/usr" | cut -f1) files=$(find "$dest/usr" -type f | wc -l)"
  grep -rl 'com.termux' "$dest/usr" 2>/dev/null && echo "WARN com.termux found" || echo "no com.termux strings"
}
# stage ncurses ships no .pc; provide a build-time one pointing at the stage
mkdir -p $WORK/pc
cat > $WORK/pc/ncurses.pc <<PCEOF
prefix=$STAGE1
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib
includedir=\${prefix}/include
Name: ncurses
Description: ncurses (stage, narrow)
Version: 6.4
Libs: -L\${libdir} -lncurses
Cflags: -I\${includedir} -I\${includedir}/ncurses
PCEOF
export PKG_CONFIG_PATH=$WORK/pc:$PKG_CONFIG_PATH
export PKG_CONFIG_LIBDIR=$WORK/pc:$PKG_CONFIG_LIBDIR
fix_runpath(){ python3 - "$1" <<'PYEOF'
import os,sys
root=sys.argv[1]; p=b'/data/data/com.novainc.agt/files/usr/lib'
dup=p+b':'+p+b'\x00'; single=p+b'\x00'+b'\x00'*(len(p)+1)
for dp,dn,fn in os.walk(root):
  for f in fn:
    fp=os.path.join(dp,f)
    if os.path.islink(fp): continue
    d=open(fp,'rb').read()
    if d[:4]==b'\x7fELF' and dup in d:
      open(fp,'wb').write(d.replace(dup,single)); print('runpath dedup',fp)
PYEOF
}
scrub_build_paths(){ python3 - "$1" <<'PYEOF'
import os,sys
root=sys.argv[1]
stage_libs=[b':/home/hatch/workspace/Agt-tools/native-build/stage/usr/lib',
            b':/home/hatch/workspace/agt-package-native/deps/usr/lib']
prefixes=[b'/home/hatch/workspace/Agt-tools/native-build/stage/usr',
          b'/home/hatch/workspace/agt-package-native/deps/usr',
          b'/home/hatch/workspace/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin/']
for dp,dn,fn in os.walk(root):
  for f in fn:
    fp=os.path.join(dp,f)
    if os.path.islink(fp): continue
    d=open(fp,'rb').read(); orig=d
    if d[:4]==b'\x7fELF':
      for s in stage_libs: d=d.replace(s,b'\x00'*len(s))
      for p in prefixes:
        repl=b'/usr'+b' '*(len(p)-4)
        d=d.replace(p,repl)
      if d!=orig:
        assert len(d)==len(orig)
        open(fp,'wb').write(d); print('scrubbed build paths',fp)
PYEOF
}
