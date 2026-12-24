#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
extract fish-4.0.2.tar.xz fish-src
export PATH=$HOME/.cargo/bin:$PATH
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$CC
export CC_aarch64_linux_android=$CC CXX_aarch64_linux_android=$CXX AR_aarch64_linux_android=$AR
export CFLAGS_aarch64_linux_android="-O2 -fPIC -I$STAGE1/include -I$STAGE1/include/ncurses -I$STAGE2/include"
mkdir -p build && cd build
cmake .. -DCMAKE_SYSTEM_NAME=Linux -DCMAKE_SYSTEM_PROCESSOR=aarch64 -DCMAKE_MAKE_PROGRAM=/usr/bin/make \
  -DCMAKE_C_COMPILER=$CC -DCMAKE_CXX_COMPILER=$CXX \
  -DCMAKE_INSTALL_PREFIX=$PREFIX -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_FIND_ROOT_PATH=$STAGE1\;$STAGE2 \
  -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=ONLY -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=ONLY -DRust_CARGO_TARGET=aarch64-linux-android -DWITH_GETTEXT=OFF -DBUILD_DOCS=OFF
make -j4
rm -rf $WORK/build/fish-install
make install DESTDIR=$WORK/build/fish-install
finalize fish $WORK/build/fish-src COPYING
