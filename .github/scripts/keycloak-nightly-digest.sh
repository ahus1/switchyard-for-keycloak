#!/usr/bin/env bash
# Prints the line of the run summary that names the Keycloak nightly image a suite tested (R-TST-25, D-385).
# Usage: keycloak-nightly-digest.sh <suite>; DOCKER overrides the docker command for the fixtures.
set -euo pipefail

suite=$1
image=quay.io/keycloak/keycloak:nightly
if digest=$(${DOCKER:-docker} image inspect "$image" --format '{{index .RepoDigests 0}}' 2>/dev/null) && [[ -n "$digest" ]]; then
  echo "The $suite suite tested \`$digest\`."
else
  echo "The $suite suite did not pull \`$image\`, so it names no digest."
fi
