#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Inspects the latest stable release's image and the current hardened base for the automatic security respin (035, R-REL-27 to R-REL-31, R-REL-33, R-REL-34):
# it selects the highest stable release, pins both image indexes to digests, checks the released image's base labels and, per platform, reads the
# installed RPMs of the released image and the base without starting either image, then compares them (D-331).
# Usage: check-security-respin.sh release
#        check-security-respin.sh inspect <version> <new output directory>
#        check-security-respin.sh advisories <output directory of inspect>
# `release` prints the version. `inspect` writes into the directory: result (unchanged=true|false), versions of the pins, and, when the base changed,
# <released|base>-<arch>.json (the inventories) and changes-<arch>.json (see security_respin.py compare) for amd64 and arm64.
# `advisories` asks Red Hat's security data API (see security_respin.py fixes) which of the changed packages have a qualifying fix and writes fixes.json
# ({"fixes": [...], "ignored": [...]}; no fixes means only that the API reports none); an unchanged base makes no request. Any failure fails the script.
# It pulls a platform image by its own manifest digest, creates (never starts) a container, copies two paths and removes the container.
# The shared image cache is left alone. Any failure fails the script; nothing is read as "no change" after an error.
# SECURITY_RESPIN_IMAGE and SECURITY_RESPIN_BASE override the images for the tests.
set -euo pipefail
cd "$(dirname "$0")/../.."

helper=.github/scripts/security_respin.py
image=${SECURITY_RESPIN_IMAGE:-quay.io/ahus1/switchyard}
base=${SECURITY_RESPIN_BASE:-registry.access.redhat.com/hi/openjdk:21-runtime}
expected_base=registry.access.redhat.com/hi/openjdk:21-runtime # what build-image.sh records as the base name
readonly image base expected_base helper
version_pattern='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'

fail() {
  echo "$*" >&2
  exit 1
}

mkdir -p dev/.generated
work=$(mktemp -d dev/.generated/security-respin.XXXXXX)
work=$PWD/$work
containers=()
cleanup_failed=0
cleanup() {
  local name
  for name in ${containers[@]+"${containers[@]}"}; do
    docker rm "$name" > /dev/null 2>&1 || { echo "Container $name could not be removed." >&2; cleanup_failed=1; }
  done
  rm -rf "$work"
  return 0
}
finish() {
  local status=$?
  cleanup
  if [ "$status" = 0 ] && [ "$cleanup_failed" = 1 ]; then status=1; fi
  exit "$status"
}
trap finish EXIT

# index_json REF DIR: writes DIR/index.json for the image index and prints its digest
index_json() {
  docker buildx imagetools inspect "$1" --format '{{json .Manifest}}' > "$2/index.json" || fail "The image $1 cannot be inspected."
  jq -er '.digest | select(type == "string" and test("^sha256:[0-9a-f]{64}$"))' "$2/index.json" \
    || fail "The image $1 has no valid index digest."
}

# pin REPOSITORY TAG NAME: prints "<index digest> <amd64 digest> <arm64 digest>"; the platforms are read from the index pinned by its digest
pin() {
  local repository=$1 tag=$2 name=$3 digest pinned
  mkdir -p "$work/$name"
  digest=$(index_json "$repository:$tag" "$work/$name") || return 1
  index_json "$repository@$digest" "$work/$name" > /dev/null || return 1
  pinned=$(python3 "$helper" platforms "$work/$name/index.json") || fail "The image $repository:$tag has no usable platforms."
  [ "${pinned%% *}" = "$digest" ] || fail "The image $repository:$tag changed while it was pinned."
  echo "$pinned"
}

# extract REPOSITORY ARCH PLATFORM_DIGEST OUTPUT: reads the installed packages of the platform image without starting it
extract() {
  local repository=$1 arch=$2 digest=$3 output=$4 ref name dir
  ref=$repository@$digest
  dir=$work/extract-$arch-${digest#sha256:}
  mkdir -p "$dir"
  docker pull --quiet --platform "linux/$arch" "$ref" > /dev/null || fail "The image $ref cannot be pulled."
  # the hardened base has no command, so a placeholder is needed to create the container; it is never started
  name=$(docker create --platform "linux/$arch" "$ref" /not-executed) || fail "A container of $ref cannot be created."
  containers+=("$name")
  mkdir -p "$dir/rpm"
  docker cp "$name:/usr/lib/sysimage/rpm/." "$dir/rpm" || fail "The RPM database of $ref cannot be copied."
  docker cp "$name:/usr/lib/os-release" "$dir/os-release" || fail "The OS release of $ref cannot be copied."
  docker rm "$name" > /dev/null || fail "The container $name cannot be removed."
  for i in "${!containers[@]}"; do [ "${containers[$i]}" != "$name" ] || unset 'containers[i]'; done
  if [ "$(grep -c '^ID=' "$dir/os-release" || true)" != 1 ] ||
    ! grep -qEx 'ID=("hummingbird"|hummingbird)' "$dir/os-release"; then
    fail "The image $ref is not a Hummingbird image."
  fi
  [ ! -L "$dir/rpm" ] && [ -z "$(find "$dir/rpm" -type l -print -quit)" ] || fail "The RPM database of $ref contains a symbolic link."
  [ -s "$dir/rpm/rpmdb.sqlite" ] && [ -f "$dir/rpm/rpmdb.sqlite" ] || fail "The image $ref has no SQLite RPM database."
  rpm --dbpath "$dir/rpm" -qa --qf '%{NAME}\t%{EPOCHNUM}\t%{VERSION}\t%{RELEASE}\t%{ARCH}\n' > "$dir/query.tsv" || fail "The RPM database of $ref cannot be read."
  python3 "$helper" inventory "$dir/query.tsv" > "$output" || fail "The RPM database of $ref has no valid inventory."
  rm -rf "$dir"
}

case "${1:-}" in
  release)
    [ $# = 1 ] || fail "Usage: check-security-respin.sh release"
    gh api --paginate --slurp "repos/${GITHUB_REPOSITORY:-ahus1/switchyard-for-keycloak}/releases?per_page=100" \
      > "$work/releases.json" || fail "The releases cannot be listed."
    python3 "$helper" select-release "$work/releases.json"
    ;;
  inspect)
    [ $# = 3 ] || fail "Usage: check-security-respin.sh inspect <version> <new output directory>"
    version=$2
    out=$3
    [[ $version =~ $version_pattern ]] || fail "The version $version is not <major>.<minor>.<patch>."
    [ ! -e "$out" ] && [ ! -L "$out" ] || fail "Refusing to overwrite the existing $out"
    declare -A released_digest base_digest
    released_pin=$(pin "$image" "$version" released) || fail "The release image cannot be pinned."
    read -r released_index "released_digest[amd64]" "released_digest[arm64]" <<< "$released_pin"
    base_repository=${base%:*}
    base_pin=$(pin "$base_repository" "${base##*:}" base) || fail "The base image cannot be pinned."
    read -r base_index "base_digest[amd64]" "base_digest[arm64]" <<< "$base_pin"
    for arch in amd64 arm64; do
      docker buildx imagetools inspect "$image@${released_digest[$arch]}" --format '{{json .Image}}' > "$work/config-$arch.json" \
        || fail "The $arch image configuration cannot be read."
    done
    label_digest=$(python3 "$helper" labels "$expected_base" "amd64=$work/config-amd64.json" "arm64=$work/config-arm64.json")
    mkdir -p "$out"
    {
      echo "released_index=$released_index"
      echo "base_index=$base_index"
      echo "label_base_index=$label_digest"
    } > "$out/pins"
    if [ "$label_digest" = "$base_index" ]; then
      echo "unchanged=true" > "$out/result"
      echo "The base $base@$base_index is the one that $image:$version was built on."
      exit 0
    fi
    for arch in amd64 arm64; do
      extract "$image" "$arch" "${released_digest[$arch]}" "$out/released-$arch.json"
      extract "$base_repository" "$arch" "${base_digest[$arch]}" "$out/base-$arch.json"
      python3 "$helper" compare "$out/released-$arch.json" "$out/base-$arch.json" "$arch" > "$out/changes-$arch.json"
    done
    echo "unchanged=false" > "$out/result"
    echo "Compared $image:$version with $base@$base_index."
    ;;
  advisories)
    [ $# = 2 ] || fail "Usage: check-security-respin.sh advisories <output directory of inspect>"
    out=$2
    [ -f "$out/result" ] || fail "$out has no inspection result."
    [ ! -e "$out/fixes.json" ] || fail "Refusing to overwrite the existing $out/fixes.json"
    case "$(cat "$out/result")" in
      unchanged=true) echo '{"fixes": [], "ignored": []}' > "$out/fixes.json" ;;
      unchanged=false)
        python3 "$helper" fixes "$out/changes-amd64.json" "$out/changes-arm64.json" > "$work/fixes.json" || fail "The advisory data cannot be evaluated."
        mv "$work/fixes.json" "$out/fixes.json"
        ;;
      *) fail "$out has an unknown inspection result." ;;
    esac
    echo "Fixes: $(jq '.fixes | length' "$out/fixes.json")"
    ;;
  *) fail "Usage: check-security-respin.sh release | inspect <version> <new output directory> | advisories <output directory>" ;;
esac
