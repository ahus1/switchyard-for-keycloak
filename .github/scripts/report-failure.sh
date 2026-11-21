#!/usr/bin/env bash
# Opens an issue for each failed job of a scheduled workflow, or comments on the open one (R-CI-12, D-150).
# Usage: report-failure.sh <workflow> <run-url> <needs-json>, where <needs-json> is toJSON(needs) of the report job.
set -euo pipefail

workflow=$1
run_url=$2
needs=$3

gh label create ci-failure --color B60205 --description "A scheduled CI job fails" 2>/dev/null || true

while IFS= read -r job; do
  title="$workflow: $job fails"
  issue=$(gh issue list --label ci-failure --state open --limit 100 --json number,title \
    --jq "[.[] | select(.title == \"$title\")][0].number // empty")
  if [[ -n "$issue" ]]; then
    gh issue comment "$issue" --body "It failed again: $run_url"
  else
    gh issue create --label ci-failure --title "$title" --body "The job \`$job\` of the workflow \`$workflow\` failed: $run_url"
  fi
done < <(jq -r 'to_entries[] | select(.value.result == "failure") | .key' <<< "$needs")
