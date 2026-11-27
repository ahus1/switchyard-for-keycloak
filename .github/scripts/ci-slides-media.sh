#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts the sandbox, runs the demo's cycle in it and keeps the screenshots and the video; the slides-media workflow and dev/ci.sh slides-media call it (R-SLD-15, D-248).
# Usage: ci-slides-media.sh
# Needs Java, Docker, and Node.js with npm of the version in .nvmrc on the PATH; the sandbox's ports must be free.
# The results are in dev/.generated/slides-media/: demo/ and grafana/ with PNGs in both modes, video/ and steps.json with the times of the steps.
set -euo pipefail
cd "$(dirname "$0")/../.."

out="$PWD/dev/.generated/slides-media"
env_file="$PWD/dev/.generated/sandbox.env"
rm -rf "$out"
# a sandbox that was killed leaves its file behind, which would pass for a running one
rm -f "$env_file"
mkdir -p "$out"
fifo="$out/console"
sandbox_log="$out/sandbox.log"
mkfifo "$fifo"
: >"$sandbox_log"

(cd docs/slides && npm ci --no-audit --no-fund >/dev/null)

dev/sandbox.sh <"$fifo" >"$sandbox_log" 2>&1 &
sandbox_pid=$!
# keeps the console open, so the sandbox waits for commands instead of reading its end
exec 3>"$fifo"

stop_sandbox() {
  echo stop >&3 || true
  exec 3>&- || true
  for _ in $(seq 1 120); do
    kill -0 "$sandbox_pid" 2>/dev/null || break
    sleep 1
  done
  if kill -0 "$sandbox_pid" 2>/dev/null; then
    kill "$sandbox_pid" || true
    wait "$sandbox_pid" || true
  fi
  rm -f "$fifo"
}
trap stop_sandbox EXIT

echo "Waiting for the sandbox …"
for _ in $(seq 1 900); do
  [ -f "$env_file" ] && grep -q "^GRAFANA_URL=" "$env_file" && break
  if ! kill -0 "$sandbox_pid" 2>/dev/null; then
    echo "The sandbox stopped; see $sandbox_log" >&2
    tail -n 30 "$sandbox_log" >&2
    exit 1
  fi
  sleep 1
done
[ -f "$env_file" ] || { echo "The sandbox did not start within 15 minutes; see $sandbox_log" >&2; exit 1; }

(cd docs/slides && node media/scenario.mjs "$env_file" "$fifo" "$sandbox_log" "$out")
echo "Screenshots and video in $out"
