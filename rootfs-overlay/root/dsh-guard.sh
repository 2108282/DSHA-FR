# DSHA-GUARD-V14: source repeatedly without stacking traps or changing BASH_ENV.
source /root/dsh-guard-policy.sh
rm() { /root/dsh-bin/rm "$@"; }
rmdir() { /root/dsh-bin/rmdir "$@"; }
unlink() { /root/dsh-bin/unlink "$@"; }
truncate() { /root/dsh-bin/truncate "$@"; }
find() { /root/dsh-bin/find "$@"; }
dd() { /root/dsh-bin/dd "$@"; }
mkfs() { /root/dsh-bin/mkfs "$@"; }
mkfs.ext4() { /root/dsh-bin/mkfs.ext4 "$@"; }
mkfs.vfat() { /root/dsh-bin/mkfs.vfat "$@"; }
fdisk() { /root/dsh-bin/fdisk "$@"; }
reboot() { /root/dsh-bin/reboot "$@"; }
shutdown() { /root/dsh-bin/shutdown "$@"; }
halt() { /root/dsh-bin/halt "$@"; }
poweroff() { /root/dsh-bin/poweroff "$@"; }
wipe() { /root/dsh-bin/wipe "$@"; }
mv() { /root/dsh-bin/mv "$@"; }
adb() { /root/dsh-bin/adb "$@"; }
nsenter() {
  if [[ ${DSH_SHELL:-0} == 1 || ${DSH_CONFIRM:-0} == 1 || -n ${DSH_SESSION_ID:-} ]]; then
    /root/dsh-bin/nsenter "$@"
  else
    command nsenter "$@"
  fi
}
# Lex only redirection operands, never eval the command. Quoted text containing '>'
# is data. >, >| and &> overwrite; >> appends and >& duplicates descriptors.
# Simple $var/${var} operands are resolved with indirect expansion, never eval.
__dsha_guard_redirection() {
  local __dsha_text="$1" __dsha_i=0 __dsha_ch __dsha_quote='' __dsha_word='' __dsha_target=0 __dsha_escaped=0 __dsha_var __dsha_rest
  [[ "$__dsha_text" == *'>'* ]] || return 0
  [[ "$__dsha_text" != '[['* ]] || return 0
  [ "${DSH_SHELL:-0}" = 1 ] || return 0
  local -a __dsha_writes=()
  local __dsha_mode='='
  while (( __dsha_i < ${#__dsha_text} )); do
    __dsha_ch="${__dsha_text:__dsha_i:1}"
    ((__dsha_i+=1))
    if [ "$__dsha_escaped" = 1 ]; then __dsha_word+="$__dsha_ch"; __dsha_escaped=0; continue; fi
    if [ "$__dsha_ch" = '\' ] && [ "$__dsha_quote" != "'" ]; then __dsha_escaped=1; continue; fi
    if [ -n "$__dsha_quote" ]; then
      if [ "$__dsha_ch" = "$__dsha_quote" ]; then __dsha_quote=''; continue; fi
    else
      case "$__dsha_ch" in
        "'"|'"') __dsha_quote="$__dsha_ch"; continue ;;
        '>')
          if [ "$__dsha_target" = 1 ] && [ -n "$__dsha_word" ]; then __dsha_writes+=("$__dsha_mode$__dsha_word"); fi
          __dsha_word=''; __dsha_target=1; __dsha_mode='='
          case "${__dsha_text:__dsha_i:1}" in '>' ) __dsha_mode='+'; ((__dsha_i+=1)) ;; '&') __dsha_target=0; ((__dsha_i+=1)) ;; '|') ((__dsha_i+=1)) ;; esac
          continue ;;
        ' '|$'\t'|$'\n'|';'|'|'|'&'|'<'|')'|'(')
          if [ "$__dsha_target" = 1 ] && [ -n "$__dsha_word" ]; then
            __dsha_writes+=("$__dsha_mode$__dsha_word")
            __dsha_target=0
          fi
          __dsha_word=''; continue ;;
      esac
    fi
    if [ "$__dsha_target" = 1 ] && [ "$__dsha_ch" = '$' ] && [ "$__dsha_quote" != "'" ]; then
      __dsha_rest="${__dsha_text:__dsha_i}"
      if [[ "$__dsha_rest" =~ ^\{([a-zA-Z_][a-zA-Z_0-9]*)\} ]]; then
        __dsha_var="${BASH_REMATCH[1]}"; __dsha_word+="${!__dsha_var-}"; ((__dsha_i+=${#__dsha_var}+2)); continue
      elif [[ "$__dsha_rest" =~ ^([a-zA-Z_][a-zA-Z_0-9]*) ]]; then
        __dsha_var="${BASH_REMATCH[1]}"; __dsha_word+="${!__dsha_var-}"; ((__dsha_i+=${#__dsha_var})); continue
      fi
    fi
    __dsha_word+="$__dsha_ch"
  done
  if [ "$__dsha_target" = 1 ] && [ -n "$__dsha_word" ]; then __dsha_writes+=("$__dsha_mode$__dsha_word"); fi
  [ "${#__dsha_writes[@]}" -ne 0 ] || return 0
  if [ "${#__dsha_writes[@]}" = 1 ] && [ "${__dsha_writes[0]:1}" = /dev/null ]; then return 0; fi
  __dsha_review redirect "$__dsha_text" "${__dsha_writes[@]}"
}
__dsha_guard_debug() {
  [[ "$1" == *'>'* ]] || return 0
  # Regex matching in the parser must not clobber the caller's BASH_REMATCH.
  local -a __dsha_saved_match=("${BASH_REMATCH[@]}")
  local __dsha_result=0
  __dsha_guard_redirection "$1" || __dsha_result=$?
  BASH_REMATCH=("${__dsha_saved_match[@]}")
  return "$__dsha_result"
}
# extdebug is required for a nonzero DEBUG result to skip the pending command.
# Bash suppresses DEBUG re-entry while its handler runs; do not untrap/retrap.
# Preserve an inherited DEBUG trap (bash hides non-inherited traps while sourcing).
if [ -z "$(trap -p DEBUG)" ] || [[ "$(trap -p DEBUG)" == *'__dsha_guard_debug'* ]]; then
  shopt -s extdebug
  trap '__dsha_guard_debug "$BASH_COMMAND"' DEBUG
fi
