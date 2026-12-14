#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Publishes the checked image of a release: first the numbered tag <version>-0, which never moves, and only after that succeeded the
# mutable <version> tag and, for the highest release, latest (R-REL-4, R-REL-23, D-327).
# It fails closed when the numbered tag exists, or when a registry or authorization error does not tell whether it does.
# If an alias fails after the numbered tag, the numbered tag stays and its number is not reused.
# Credentials come from skopeo's auth file (REGISTRY_AUTH_FILE), never from the arguments.
# Usage: release-publish.sh <archive> <sha256> <version> <true|false: latest> [registry/repository]
# RELEASE_PUBLISH_IMAGE overrides the publisher and PUBLISH_TLS_VERIFY=false allows a local registry, both for the tests.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)

[ $# -ge 4 ] && [ $# -le 5 ] || { echo "Usage: release-publish.sh <archive> <sha256> <version> <true|false> [registry/repository]" >&2; exit 2; }
archive=$1
sha=$2
version=$3
latest=$4
repository=${5:-quay.io/ahus1/switchyard}
publisher=${RELEASE_PUBLISH_IMAGE:-$here/publish-image.sh}
verify=${PUBLISH_TLS_VERIFY:-true}

[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || { echo "The version $version is not <major>.<minor>.<patch>." >&2; exit 1; }
[[ $latest = true || $latest = false ]] || { echo "latest must be true or false." >&2; exit 1; }
if [ -n "${REGISTRY_AUTH_FILE:-}" ] && [ ! -s "$REGISTRY_AUTH_FILE" ]; then
  echo "The registry auth file $REGISTRY_AUTH_FILE is missing or empty." >&2
  exit 1
fi

numbered=$repository:$version-0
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
    echo "::error::Partial publication: $numbered is published, but $alias is not updated. Do not reuse the tag $numbered for a different image."
    exit 1
  fi
done
echo "Published the release image $numbered and its aliases"
