#!/usr/bin/env bash
# Usage: kolt-home-delta.sh snapshot|report
#
# `snapshot` (right after the cache restore) lists the files under the cached
# ~/.kolt directories; `report` (at the end of the job) prints what the job
# added since, which is what the restored cache failed to provide. kolt does
# not log individual Maven downloads, so this is the only way to see whether
# a warm run fetched anything (#580).
set -euo pipefail

dirs=("$HOME/.kolt/cache" "$HOME/.kolt/toolchains" "$HOME/.kolt/tools")
snapshot_file="${RUNNER_TEMP:-/tmp}/kolt-home-files.txt"

list_files() {
  find "${dirs[@]}" -type f 2>/dev/null | LC_ALL=C sort || true
}

case "${1:-}" in
  snapshot)
    list_files >"$snapshot_file"
    echo "$(wc -l <"$snapshot_file" | tr -d ' ') files under ~/.kolt after cache restore"
    ;;
  report)
    if [ ! -f "$snapshot_file" ]; then
      echo "::warning title=kolt cache delta::no snapshot taken"
      exit 0
    fi
    added=$(list_files | LC_ALL=C comm -13 "$snapshot_file" -)
    if [ -z "$added" ]; then
      echo "::notice title=kolt cache delta::nothing added under ~/.kolt/{cache,toolchains,tools}"
      exit 0
    fi
    for d in "${dirs[@]}"; do
      n=$(printf '%s\n' "$added" | grep -c "^$d/" || true)
      echo "~${d#"$HOME"}: $n files added"
    done
    echo "::notice title=kolt cache delta::$(printf '%s\n' "$added" | wc -l | tr -d ' ') files added under ~/.kolt; see the step log"
    echo "::group::added Maven artifacts and tools"
    printf '%s\n' "$added" | grep -v "^$HOME/.kolt/toolchains/" | sed "s|^$HOME|~|" || true
    echo "::endgroup::"
    ;;
  *)
    echo "usage: kolt-home-delta.sh snapshot|report" >&2
    exit 2
    ;;
esac
