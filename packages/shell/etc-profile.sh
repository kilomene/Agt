# AGT native Linux system profile.
# Login shells read this before the home profile. It must preserve
# the spawn environment instead of replacing PATH, because add on
# tools, provisioned runtimes and user pip scripts all live outside
# the prefix bin. App console and dashboard terminal parity starts
# here: addons bin, prefix bin, home local bin, home bin, then any
# runtime or system entries already present.
export PREFIX="${PREFIX:-/data/data/com.novainc.agt/files/usr}"
_agt_addons_bin="/data/user/0/com.novainc.agt/files/addons/bin"
_agt_new_path="$_agt_addons_bin:$PREFIX/bin:$HOME/.local/bin:$HOME/bin"
_agt_old_ifs="$IFS"
IFS=:
for _agt_entry in $PATH; do
  case ":$_agt_new_path:" in
    *":$_agt_entry:"*) ;;
    *) [ -n "$_agt_entry" ] && _agt_new_path="$_agt_new_path:$_agt_entry" ;;
  esac
done
IFS="$_agt_old_ifs"
PATH="$_agt_new_path:/system/bin:/system/xbin"
_agt_new_path=""
IFS=:
for _agt_entry in $PATH; do
  case ":$_agt_new_path:" in
    *":$_agt_entry:"*) ;;
    *) [ -n "$_agt_entry" ] && _agt_new_path="${_agt_new_path:+$_agt_new_path:}$_agt_entry" ;;
  esac
done
IFS="$_agt_old_ifs"
export PATH="$_agt_new_path"
hash -r 2>/dev/null || true
unset _agt_addons_bin _agt_new_path _agt_entry _agt_old_ifs
export TMPDIR="${TMPDIR:-$PREFIX/tmp}"
case "${TERM:-}" in
  ""|dumb) export TERM="xterm-256color" ;;
  *) export TERM ;;
esac
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"
export MANPATH="$PREFIX/share/man:${MANPATH:-}"
export SHELL="${SHELL:-$PREFIX/bin/bash}"
