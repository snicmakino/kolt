#!/usr/bin/env bash
# Verify scripts/ktest.sh names failed and unfinished tests and cuts off a
# hung run (#578). Each case drives the script with a fake command that
# prints Kotlin/Native GTest logger output.
set -u

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
KTEST_SH="${KTEST_SH:-$SCRIPT_DIR/../scripts/ktest.sh}"

TESTDIR=$(mktemp -d)
trap 'rm -rf "$TESTDIR"' EXIT
export KTEST_LOG_DIR="$TESTDIR/logs"

failures=0
fail() {
  echo "FAIL: $1" >&2
  failures=$((failures + 1))
}

# Prints the output of the last run outside any ::group:: fold, since GHA
# collapses folds and the failure must be visible without expanding one.
unfolded() {
  awk '/^::group::/{f=1; next} /^::endgroup::/{f=0; next} !f' "$TESTDIR/out"
}

run() {
  bash "$KTEST_SH" "$@" >"$TESTDIR/out" 2>&1
}

fake() {
  local path="$TESTDIR/$1"
  printf '#!/bin/sh\n%s\n' "$2" >"$path"
  chmod +x "$path"
  echo "$path"
}

# A test that throws: the GTest logger prints the stack trace, then FAILED.
cmd=$(fake failing "
echo '[ RUN      ] kolt.a.ATest.passes'
echo '[       OK ] kolt.a.ATest.passes (1 ms)'
echo '[ RUN      ] kolt.a.ATest.breaks'
echo 'kotlin.AssertionError: expected:<1> but was:<2>' >&2
echo '[  FAILED  ] kolt.a.ATest.breaks (2 ms)'
echo '[  FAILED  ] 1 test, listed below:'
echo '[  FAILED  ] kolt.a.ATest.breaks'
exit 1")
run failing 60 "$cmd"
rc=$?
[ "$rc" -eq 1 ] || fail "failing: exit code $rc, want 1"
unfolded | grep -q '::error.*kolt.a.ATest.breaks' || fail "failing: no error annotation naming the test"
unfolded | grep -q 'expected:<1> but was:<2>' || fail "failing: test output not shown outside the fold"
unfolded | grep -q 'kolt.a.ATest.passes' && fail "failing: passing test reported"

# The process exits mid-test without a FAILED line (no stack trace either):
# the test that was running is the only lead.
cmd=$(fake exiting "
echo '[ RUN      ] kolt.b.BTest.exits'
echo 'partial output'
exit 3")
run exiting 60 "$cmd"
rc=$?
[ "$rc" -eq 3 ] || fail "exiting: exit code $rc, want 3"
unfolded | grep -q '::error.*kolt.b.BTest.exits' || fail "exiting: unfinished test not named"
unfolded | grep -q 'partial output' || fail "exiting: unfinished test output not shown"

# A hang in a grandchild that ignores SIGTERM: the timeout must escalate to
# SIGKILL for the whole process group even after the command itself exits.
cmd=$(fake hanging "
echo '[ RUN      ] kolt.c.CTest.hangs'
sh -c 'trap \"\" TERM; echo \$\$ > \"$TESTDIR/grandchild.pid\"; exec sleep 300'")
start=$(date +%s)
run hanging 2 "$cmd"
rc=$?
elapsed=$(($(date +%s) - start))
[ "$rc" -eq 124 ] || fail "hanging: exit code $rc, want 124"
[ "$elapsed" -lt 30 ] || fail "hanging: took ${elapsed}s to cut off a 2s timeout"
unfolded | grep -q '::error.*kolt.c.CTest.hangs' || fail "hanging: running test not named"
if [ -f "$TESTDIR/grandchild.pid" ] && kill -0 "$(cat "$TESTDIR/grandchild.pid")" 2>/dev/null; then
  fail "hanging: grandchild still alive after timeout"
  kill -KILL "$(cat "$TESTDIR/grandchild.pid")"
fi

cmd=$(fake passing "
echo '[ RUN      ] kolt.d.DTest.ok'
echo '[       OK ] kolt.d.DTest.ok (1 ms)'")
run passing 60 "$cmd"
rc=$?
[ "$rc" -eq 0 ] || fail "passing: exit code $rc, want 0"
unfolded | grep -q '::error' && fail "passing: error annotation on a green run"

if [ "$failures" -ne 0 ]; then
  echo "$failures check(s) failed" >&2
  exit 1
fi
echo "ktest_test: all checks passed"
