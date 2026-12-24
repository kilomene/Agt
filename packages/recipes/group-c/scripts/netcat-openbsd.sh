#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
extract netcat-openbsd-1.226.tar.gz netcat-src
# Apply Debian patch series shipped in the official salsa tree
# (port-to-linux-with-libbsd, build-without-TLS-support: libtls not in stage)
while read -r p; do case "$p" in ''|'#'*) continue;; esac; echo "patch $p"; patch -p1 -s < debian/patches/$p; done < debian/patches/series
# minimal libbsd shim headers (strtonum/readpassphrase not in bionic/stage)
mkdir -p compat/bsd
cat > compat/bsd/stdlib.h <<'HEOF'
#pragma once
#include <stdlib.h>
#include <errno.h>
#include <limits.h>
static inline long long strtonum(const char *nptr, long long minval, long long maxval, const char **errstr){
  char *end=NULL; errno=0; long long v=strtoll(nptr,&end,10);
  if(errstr) *errstr=NULL;
  if(errno==ERANGE || v<minval || v>maxval){ if(errstr) *errstr=(v<minval||errno==ERANGE&&v<0)?"too small":"too large"; return 0; }
  if(end==nptr || *end!='\0'){ if(errstr) *errstr="invalid"; return 0; }
  return v;
}
HEOF
cat > compat/bsd/string.h <<'HEOF'
#pragma once
#include <string.h>
#ifndef NC_EXPLICIT_BZERO
#define NC_EXPLICIT_BZERO
static inline void explicit_bzero(void *p, unsigned long n){ volatile unsigned char *v=p; while(n--) *v++=0; }
#endif
HEOF
cat > compat/bsd/readpassphrase.h <<'HEOF'
#pragma once
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#ifndef NC_EXPLICIT_BZERO
#define NC_EXPLICIT_BZERO
static inline void explicit_bzero(void *p, unsigned long n){ volatile unsigned char *v=p; while(n--) *v++=0; }
#endif
#define RPP_ECHO_OFF 0x00
#define RPP_ECHO_ON 0x01
#define RPP_REQUIRE_TTY 0x02
#define RPP_FORCELOWER 0x04
#define RPP_FORCEUPPER 0x08
#define RPP_SEVENBIT 0x10
#define RPP_STDIN 0x20
static inline char *readpassphrase(const char *prompt, char *buf, size_t bufsiz, int flags){
  (void)flags;
  FILE *tty=fopen("/dev/tty","r+");
  FILE *in=tty?tty:stdin; FILE *out=tty?tty:stderr;
  if(prompt) fputs(prompt,out);
  if(!fgets(buf,bufsiz,in)){ if(tty) fclose(tty); return NULL; }
  buf[strcspn(buf,"\r\n")]='\0';
  if(tty) fclose(tty);
  return buf;
}
HEOF
$CC $CFLAGS -Icompat -D_GNU_SOURCE -DDEBIAN_VERSION='"1.226-1"' -Wno-error=implicit-function-declaration -DIPTOS_LOWCOST=0x02 -o nc netcat.c atomicio.c socks.c $LDFLAGS
rm -rf $WORK/build/netcat-openbsd-install
mkdir -p $WORK/build/netcat-openbsd-install$PREFIX/bin $WORK/build/netcat-openbsd-install$PREFIX/share/man/man1
install -m755 nc $WORK/build/netcat-openbsd-install$PREFIX/bin/nc
ln -sf nc $WORK/build/netcat-openbsd-install$PREFIX/bin/netcat
install -m644 nc.1 $WORK/build/netcat-openbsd-install$PREFIX/share/man/man1/nc.1
finalize netcat-openbsd $WORK/build/netcat-src debian/copyright
ls -l $WORK/stage/netcat-openbsd/usr/bin
