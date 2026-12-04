#!/usr/bin/env bash
# Verify scripts/rerun-no-runner.sh re-runs only jobs GitHub never assigned a
# runner to, against job and annotation JSON recorded from real runs (#625).
set -u

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
RERUN_SH="$SCRIPT_DIR/../scripts/rerun-no-runner.sh"
FIXTURES="$SCRIPT_DIR/fixtures/rerun-no-runner"

TESTDIR=$(mktemp -d)
trap 'rm -rf "$TESTDIR"' EXIT

# A fake gh that serves GET requests from $FIXTURE and records POSTs.
cat >"$TESTDIR/gh" <<'EOF'
#!/usr/bin/env bash
[ "$1" = api ] || exit 2
shift
if [ "$1" = -X ] && [ "$2" = POST ]; then
  echo "POST $3" >>"$CALLS"
  exit 0
fi
case "$1" in
  */check-runs/*/annotations) id=${1%/annotations}; cat "$FIXTURE/annotations-${id##*/}.json" ;;
  */attempts/*/jobs*) cat "$FIXTURE/jobs.json" ;;
  */workflows/*/runs*) printf '{"workflow_runs":[{"id":%s}]}\n' "$LATEST_RUN_ID" ;;
  *) echo "unexpected gh api $1" >&2; exit 2 ;;
esac
EOF
chmod +x "$TESTDIR/gh"
export GH="$TESTDIR/gh" CALLS="$TESTDIR/calls"
export REPO=o/r RUN_ID=100 WORKFLOW_ID=7 HEAD_BRANCH=b

failures=0
# expect <label> <fixture> <run_attempt> <event> <latest run id> <expected POST or empty>
expect() {
  local label="$1" got
  rm -f "$CALLS"
  if ! FIXTURE="$FIXTURES/$2" RUN_ATTEMPT="$3" EVENT="$4" LATEST_RUN_ID="$5" \
    bash "$RERUN_SH" >"$TESTDIR/out" 2>&1; then
    echo "FAIL: $label: script failed" >&2
    cat "$TESTDIR/out" >&2
    failures=$((failures + 1))
    return
  fi
  got=$(cat "$CALLS" 2>/dev/null)
  if [ "$got" != "$6" ]; then
    echo "FAIL: $label: expected '${6}', got '${got}'" >&2
    cat "$TESTDIR/out" >&2
    failures=$((failures + 1))
  fi
}

expect "macOS job never got a runner" no-runner 1 push 100 \
  "POST repos/o/r/actions/runs/100/rerun-failed-jobs"
expect "a genuine failure next to it is left alone" no-runner-and-failure 1 pull_request 100 \
  "POST repos/o/r/actions/jobs/144396742269/rerun"
expect "cancelled by a superseding push" superseded 1 pull_request 100 ""
expect "attempt limit reached" no-runner 4 push 100 ""
expect "a newer run of the same PR exists" no-runner 1 pull_request 101 ""

if [ "$failures" -ne 0 ]; then
  exit 1
fi
echo "rerun_no_runner_test: all checks passed"
