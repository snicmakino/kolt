#!/usr/bin/env bash
# Usage: ktest.sh <name> <timeout-seconds> <command> [args...]
#
# Runs a Kotlin/Native test command (`kolt test` or a test kexe) with the
# default GTest logger and writes its combined output to
# $KTEST_LOG_DIR/<name>.log. Afterwards it prints the whole log in a folded
# group and, outside the fold, an error annotation plus the captured output
# for every failed test and for the test that was still running when the
# process exited or was killed.
#
# Do not pass --ktest_logger=SILENT: it drops the [ RUN ] lines, and a test
# that ends the process (exit, crash) or hangs leaves no other trace (#578).
#
# On timeout the command's whole process group is killed, so a hung forked
# grandchild goes too, and the exit code is 124.
set -uo pipefail

if [ "$#" -lt 3 ]; then
  echo "usage: ktest.sh <name> <timeout-seconds> <command> [args...]" >&2
  exit 2
fi
name=$1
limit=$2
shift 2

log_dir=${KTEST_LOG_DIR:-ktest-logs}
mkdir -p "$log_dir"
log="$log_dir/$name.log"
marker="$log_dir/$name.timed-out"
rm -f "$marker"

# Job control gives each background job its own process group, so the
# watchdog can kill the command together with everything it forked.
set -m
"$@" >"$log" 2>&1 &
pid=$!
{
  sleep "$limit"
  : >"$marker"
  kill -TERM -- "-$pid"
  sleep 10
  kill -KILL -- "-$pid"
} >/dev/null 2>&1 &
watchdog=$!
set +m

wait "$pid"
rc=$?
if [ -f "$marker" ]; then
  # The command may die on SIGTERM while a descendant ignores it; let the
  # watchdog reach its SIGKILL.
  wait "$watchdog" 2>/dev/null
  rc=124
else
  kill -- "-$watchdog" 2>/dev/null
  wait "$watchdog" 2>/dev/null
fi

echo "::group::$name log"
cat "$log"
echo "::endgroup::"

if [ "$rc" -eq 124 ]; then
  echo "::error title=$name timed out::$name did not finish within ${limit}s and was killed"
fi

# A test's block is everything between its [ RUN ] line and its [ OK ] /
# [ FAILED ] line; the stack trace of a failure lands inside it.
reported=$(awk -v exit_desc="$([ "$rc" -eq 124 ] && echo "was killed by the timeout" || echo "exited with code $rc")" '
  function report(title, test) {
    printf "::error title=%s::%s\n", title, test
    printf "%s", block
    print "----------"
  }
  /^\[ RUN      \] / { test = substr($0, 14); block = ""; running = 1; next }
  /^\[       OK \] / { running = 0; next }
  /^\[  FAILED  \] / {
    if (running) report("Test failed", test)
    running = 0
    next
  }
  running { block = block $0 "\n" }
  END {
    if (running) report("Test did not finish (process " exit_desc ")", test)
  }
' "$log")

if [ "$rc" -ne 0 ]; then
  if [ -n "$reported" ]; then
    printf '%s\n' "$reported"
  else
    echo "::error title=$name failed::exit code $rc and no failed test in the log; last lines:"
    tail -n 40 "$log"
  fi
fi

exit "$rc"
