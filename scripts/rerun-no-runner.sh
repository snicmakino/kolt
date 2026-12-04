#!/usr/bin/env bash
# Re-run the jobs of a completed workflow run that GitHub cancelled because no
# hosted runner ever picked them up (#625). Failures, timeouts and jobs
# cancelled by a superseding push are left alone.
#
# Env: REPO, RUN_ID, RUN_ATTEMPT, WORKFLOW_NAME, WORKFLOW_ID, EVENT,
# HEAD_BRANCH, HEAD_REPO (from the workflow_run payload); MAX_ATTEMPTS (default 4, i.e. three automatic
# re-runs); GH (default gh).
set -euo pipefail

GH=${GH:-gh}
MAX_ATTEMPTS=${MAX_ATTEMPTS:-4}

if [ "$RUN_ATTEMPT" -ge "$MAX_ATTEMPTS" ]; then
  echo "Run $RUN_ID is at attempt $RUN_ATTEMPT (limit $MAX_ATTEMPTS); not re-running."
  exit 0
fi

# Re-running a run that shares its concurrency group with a newer run would
# cancel the newer one. Unit tests gives each push its own group (#579);
# PR runs and Release runs group by ref whatever the triggering event.
if [ "$WORKFLOW_NAME" != "Unit tests" ] || [ "$EVENT" != push ]; then
  latest=$("$GH" api -X GET "repos/$REPO/actions/workflows/$WORKFLOW_ID/runs" \
    -f branch="$HEAD_BRANCH" -F per_page=20 |
    jq -r --arg repo "$HEAD_REPO" '[.workflow_runs[] | select(.head_repository.full_name == $repo)][0].id')
  if [ "$latest" != "$RUN_ID" ]; then
    echo "Run $RUN_ID is superseded by run $latest; not re-running."
    exit 0
  fi
fi

jobs=$("$GH" api "repos/$REPO/actions/runs/$RUN_ID/attempts/$RUN_ATTEMPT/jobs?per_page=100")

# The job shape alone matches a queued job cancelled by a superseding push as
# well; only the annotation tells the two apart.
no_runner=()
for id in $(jq -r '.jobs[] | select(.conclusion == "cancelled" and (.runner_id // 0) == 0 and (.steps | length) == 0) | .id' <<<"$jobs"); do
  if "$GH" api "repos/$REPO/check-runs/$id/annotations" |
    jq -e 'any(.[]; .message | startswith("The job was not acquired by Runner"))' >/dev/null; then
    no_runner+=("$id")
  fi
done

if [ "${#no_runner[@]}" -eq 0 ]; then
  echo "No job in run $RUN_ID attempt $RUN_ATTEMPT was cancelled for lack of a runner."
  exit 0
fi
echo "Cancelled without a runner: $(jq -r --arg ids "${no_runner[*]}" '[.jobs[] | select(.id | tostring | IN($ids | split(" ")[])) | .name] | join(", ")' <<<"$jobs")"

other_failures=$(jq -r --arg ids "${no_runner[*]}" '[.jobs[] | select(.conclusion != "success" and .conclusion != "skipped" and .conclusion != "neutral") | select(.id | tostring | IN($ids | split(" ")[]) | not)] | length' <<<"$jobs")
if [ "$other_failures" -eq 0 ]; then
  "$GH" api -X POST "repos/$REPO/actions/runs/$RUN_ID/rerun-failed-jobs"
  echo "Re-running the failed jobs of run $RUN_ID."
else
  # Re-running one job copies the others into the new attempt without their
  # annotations, so any further no-runner job here is not detected again.
  "$GH" api -X POST "repos/$REPO/actions/jobs/${no_runner[0]}/rerun"
  echo "Other jobs failed; re-running job ${no_runner[0]} and its dependents only."
fi
