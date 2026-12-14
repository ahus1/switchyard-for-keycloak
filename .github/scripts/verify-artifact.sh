#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Fails unless the downloaded workflow artifact file has the SHA-256 that its producing job recorded in its outputs (R-REL-23, D-324).
# Usage: verify-artifact.sh <file> <sha256>
set -euo pipefail

[ $# = 2 ] || { echo "Usage: verify-artifact.sh <file> <sha256>" >&2; exit 2; }
file=$1
sha=$2
[[ $sha =~ ^[0-9a-f]{64}$ ]] || { echo "The recorded checksum of $file is not a SHA-256." >&2; exit 1; }
{ [ -f "$file" ] && [ ! -L "$file" ]; } || { echo "The artifact file $file is missing." >&2; exit 1; }
[ "$(sha256sum "$file" | cut -d' ' -f1)" = "$sha" ] || { echo "The artifact file $file does not match its recorded checksum." >&2; exit 1; }
