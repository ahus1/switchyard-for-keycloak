#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Chooses the number of a respin from the active numbered tags of the release on the public Quay API, reading every page (R-REL-10, R-REL-26).
# The number is one above the highest existing <version>-<n>, and at least 1, so older respins stay and no -0 is invented for an older release.
# It fails, and prints no number, when the API answers with an error, an incomplete listing or something that is not a tag listing.
# Usage: respin-tags.sh next <version>
# RESPIN_TAGS_API overrides the tag endpoint for the tests.
set -euo pipefail
cd "$(dirname "$0")/../.."

[ "${1:-}" = next ] && [ $# = 2 ] || { echo "Usage: respin-tags.sh next <version>" >&2; exit 2; }
version=$2
[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || { echo "The version $version is not <major>.<minor>.<patch>." >&2; exit 1; }

api=${RESPIN_TAGS_API:-https://quay.io/api/v1/repository/ahus1/switchyard/tag/}
max_pages=1000
mkdir -p dev/.generated
work=$(mktemp -d dev/.generated/respin-tags.XXXXXX)
trap 'rm -rf "$work"' EXIT

last=0
page=1
while :; do
  [ "$page" -le "$max_pages" ] || { echo "The tag listing has more than $max_pages pages." >&2; exit 1; }
  status=$(curl -sS --max-time 60 --retry 3 -o "$work/page.json" -w '%{http_code}' \
    "$api?onlyActiveTags=true&limit=100&page=$page&filter_tag_name=like:$version-") \
    || { echo "The tag listing of page $page is unavailable." >&2; exit 1; }
  [ "$status" = 200 ] || { echo "The tag listing of page $page answered HTTP $status." >&2; exit 1; }
  jq -e --argjson page "$page" '
    type == "object" and (.tags | type == "array") and (.has_additional | type == "boolean")
    and (all(.tags[]; type == "object" and (.name | type == "string")))
    and ((has("page") | not) or .page == $page)' "$work/page.json" > /dev/null \
    || { echo "The tag listing of page $page is malformed." >&2; exit 1; }
  n=$(jq -r --arg v "$version" '[.tags[].name | select(startswith($v + "-")) | ltrimstr($v + "-") | select(test("^[0-9]+$")) | tonumber] | max // 0' "$work/page.json")
  if (( n > last )); then last=$n; fi
  [ "$(jq -r .has_additional "$work/page.json")" = true ] || break
  page=$((page + 1))
done
echo $((last + 1))
