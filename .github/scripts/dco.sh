#!/usr/bin/env bash
# Fails on any commit between two commits without a Signed-off-by line (R-CI-14).
# Usage: dco.sh <base> <head>
set -euo pipefail

base=$1
head=$2

unsigned=0
while IFS= read -r commit; do
  if ! git log -1 --format=%B "$commit" | grep -qE '^Signed-off-by: .+ <.+>$'; then
    echo "::error::Commit $(git log -1 --format='%h %s' "$commit") has no Signed-off-by line; sign it off with git commit -s."
    unsigned=$((unsigned + 1))
  fi
done < <(git rev-list --no-merges "$base..$head")

if ((unsigned > 0)); then
  exit 1
fi
echo "Every commit is signed off."
