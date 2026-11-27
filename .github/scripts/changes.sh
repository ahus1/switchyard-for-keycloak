#!/usr/bin/env bash
# Sets the outputs code, markdown, workflows, compose, kubernetes, slides and matrix from the files that changed between two commits
# (R-CI-3, D-146, D-169).
# Usage: changes.sh <base> <head> <always> [<examples-and-matrix>]
# With <always> true, as for a run by hand or the nightly run, every output is true (D-154); with <examples-and-matrix> true,
# as for a pull request with the label full-ci, compose, kubernetes, slides and matrix are true.
set -euo pipefail

base=$1
head=$2
always=$3
full=${4:-false}

if [[ -z "$base" || "$base" =~ ^0+$ ]] || ! git cat-file -e "$base^{commit}" 2>/dev/null; then
  # no successful run yet, or its commit is gone: treat everything as changed
  files=$(git ls-files)
else
  files=$(git diff --name-only "$base" "$head")
fi

code=false
markdown=false
workflows=false
compose=false
kubernetes=false
slides=false
matrix=false
while IFS= read -r file; do
  [[ -z "$file" ]] && continue
  case "$file" in
    switchyard-*/*.md) markdown=true; code=true ;; # ships in a module, like the README of the ZIP
    docs/reference.md) markdown=true; code=true ;; # the options tests read it (R-CI-19)
    *.md) markdown=true ;;
    docs/logo/switchyard.svg) code=true ;; # the proxy's status page serves it
    */.markdownlint-cli2.jsonc) markdown=true ;; # a directory's own settings of the Markdown checks
    .spec/* | docs/* | .github/ISSUE_TEMPLATE/* | .github/DISCUSSION_TEMPLATE/*) ;;
    # the tools and settings of the Markdown checks
    package.json | package-lock.json | .markdownlint-cli2.jsonc | lychee.toml | .github/markdownlint/* | .github/scripts/CheckIds.java) markdown=true ;;
    # CheckIds compares the default upgrade path with the POM
    pom.xml | .github/supported-versions.json) markdown=true; code=true ;;
    # the pinned tools that the Compose, Kubernetes, docs and lint jobs download; code stays false
    .github/tools.env) markdown=true ;;
    # the Node.js version of the docs and slides jobs; code stays false
    .nvmrc) markdown=true ;;
    *) code=true ;;
  esac
  case "$file" in
    .github/workflows/* | .github/dependabot.yml | .github/tools.env | *.sh) workflows=true ;;
  esac
  case "$file" in
    # the decks, the logo that they show, the Node version of the build, and its script
    docs/slides/* | docs/logo/* | .nvmrc | .github/scripts/ci-slides.sh) slides=true ;;
  esac
  case "$file" in
    # the jobs themselves and this filter
    .github/workflows/ci.yml | .github/scripts/changes.sh) compose=true; kubernetes=true; slides=true; matrix=true ;;
    # the Kubernetes example reuses the Compose example's setup and the smoke test
    examples/compose/* | examples/*.sh) compose=true; kubernetes=true ;;
    # the ZIP that the Compose job unpacks, and the helper scripts that its bin/ links to
    switchyard-dist/* | dev/*) compose=true ;;
    examples/kubernetes/*) kubernetes=true ;;
    .github/tools.env) compose=true; kubernetes=true ;;
    .github/supported-versions.json) matrix=true ;;
  esac
done <<< "$files"

if [[ "$always" == "true" ]]; then
  code=true
  markdown=true
  workflows=true
  slides=true
  full=true
fi
if [[ "$full" == "true" ]]; then
  compose=true
  kubernetes=true
  slides=true
  matrix=true
fi

{
  echo "code=$code"
  echo "markdown=$markdown"
  echo "workflows=$workflows"
  echo "compose=$compose"
  echo "kubernetes=$kubernetes"
  echo "slides=$slides"
  echo "matrix=$matrix"
} >> "${GITHUB_OUTPUT:-/dev/stdout}"
