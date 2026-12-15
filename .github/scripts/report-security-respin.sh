#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Records the security check's decision in the log and the job summary and decides whether to start the respin (035, R-REL-28, R-REL-30, R-REL-31).
# Usage: report-security-respin.sh <version> <directory of check-security-respin.sh inspect and advisories>
# It writes dispatch=true|false to $GITHUB_OUTPUT: true only when the advisory data has a qualifying fix; an unchanged base or no fix, as the
# API reports it, is not a failure and starts nothing. Missing or unknown results fail instead of meaning no fix (R-REL-33).
set -euo pipefail

fail() {
  echo "::error::$*" >&2
  exit 1
}

[ $# = 2 ] || fail "Usage: report-security-respin.sh <version> <directory>"
version=$1
dir=$2
[ -f "$dir/result" ] && [ -f "$dir/pins" ] && [ -f "$dir/fixes.json" ] || fail "$dir has no complete check result."
jq -e '(.fixes | type == "array") and (.ignored | type == "array")' "$dir/fixes.json" > /dev/null || fail "$dir/fixes.json is malformed."

summary=${GITHUB_STEP_SUMMARY:-/dev/null}
say() {
  echo "$*"
  echo "$*" >> "$summary"
}

say "### Security respin check of $version"
say ""
case "$(cat "$dir/result")" in
  unchanged=true)
    dispatch=false
    say "The base image is the one that $version was built on; there is no new base, and no respin starts."
    ;;
  unchanged=false)
    count=$(jq '.fixes | length' "$dir/fixes.json")
    base=$(sed -n 's/^base_index=//p' "$dir/pins")
    say "The base moved to \`$base\`."
    if [ "$count" = 0 ]; then
      dispatch=false
      say "Red Hat's security data reports no qualifying fix in the changed packages, so no respin starts. This does not prove that the image has no known vulnerabilities."
    else
      dispatch=true
      say "Red Hat's security data reports $count qualifying fix(es); the respin of $version is required:"
      say ""
      say "| Package | Architecture | Installed | Fixed in base | Advisory | CVE | Severity |"
      say "|---|---|---|---|---|---|---|"
      jq -r '.fixes[] | "| \(.package) | \(.architecture) | \(.old) | \(.new) | \(.advisory) | \(.cve) | \(.severity) |"' "$dir/fixes.json" | tee -a "$summary"
    fi
    ignored=$(jq '.ignored | length' "$dir/fixes.json")
    [ "$ignored" = 0 ] || say "Fixes ignored because the base has not reached them or their severity is Low: $ignored."
    ;;
  *) fail "$dir has an unknown check result." ;;
esac
echo "dispatch=$dispatch" >> "${GITHUB_OUTPUT:-/dev/null}"
