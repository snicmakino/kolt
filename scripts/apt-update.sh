#!/usr/bin/env bash
# `apt-get update` with retries. A mirror in the middle of a sync serves
# indexes whose size or hash does not match, and a later attempt usually
# gets a consistent set (#592). A mirror can also stall a fetch for good, so
# each attempt has a time limit.
set -uo pipefail

cmd=${APT_UPDATE_CMD:-sudo apt-get update}
delay=${APT_UPDATE_DELAY:-20}
limit=${APT_UPDATE_TIMEOUT:-180}
attempts=4

for attempt in $(seq 1 "$attempts"); do
  # shellcheck disable=SC2086 # $cmd is a command line, split on purpose
  timeout --kill-after=10 "$limit" $cmd "$@" && exit 0
  if [ "$attempt" -lt "$attempts" ]; then
    echo "::warning::apt-get update failed (attempt $attempt of $attempts); retrying in $((delay * attempt)) s"
    sleep $((delay * attempt))
  fi
done
echo "::error::apt-get update failed $attempts times"
exit 1
