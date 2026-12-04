#!/usr/bin/env bash
# `apt-get update` / `apt-get install` with retries. A mirror in the middle of
# a sync serves indexes whose size or hash does not match, and a later attempt
# usually gets a consistent set (#592). A mirror can also stall a fetch for
# good, so each attempt has a time limit (#629).
#
# `install` retries only the download. Killing apt-get while dpkg runs leaves
# dpkg interrupted and fails every later attempt, so the packages are
# installed once, from the local cache and without a time limit, after the
# download succeeds.
#
# Usage: apt-get.sh update [apt-get args...]
#        apt-get.sh install [apt-get args...] <packages...>
set -uo pipefail

cmd=${APT_GET_CMD:-sudo apt-get}
delay=${APT_GET_DELAY:-20}
limit=${APT_GET_TIMEOUT:-180}
attempts=4

with_retry() {
  local attempt
  for attempt in $(seq 1 "$attempts"); do
    # shellcheck disable=SC2086 # $cmd is a command line, split on purpose
    timeout --kill-after=10 "$limit" $cmd "$@" && return 0
    if [ "$attempt" -lt "$attempts" ]; then
      echo "::warning::apt-get $1 failed (attempt $attempt of $attempts); retrying in $((delay * attempt)) s"
      sleep $((delay * attempt))
    fi
  done
  echo "::error::apt-get $1 failed $attempts times"
  return 1
}

mode=${1:-}
shift || true
case "$mode" in
  update)
    with_retry update "$@"
    ;;
  install)
    with_retry install --download-only "$@" || exit 1
    # shellcheck disable=SC2086
    $cmd install "$@"
    ;;
  *)
    echo "usage: $0 update|install [apt-get args...]" >&2
    exit 2
    ;;
esac
