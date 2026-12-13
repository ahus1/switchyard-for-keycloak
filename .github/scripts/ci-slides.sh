#!/usr/bin/env bash
# Builds each deck's web page and exports its PDF in both modes; the CI job slides and dev/ci.sh call it (R-SLD-2, R-SLD-9, D-242).
# Usage: ci-slides.sh
# Needs Node.js with npm of the version in .nvmrc on the PATH; the first run downloads Playwright's Chromium.
# The results are in docs/slides/dist/<deck>/ (the web page) and docs/slides/dist/switchyard-<deck>-<title>.pdf and its -dark.pdf, which git ignores;
# deck.mjs names them and puts the version in the footer (R-SLD-16).
set -euo pipefail
cd "$(dirname "$0")/../../docs/slides"

npm ci
# a cache from before a change of the theme can make the export stale
rm -rf node_modules/.vite
rm -rf dist

shopt -s nullglob
decks=()
for file in *.md; do
  case "$file" in
    README.md | LICENSE.md) ;;
    *) decks+=("${file%.md}") ;;
  esac
done
if [[ "${#decks[@]}" -eq 0 ]]; then
  echo "No deck found in docs/slides" >&2
  exit 1
fi

for deck in "${decks[@]}"; do
  echo "=== $deck"
  node deck.mjs build "$deck"
  if [[ "$deck" == conference ]]; then
    node tests/lightbox.mjs
    node deck.mjs build "$deck" --base /slides/conference/ --out dist/conference-absolute
    node tests/lightbox.mjs --absolute
    node deck.mjs build "$deck" --base=/slides/conference/ --router-mode=hash --out=dist/conference-override
    node tests/lightbox.mjs --override
  fi
  node deck.mjs export "$deck"
  node deck.mjs export "$deck" --dark
done
