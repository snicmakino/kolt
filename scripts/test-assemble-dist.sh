#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$root/scripts/assemble-dist.sh"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
DIST_ROOT="$work/dist"
BTA_IMPL_JARS=("org.example:sample:1.0:sample-1.0.jar")
printf 'mirror artifact' > "$work/sample.jar"
printf 'corrupt' > "$work/corrupt.jar"
mirror_content="$work/sample.jar"
digest="$(sha256sum "$work/sample.jar" | cut -d ' ' -f 1)"
BTA_IMPL_SHA256=("$digest  sample-1.0.jar")
MAVEN_CENTRAL_BASE="https://primary.invalid/maven2"

curl() {
  local output="" url="${*: -1}"
  while (($#)); do
    if [[ "$1" == -o ]]; then
      output="$2"
      shift 2
    else
      shift
    fi
  done
  printf '%s\n' "$url" >> "$work/urls"
  if [[ "$url" == "$MAVEN_CENTRAL_BASE/"* ]]; then
    return 22
  fi
  [[ "$url" == "https://maven-central.storage-download.googleapis.com/maven2/org/example/sample/1.0/sample-1.0.jar" ]]
  cp "$mirror_content" "$output"
}

fetch_bta_impl > "$work/output"
[[ "$(wc -l < "$work/urls")" -eq 2 ]]
grep -Fxq "$MAVEN_CENTRAL_BASE/org/example/sample/1.0/sample-1.0.jar" "$work/urls"
grep -Fxq "https://maven-central.storage-download.googleapis.com/maven2/org/example/sample/1.0/sample-1.0.jar" "$work/urls"
grep -Fq 'sample-1.0.jar: OK' "$work/output"
printf 'PASS: Central failure uses the mirror and verifies sha256\n'

mirror_content="$work/corrupt.jar"
if fetch_bta_impl > "$work/corrupt-output" 2>&1; then
  printf 'FAIL: corrupt mirror artifact was accepted\n' >&2
  exit 1
fi
grep -Fq 'sample-1.0.jar: FAILED' "$work/corrupt-output"
printf 'PASS: corrupt mirror artifact is rejected by sha256\n'
