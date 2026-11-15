#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Shows the proxy status of the running sandbox (R-SBX-5).
set -euo pipefail
. "${SANDBOX_ENV_FILE:-$(dirname "$0")/.generated/sandbox.env}"
curl -sS --fail-with-body -H @<(printf 'Authorization: Bearer %s\n' "$SWITCHYARD_SECRET") "$MANAGEMENT_URL/q/switchyard/status"
echo
