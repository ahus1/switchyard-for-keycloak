#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Fails when Red Hat's Preflight finds that the proxy image breaks the rules for images built on a Red Hat base image,
# such as the labels that must not claim Red Hat as the vendor (R-REL-20); it runs the checks that Red Hat's container certification runs.
# Preflight pulls the image from a registry, so the script builds the amd64 image from the context and pushes it to a throwaway local registry.
# With --oci, it checks the amd64 image of the OCI image archive that build-image.sh --export wrote, without building or pulling anything:
# it copies the archive's index with its digests into a throwaway local registry of its own and runs Preflight against that (R-REL-20, D-324).
# Preflight must exit with 0 and report PASSED; either failing fails the check.
# Usage: preflight.sh <image context> | --oci <archive> <sha256>
set -euo pipefail
start=$PWD
cd "$(dirname "$0")/../.."

if [ "${1:-}" = --oci ]; then
  # shellcheck source=.github/scripts/image-oci.sh
  . .github/scripts/image-oci.sh
  archive=$(cd "$start" && realpath "${2:?archive}")
  oci_prepare "$archive" "${3:-}" preflight
  registry=switchyard-preflight-$$-$RANDOM
  # the container ID, not its name, says what this run created, so a name that another user holds is never removed
  trap '[ ! -s "$OCI_WORK/registry.cid" ] || docker rm -f "$(cat "$OCI_WORK/registry.cid")" > /dev/null 2>&1 || true; rm -rf "$OCI_WORK"' EXIT
  docker run -d --rm --name "$registry" --cidfile "$OCI_WORK/registry.cid" -p 127.0.0.1::5000 "${REGISTRY_IMAGE:-mirror.gcr.io/library/registry:2}" > /dev/null
  address=$(docker port "$(cat "$OCI_WORK/registry.cid")" 5000/tcp | head -1)
  for _ in $(seq 1 30); do
    curl -sf "http://$address/v2/" > /dev/null && break
    sleep 1
  done
  reference=$address/switchyard:preflight
  skopeo copy --quiet --all --preserve-digests --dest-tls-verify=false "oci:$OCI_WORK/layout" "docker://$reference"
  status=0
  (cd "$OCI_WORK" && preflight check container "$reference" --insecure --platform amd64) > "$OCI_WORK/result.log" 2>&1 || status=$?
  if [ "$status" != 0 ] || grep -q -E 'result=FAILED|Preflight result: FAILED' "$OCI_WORK/result.log" \
    || ! grep -q "Preflight result: PASSED" "$OCI_WORK/result.log"; then
    grep -E 'result=FAILED|Preflight result' "$OCI_WORK/result.log" || tail -20 "$OCI_WORK/result.log"
    echo "Preflight failed for $archive (exit status $status)" >&2
    exit 1
  fi
  echo "Preflight passed for $archive"
  exit 0
fi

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
