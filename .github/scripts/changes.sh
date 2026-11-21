#!/usr/bin/env bash
# Sets the outputs code, markdown and workflows from the files that changed between two commits (R-CI-3, D-146).
# Usage: changes.sh <base> <head> <always-code>
set -euo pipefail

base=$1
head=$2
always_code=$3

if [[ "$base" =~ ^0+$ ]] || ! git cat-file -e "$base^{commit}" 2>/dev/null; then
  # a new branch or a force push without the old commit: treat everything as changed
  files=$(git ls-files)
else
  files=$(git diff --name-only "$base" "$head")
fi

code=false
markdown=false
workflows=false
while IFS= read -r file; do
  [[ -z "$file" ]] && continue
  case "$file" in
    *.md) markdown=true ;;
    .spec/* | docs/*) ;;
    *) code=true ;;
  esac
  case "$file" in
    .github/workflows/* | *.sh) workflows=true ;;
  esac
done <<< "$files"

if [[ "$always_code" == "true" ]]; then
  code=true
fi

{
  echo "code=$code"
  echo "markdown=$markdown"
  echo "workflows=$workflows"
} >> "${GITHUB_OUTPUT:-/dev/stdout}"
# throwaway change for the CI check of T-99
