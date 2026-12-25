#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the daily test of Keycloak's moving nightly (keycloak-nightly.yml, keycloak-nightly-digest.sh; R-CI-11, R-CI-12, R-TST-25, D-385)
# without GitHub, a registry or a build: the triggers, the permissions, both suites on the latest snapshots, the digest in the summary and the failure report.
# They need python3.
# Usage: test-keycloak-nightly.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
root=$(mktemp -d dev/.generated/test-keycloak-nightly.XXXXXX)
root=$PWD/$root
trap 'rm -rf "$root"' EXIT
workflow=.github/workflows/keycloak-nightly.yml
digest=$PWD/.github/scripts/keycloak-nightly-digest.sh
failures=0

expect_ok() {
  local name=$1 out
  shift
  if out=$("$@" 2>&1); then echo "ok   $name"; else
    echo "FAIL $name: failed: $out" >&2
    failures=$((failures + 1))
  fi
}

expect_out() {
  local name=$1 expected=$2 out
  shift 2
  out=$("$@" 2>&1) || true
  if [ "$out" == "$expected" ]; then echo "ok   $name"; else
    echo "FAIL $name: '$out' is not '$expected'" >&2
    failures=$((failures + 1))
  fi
}

# how often a text, which may span lines, occurs in the workflow
count() { [ "$(python3 -c 'import sys; print(open(sys.argv[1]).read().count(sys.argv[2]))' "$workflow" "$1")" == "$2" ]; }
has() { ! count "$1" 0; }
lacks() { ! grep -q -E -- "$1" "$workflow"; }

# --- the workflow

expect_ok "it runs daily" has "- cron: '23 14 * * *'"
expect_ok "a maintainer can start it" has "workflow_dispatch:"
expect_ok "no other workflow calls it" lacks "workflow_call|pull_request"
expect_ok "its default permission is read-only" has $'permissions:\n  contents: read'
expect_ok "only the report may write, and only issues" count "issues: write" 1
expect_ok "nothing else writes" lacks "(contents|packages|pull-requests|actions|id-token): write"
expect_ok "the default suite takes the latest snapshots" has "./mvnw -B -U verify -pl switchyard-e2e -am -Pkeycloak-nightly -Dtest=none"
expect_ok "the extended suite takes the latest snapshots" has "./mvnw -B -U verify -pl switchyard-e2e -am -Pkeycloak-nightly -Pextended -Dtest=none"
expect_ok "both suites record their digest" count "keycloak-nightly-digest.sh" 2
expect_ok "a failed suite records its digest too" count $'- if: always()\n        run: .github/scripts/keycloak-nightly-digest.sh' 2
# shellcheck disable=SC2016 # the literal text of the workflow
expect_ok "the digest goes to the run summary" count '>> "$GITHUB_STEP_SUMMARY"' 2
expect_ok "only a scheduled failure reports" has "if: failure() && github.event_name == 'schedule'"
expect_ok "the report names the workflow" has '.github/scripts/report-failure.sh "Keycloak nightly"'
expect_ok "the checkouts keep no credential" count "persist-credentials: false" 3
expect_ok "nothing names a pinned image" lacks "sha256:|keycloak\\.nightly\\."

# --- the digest of the run summary, with a fake docker

cat > "$root/docker" <<'EOF'
#!/usr/bin/env bash
[ "$*" == "image inspect quay.io/keycloak/keycloak:nightly --format {{index .RepoDigests 0}}" ] || exit 2
[ -n "${FAKE_DIGEST:-}" ] || { echo "Error: No such image" >&2; exit 1; }
echo "$FAKE_DIGEST"
EOF
chmod +x "$root/docker"
named=quay.io/keycloak/keycloak@sha256:$(printf '1%.0s' {1..64})
expect_out "a pulled image names its digest" "The default suite tested \`$named\`." \
  env DOCKER="$root/docker" FAKE_DIGEST="$named" "$digest" default
expect_out "a suite that never pulled says so and does not fail" "The extended suite did not pull \`quay.io/keycloak/keycloak:nightly\`, so it names no digest." \
  env DOCKER="$root/docker" FAKE_DIGEST= "$digest" extended

if [ "$failures" -gt 0 ]; then
  echo "$failures Keycloak nightly check(s) failed" >&2
  exit 1
fi
echo "All Keycloak nightly checks passed"
