#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Publishes the checked image of a respin: first the numbered tag <version>-<n>, which never moves, and only after that succeeded the
# mutable <version> tag and, for the highest release, latest (R-REL-10, R-REL-23, R-REL-26, D-327).
# Immediately before it writes, it reads the tags again, and fails unless n is still the next number and no tag of that name exists.
# It fails closed on a registry or authorization error. If an alias fails after the numbered tag, the numbered tag stays, and its number is not reused.
# Credentials come from skopeo's auth file (REGISTRY_AUTH_FILE), never from the arguments.
# Usage: respin-publish.sh <archive> <sha256> <version> <n> <true|false: latest> [registry/repository]
# RESPIN_PUBLISH_IMAGE overrides the publisher and PUBLISH_TLS_VERIFY=false allows a local registry, both for the tests.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)

[ $# -ge 5 ] && [ $# -le 6 ] || { echo "Usage: respin-publish.sh <archive> <sha256> <version> <n> <true|false> [registry/repository]" >&2; exit 2; }
archive=$1
sha=$2
version=$3
number=$4
latest=$5
repository=${6:-quay.io/ahus1/switchyard}
publisher=${RESPIN_PUBLISH_IMAGE:-$here/publish-image.sh}
verify=${PUBLISH_TLS_VERIFY:-true}

[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || { echo "The version $version is not <major>.<minor>.<patch>." >&2; exit 1; }
[[ $number =~ ^[1-9][0-9]*$ ]] || { echo "The respin number $number is not a positive integer." >&2; exit 1; }
[[ $latest = true || $latest = false ]] || { echo "latest must be true or false." >&2; exit 1; }
if [ -n "${REGISTRY_AUTH_FILE:-}" ] && [ ! -s "$REGISTRY_AUTH_FILE" ]; then
  echo "The registry auth file $REGISTRY_AUTH_FILE is missing or empty." >&2
  exit 1
fi

next=$("$here/respin-tags.sh" next "$version")
[ "$next" = "$number" ] || { echo "The next respin number is $next, not the planned $number; another respin has published meanwhile." >&2; exit 1; }

numbered=$repository:$version-$number
if out=$(skopeo inspect --raw --tls-verify="$verify" "docker://$numbered" 2>&1); then
  echo "The tag $numbered exists already and is not replaced." >&2
  exit 1
fi
case "$out" in
  *"manifest unknown"* | *"name unknown"*) ;; # the tag is absent
  *) echo "Whether $numbered exists cannot be told: $out" >&2; exit 1 ;;
esac

"$publisher" "$archive" "$sha" "$numbered"

aliases=("$repository:$version")
if [ "$latest" = true ]; then aliases+=("$repository:latest"); fi
for alias in "${aliases[@]}"; do
  if ! "$publisher" "$archive" "$sha" "$alias"; then
    echo "::error::Partial publication: $numbered is published, but $alias is not updated. Do not reuse the number $number for a different image."
    exit 1
  fi
done
echo "Published the respin $numbered and its aliases"
