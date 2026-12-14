#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Fails when a dependency that a JAR bundles is not under a licence of the CNCF Allowlist License Policy
# (https://github.com/cncf/foundation/blob/main/policies-guidance/allowed-third-party-license-policy.md),
# unless .github/license-exceptions.txt lists it, and when that file lists a dependency that no longer needs it.
# It reads the CycloneDX SBOMs of the modules, target/bom.json, so run it after a build that reaches the package phase;
# the CI jobs verify, and the nightly and release workflows call it.
# It also fails when a file of the release has no licence or NOTICE file (R-REL-18).
# A component under several licences passes when one of them is allowed, as Maven's licence lists mean "or".
# Usage: check-licenses.sh [source-directory]
# It checks the repository that holds the script, or the source directory, such as a release workflow's checkout of the selected commit.
set -euo pipefail
cd "${1:-$(dirname "$0")/../..}"

# Apache-2.0 is the project's own licence; the others are the allowlist's SPDX identifiers
allowed=" Apache-2.0 0BSD BSD-2-Clause BSD-2-Clause-FreeBSD BSD-3-Clause MIT MIT-0 ISC OpenSSL OpenSSL-standalone PSF-2.0 Python-2.0 Python-2.0.1 PostgreSQL SSLeay-standalone UPL-1.0 X11 Zlib "
exceptions=.github/license-exceptions.txt

boms=(switchyard-*/target/bom.json)
if [ ! -e "${boms[0]}" ]; then
  echo "No switchyard-*/target/bom.json: run a build that reaches the package phase first" >&2
  exit 1
fi

trim() {
  local value="$1"
  value="${value#"${value%%[![:space:]]*}"}"
  echo "${value%"${value##*[![:space:]]}"}"
}

declare -A excepted=()
while IFS='|' read -r coordinate _; do
  coordinate=$(trim "$coordinate")
  [[ -z "$coordinate" || "$coordinate" == \#* ]] && continue
  excepted[$coordinate]=unused
done < "$exceptions"

failed=0
checked=0
while IFS=$'\t' read -r coordinate version licences; do
  checked=$((checked + 1))
  ok=false
  # an expression such as "A OR B" and a list of licences are both alternatives
  IFS='|' read -ra alternatives <<< "$(echo "$licences" | sed -E 's/ OR /|/g; s/[()]//g')"
  for licence in "${alternatives[@]}"; do
    licence=$(trim "$licence")
    [[ "$allowed" == *" $licence "* ]] && ok=true
  done
  if [ -n "${excepted[$coordinate]:-}" ]; then
    excepted[$coordinate]=used
  elif ! $ok; then
    echo "$coordinate $version: ${licences:-no licence} is not on the CNCF allowlist; replace it, or list it in $exceptions with the reason" >&2
    failed=1
  fi
done < <(jq -r '.components[]? | [((.group // "") + ":" + .name), (.version // ""), ([.licenses[]? | (.license.id // .license.name // .expression)] | join("|"))] | @tsv' "${boms[@]}" | sort -u)

for coordinate in "${!excepted[@]}"; do
  if [ "${excepted[$coordinate]}" = unused ]; then
    echo "$exceptions lists $coordinate, which needs no exception: remove it" >&2
    failed=1
  fi
done

# Apache-2.0 section 4(d): each file of the release carries the licence and the NOTICE file
release=switchyard-dist/target/release
check_notice() {
  local pattern=$1 licence=$2 notice=$3 file listing wanted
  for file in $pattern; do
    [ -e "$file" ] || { echo "No $pattern to check" >&2; failed=1; continue; }
    listing=$(unzip -Z1 "$file")
    for wanted in "$licence" "$notice"; do
      if ! grep -qE "^$wanted\$" <<< "$listing"; then
        echo "$file has no $wanted" >&2
        failed=1
      fi
    done
  done
}
check_notice "$release/switchyard-spi-*.jar" META-INF/LICENSE.txt META-INF/NOTICE
check_notice "$release/switchyard-[0-9]*.jar" META-INF/switchyard/LICENSE META-INF/switchyard/NOTICE
check_notice "$release/switchyard-[0-9]*.zip" '[^/]+/LICENSE.txt' '[^/]+/NOTICE'

[ "$failed" = 0 ] || exit 1
echo "$checked bundled dependencies are under the CNCF allowlist or have an exception"
