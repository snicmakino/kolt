#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
kolt="$(realpath "${1:?pass the kolt binary to test}")"
work="$(mktemp -d)"
trap 'cd "$work"; "$kolt" daemon stop >/dev/null 2>&1 || true; rm -rf "$work"' EXIT
cp -R "$root/spike/daemon-self-host-smoke/src" "$work/src"
mv "$work/src/main/kotlin/Hello.kt" "$work/src/main/kotlin/Main.kt"
sed 's/version = "2.4.0"/version = "2.3.20"/' \
  "$root/spike/daemon-self-host-smoke/kolt.toml" > "$work/kolt.toml"
cd "$work"

"$kolt" build > cold.stdout 2> cold.stderr
warning='warning: kolt daemon supports Kotlin >= 2.4.0; your kolt.toml requests 2.3.20'
if ! grep -Fq "$warning" cold.stderr; then
  echo 'FAIL: Kotlin 2.3.20 did not report the 2.4.0 daemon floor' >&2
  exit 1
fi
grep -Fq 'falling back to subprocess compile' cold.stderr
grep -Fq -- '--no-daemon' cold.stderr
"$kolt" run > run.stdout 2> run.stderr || { cat run.stderr >&2; exit 1; }
grep -Fxq 'kolt daemon self-host smoke: ok' run.stdout
if grep -Fq 'warning: kolt daemon supports Kotlin' run.stderr; then
  echo 'FAIL: the cache hit repeated the floor warning' >&2
  exit 1
fi
"$kolt" build --release --no-daemon > explicit.stdout 2> explicit.stderr
test -f build/release/smoke.jar
if grep -Fq 'warning: kolt daemon supports Kotlin' explicit.stderr; then
  echo 'FAIL: explicit subprocess compilation emitted the floor warning' >&2
  exit 1
fi
echo 'PASS: Kotlin 2.3.20 falls back, runs, and keeps cache hits and explicit subprocess builds quiet'
