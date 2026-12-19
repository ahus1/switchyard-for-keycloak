#!/usr/bin/env bash
# Lints the workflows and the shell scripts; the CI job lint and dev/ci.sh call it (R-DEV-15).
# Usage: ci-lint.sh
# Needs shellcheck, actionlint and zizmor on the PATH; versions are pinned in .github/tools.env.
set -euo pipefail
cd "$(dirname "$0")/../.."

# actionlint skips ShellCheck silently when it is missing
shellcheck --version
actionlint
zizmor .github/
shellcheck .github/scripts/*.sh dev/*.sh examples/smoke-test.sh examples/compose/setup/setup.sh examples/compose/clone/clone.sh \
  examples/kubernetes/ci.sh examples/kubernetes/rollout-diagnostics.sh switchyard-e2e/src/main/resources/ldap/start.sh

# fixtures of the smoke test's peer and route checks (R-SBX-29)
.github/scripts/test-smoke-routes.sh

# fixtures of rollout request failures and best-effort Kubernetes diagnostics (R-K8S-3)
.github/scripts/test-kubernetes-diagnostics.sh

# fixtures of the respin's context, tag numbering and publication order (R-REL-10, R-REL-25, R-REL-26)
.github/scripts/test-respin.sh

# fixtures of the release's job gates, version commit bundle, branch cleanup and image publication (R-REL-1, R-REL-2, R-REL-19 to R-REL-24)
.github/scripts/test-release.sh

# fixtures of the nightly's job gates, skip behavior, failure report and image helpers (R-CI-9, R-REL-19 to R-REL-24)
.github/scripts/test-nightly.sh

# fixtures of the read-only Keycloak nightly verification of a pin change: pin changes, head and digest binding, the provider identity, the summary gate and the permissions (R-CI-11, R-CI-23, R-CI-25, D-336)
.github/scripts/test-keycloak-nightly.sh

# fixtures of the proposal of a matched nightly pin: the image-to-artifact mapping, the owned branch and pull request, the DCO, the dispatch of the read-only verification, head races, failures and the workflow's permissions (R-CI-21 to R-CI-26, D-335, D-336)
.github/scripts/test-nightly-update.sh

# fixtures of Scorecard's trusted analysis, publication outcomes and evidence uploads (R-CI-36 to R-CI-43)
.github/scripts/test-scorecard.sh

# fixtures of dependency-review coverage, required-summary gating and missing-graph guidance (R-CI-45, R-CI-47)
.github/scripts/test-dependency-review.sh

# fixtures of weekly npm updates and the preserved Actions and Maven Dependabot policies (R-CI-50, D-350)
.github/scripts/test-dependabot-config.sh

# fixtures of the security respin's release selection, image pinning, label checks, RPM inventories, comparison, cleanup, advisory matching, the decision, the dispatch and the workflow's job boundaries (R-REL-27 to R-REL-36)
.github/scripts/test-security-respin.sh
