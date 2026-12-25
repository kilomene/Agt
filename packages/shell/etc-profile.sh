# AGT native Linux system profile.
# Minimal safe startup only. Console spawn is login bash and
# does not force this file. Keep no prompt command, no command
# lookup, no completion and no home bashrc chain here. The
# 1.7.46 heavy profile road died signal 31 on armv7 before
# prompt while noninteractive probe stayed green.
export PREFIX="${PREFIX:-/data/data/com.novainc.agt/files/usr}"
case ":$PATH:" in
  *":$PREFIX/bin:"*) ;;
  *) PATH="$PREFIX/bin:$HOME/.local/bin:$HOME/bin:$PATH:/system/bin:/system/xbin" ;;
esac
export PATH
export TMPDIR="${TMPDIR:-$PREFIX/tmp}"
case "${TERM:-}" in
  ""|dumb) export TERM="xterm-256color" ;;
  *) export TERM ;;
esac
export SHELL="${SHELL:-$PREFIX/bin/bash}"
