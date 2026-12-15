#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts the existing respin workflow for the release that the security check selected (035, R-REL-30, R-REL-32, R-REL-33, D-330).
# Usage: dispatch-security-respin.sh <version>
# It runs only for the production repository on main, and fails unless GitHub answers with the dispatched run's ID and URL; a dispatch alone does not
# mean that an image was published, as the respin run reports its own result. GH_TOKEN is the workflow's GITHUB_TOKEN.
set -euo pipefail

production=ahus1/switchyard-for-keycloak
version_pattern='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'

fail() {
  echo "::error::$*" >&2
  exit 1
}

[ $# = 1 ] || fail "Usage: dispatch-security-respin.sh <version>"
version=$1
[[ $version =~ $version_pattern ]] || fail "The version $version is not <major>.<minor>.<patch>."
[ "${GITHUB_REPOSITORY:-}" = "$production" ] && [ "${GITHUB_REF:-}" = refs/heads/main ] \
  || fail "The respin is started only by $production on main, not by ${GITHUB_REPOSITORY:-an unknown repository} on ${GITHUB_REF:-an unknown ref}."

body=$(jq -n --arg version "$version" '{ref: "main", inputs: {version: $version}, return_run_details: true}')
response=$(gh api --method POST "repos/$production/actions/workflows/respin.yml/dispatches" --input - <<< "$body") \
  || fail "The respin of $version could not be started."
run_id=$(jq -er '.workflow_run_id | select(type == "number" and . > 0 and . == floor) | tostring' <<< "$response" 2> /dev/null) \
  || fail "GitHub did not return the ID of the respin run for $version."
run_url=$(jq -er '.html_url | select(type == "string")' <<< "$response" 2> /dev/null) \
  || fail "GitHub did not return the URL of the respin run $run_id."
[ "$run_url" = "${GITHUB_SERVER_URL:-https://github.com}/$production/actions/runs/$run_id" ] \
  || fail "GitHub returned an unexpected URL for the respin run $run_id."

echo "Started the respin of $version: $run_url"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  echo "Started the [respin of $version]($run_url). Its own run reports whether an image was published." >> "$GITHUB_STEP_SUMMARY"
fi
if [ -n "${GITHUB_OUTPUT:-}" ]; then
  echo "run-url=$run_url" >> "$GITHUB_OUTPUT"
fi
