#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Functions that build-image.sh, scan-secrets.sh, preflight.sh and publish-image.sh share to handle the one OCI image archive
# that the build exports, checks and publishes (R-REL-19, R-REL-20, R-REL-23, D-324). Source it; it only defines functions.

oci_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
readonly oci_platforms="linux/amd64 linux/arm64" # fixed: nothing from the environment may change what is checked or published

oci_fail() {
  echo "$*" >&2
  return 1
}

# oci_blob LAYOUT DIGEST: the path of the blob, which must exist and hold the bytes that its digest names
oci_blob() {
  local layout=$1 digest=$2 file
  [[ $digest =~ ^sha256:[0-9a-f]{64}$ ]] || oci_fail "Invalid digest '$digest'" || return 1
  file=$layout/blobs/sha256/${digest#sha256:}
  [ -f "$file" ] || oci_fail "Blob $digest is missing" || return 1
  [ "$(sha256sum "$file" | cut -d' ' -f1)" = "${digest#sha256:}" ] || oci_fail "Blob $digest does not match its digest" || return 1
  echo "$file"
}

# oci_check_sha256 FILE EXPECTED: fails unless the file has the SHA-256 that was recorded when it was built
oci_check_sha256() {
  local file=$1 expected=$2 actual
  [ -f "$file" ] || oci_fail "OCI archive $file does not exist" || return 1
  [[ $expected =~ ^[0-9a-f]{64}$ ]] || oci_fail "Invalid SHA-256 '$expected'" || return 1
  actual=$(sha256sum "$file" | cut -d' ' -f1)
  [ "$actual" = "$expected" ] || oci_fail "Checksum of $file is $actual, expected $expected" || return 1
}

# oci_check_entries ARCHIVE: fails unless the archive holds only regular files and directories that an OCI layout has, each once;
# it reads whole listings into variables, as a pipe into grep -q can end early and lose the failure under pipefail
oci_check_entries() {
  local archive=$1 verbose names types name type duplicates
  verbose=$(tar --quoting-style=escape -tvf "$archive") || oci_fail "OCI archive $archive cannot be listed" || return 1
  names=$(tar --quoting-style=escape -tf "$archive") || oci_fail "OCI archive $archive cannot be listed" || return 1
  types=$(cut -c1 <<< "$verbose")
  [ "$(wc -l <<< "$types")" = "$(wc -l <<< "$names")" ] || oci_fail "OCI archive $archive has an inconsistent listing" || return 1
  if grep -q -v -E '^[-d]$' <<< "$types"; then
    oci_fail "OCI archive $archive contains links or special files" || return 1
  fi
  while IFS= read -r name; do
    [[ $name =~ ^(\./)?(oci-layout|index\.json|blobs(/sha256(/[0-9a-f]{64})?)?/?)$ ]] \
      || oci_fail "OCI archive $archive contains the unexpected or unsafe entry '$name'" || return 1
  done <<< "$names"
  duplicates=$(sed -e 's|^\./||' -e 's|/$||' <<< "$names" | sort | uniq -d)
  [ -z "$duplicates" ] || oci_fail "OCI archive $archive contains duplicate entries" || return 1
}

# oci_unpack ARCHIVE DIR: extracts the archive into the directory after its entries pass oci_check_entries
oci_unpack() {
  local archive=$1 dir=$2
  [ -f "$archive" ] || oci_fail "OCI archive $archive does not exist" || return 1
  oci_check_entries "$archive" || return 1
  mkdir -p "$dir"
  tar -xf "$archive" -C "$dir" --no-same-owner --no-same-permissions
  [ -f "$dir/index.json" ] && [ -f "$dir/oci-layout" ] || oci_fail "$archive is not an OCI layout" || return 1
}

# oci_index_digest LAYOUT: the digest of the image index that the layout's index.json names, which is the digest that publication keeps
oci_index_digest() {
  local layout=$1 count type digest
  count=$(jq '.manifests | length' "$layout/index.json")
  [ "$count" = 1 ] || oci_fail "The layout names $count top-level manifests, expected one image index" || return 1
  type=$(jq -r '.manifests[0].mediaType' "$layout/index.json")
  case "$type" in
    application/vnd.oci.image.index.v1+json | application/vnd.docker.distribution.manifest.list.v2+json) ;;
    *) oci_fail "The top-level manifest is $type, expected an image index" || return 1 ;;
  esac
  digest=$(jq -r '.manifests[0].digest' "$layout/index.json")
  oci_blob "$layout" "$digest" > /dev/null || return 1
  echo "$digest"
}

# oci_validate LAYOUT: fails unless the index holds each supported platform exactly once and nothing else,
# with intact manifests whose configs name that platform
oci_validate() {
  local layout=$1 index_digest index found expected manifest platform digest config_digest config
  index_digest=$(oci_index_digest "$layout") || return 1
  index=$(oci_blob "$layout" "$index_digest") || return 1
  found=$(jq -r '.manifests[] | "\(.platform.os // "none")/\(.platform.architecture // "none")\(if .platform.variant then "/" + .platform.variant else "" end)"' "$index" | sort)
  expected=$(tr ' ' '\n' <<< "$oci_platforms" | sort)
  [ "$found" = "$expected" ] || oci_fail "The image index holds platforms [$(echo "$found" | tr '\n' ' ')], expected exactly [$(echo "$expected" | tr '\n' ' ')]" || return 1
  while IFS=$'\t' read -r platform digest; do
    manifest=$(oci_blob "$layout" "$digest") || return 1
    config_digest=$(jq -r '.config.digest' "$manifest")
    config=$(oci_blob "$layout" "$config_digest") || return 1
    [ "$(jq -r '"\(.os)/\(.architecture)"' "$config")" = "$platform" ] \
      || oci_fail "The config of $digest does not describe $platform" || return 1
    jq -r '.layers[].digest' "$manifest" | while read -r layer; do
      oci_blob "$layout" "$layer" > /dev/null || exit 1
    done || return 1
  done < <(jq -r '.manifests[] | [(.platform.os + "/" + .platform.architecture), .digest] | @tsv' "$index")
}

# oci_platform_digest LAYOUT PLATFORM: the digest of the platform's image manifest
oci_platform_digest() {
  local layout=$1 platform=$2 index
  index=$(oci_blob "$layout" "$(oci_index_digest "$layout")") || return 1
  jq -r --arg p "$platform" '.manifests[] | select((.platform.os + "/" + .platform.architecture) == $p) | .digest' "$index"
}

# oci_select LAYOUT PLATFORM FILE: copies the platform's image into a Docker image archive for the scanner,
# and fails unless the archive's config names that platform
oci_select() {
  local layout=$1 platform=$2 file=$3 config
  skopeo --override-os "${platform%/*}" --override-arch "${platform#*/}" copy --quiet \
    "oci:$layout" "docker-archive:$file:switchyard:${platform#*/}" || oci_fail "Selecting $platform failed" || return 1
  config=$(tar -xOf "$file" "$(tar -xOf "$file" manifest.json | jq -r '.[0].Config')") || return 1
  [ "$(echo "$config" | jq -r '"\(.os)/\(.architecture)"')" = "$platform" ] \
    || oci_fail "The selected image is not $platform" || return 1
}

# oci_workdir PREFIX: a private work directory below dev/.generated of the repository; callers remove it
oci_workdir() {
  mkdir -p "$oci_root/dev/.generated"
  mktemp -d "$oci_root/dev/.generated/$1.XXXXXX"
}

# oci_require_trivy: fails unless the Trivy on the PATH is the version that .github/tools.env pins
oci_require_trivy() {
  local pinned actual
  pinned=$(sed -n 's/^TRIVY_VERSION=//p' "$oci_root/.github/tools.env")
  actual=$(trivy --version | sed -n 's/^Version: *//p' | head -1)
  [ -n "$pinned" ] && [ "$actual" = "$pinned" ] || oci_fail "Trivy is '$actual', expected the pinned $pinned" || return 1
}

# oci_prepare ARCHIVE SHA256 [PREFIX]: checks the checksum that the build recorded, then unpacks a validated copy of the archive
# into a new work directory, named in OCI_WORK, with the layout in OCI_WORK/layout
oci_prepare() {
  local archive=$1 sha=${2:-}
  oci_check_sha256 "$archive" "$sha" || return 1
  OCI_WORK=$(oci_workdir "${3:-oci}")
  { oci_unpack "$archive" "$OCI_WORK/layout" && oci_validate "$OCI_WORK/layout"; } || { rm -rf "$OCI_WORK"; return 1; }
}
