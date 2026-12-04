#!/usr/bin/env bash
# Re-run the jobs of a completed workflow run that GitHub cancelled because no
# hosted runner ever picked them up (#625). Failures, timeouts and jobs
# cancelled by a superseding push are left alone.
#
# Env: REPO, RUN_ID, RUN_ATTEMPT, EVENT, HEAD_BRANCH, WORKFLOW_ID (from the
# workflow_run payload); MAX_ATTEMPTS (default 4, i.e. three automatic
# re-runs); GH (default gh).
set -euo pipefail

GH=${GH:-gh}
MAX_ATTEMPTS=${MAX_ATTEMPTS:-4}

if [ "$RUN_ATTEMPT" -ge "$MAX_ATTEMPTS" ]; then
  echo "Run $RUN_ID is at attempt $RUN_ATTEMPT (limit $MAX_ATTEMPTS); not re-running."
  exit 0
fi

# A PR run shares its concurrency group with later pushes to the PR, so
# re-running a superseded run would cancel the newer one.
if [ "$EVENT" = pull_request ]; then
  latest=$("$GH" api "repos/$REPO/actions/workflows/$WORKFLOW_ID/runs?event=pull_request&branch=$HEAD_BRANCH&per_page=1" |
    jq -r '.workflow_runs[0].id')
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
