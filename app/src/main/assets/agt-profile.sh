# AGT shell profile.
# Minimal safe startup only. Distro names are real prefix bin
# links, aliases below are convenience only. Keep no prompt
# command, no prompt substitution, no editor lookup, no
# completion and no history hooks here.
AGT_PREFIX="${AGT_PREFIX:-/data/data/com.novainc.agt/files/usr}"
case ":$PATH:" in
  *":$AGT_PREFIX/bin:"*) ;;
  *) PATH="$AGT_PREFIX/bin:$HOME/.local/bin:$HOME/bin:$PATH:/system/bin:/system/xbin" ;;
esac
export PATH
case "${TERM:-}" in
  ""|dumb) export TERM="xterm-256color" ;;
  *) export TERM ;;
esac
PS1='[agt:native] \w \$ '
export PS1
alias ll='ls -alF'
alias la='ls -A'
alias l='ls -CF'
alias distro='agt-distro'
alias apt-distro='agt-distro'
alias proot-distro='agt-distro'
alias aptdistro='agt-distro'
alias agtdistro='agt-distro'
command_not_found_handle() {
  printf '%s: command not found\n' "$1" >&2
  case "$1" in
    agt-ditro|agt-disto|agt-distr|agt-distroo|apt-ditro|proot-ditro|distroo|agt_distro)
      printf 'Did you mean: agt-distro login alpine\n' >&2
      printf 'Aliases work too: apt-distro login alpine, proot-distro login alpine\n' >&2
      return 127 ;;
    aphin|aphine|alphine|alpin|ubantu|ubunto|debain|debian13)
      printf 'Did you mean: agt-distro login %s\n' "$1" >&2
      return 127 ;;
  esac
  printf 'Try: pkg search %s\n' "$1" >&2
  printf 'Or enter a distro: agt-distro login alpine | ubuntu | debian\n' >&2
  return 127
}
