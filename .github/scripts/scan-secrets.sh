#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Fails when Trivy's secret scanner finds a secret in what a release or a nightly publishes, before anything is published.
# files <directory>: the files in the directory, with the ZIPs and JARs unpacked, as they hold the shipped files.
# image <context>: the proxy image built for amd64 from the context and loaded locally, as build-image.sh builds and pushes in one step.
# oci <archive> <sha256>: both platforms of the OCI image archive that build-image.sh --export wrote, each selected into an archive of its own
# and scanned by the pinned Trivy; it fails on a finding, on a missing, duplicate or unexpected platform, and when the selection or Trivy fails.
# Usage: scan-secrets.sh files <directory> | image <context> | oci <archive> <sha256>
set -euo pipefail
start=$PWD
cd "$(dirname "$0")/../.."

mode=${1:?files or image}
target=${2:?directory or image context}
scan=(trivy --quiet)
common=(--scanners secret --offline-scan --exit-code 1 --skip-version-check --disable-telemetry)

case "$mode" in
  files)
    work=$(mktemp -d dev/.generated/scan.XXXXXX 2>/dev/null || { mkdir -p dev/.generated && mktemp -d dev/.generated/scan.XXXXXX; })
    trap 'rm -rf "$work"' EXIT
    cp -r "$target"/. "$work/"
    while IFS= read -r -d '' archive; do
      unzip -q -o "$archive" -d "$archive.unpacked"
    done < <(find "$work" -type f \( -name '*.zip' -o -name '*.jar' \) -print0)
    "${scan[@]}" fs "${common[@]}" "$work"
    ;;
  image)
    tag=switchyard-scan:local
    mkdir -p "$target/data" "$target/spill" # an artifact drops the empty directories
    docker build --quiet --tag "$tag" "$target" > /dev/null
    "${scan[@]}" image "${common[@]}" "$tag"
    ;;
  oci)
    # shellcheck source=.github/scripts/image-oci.sh
    . .github/scripts/image-oci.sh
    archive=$(cd "$start" && realpath "$target")
    oci_require_trivy
    oci_prepare "$archive" "${3:-}" scan
    trap 'rm -rf "$OCI_WORK"' EXIT
    for platform in $oci_platforms; do
      file=$OCI_WORK/${platform#*/}.tar
      oci_select "$OCI_WORK/layout" "$platform" "$file"
      "${scan[@]}" image "${common[@]}" --input "$file"
      echo "No secrets found in the $platform image of $target"
    done
    ;;
  *)
    echo "Usage: scan-secrets.sh files <directory> | image <context> | oci <archive> <sha256>" >&2
    exit 2
    ;;
esac
[ "$mode" = oci ] || echo "No secrets found in the $mode scan of $target"
