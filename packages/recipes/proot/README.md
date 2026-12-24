# PRoot recipe

AGT proot package payload is built from Termux proot fork 5.1.107.95,
GPL-2.0-or-later, source https://github.com/termux/proot, with static
talloc 2.4.3 and Homedroid Android patches in patches/. Homedroid is
GPL-3.0, as referenced
in local research copy. Build script build-proot.sh downloads pinned
source archives, verifies sha256, applies patches, cross compiles
arm64 API 26 with Android NDK, and writes proot plus loaders to out/.

Why this fork: upstream proot 5.3.0 on the AGT phone ran Alpine musl
shell builtins, but guest external commands failed with PROOT_NO_SECCOMP
and Ubuntu or Debian glibc guests died with signal 31 SIGSYS. Termux
fork plus Homedroid Android sigsys patches is the proven Android road
used by Homedroid Alpine. Phone proof still required after packaging.
