#!/usr/bin/env bash
# Writes the body of a GitHub Release: the notes file, the supported Keycloak versions and the issues closed since the
# previous release (R-REL-8). Usage: release-notes.sh <version> <notes-file>; needs GH_TOKEN and the tags fetched.
set -euo pipefail

version=$1
notes=$2

# the highest release below this version
previous=$({ git tag -l 'v*' | sed 's/^v//'; echo "$version"; } | sort -V -u | grep -B1 -x -F "$version" | head -1)
if [[ "$previous" == "$version" ]]; then previous=""; fi

cat "$notes"
echo
echo "## Supported Keycloak versions"
echo
jq -r '"This release supports Keycloak " + (.supported | join(", ")) + ".",
  "", "The tested upgrade paths:", "",
  (.paths[] | "- \(.blue) to \(.green)")' .github/supported-versions.json
echo
if [[ -n "$previous" ]]; then
  since=$(git log -1 --format=%cI "v$previous")
  echo "## Issues closed since $previous"
  search="closed:>$since reason:completed -label:ci-failure"
else
  echo "## Issues closed"
  search="reason:completed -label:ci-failure"
fi
echo
issues=$(gh issue list --state closed --search "$search" --limit 1000 --json number,title \
  -q 'sort_by(.number) | .[] | "- #\(.number) \(.title)"')
echo "${issues:-None.}"
