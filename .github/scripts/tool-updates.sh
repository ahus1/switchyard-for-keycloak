#!/usr/bin/env bash
# Lists the tools pinned in .github/tools.env, and the Node.js version pinned in .nvmrc, that are behind their latest release, and with --issues opens one issue per tool and version (R-DEV-22, D-192, D-246).
# A release younger than 7 days is skipped, as Dependabot's cooldown does.
# Usage: tool-updates.sh [--issues]
set -euo pipefail

issues=false
case "${1:-}" in
  '') ;;
  --issues) issues=true ;;
  *) echo "Usage: $0 [--issues]" >&2; exit 2 ;;
esac

cd "$(dirname "$0")/../.."
# shellcheck disable=SC1091 # the file is in the repository, which shellcheck does not follow without -x
. .github/tools.env

cooldown_days=7
now=$(date +%s)
behind=0

check() {
  local tool=$1 repo=$2 pinned=$3 tag_prefix=$4
  local release tag published version age_days title body
  release=$(gh api "repos/$repo/releases/latest")
  tag=$(jq -r .tag_name <<< "$release")
  published=$(jq -r .published_at <<< "$release")
  version=${tag#"$tag_prefix"}
  version=${version#v}
  [ "$version" != "$pinned" ] || return 0
  age_days=$(( (now - $(date -d "$published" +%s)) / 86400 ))
  [ "$age_days" -ge "$cooldown_days" ] || return 0
  echo "$tool $pinned -> $version"
  behind=$((behind + 1))
  $issues || return 0
  title="Update $tool to $version"
  if gh issue list --state open --search "in:title \"$title\"" --json title -q '.[].title' | grep -qxF "$title"; then
    return 0
  fi
  body="$tool is pinned at $pinned in \`.github/tools.env\`, and [$version](https://github.com/$repo/releases/tag/$tag) has been out for $age_days days.
Update the version in \`.github/tools.env\`, and update the checksum with it, where the file has one for the tool."
  gh issue create --title "$title" --body "$body" > /dev/null
}

check_node() {
  local pinned major index candidate version date age_days title body
  pinned=$(tr -d '[:space:]' < .nvmrc)
  pinned=${pinned#v}
  major=${pinned%%.*}
  index=$(curl -sSfL https://nodejs.org/dist/index.json)
  for candidate in \
    "$(jq -c --arg m "v$major." '[.[] | select(.version | startswith($m))][0]' <<< "$index")" \
    "$(jq -c --argjson m "$major" '[.[] | select(.lts != false and (.version | ltrimstr("v") | split(".")[0] | tonumber) > $m)][0]' <<< "$index")"; do
    [ "$candidate" != null ] || continue
    version=$(jq -r '.version | ltrimstr("v")' <<< "$candidate")
    date=$(jq -r .date <<< "$candidate")
    [ "$(printf '%s\n%s\n' "$pinned" "$version" | sort -V | tail -n 1)" = "$version" ] || continue
    [ "$version" != "$pinned" ] || continue
    age_days=$(( (now - $(date -d "$date" +%s)) / 86400 ))
    [ "$age_days" -ge "$cooldown_days" ] || continue
    echo "Node.js $pinned -> $version"
    behind=$((behind + 1))
    $issues || continue
    title="Update Node.js to $version"
    if gh issue list --state open --search "in:title \"$title\"" --json title -q '.[].title' | grep -qxF "$title"; then
      continue
    fi
    body="Node.js is pinned at $pinned in \`.nvmrc\`, and [$version](https://nodejs.org/en/blog/release/v$version) has been out for $age_days days.
Update \`.nvmrc\`, then build and export the decks in \`docs/slides\` with the new version."
    gh issue create --title "$title" --body "$body" > /dev/null
  done
}

check lychee lycheeverse/lychee "$LYCHEE_VERSION" lychee-
check actionlint rhysd/actionlint "$ACTIONLINT_VERSION" ''
check trivy aquasecurity/trivy "$TRIVY_VERSION" ''
check preflight redhat-openshift-ecosystem/openshift-preflight "$PREFLIGHT_VERSION" ''
check minikube kubernetes/minikube "$MINIKUBE_VERSION" ''
check zizmor zizmorcore/zizmor "$ZIZMOR_VERSION" ''
check podman-compose containers/podman-compose "$PODMAN_COMPOSE_VERSION" ''
check_node

echo "$behind tool(s) behind their latest release"
