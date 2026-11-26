#!/usr/bin/env bash
# Builds the proxy image for amd64 and arm64 on the digest of the current base image, and pushes it with each tag
# (R-REL-4, R-REL-15, R-REL-16). Usage: build-image.sh <context> <commit> <version> <image:tag>...
set -euo pipefail

context=$1
commit=$2
version=$3
shift 3

base=registry.access.redhat.com/hi/openjdk:21-runtime
digest=$(docker buildx imagetools inspect "$base" --format '{{json .Manifest}}' | jq -r .digest)
echo "Building on $base@$digest"

args=()
for tag in "$@"; do
  args+=(--tag "$tag")
done

mkdir -p "$context/data" "$context/spill" # an artifact drops the empty directories
docker buildx build "$context" --push --provenance=false \
  --platform linux/amd64,linux/arm64 \
  --build-arg "BASE_IMAGE=$base@$digest" \
  --label "org.opencontainers.image.revision=$commit" \
  --label "org.opencontainers.image.version=$version" \
  --label "org.opencontainers.image.created=$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  --label "org.opencontainers.image.base.name=$base" \
  --label "org.opencontainers.image.base.digest=$digest" \
  "${args[@]}"
