#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Publishes the checked OCI image archive that build-image.sh --export wrote, with the index and every platform image under their own digests,
# to each destination, and fails unless the registry holds the index digest of the checked archive (R-REL-23, D-324).
# It runs no build and no scanner; registry credentials come from skopeo's own login (REGISTRY_AUTH_FILE), never from the arguments.
# Usage: publish-image.sh <archive> <sha256> <registry/repository:tag>...
# Set PUBLISH_TLS_VERIFY=false for a local registry without TLS.
set -euo pipefail
start=$PWD
cd "$(dirname "$0")/../.."
# shellcheck source=.github/scripts/image-oci.sh
. .github/scripts/image-oci.sh

[ $# -ge 3 ] || { echo "Usage: publish-image.sh <archive> <sha256> <registry/repository:tag>..." >&2; exit 2; }
archive=$(cd "$start" && realpath "$1")
sha=$2
shift 2
for destination in "$@"; do
  [[ $destination =~ ^[A-Za-z0-9._-]+(:[0-9]+)?(/[A-Za-z0-9._-]+)+:[A-Za-z0-9._-]+$ ]] \
    || { echo "Destination '$destination' must be registry/repository:tag" >&2; exit 2; }
done

oci_prepare "$archive" "$sha" publish
trap 'rm -rf "$OCI_WORK"' EXIT
index=$(oci_index_digest "$OCI_WORK/layout")
verify=${PUBLISH_TLS_VERIFY:-true}

for destination in "$@"; do
  skopeo copy --quiet --all --preserve-digests --dest-tls-verify="$verify" "oci:$OCI_WORK/layout" "docker://$destination"
  published=$(skopeo inspect --raw --tls-verify="$verify" "docker://$destination" | sha256sum | cut -d' ' -f1)
  [ "sha256:$published" = "$index" ] || { echo "$destination holds sha256:$published, expected the checked index $index" >&2; exit 1; }
  for platform in $oci_platforms; do
    expected=$(oci_platform_digest "$OCI_WORK/layout" "$platform")
    actual=$(skopeo inspect --raw --tls-verify="$verify" "docker://${destination%:*}@$expected" | sha256sum | cut -d' ' -f1)
    [ "sha256:$actual" = "$expected" ] || { echo "$destination does not hold the $platform image $expected" >&2; exit 1; }
  done
  echo "Published $destination with index $index"
done
