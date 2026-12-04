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
[ "$1" = -X ] && shift 2
case "$1" in
  */check-runs/*/annotations) id=${1%/annotations}; cat "$FIXTURE/annotations-${id##*/}.json" ;;
  */attempts/*/jobs*) cat "$FIXTURE/jobs.json" ;;
  */workflows/*/runs)
    event=$(printf '%s\n' "$@" | sed -n 's/^event=//p')
    jq -n --argjson runs "$RUNS" --arg event "$event" \
      '{workflow_runs: [$runs[] | select($event == "" or .event == $event)]}' ;;
  *) echo "unexpected gh api $1" >&2; exit 2 ;;
esac
EOF
chmod +x "$TESTDIR/gh"
export GH="$TESTDIR/gh" CALLS="$TESTDIR/calls"
export REPO=o/r RUN_ID=100 WORKFLOW_ID=7 HEAD_BRANCH=b HEAD_REPO=o/r

failures=0
run() { printf '{"id":%s,"event":"%s","head_repository":{"full_name":"%s"}}' "$1" "$2" "$3"; }
only="[$(run 100 pull_request o/r)]"
newer="[$(run 101 pull_request o/r),$(run 100 pull_request o/r)]"
fork_newer="[$(run 101 pull_request fork/r),$(run 100 pull_request o/r)]"
release_newer="[$(run 101 workflow_dispatch o/r),$(run 100 workflow_dispatch o/r)]"
release_dispatch_after_push="[$(run 101 workflow_dispatch o/r),$(run 100 push o/r)]"
main_newer="[$(run 101 push o/r),$(run 100 push o/r)]"

# expect <label> <fixture> <run_attempt> <workflow> <event> <runs of the ref> <expected POST or empty>
expect() {
  local label="$1" got
  rm -f "$CALLS"
  if ! FIXTURE="$FIXTURES/$2" RUN_ATTEMPT="$3" WORKFLOW_NAME="$4" EVENT="$5" RUNS="$6" \
    bash "$RERUN_SH" >"$TESTDIR/out" 2>&1; then
    echo "FAIL: $label: script failed" >&2
    cat "$TESTDIR/out" >&2
    failures=$((failures + 1))
    return
  fi
  got=$(cat "$CALLS" 2>/dev/null)
  if [ "$got" != "$7" ]; then
    echo "FAIL: $label: expected '${7}', got '${got}'" >&2
    cat "$TESTDIR/out" >&2
    failures=$((failures + 1))
  fi
}

expect "macOS job never got a runner" no-runner 1 "Unit tests" pull_request "$only" \
  "POST repos/o/r/actions/runs/100/rerun-failed-jobs"
expect "a genuine failure next to it is left alone" no-runner-and-failure 1 "Unit tests" pull_request "$only" \
  "POST repos/o/r/actions/jobs/144396742269/rerun"
expect "cancelled by a superseding push" superseded 1 "Unit tests" pull_request "$only" ""
expect "attempt limit reached" no-runner 4 "Unit tests" pull_request "$only" ""
expect "a newer run of the same PR exists" no-runner 1 "Unit tests" pull_request "$newer" ""
expect "a newer run is from a fork with the same branch name" no-runner 1 "Unit tests" pull_request "$fork_newer" \
  "POST repos/o/r/actions/runs/100/rerun-failed-jobs"
expect "a newer Release run on the same ref exists" no-runner 1 Release workflow_dispatch "$release_newer" ""
expect "a Release dispatch on the pushed tag is newer" no-runner 1 Release push "$release_dispatch_after_push" ""
expect "main pushes do not share a concurrency group" no-runner 1 "Unit tests" push "$main_newer" \
  "POST repos/o/r/actions/runs/100/rerun-failed-jobs"

if [ "$failures" -ne 0 ]; then
  exit 1
fi
echo "rerun_no_runner_test: all checks passed"
