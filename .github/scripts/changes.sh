#!/usr/bin/env bash
# Sets the outputs code, markdown, workflows, compose, kubernetes, slides, matrix and extended from the files that changed between two commits
# (R-CI-3, R-CI-53, D-146, D-169).
# It names each file and the outputs it sets on stderr.
# Usage: changes.sh <base> <head> <always> [<examples-and-matrix>]
# With <always> true, as for a run by hand or the nightly run, every output is true (D-154); with <examples-and-matrix> true,
# as for a pull request with the label full-ci, compose, kubernetes, slides, matrix and extended are true.
set -euo pipefail

base=$1
head=$2
always=$3
full=${4:-false}

if [[ -z "$base" || "$base" =~ ^0+$ ]] || ! git cat-file -e "$base^{commit}" 2>/dev/null; then
  # no successful run yet, or its commit is gone: treat everything as changed
  files=$(git ls-files)
  echo "changes.sh: no usable base '$base', so all files count as changed" >&2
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
extended=false
# sets an output to true and remembers it for the line that names the file, which goes to stderr so the outputs stay clean
on() {
  printf -v "$1" true
  [[ " ${hit[*]:-} " == *" $1 "* ]] || hit+=("$1")
}

while IFS= read -r file; do
  [[ -z "$file" ]] && continue
  hit=()
  case "$file" in
    switchyard-*/*.md) on markdown; on code ;; # ships in a module, like the README of the ZIP
    docs/reference.md) on markdown; on code ;; # the options tests read it (R-CI-19)
    *.md) on markdown ;;
    docs/logo/switchyard.svg) on code ;; # the proxy's status page serves it
    */.markdownlint-cli2.jsonc) on markdown ;; # a directory's own settings of the Markdown checks
    .spec/* | docs/* | .github/ISSUE_TEMPLATE/* | .github/DISCUSSION_TEMPLATE/*) ;;
    # the tools and settings of the Markdown checks
    package.json | package-lock.json | .markdownlint-cli2.jsonc | lychee.toml | .github/markdownlint/* | .github/scripts/CheckIds.java) on markdown ;;
    # CheckIds compares the default upgrade path with the POM
    pom.xml | .github/supported-versions.json) on markdown; on code ;;
    # the pinned tools that the Compose, Kubernetes, docs and lint jobs download; code stays false
    .github/tools.env) on markdown ;;
    # the Node.js version of the docs and slides jobs; code stays false
    .nvmrc) on markdown ;;
    *) on code ;;
  esac
  case "$file" in
    .github/workflows/* | .github/dependabot.yml | .github/tools.env | *.sh) on workflows ;;
  esac
  case "$file" in
    # the decks, the logo that they show, the Node version of the build, and its script
    docs/slides/* | docs/logo/* | .nvmrc | .github/scripts/ci-slides.sh) on slides ;;
  esac
  case "$file" in
    # the jobs themselves and this filter
    .github/workflows/ci.yml | .github/scripts/changes.sh) on compose; on kubernetes; on slides; on matrix; on extended ;;
    # the Kubernetes example reuses the Compose example's setup and the smoke test
    examples/compose/* | examples/*.sh) on compose; on kubernetes ;;
    # the ZIP that the Compose job unpacks, and the helper scripts that its bin/ links to
    switchyard-dist/* | dev/*) on compose ;;
    examples/kubernetes/* | examples/kubernetes-ci/*) on kubernetes ;;
    .github/tools.env) on compose; on kubernetes ;;
    .github/supported-versions.json) on matrix ;;
    # the end-to-end tests and their test providers, among them the extended ones
    switchyard-e2e/* | switchyard-e2e-providers/*) on extended ;;
  esac
  echo "changes.sh: $file -> ${hit[*]:-no output}" >&2
done <<< "$files"

if [[ "$always" == "true" ]]; then
  code=true
  markdown=true
  workflows=true
  slides=true
  full=true
  echo "changes.sh: always is true, so code, markdown, workflows, slides, compose, kubernetes, matrix and extended are true" >&2
fi
if [[ "$full" == "true" ]]; then
  compose=true
  kubernetes=true
  slides=true
  matrix=true
  extended=true
  echo "changes.sh: full is true, so compose, kubernetes, slides, matrix and extended are true" >&2
fi

{
  echo "code=$code"
  echo "markdown=$markdown"
  echo "workflows=$workflows"
  echo "compose=$compose"
  echo "kubernetes=$kubernetes"
  echo "slides=$slides"
  echo "matrix=$matrix"
  echo "extended=$extended"
} >> "${GITHUB_OUTPUT:-/dev/stdout}"
