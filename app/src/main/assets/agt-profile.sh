# AGT shell profile. Native context by default, distro context inside proot.
# Sourced from home profile files by agt-shell-setup. Safe to source twice.
# No load guard. Idempotent, runs every login so PATH
# always normalizes prefix first despite stale parent state.

AGT_PREFIX="${AGT_PREFIX:-/data/data/com.novainc.agt/files/usr}"
# Normalize PATH for app console and web terminal parity. Core
# prefix first, user pip scripts second, home bin third, then
# runtime, add on and system entries already present. Packages
# is internal core, never an add on dependency.
_agt_new_path="$AGT_PREFIX/bin:$HOME/.local/bin:$HOME/bin"
_old_ifs="$IFS"
IFS=:
for _agt_entry in $PATH; do
  case ":$_agt_new_path:" in
    *":$_agt_entry:"*) ;;
    *) [ -n "$_agt_entry" ] && _agt_new_path="$_agt_new_path:$_agt_entry" ;;
  esac
done
IFS="$_old_ifs"
PATH="$_agt_new_path:/system/bin:/system/xbin"
# Deduplicate system entries while preserving order.
_agt_new_path=""
IFS=:
for _agt_entry in $PATH; do
  case ":$_agt_new_path:" in
    *":$_agt_entry:"*) ;;
    *) [ -n "$_agt_entry" ] && _agt_new_path="${_agt_new_path:+$_agt_new_path:}$_agt_entry" ;;
  esac
done
IFS="$_old_ifs"
PATH="$_agt_new_path"
export PATH
hash -r 2>/dev/null || true
unset _agt_new_path _agt_entry _old_ifs
export MANPATH="$AGT_PREFIX/share/man:${MANPATH:-}"
case "${TERM:-}" in
  ""|dumb) export TERM="xterm-256color" ;;
  *) export TERM ;;
esac
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"
if [ -z "${EDITOR:-}" ]; then
  if command -v nano >/dev/null 2>&1; then EDITOR=nano
  elif command -v vim >/dev/null 2>&1; then EDITOR=vim
  else EDITOR=vi
  fi
  export EDITOR
fi
export VISUAL="${VISUAL:-$EDITOR}"
export PAGER="${PAGER:-less}"
export HISTFILE="${HISTFILE:-$HOME/.bash_history}"
export HISTSIZE=5000
export HISTFILESIZE=10000
export HISTCONTROL=ignoreboth:erasedups
shopt -s histappend checkwinsize cmdhist lithist 2>/dev/null || true
PROMPT_COMMAND="history -a; history -n${PROMPT_COMMAND:+; $PROMPT_COMMAND}"
export PROMPT_COMMAND

alias ll='ls -alF'
alias la='ls -A'
alias l='ls -CF'
alias grep='grep --color=auto'
alias egrep='grep -E --color=auto'
alias fgrep='grep -F --color=auto'
alias ..='cd ..'
alias ...='cd ../..'
alias cls='clear'
alias distro='agt-distro'
alias apt-distro='agt-distro'
alias proot-distro='agt-distro'
alias aptdistro='agt-distro'
alias agtdistro='agt-distro'
alias alpine='agt-distro login alpine'
alias ubuntu='agt-distro login ubuntu'
alias debian='agt-distro login debian'

agt_context() {
  if [ -n "${AGT_DISTRO:-}" ]; then
    printf '%s' "$AGT_DISTRO"
  else
    printf '%s' "native"
  fi
}
PS1='[agt:$(agt_context)] \w \$ '
export PS1

command_not_found_handle() {
  printf '%s: command not found\n' "$1" >&2
  case "$1" in
    agt-ditro|agt-disto|agt-distr|agt-distroo|apt-ditro|proot-ditro|distroo|agt_distro)
      printf 'Did you mean: agt-distro login alpine\n' >&2
      printf 'Aliases work too: apt-distro login alpine, proot-distro login alpine\n' >&2
      return 127 ;;
    pk|pkgg|agt-pk|agt-pkgg)
      printf 'Did you mean: pkg search %s\n' "$1" >&2
      return 127 ;;
    alphine|alpin|ubantu|ubunto|debain)
      printf 'Did you mean: agt-distro login %s\n' "$1" >&2
      printf 'Spelling is forgiven there: alphine, ubantu and debain all work.\n' >&2
      return 127 ;;
  esac
  printf 'Try: pkg search %s\n' "$1" >&2
  printf 'Or enter a distro: agt-distro login alpine | ubuntu | debian\n' >&2
  printf 'Aliases work too: apt-distro login alpine, proot-distro login alpine\n' >&2
  return 127
}

# Completion. Bash completion is optional in the prefix, so these
# functions are self contained and load without bash-completion package.
_agt_pkg_complete() {
  local cur prev words
  cur="${COMP_WORDS[COMP_CWORD]}"
  prev="${COMP_WORDS[COMP_CWORD-1]}"
  if [ "$COMP_CWORD" -eq 1 ]; then
    words="update upgrade search install reinstall remove uninstall list list-installed show files request clean repair queue channel config source-list source-add source-remove version help"
  elif [ "$prev" = "channel" ]; then
    words="stable testing"
  elif [ "$prev" = "queue" ]; then
    words="cancel retry"
  elif [ "$prev" = "config" ]; then
    words="maintainer-scripts"
  elif [ "$prev" = "maintainer-scripts" ]; then
    words="prompt allow deny"
  else
    words="$(pkg list 2>/dev/null | awk '{print $1}')"
  fi
  COMPREPLY=( $(compgen -W "$words" -- "$cur") )
}
complete -F _agt_pkg_complete pkg 2>/dev/null || true

_agt_distro_complete() {
  local cur prev words
  cur="${COMP_WORDS[COMP_CWORD]}"
  prev="${COMP_WORDS[COMP_CWORD-1]}"
  if [ "$COMP_CWORD" -eq 1 ]; then
    words="install login run proof list remove backup restore doctor help"
  elif [ "$prev" = "restore" ]; then
    words="alpine alphine ubuntu ubantu debian debain"
  else
    words="alpine alphine ubuntu ubantu debian debain"
  fi
  COMPREPLY=( $(compgen -W "$words" -- "$cur") )
}
complete -F _agt_distro_complete agt-distro apt-distro proot-distro aptdistro agtdistro distro 2>/dev/null || true

_agt_simple_complete() {
  local cur words
  cur="${COMP_WORDS[COMP_CWORD]}"
  case "${COMP_WORDS[0]}" in
    apt|apt-get) words="update upgrade install remove purge search show policy list clean autoclean check download source" ;;
    dpkg) words="-i --install -r --remove -P --purge -l --list -L --listfiles -s --status -S --search --configure --audit --version" ;;
    pip|pip3) words="install uninstall list show freeze download wheel hash config cache debug inspect check completion" ;;
    git) words="status add commit push pull fetch clone checkout switch branch merge rebase log diff show stash tag remote reset restore init" ;;
    *) words="" ;;
  esac
  COMPREPLY=( $(compgen -W "$words" -- "$cur") )
}
complete -F _agt_simple_complete apt apt-get dpkg pip pip3 git 2>/dev/null || true
