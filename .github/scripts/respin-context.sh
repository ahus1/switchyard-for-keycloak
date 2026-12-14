#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Builds the image context of a respin from the released files, without Maven (R-REL-25): the proxy JAR, and the LICENSE.txt, the generated NOTICE
# and the third-party licence list from the released ZIP, each verified against the checksum that the release recorded for it.
# The Dockerfile is the one at the release tag. Usage: respin-context.sh <version> <release-directory> <Dockerfile> <new-context-directory>
set -euo pipefail

[ $# = 4 ] || { echo "Usage: respin-context.sh <version> <release-directory> <Dockerfile> <new-context-directory>" >&2; exit 2; }
version=$1
release=$2
dockerfile=$3
context=$4

[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || { echo "The version $version is not <major>.<minor>.<patch>." >&2; exit 1; }
[ -f "$dockerfile" ] || { echo "The Dockerfile $dockerfile does not exist." >&2; exit 1; }
{ [ ! -e "$context" ] && [ ! -L "$context" ]; } || { echo "Refusing to reuse the existing $context" >&2; exit 1; }

# verify FILE: fails unless the recorded checksum names this file and matches it
verify() {
  local file=$1 record lines hash name
  [ -f "$release/$file" ] && [ -f "$release/$file.sha256" ] || { echo "The release lacks $file or its checksum." >&2; return 1; }
  record=$(cat "$release/$file.sha256")
  lines=$(wc -l <<< "$record")
  read -r hash name <<< "$record"
  name=${name#\*}
  [ "$lines" = 1 ] && [ "$name" = "$file" ] && [[ $hash =~ ^[0-9a-f]{64}$ ]] || { echo "The checksum file of $file is malformed." >&2; return 1; }
  [ "$(sha256sum "$release/$file" | cut -d' ' -f1)" = "$hash" ] || { echo "The checksum of $file does not match." >&2; return 1; }
}

verify "switchyard-$version.jar"
verify "switchyard-$version.zip"

root=switchyard-$version
mkdir -p "$context"
cp "$dockerfile" "$context/Dockerfile"
cp "$release/switchyard-$version.jar" "$context/switchyard.jar"

# extract ENTRY TARGET: a file of the verified ZIP, which must exist exactly once and not be empty
extract() {
  local entry=$root/$1 target=$context/$2
  [ "$(unzip -Z1 "$release/switchyard-$version.zip" | grep -c -x -F "$entry")" = 1 ] || { echo "The release ZIP does not hold $entry exactly once." >&2; return 1; }
  unzip -p "$release/switchyard-$version.zip" "$entry" > "$target"
  [ -s "$target" ] || { echo "$entry in the release ZIP is empty." >&2; return 1; }
}

extract LICENSE.txt LICENSE.txt
extract NOTICE NOTICE
extract licenses/switchyard-proxy-THIRD-PARTY.txt THIRD-PARTY.txt
echo "Image context of $version in $context"
