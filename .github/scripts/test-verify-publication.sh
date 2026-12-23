#!/usr/bin/env bash
set -euo pipefail

root="$(mktemp -d)"
trap 'rm -rf -- "$root"' EXIT
script="$(dirname "$0")/verify-publication.sh"

# Execute the real download loop with a deterministic clock and no network.
sleep() {
  SECONDS=$((SECONDS + $1))
  echo "sleep $1" >> "$root/events"
}

curl() {
  local limit file url
  while [[ $# -gt 1 ]]; do
    case "$1" in
      --max-time) limit="$2"; shift ;;
      --output) file="$2"; shift ;;
    esac
    shift
  done
  url="$1"
  echo "request $SECONDS $limit $url" >> "$root/events"
  if [[ "$scenario" == timeout && "$url" == */crap-java-core-1.0.0.jar ]]; then
    # Leave only six seconds for the rest of the downloads, including the portal.
    (( SECONDS >= 1785 )) || return 1
    SECONDS=1794
  fi
  if [[ "$scenario" == delayed && "$url" == */crap-java-gradle-plugin-1.0.0.jar ]]; then
    (( SECONDS >= 660 )) || return 1
  fi
  if [[ "$url" == https://plugins.gradle.org/* ]]; then
    if [[ "$scenario" == timeout ]]; then
      return 1
    elif (( SECONDS == 660 )); then
      echo '<p id="plugin-id-version">0.9.9</p>' > "$file"
    else
      echo '<p id="plugin-id-version">1.0.0</p>' > "$file"
    fi
  else
    echo test > "$file"
  fi
}

gpg() {
  echo "signature $*" >> "$root/events"
  [[ "$scenario" != invalid ]]
}

# Use a separate shell with errexit enabled even when the caller expects failure.
export -f curl sleep gpg
export root script
check() {
  : > "$root/events"
  export scenario="$1"
  bash -c 'unset SECONDS; SECONDS=0; source "$script" 1.0.0 "$root/files"' > "$root/log" 2>&1
}

check ready
[[ "$(wc -l < "$root/events")" -eq 37 ]]
check delayed
[[ "$(grep -c '^signature ' "$root/events")" -eq 12 ]]
grep -Fq 'request 675 60 https://plugins.gradle.org/' "$root/events"

if check timeout; then
  echo "Accepted a download past the shared deadline" >&2
  exit 1
fi
grep -Fq 'request 1794 6 https://plugins.gradle.org/' "$root/events"
[[ "$(tail -n 1 "$root/events")" == 'sleep 6' ]]
grep -Fq 'deadline expired waiting for https://plugins.gradle.org/' "$root/log"

if check invalid; then
  echo "Ignored an invalid signature" >&2
  exit 1
fi
[[ "$(wc -l < "$root/events")" -eq 3 ]]
echo "Registry verification tests passed."
