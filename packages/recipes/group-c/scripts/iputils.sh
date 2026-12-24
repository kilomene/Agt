#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
extract iputils-20240905.tar.xz iputils-src
# host has no meson/ninja; compile the same source lists meson.build declares,
# with a hand-written config.h equivalent to meson options USE_CAP=false USE_IDN=false USE_GETTEXT=false
cat > config.h <<'HEOF'
#define PACKAGE_NAME "iputils"
/* getrandom is API 28 on bionic, omitted for API 26 */
#define HAVE_NANOSLEEP 1
#define HAVE_STRUCT_ICMP6_NODEINFO 1
#define TIME_WITH_SYS_TIME 1
#define HAVE_ERROR_H 1
HEOF
sed 's/@VCS_TAG@/20240905/' git-version.h.meson > git-version.h
# bionic has getprogname(), not glibc program_invocation_short_name
sed -i 's/program_invocation_short_name/getprogname()/g' clockdiff.c
FLAGS="-I. $CFLAGS -D_GNU_SOURCE -include config.h -include git-version.h -Wno-error=implicit-function-declaration -Wno-error=int-conversion"
$CC $FLAGS -o ping/ping ping/ping.c ping/ping_common.c ping/ping6_common.c ping/node_info.c iputils_common.c md5.c $LDFLAGS -lm
$CC $FLAGS -o tracepath tracepath.c iputils_common.c md5.c $LDFLAGS
$CC $FLAGS -o arping arping.c iputils_common.c md5.c $LDFLAGS
$CC $FLAGS -o clockdiff clockdiff.c iputils_common.c md5.c $LDFLAGS
rm -rf $WORK/build/iputils-install
mkdir -p $WORK/build/iputils-install$PREFIX/bin $WORK/build/iputils-install$PREFIX/share/man/man8
for b in ping/ping tracepath arping clockdiff; do install -m755 $b $WORK/build/iputils-install$PREFIX/bin/$(basename $b); done
for m in doc/ping.8 doc/tracepath.8 doc/arping.8 doc/clockdiff.8; do install -m644 $m $WORK/build/iputils-install$PREFIX/share/man/man8/; done
finalize iputils $WORK/build/iputils-src LICENSE
ls -l $WORK/stage/iputils/usr/bin
