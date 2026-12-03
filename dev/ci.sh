#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Runs the jobs of CI locally, each by calling the script that CI calls (R-DEV-8, R-DEV-15).
# A job whose tool is missing fails and names the tool instead of being skipped (D-188); nothing is installed.
# Each job's output goes to dev/.generated/ci/<job>.log; the terminal shows one line per job.
# Usage: dev/ci.sh [JOB...]   with no job, all of them, in this order:
#   verify upgrade-paths compose kubernetes docs slides lint dco
# On request only: slides-media, which runs the sandbox for about 15 minutes.
# Needs: java and docker for the build jobs; the other tools per job are listed by the failure message.
# the job_* functions are called by name
# shellcheck disable=SC2329
set -euo pipefail
cd "$(dirname "$0")/.."

all_jobs=(verify upgrade-paths compose kubernetes docs slides lint dco)
on_request_jobs=(slides-media)
logs=dev/.generated/ci

usage() {
  echo "Usage: dev/ci.sh [JOB...]"
  echo "Runs the jobs of CI locally; with no job, all of them. Jobs: ${all_jobs[*]}"
  echo "On request only: ${on_request_jobs[*]}"
}

for arg in "$@"; do
  case "$arg" in
    -h | --help) usage; exit 0 ;;
  esac
done

jobs=("$@")
[ "${#jobs[@]}" -gt 0 ] || jobs=("${all_jobs[@]}")
for job in "${jobs[@]}"; do
  case " ${all_jobs[*]} ${on_request_jobs[*]} " in
    *" $job "*) ;;
    *) echo "Unknown job $job" >&2; usage >&2; exit 2 ;;
  esac
done

if ! command -v java >/dev/null; then
  echo "java is missing from the PATH" >&2
  exit 1
fi
java -version 2>&1 | head -n 1

mkdir -p "$logs"

# shellcheck source=/dev/null
. .github/tools.env

first_version() { grep -oE '[0-9]+(\.[0-9]+)+' | head -n 1 || true; }

warn_version() {
  local tool="$1" pinned="$2" local_version="$3"
  if [ "$local_version" != "$pinned" ]; then
    echo "WARNING: $tool is ${local_version:-of an unknown version}, CI uses $pinned" >&2
  fi
}

check_pinned() {
  if command -v lychee >/dev/null; then
    warn_version lychee "$LYCHEE_VERSION" "$(lychee --version 2>&1 | first_version)"
  fi
  if command -v actionlint >/dev/null; then
    warn_version actionlint "$ACTIONLINT_VERSION" "$(actionlint -version 2>&1 | first_version)"
  fi
  if command -v minikube >/dev/null; then
    warn_version minikube "$MINIKUBE_VERSION" "$(minikube version --short 2>&1 | first_version)"
  fi
  if command -v zizmor >/dev/null; then
    warn_version zizmor "$ZIZMOR_VERSION" "$(zizmor --version 2>&1 | first_version)"
  fi
  if command -v podman-compose >/dev/null; then
    warn_version podman-compose "$PODMAN_COMPOSE_VERSION" "$(podman-compose --version 2>&1 | first_version)"
  fi
}
check_pinned

# prints the missing tool and returns 1, so the job fails
require() {
  local tool
  for tool in "$@"; do
    if ! command -v "$tool" >/dev/null; then
      echo "Missing tool: $tool is not on the PATH (D-188)"
      return 1
    fi
  done
}

require_compose() {
  require docker || return 1
  if ! docker compose version >/dev/null 2>&1; then
    echo "Missing tool: docker compose (the Compose plugin) is not available (D-188)"
    return 1
  fi
}

job_verify() {
  require java docker || return 1
  .github/scripts/ci-verify.sh
}

job_upgrade-paths() {
  require java docker || return 1
  local pairs
  if command -v jq >/dev/null; then
    pairs="$(jq -r '.paths[] | "\(.blue) \(.green)"' .github/supported-versions.json)"
  elif command -v python3 >/dev/null; then
    pairs="$(python3 -c 'import json; [print(p["blue"], p["green"]) for p in json.load(open(".github/supported-versions.json"))["paths"]]')"
  else
    echo "Missing tool: jq or python3 is needed to read .github/supported-versions.json (D-188)"
    return 1
  fi
  local failed=0 blue green
  while read -r blue green; do
    [ -n "$blue" ] || continue
    echo "=== upgrade path $blue -> $green"
    if .github/scripts/ci-upgrade-path.sh "$blue" "$green"; then
      echo "=== upgrade path $blue -> $green: PASS"
    else
      echo "=== upgrade path $blue -> $green: FAIL"
      failed=1
    fi
  done <<< "$pairs"
  return "$failed"
}

job_compose() {
  require java unzip curl lychee podman-compose || return 1
  require_compose || return 1
  local status=0
  .github/scripts/ci-compose.sh || status=$?
  if [ "$status" -ne 0 ]; then
    .github/scripts/ci-compose.sh collect "$logs/compose-containers.log" || true
  fi
  .github/scripts/ci-compose.sh down || true
  return "$status"
}

job_kubernetes() {
  require java docker kubectl minikube python3 || return 1
  local status=0
  examples/kubernetes/ci.sh || status=$?
  if [ "$status" -ne 0 ]; then
    examples/kubernetes/ci.sh collect "$logs/kubernetes" || true
  fi
  return "$status"
}

job_docs() {
  require node npm lychee java || return 1
  .github/scripts/ci-docs.sh
}

job_slides() {
  require node npm || return 1
  .github/scripts/ci-slides.sh
}

job_slides-media() {
  require node npm docker || return 1
  .github/scripts/ci-slides-media.sh
}

job_lint() {
  require shellcheck actionlint zizmor || return 1
  .github/scripts/ci-lint.sh
}

job_dco() {
  require git || return 1
  .github/scripts/dco.sh "$(git merge-base origin/main HEAD)" HEAD
}

format_duration() {
  local s="$1"
  if [ "$s" -ge 60 ]; then
    printf '%dm%02ds' $((s / 60)) $((s % 60))
  else
    printf '%ds' "$s"
  fi
}

results=()
failed=0
total_start=$SECONDS
for job in "${jobs[@]}"; do
  log="$logs/$job.log"
  echo "Running $job …"
  start=$SECONDS
  status=0
  "job_$job" > "$log" 2>&1 || status=$?
  duration="$(format_duration $((SECONDS - start)))"
  if [ "$status" -eq 0 ]; then
    line="$(printf '%-14s PASS   %s' "$job" "$duration")"
  else
    failed=1
    line="$(printf '%-14s FAIL   %s   %s' "$job" "$duration" "$log")"
    grep -m 1 '^Missing tool' "$log" || true
  fi
  echo "$line"
  results+=("$line")
done

echo
echo "Summary:"
printf '  %s\n' "${results[@]}"
echo "Total time: $(format_duration $((SECONDS - total_start)))"
exit "$failed"
