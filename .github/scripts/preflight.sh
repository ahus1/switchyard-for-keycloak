#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Fails when Red Hat's Preflight finds that the proxy image breaks the rules for images built on a Red Hat base image,
# such as the labels that must not claim Red Hat as the vendor (R-REL-20); it runs the checks that Red Hat's container certification runs.
# Preflight pulls the image from a registry, so the script builds the amd64 image from the context and pushes it to a throwaway local registry.
# Usage: preflight.sh <image context>
set -euo pipefail
cd "$(dirname "$0")/../.."

context=${1:?image context}
port=5055
registry=switchyard-preflight-registry
reference=localhost:$port/switchyard:preflight
work=$(mktemp -d dev/.generated/preflight.XXXXXX 2>/dev/null || { mkdir -p dev/.generated && mktemp -d dev/.generated/preflight.XXXXXX; })
cleanup() {
  docker rm -f "$registry" > /dev/null 2>&1 || true
  docker rmi -f "$reference" > /dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

docker run -d --rm --name "$registry" -p "$port:5000" mirror.gcr.io/library/registry:2 > /dev/null
docker build --quiet --tag "$reference" "$context" > /dev/null
for _ in $(seq 1 30); do
  curl -sf "http://localhost:$port/v2/" > /dev/null && break
  sleep 1
done
docker push --quiet "$reference" > /dev/null
# Preflight exits with 0 when a check fails, so the script reads its verdict
(cd "$work" && preflight check container "$reference" --insecure) > "$work/result.log" 2>&1 || true
if ! grep -q "Preflight result: PASSED" "$work/result.log"; then
  grep -E 'result=FAILED|Preflight result' "$work/result.log" || tail -20 "$work/result.log"
  echo "Preflight failed for $context" >&2
  exit 1
fi
echo "Preflight passed for $context"
