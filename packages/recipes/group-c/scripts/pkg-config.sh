#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
extract pkg-config-0.29.2.tar.gz pkg-config-src
export CFLAGS="$CFLAGS -Wno-error=implicit-function-declaration -Wno-error=int-conversion -Wno-error=implicit-int"
./configure --host=aarch64-linux-android --prefix=$PREFIX \
  --with-internal-glib \
  --with-pc-path=$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig \
  --with-system-include-path=$PREFIX/include \
  --with-system-library-path=$PREFIX/lib \
  glib_cv_stack_grows=no glib_cv_uscore=no ac_cv_func_posix_getpwuid_r=yes ac_cv_func_posix_getgrgid_r=yes
make -j4
rm -rf $WORK/build/pkg-config-install
make install DESTDIR=$WORK/build/pkg-config-install
finalize pkg-config $WORK/build/pkg-config-src COPYING
ls -lR $WORK/stage/pkg-config/usr/bin $WORK/stage/pkg-config/usr/share/doc
# triplet name as symlink, not a second copy
cd $WORK/stage/pkg-config/usr/bin && rm -f aarch64-unknown-linux-android-pkg-config && ln -s pkg-config aarch64-unknown-linux-android-pkg-config
