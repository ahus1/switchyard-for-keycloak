#!/usr/bin/env bash
# Writes the body of a GitHub Release: the notes file, the supported Keycloak versions from docs/supported-versions.md
# (D-255) and the issues closed since the previous release (R-REL-8). The notes' links, relative or to main, lead to the
# release's tag, as the docs there describe the release.
# Usage: release-notes.sh <version> <notes-file>; needs GH_TOKEN and the tags fetched.
set -euo pipefail

version=$1
notes=$2

# the highest release below this version
previous=$({ git tag -l 'v*' | sed 's/^v//'; echo "$version"; } | sort -V -u | grep -B1 -x -F "$version" | head -1)
if [[ "$previous" == "$version" ]]; then previous=""; fi

repo=${GITHUB_REPOSITORY:-ahus1/switchyard-for-keycloak}
tree="https://github.com/$repo/blob/v$version"
sed -E -e "s#\]\(https://github\.com/$repo/blob/main/#]($tree/#g" \
  -e "s#\]\(\.\./\.\./#]($tree/#g" \
  -e "s#\]\(\.\./#]($tree/docs/#g" \
  -e "s#\]\(([^):#]+\.md[^)]*)\)#]($tree/docs/release-notes/\1)#g" "$notes"
echo
sed -e '1s/^# /## /' -e '/^<!--/d' docs/supported-versions.md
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
