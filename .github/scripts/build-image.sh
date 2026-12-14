#!/usr/bin/env bash
# Builds the proxy image for amd64 and arm64 on the digest of the current base image (R-REL-4, R-REL-15, R-REL-16).
# It pushes nothing and needs no registry credentials: it exports the one OCI image archive that the checks and the
# publication use, with its SHA-256 in <archive>.sha256, and fails unless the archive holds exactly the supported platforms (R-REL-19, D-324).
# Usage: build-image.sh --export <archive> <context> <commit> <version>
set -euo pipefail

if [ "${1:-}" != --export ] || [ $# != 5 ]; then
  echo "Usage: build-image.sh --export <archive> <context> <commit> <version>" >&2
  exit 2
fi
export_archive=$2
context=$3
commit=$4
version=$5
for path in "$export_archive" "$export_archive.sha256"; do
  [ ! -e "$path" ] && [ ! -L "$path" ] || { echo "Refusing to overwrite the existing $path" >&2; exit 1; }
done

base=${SWITCHYARD_BASE_IMAGE:-registry.access.redhat.com/hi/openjdk:21-runtime} # the override is for the tests only
digest=$(docker buildx imagetools inspect "$base" --format '{{json .Manifest}}' | jq -r .digest)
echo "Building on $base@$digest"

labels=(
  --label "org.opencontainers.image.revision=$commit"
  --label "org.opencontainers.image.version=$version"
  --label "org.opencontainers.image.created=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  --label "org.opencontainers.image.base.name=$base"
  --label "org.opencontainers.image.base.digest=$digest"
)
mkdir -p "$context/data" "$context/spill" # an artifact drops the empty directories

# shellcheck source=.github/scripts/image-oci.sh
. "$(dirname "$0")/image-oci.sh"
docker buildx build "$context" --provenance=false --sbom=false \
  --platform "${oci_platforms// /,}" \
  --build-arg "BASE_IMAGE=$base@$digest" \
  "${labels[@]}" \
  --output "type=oci,dest=$export_archive"
check=$(oci_workdir build-check)
trap 'rm -rf "$check"' EXIT
oci_unpack "$export_archive" "$check/layout"
oci_validate "$check/layout"
echo "$(sha256sum "$export_archive" | cut -d' ' -f1)  $(basename "$export_archive")" > "$export_archive.sha256"
echo "Exported $export_archive with index $(oci_index_digest "$check/layout")"
