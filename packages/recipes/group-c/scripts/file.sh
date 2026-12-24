#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
# host build for magic compiler
extract file-5.46.tar.gz file-host
env -u CFLAGS -u CXXFLAGS -u CPPFLAGS -u LDFLAGS CC=gcc ./configure --disable-shared --enable-static >/dev/null
make -j4
HOSTFILE=$PWD/src/file
$HOSTFILE --version
extract file-5.46.tar.gz file-src
./configure --host=aarch64-linux-android --prefix=$PREFIX \
  --disable-libseccomp --enable-zlib --disable-bzlib --disable-xzlib --disable-zstdlib --disable-lzlib
make -j4 FILE_COMPILE=$HOSTFILE
rm -rf $WORK/build/file-install
make install DESTDIR=$WORK/build/file-install FILE_COMPILE=$HOSTFILE
finalize file $WORK/build/file-src COPYING
ls -l $WORK/stage/file/usr/bin $WORK/stage/file/usr/lib $WORK/stage/file/usr/share/misc 2>/dev/null || ls -R $WORK/stage/file/usr/share | head -30
