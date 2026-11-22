#!/usr/bin/env bash
# Sets the outputs code, markdown and workflows from the files that changed between two commits (R-CI-3, D-146).
# Usage: changes.sh <base> <head> <always>
# With <always> true, as for a run by hand, every output is true (D-154).
set -euo pipefail

base=$1
head=$2
always=$3

if [[ -z "$base" || "$base" =~ ^0+$ ]] || ! git cat-file -e "$base^{commit}" 2>/dev/null; then
  # no successful run yet, or its commit is gone: treat everything as changed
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
    switchyard-*/*.md) markdown=true; code=true ;; # ships in a module, like the README of the ZIP
    docs/reference.md) markdown=true; code=true ;; # the options tests read it (R-CI-19)
    *.md) markdown=true ;;
    */.markdownlint-cli2.jsonc) markdown=true ;; # a directory's own settings of the Markdown checks
    .spec/* | docs/* | .github/ISSUE_TEMPLATE/* | .github/DISCUSSION_TEMPLATE/*) ;;
    # the tools and settings of the Markdown checks
    package.json | package-lock.json | .markdownlint-cli2.jsonc | lychee.toml | .github/markdownlint/* | .github/scripts/CheckIds.java) markdown=true ;;
    # CheckIds compares the default upgrade path with the POM
    pom.xml | .github/supported-versions.json) markdown=true; code=true ;;
    *) code=true ;;
  esac
  case "$file" in
    .github/workflows/* | .github/dependabot.yml | *.sh) workflows=true ;;
  esac
done <<< "$files"

if [[ "$always" == "true" ]]; then
  code=true
  markdown=true
  workflows=true
fi

{
  echo "code=$code"
  echo "markdown=$markdown"
  echo "workflows=$workflows"
} >> "${GITHUB_OUTPUT:-/dev/stdout}"
