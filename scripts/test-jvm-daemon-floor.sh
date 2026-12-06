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

fail() {
  echo "FAIL: $1" >&2
  for log in cold.stdout cold.stderr run.stdout run.stderr explicit.stdout explicit.stderr; do
    if [[ -f "$log" ]]; then
      echo "$log:" >&2
      cat "$log" >&2
    fi
  done
  exit 1
}

grep -Fxq 'version = "2.3.20"' kolt.toml || fail 'fixture must use Kotlin 2.3.20'
"$kolt" build > cold.stdout 2> cold.stderr || fail 'cold subprocess build failed'
warning='warning: kolt daemon supports Kotlin >= 2.4.0; your kolt.toml requests 2.3.20'
if ! grep -Fq "$warning" cold.stderr; then
  fail 'Kotlin 2.3.20 did not report the 2.4.0 daemon floor'
fi
grep -Fq 'falling back to subprocess compile' cold.stderr || fail 'missing fallback warning'
grep -Fq -- '--no-daemon' cold.stderr || fail 'missing warning suppression guidance'
"$kolt" run > run.stdout 2> run.stderr || fail 'built output did not run'
grep -Fxq 'kolt daemon self-host smoke: ok' run.stdout || fail 'unexpected application output'
if grep -Fq 'warning: kolt daemon supports Kotlin' run.stderr; then
  fail 'the cache hit repeated the floor warning'
fi
"$kolt" build --release --no-daemon > explicit.stdout 2> explicit.stderr || fail 'explicit subprocess build failed'
test -f build/release/smoke.jar || fail 'explicit subprocess build did not produce the jar'
if grep -Fq 'warning: kolt daemon supports Kotlin' explicit.stderr; then
  fail 'explicit subprocess compilation emitted the floor warning'
fi
echo 'PASS: Kotlin 2.3.20 falls back, runs, and keeps cache hits and explicit subprocess builds quiet'
