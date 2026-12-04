#!/usr/bin/env bash
# Verify scripts/macos-relevant.sh decides from a PR's changed files whether
# the macOS job must run (#612).
set -u

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
FILTER="$SCRIPT_DIR/../scripts/macos-relevant.sh"

failures=0
expect() {
  local want="$1" label="$2"
  shift 2
  local got
  got=$(printf '%s\n' "$@" | bash "$FILTER")
  if [ "$got" != "$want" ]; then
    echo "FAIL: $label: expected $want, got $got" >&2
    failures=$((failures + 1))
  fi
}

expect false "docs and markdown" docs/adr/0002-x.md README.ja.md .kiro/steering/tech.md
expect false "windows-only work" scripts/windows-deadline.ps1 test/windows_deadline_test.ps1 \
  test/fixtures/windows-daemon/kolt.toml src/mingwMain/kotlin/kolt/infra/Process.kt install.ps1
expect false "linux-only source sets" src/linuxMain/kotlin/a.kt src/linuxTest/kotlin/b.kt
expect false "other workflows" .github/workflows/self-host-smoke.yml .github/workflows/release.yml \
  .github/workflows/windows-dist.yml
expect true "shared native code" src/nativeMain/kotlin/kolt/cli/BuildCommands.kt
expect true "posix code" docs/x.md src/posixMain/kotlin/kolt/infra/Process.kt
expect true "this workflow" .github/workflows/unit-tests.yml
expect true "build config" kolt.toml
expect true "unknown new path" newdir/file.txt
expect false "no files"

if [ "$failures" -ne 0 ]; then
  exit 1
fi
echo "macos_relevant_test: all checks passed"
