#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
if [ "$RESUME" = 1 ]; then cd $WORK/build/vim-src; else extract vim-9.1.1500.tar.gz vim-src; fi
export CFLAGS="$CFLAGS -Wno-error=implicit-function-declaration -Wno-error=int-conversion"
# cross cache values so configure does not try to run target binaries
export vim_cv_getcwd_broken=no vim_cv_memmove_handles_overlap=yes vim_cv_stat_ignores_slash=no
export vim_cv_terminfo=yes vim_cv_tgetent=zero vim_cv_toupper_broken=no
export vim_cv_tty_group=world vim_cv_tty_mode=0620
export ac_cv_sizeof_int=4 ac_cv_sizeof_long=8 ac_cv_sizeof_off_t=8 ac_cv_sizeof_time_t=8
[ "$RESUME" = 1 ] || ./configure --host=aarch64-linux-android --prefix=$PREFIX \
  --with-features=huge --enable-multibyte --enable-terminal \
  --disable-gui --without-x --disable-netbeans --disable-arabic --disable-rightleft \
  --disable-pythoninterp --disable-python3interp --disable-rubyinterp \
  --disable-perlinterp --disable-luainterp --disable-tclinterp --disable-mzschemeinterp \
  --with-tlib=ncurses --disable-nls 2>&1 | tail -30
make -j2
rm -rf $WORK/build/vim-install
make install DESTDIR=$WORK/build/vim-install
finalize vim $WORK/build/vim-src LICENSE README.md
ls -l $WORK/stage/vim/usr/bin | head -20
