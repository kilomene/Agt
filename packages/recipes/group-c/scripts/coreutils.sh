#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
extract coreutils-9.7.tar.xz coreutils-src
export CFLAGS="$CFLAGS -Wno-error=implicit-function-declaration -Wno-error=int-conversion -Wno-error=implicit-int"
./configure --host=aarch64-linux-android --prefix=$PREFIX \
  --disable-nls --without-selinux --disable-acl --disable-xattr --disable-libcap --disable-libsmack \
  --without-libgmp --without-openssl \
  ac_cv_func_malloc_0_nonnull=yes ac_cv_func_realloc_0_nonnull=yes \
  fu_cv_sys_stat_statfs2_bsize=yes gl_cv_func_working_utimes=yes \
  ac_cv_search_clock_gettime='none required' 2>&1 | tail -30
make -j4
rm -rf $WORK/build/coreutils-install
make install DESTDIR=$WORK/build/coreutils-install
finalize coreutils $WORK/build/coreutils-src COPYING
ls $WORK/stage/coreutils/usr/bin | tr '\n' ' '; echo; ls $WORK/stage/coreutils/usr/bin | wc -l
