#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Proposes the current Keycloak nightly as the pin of pom.xml in a pull request that a maintainer merges
# (keycloak-nightly-update.yml; R-CI-21 to R-CI-26, D-335, D-336).
# It needs bash, git, jq, skopeo, curl, gh and sha256sum; GH_TOKEN is the workflow's GITHUB_TOKEN, and there is no other credential.
# Usage:
#   nightly-update.sh resolve <pom> <dir>      read-only: finds the current nightly index, and when it differs from the pin, the matched
#                                              artifacts that the same keycloak-rel run published; writes <dir>/proposal.properties
#                                              and prints changed=true|false for $GITHUB_OUTPUT
#   nightly-update.sh apply <pom> <proposal>   rewrites only the pin lines of the pom, and checks the result
#   nightly-update.sh propose <proposal> <digest> <run-url>
#                                              writes: pushes the automation-owned branch without force, creates or updates its pull
#                                              request, and dispatches the read-only verification for the pushed head
# The image and the Maven artifacts are never combined by "latest": the image's revision label names the commit of the keycloak-rel run,
# the run's container job log shows that it pushed exactly this index, and the same run's Maven job log shows the artifacts it published.
# A step that cannot show this fails the run. GitHub numbers the snapshot builds of each artifact on its own, so the build numbers differ.
set -euo pipefail

image=quay.io/keycloak/keycloak
source_repo=keycloak-rel/keycloak-rel
source_url=https://github.com/$source_repo
release_workflow='Release Nightly'
maven_job='Keycloak / release'
container_job='Keycloak Container / release'
maven=https://central.sonatype.com/repository/maven-snapshots
verification=keycloak-nightly.yml
branch=automation/keycloak-nightly-pin
marker='<!-- keycloak-nightly-update -->'
seal_prefix='<!-- keycloak-nightly-update-seal sha256:'
feature_spec=.spec/specs/030-event-type-compatibility/spec.md
subject_prefix='Update the pinned Keycloak nightly to '
bot_name='github-actions[bot]'
bot_email='41898282+github-actions[bot]@users.noreply.github.com'
bot_login='github-actions[bot]'

here=$(cd "$(dirname "$0")" && pwd)
platform_amd64=
platform_arm64=
sha_pattern='^sha256:[0-9a-f]{64}$'
snapshot_pattern='^999\.0\.0-[0-9]{8}\.[0-9]{6}-[0-9]+$'

summary() {
  [ -z "${GITHUB_STEP_SUMMARY:-}" ] || printf '%s\n' "$*" >> "$GITHUB_STEP_SUMMARY"
  return 0
}

# the outcome kinds are unchanged, invalid, failed, pending and blocked; the last three are never a pass
die() {
  local kind=$1
  shift
  echo "::error::Nightly update $kind: $*" >&2
  summary "- **$kind**: $*"
  exit 1
}

# stdout of resolve is the step's output file, so messages go to stderr
note() {
  echo "$*" >&2
  summary "- $*"
}

# $1 is a file of key=value lines; a missing or repeated key fails
get() {
  local values
  values=$(sed -n "s/^$2=//p" "$1")
  [ -n "$values" ] && [ "$(wc -l <<< "$values")" -eq 1 ] || die invalid "$1 has no single $2"
  printf '%s\n' "$values"
}

# the pin's key=value lines of a pom
pin_of() {
  "$here/nightly-pin.sh" read "$1"
}

pin_value() {
  sed -n "s/^$2=//p" <<< "$1"
}

strip_pin() {
  grep -vE '^ *<keycloak\.nightly\.[a-z.0-9]+>' || true
}

# GitHub's REST answers as validated JSON; anything else fails closed
api_get() {
  local out
  out=$(gh api "$1" 2>&1) || die failed "GitHub did not answer $1: ${out:0:300}"
  jq -e . <<< "$out" > /dev/null 2>&1 || die invalid "GitHub's answer to $1 is not JSON"
  printf '%s\n' "$out"
}

resolve_index() {
  local work=$1 raw
  raw=$work/index.json
  skopeo inspect --raw "docker://$image:nightly" > "$raw" 2> "$work/skopeo.err" \
    || die failed "the registry did not answer for $image:nightly: $(head -c 300 "$work/skopeo.err")"
  jq -e '(.mediaType | IN("application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json"))
      and (.manifests | type == "array")' "$raw" > /dev/null 2>&1 \
    || die invalid "$image:nightly is not an image index"
  index_digest=sha256:$(sha256sum "$raw" | cut -d' ' -f1)
  local arch found
  for arch in amd64 arm64; do
    found=$(jq -r --arg a "$arch" '[.manifests[] | select(.platform.os == "linux" and .platform.architecture == $a
      and ((.annotations // {})["vnd.docker.reference.type"] // "") != "attestation-manifest") | .digest] | .[]' "$raw")
    [ -n "$found" ] && [ "$(wc -l <<< "$found")" -eq 1 ] && [[ "$found" =~ $sha_pattern ]] \
      || die invalid "the index $index_digest has no single valid linux/$arch image"
    printf -v "platform_$arch" '%s' "$found"
  done
}

# the keycloak-rel commit that built both platform images
image_revision() {
  local arch digest config revision
  revision=
  for arch in amd64 arm64; do
    case "$arch" in
      amd64) digest=$platform_amd64 ;;
      arm64) digest=$platform_arm64 ;;
    esac
    config=$(skopeo inspect --config "docker://$image@$digest" 2> /dev/null) \
      || die failed "the registry did not answer for the $arch image $digest"
    jq -e --arg s "$source_url" '.config.Labels | type == "object" and .version == "999.0.0-SNAPSHOT"
      and .["org.opencontainers.image.version"] == "nightly" and .["org.opencontainers.image.source"] == $s
      and (.["org.opencontainers.image.revision"] | type == "string" and test("^[0-9a-f]{40}$"))' <<< "$config" > /dev/null 2>&1 \
      || die invalid "the $arch image $digest is not a nightly of $source_repo with a revision label"
    config=$(jq -r '.config.Labels["org.opencontainers.image.revision"]' <<< "$config")
    [ -z "$revision" ] || [ "$revision" == "$config" ] || die invalid "the platform images were built from different revisions, $revision and $config"
    revision=$config
  done
  source_revision=$revision
}

job_log() {
  # gh refuses a log that has terminal escape sequences, so curl reads it; the token goes in through stdin, not the arguments
  printf 'header = "Authorization: Bearer %s"\n' "${GH_TOKEN:-}" \
    | curl -fsSL --retry 3 --max-time 120 -K - -H 'Accept: application/vnd.github+json' "${GITHUB_API_URL:-https://api.github.com}/repos/$source_repo/actions/jobs/$1/logs" 2> /dev/null \
    || die failed "the log of the job $1 of $source_repo could not be read"
}

# the one successful run that built this revision and pushed exactly this index
find_run() {
  local work=$1 runs id jobs job log matching
  runs=$(api_get "repos/$source_repo/actions/runs?head_sha=$source_revision&per_page=100")
  matching=
  while read -r id; do
    [ -n "$id" ] || continue
    jobs=$(api_get "repos/$source_repo/actions/runs/$id/jobs?per_page=100")
    job=$(jq -r --arg n "$container_job" '[.jobs[] | select(.name == $n and .conclusion == "success") | .id] | if length == 1 then .[0] else empty end' <<< "$jobs")
    [ -n "$job" ] || continue
    log=$(job_log "$job")
    if grep -qF "exporting manifest list $index_digest" <<< "$log" \
      && grep -qF "pushing manifest for $image:nightly@$index_digest" <<< "$log"; then
      matching="$matching $id"
    fi
  done < <(jq -r --arg n "$release_workflow" --arg r "$source_revision" --arg s "$source_repo" '.workflow_runs[]
    | select(.name == $n and .status == "completed" and .conclusion == "success" and .head_sha == $r and .repository.full_name == $s) | .id' <<< "$runs")
  [ "$(wc -w <<< "$matching")" -eq 1 ] \
    || die invalid "no single successful $release_workflow run of $source_repo at $source_revision pushed the index $index_digest (found:${matching:- none})"
  run_id=${matching# }
  run=$(api_get "repos/$source_repo/actions/runs/$run_id")
  run_url=$(jq -er --arg u "$source_url/actions/runs/$run_id" 'select(.html_url == $u) | .html_url' <<< "$run" 2> /dev/null) \
    || die invalid "the run $run_id of $source_repo has an unexpected URL"
  api_get "repos/$source_repo/actions/runs/$run_id/jobs?per_page=100" > "$work/jobs.json"
}

# the published version of one artifact in the Maven job's log of that run
artifact_version() {
  local log=$1 path=$2 artifact=$3 prefix found
  prefix=$maven/$path/$artifact/999.0.0-SNAPSHOT/$artifact-
  prefix=${prefix//./\\.}
  found=$(grep -E 'Uploaded to [A-Za-z0-9_-]+: ' "$log" \
    | grep -oE "${prefix}999\\.0\\.0-[0-9]{8}\\.[0-9]{6}-[0-9]+\\.jar( |\$)" | sed -E "s|^.*/$artifact-||; s/\\.jar.*\$//" | sort -u || true)
  [ -n "$found" ] && [ "$(wc -l <<< "$found")" -eq 1 ] && [[ "$found" =~ $snapshot_pattern ]] \
    || die invalid "the run's Maven job does not show a single published $artifact"
  printf '%s\n' "$found"
}

timestamp_epoch() { # 999.0.0-20261216.112505-168
  local t=${1#999.0.0-}
  t=${t%-*}
  date -u -d "${t:0:4}-${t:4:2}-${t:6:2} ${t:9:2}:${t:11:2}:${t:13:2}" +%s 2> /dev/null || die invalid "$1 has no valid timestamp"
}

fetch_jar() { # path artifact version file
  local url=$maven/$1/$2/999.0.0-SNAPSHOT/$2-$3.jar sum
  curl -fsSL --retry 3 --max-time 300 -o "$4" "$url" || die failed "$url could not be downloaded"
  [ -s "$4" ] && [ "$(head -c 2 "$4")" == PK ] || die invalid "$url is not a JAR"
  sum=$(curl -fsSL --retry 3 --max-time 60 "$url.sha1" 2> /dev/null | tr -d '[:space:]') || die failed "$url.sha1 could not be downloaded"
  [ "$sum" == "$(sha1sum "$4" | cut -d' ' -f1)" ] || die invalid "$url does not match its published SHA-1"
}

cmd_resolve() {
  [ $# -eq 2 ] || die failed "Usage: nightly-update.sh resolve <pom> <dir>"
  local pom=$1 dir=$2 pin tool
  # GitHub's ubuntu-24.04 and ubuntu-26.04 runner images install these; nothing is installed here
  for tool in skopeo jq gh curl; do
    command -v "$tool" > /dev/null || die failed "$tool is not installed on this runner"
  done
  mkdir -p "$dir"
  work=$(mktemp -d "$dir/work.XXXXXX")
  trap 'rm -rf "$work"' EXIT
  pin=$(pin_of "$pom") || die invalid "the pin in $pom cannot be read"
  summary "### Keycloak nightly update"
  resolve_index "$work"
  if [ "$index_digest" == "$(pin_value "$pin" image.digest)" ]; then
    [ "$platform_amd64" == "$(pin_value "$pin" platform.amd64)" ] && [ "$platform_arm64" == "$(pin_value "$pin" platform.arm64)" ] \
      || die invalid "the pin names the current index $index_digest but other platform images"
    note "**unchanged**: the pin is the current nightly index \`$index_digest\`; no pull request is needed."
    echo "changed=false"
    echo "digest=$index_digest"
    return 0
  fi

  image_revision
  find_run "$work"
  local started ended
  started=$(date -u -d "$(jq -r .created_at <<< "$run")" +%s 2> /dev/null) || die invalid "the run $run_id has no valid start"
  ended=$(date -u -d "$(jq -r .updated_at <<< "$run")" +%s 2> /dev/null) || die invalid "the run $run_id has no valid end"
  local maven_id
  maven_id=$(jq -r --arg n "$maven_job" '[.jobs[] | select(.name == $n and .conclusion == "success") | .id] | if length == 1 then .[0] else empty end' "$work/jobs.json")
  [ -n "$maven_id" ] || die invalid "the run $run_id has no single successful job $maven_job"
  job_log "$maven_id" > "$work/maven.log"

  local providers private services stamp
  providers=$(artifact_version "$work/maven.log" org/keycloak/testframework keycloak-test-framework-remote-providers)
  private=$(artifact_version "$work/maven.log" org/keycloak keycloak-server-spi-private)
  services=$(artifact_version "$work/maven.log" org/keycloak keycloak-services)
  stamp=$(sed -E 's/^999\.0\.0-(.*)-[0-9]+$/\1/' <<< "$providers")
  [ "$stamp" == "$(sed -E 's/^999\.0\.0-(.*)-[0-9]+$/\1/' <<< "$private")" ] && [ "$stamp" == "$(sed -E 's/^999\.0\.0-(.*)-[0-9]+$/\1/' <<< "$services")" ] \
    || die invalid "the artifacts of the run have different snapshot timestamps: $providers, $private and $services"
  local epoch
  epoch=$(timestamp_epoch "$providers")
  [ "$epoch" -ge $((started - 300)) ] && [ "$epoch" -le $((ended + 300)) ] \
    || die invalid "the artifacts' timestamp $stamp is outside the run $run_id"

  fetch_jar org/keycloak/testframework keycloak-test-framework-remote-providers "$providers" "$work/providers.jar"
  fetch_jar org/keycloak keycloak-server-spi-private "$private" "$work/private.jar"
  fetch_jar org/keycloak keycloak-services "$services" "$work/services.jar"

  {
    echo "image.digest=$index_digest"
    echo "platform.amd64=$platform_amd64"
    echo "platform.arm64=$platform_arm64"
    echo "providers.version=$providers"
    echo "providers.sha256=$(sha256sum "$work/providers.jar" | cut -d' ' -f1)"
    echo "private.version=$private"
    echo "services.version=$services"
    echo "source.revision=$source_revision"
    echo "source.run=$run_id"
    echo "source.run.url=$run_url"
  } > "$dir/proposal.properties"
  note "**changed**: the nightly index \`$index_digest\` replaces \`$(pin_value "$pin" image.digest)\`; its image and artifacts come from [the run $run_id of $source_repo]($run_url) at \`$source_revision\`."
  echo "changed=true"
  echo "digest=$index_digest"
}

cmd_apply() {
  [ $# -eq 2 ] || die failed "Usage: nightly-update.sh apply <pom> <proposal>"
  local pom=$1 proposal=$2 pair prop key value expected work_pom
  local pairs=("image.digest image.digest" "platform.amd64.digest platform.amd64" "platform.arm64.digest platform.arm64"
    "providers.version providers.version" "providers.sha256 providers.sha256" "private.version private.version" "services.version services.version")
  [ -f "$pom" ] && [ -f "$proposal" ] || die failed "no $pom or $proposal"
  pin_of "$pom" > /dev/null || die invalid "the pin in $pom is malformed"
  # every value is checked before the first line changes
  for pair in "${pairs[@]}"; do
    value=$(get "$proposal" "${pair#* }")
    [[ "$value" =~ ^[A-Za-z0-9:.-]+$ ]] || die invalid "the proposed ${pair#* } is malformed"
  done
  # the edit happens on a copy that must read back as the proposal before the pom changes
  work_pom=$(mktemp "${RUNNER_TEMP:-${TMPDIR:-.}}/pom.XXXXXX")
  cp "$pom" "$work_pom"
  for pair in "${pairs[@]}"; do
    prop=${pair% *}
    key=${pair#* }
    value=$(get "$proposal" "$key")
    sed -i -E "s|^( *<keycloak\\.nightly\\.${prop//./\\.}>)[^<]*(</keycloak\\.nightly\\.${prop//./\\.}> *)\$|\\1$value\\2|" "$work_pom"
  done
  expected=$(pin_of "$work_pom") || { rm -f "$work_pom"; die invalid "the pin would be malformed after the update"; }
  for pair in "${pairs[@]}"; do
    key=${pair#* }
    [ "$(pin_value "$expected" "$key")" == "$(get "$proposal" "$key")" ] || { rm -f "$work_pom"; die invalid "the pin $key is not the proposed value"; }
  done
  cat "$work_pom" > "$pom"
  rm -f "$work_pom"
}

# the pin of a commit as text; an unreadable pom fails
pin_at() {
  local tmp
  tmp=$(mktemp "${RUNNER_TEMP:-${TMPDIR:-.}}/pom.XXXXXX")
  git show "$1:pom.xml" > "$tmp" 2> /dev/null || { rm -f "$tmp"; die failed "$1 has no pom.xml"; }
  pin_of "$tmp" || { rm -f "$tmp"; die invalid "the pin at $1 is malformed"; }
  rm -f "$tmp"
}

# the commits that the branch adds to the base are all this workflow's, and change only the pin
check_owned() { # base_sha branch_sha
  local c parents mb
  while read -r c; do
    [ -n "$c" ] || continue
    [ "$(git log -1 --format=%ae "$c")" == "$bot_email" ] && [ "$(git log -1 --format=%ce "$c")" == "$bot_email" ] \
      || die failed "the branch $branch has the commit $(git log -1 --format='%h by %ae' "$c"), which this workflow did not make; it is left untouched, so resolve it by hand"
    parents=$(git rev-list --parents -n 1 "$c" | wc -w)
    [ "$parents" -ne 2 ] || [[ "$(git log -1 --format=%s "$c")" == "$subject_prefix"* ]] \
      || die failed "the branch $branch has the commit $(git log -1 --format=%h "$c"), which is not an update of the pin; it is left untouched"
  done < <(git rev-list "$1..$2")
  mb=$(git merge-base "$1" "$2") || die failed "the branch $branch shares no history with the base"
  [ -z "$(git diff --name-only "$mb" "$2" | grep -vx pom.xml || true)" ] \
    || die failed "the branch $branch changes more than pom.xml; it is left untouched"
  [ "$(git show "$mb:pom.xml" | strip_pin)" == "$(git show "$2:pom.xml" | strip_pin)" ] \
    || die failed "the branch $branch changes more than the pin; it is left untouched"
}

short() { printf '%s' "${1:0:19}"; }

# the pull request template of the base with the automation marker below its first line and the pin evidence after it
pr_template() {
  local tmpl
  tmpl=$(git show "refs/remotes/origin/$base:.github/pull_request_template.md" 2> /dev/null) \
    || die failed "the base $base has no .github/pull_request_template.md"
  awk -v marker="$marker" -v spec="$feature_spec" '
    NR == 1 { print; print marker; first++; next }
    /^Closes #$/ { print "No issue is linked: the workflow Keycloak nightly update opens this pull request on its own (`D-335`), so it closes none."; issue++; next }
    /^Spec: / { sub(/^Spec: /, "Spec: " spec " "); print; specs++; next }
    /^- \[ \] The change needs a line in the coming release notes/ { print $0 " Not needed: the pin only changes the inputs of the tests."; notes++; next }
    /^- \[ \] Each commit is signed off/ { sub(/\[ \]/, "[x]"); print $0 " The workflow signs off its commits and checks them with `dco.sh` before it pushes."; dco++; next }
    { print }
    END { exit !(first == 1 && issue == 1 && specs == 1 && notes == 1 && dco == 1) }' <<< "$tmpl" \
    || die failed "the pull request template of $base no longer has the lines this workflow fills in"
}

pr_body() { # old-pin proposal run-url-or-empty
  local old=$1 proposal=$2 verification_line
  if [ -n "$3" ]; then
    verification_line="The read-only verification of the head that this pull request shows was dispatched: $3
Its result is not known to the update run; a maintainer reads it there."
  else
    verification_line="The read-only verification of this head is not started or not confirmed yet; see [the update run]($update_run)."
  fi
  pr_template
  cat <<BODY

## Pinned Keycloak nightly

This pull request moves the pinned Keycloak nightly of the end-to-end tests (\`D-335\`).
The workflow Keycloak nightly update owns it and its branch \`$branch\`; it adds a commit when the nightly changes again, and leaves the branch alone when anyone else has pushed to it.

| Pin | Now | Proposed |
|---|---|---|
| Image index | \`$(pin_value "$old" image.digest)\` | \`$(get "$proposal" image.digest)\` |
| amd64 image | \`$(pin_value "$old" platform.amd64)\` | \`$(get "$proposal" platform.amd64)\` |
| arm64 image | \`$(pin_value "$old" platform.arm64)\` | \`$(get "$proposal" platform.arm64)\` |
| Test providers | \`$(pin_value "$old" providers.version)\` | \`$(get "$proposal" providers.version)\` |
| Test providers JAR SHA-256 | \`$(pin_value "$old" providers.sha256)\` | \`$(get "$proposal" providers.sha256)\` |
| Private API artifact | \`$(pin_value "$old" private.version)\` | \`$(get "$proposal" private.version)\` |
| Services artifact | \`$(pin_value "$old" services.version)\` | \`$(get "$proposal" services.version)\` |

The image and the artifacts belong together: the image's revision label names \`$(get "$proposal" source.revision)\` of $source_repo, and [its run $(get "$proposal" source.run)]($(get "$proposal" source.run.url)) pushed this index and published these artifacts.
$verification_line

To merge (\`D-336\`, auto-merge is not enabled):

1. Mark this draft pull request ready for review, and approve its workflow runs if GitHub holds them back.
2. Wait for the \`summary\` check and the Keycloak nightly checks of **this exact head**, and open the nightly run's summary to see that it shows this head and the image index above.
3. Merge only when they all pass; if a check fails or the head changed, do not merge.
BODY
}

# a seal line below the marker holds the hash of the title and the rest of the body, so that an edit by a person is recognized
# the seal detects edits made before this run reads the pull request; it is no lock, as GitHub's update is not atomic
seal_hash() { # title body-without-seal
  printf '%s\n%s' "$1" "$2" | tr -d '\r' | sha256sum | cut -d' ' -f1
}

seal_body() { # title body
  local hash
  hash=$(seal_hash "$1" "$2")
  awk -v seal="$seal_prefix$hash -->" 'NR == 2 { print; print seal; next } { print }' <<< "$2"
}

seal_valid() { # title body
  local line rest
  line=$(printf '%s\n' "$2" | tr -d '\r' | sed -n 3p)
  rest=$(printf '%s\n' "$2" | tr -d '\r' | sed 3d)
  [ "$line" == "$seal_prefix$(seal_hash "$1" "$rest") -->" ]
}

pr_title() {
  printf '%s%s' "$subject_prefix" "$(short "$1")"
}

cmd_propose() {
  [ $# -eq 3 ] || die failed "Usage: nightly-update.sh propose <proposal> <digest> <run-url>"
  local proposal=$1 digest=$2
  update_run=$3
  local repo=${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is not set} base=${NIGHTLY_UPDATE_BASE:?NIGHTLY_UPDATE_BASE is not set}
  [[ "$repo" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || die failed "the repository $repo is malformed"
  [ "${GITHUB_REF:-}" == "refs/heads/$base" ] \
    || die failed "the update runs only from the default branch $base, not from ${GITHUB_REF:-an unknown ref}"
  [ -f "$proposal" ] || die failed "no proposal $proposal"
  local key
  for key in image.digest platform.amd64 platform.arm64 providers.version providers.sha256 private.version services.version source.revision source.run source.run.url; do
    [[ "$(get "$proposal" "$key")" =~ ^[A-Za-z0-9:./-]+$ ]] || die invalid "the proposed $key is malformed"
  done
  [ "$(get "$proposal" image.digest)" == "$digest" ] || die invalid "the proposal is not for the resolved index $digest"
  [[ "$digest" =~ $sha_pattern ]] || die invalid "the digest $digest is malformed"
  [ "$(git rev-parse --is-shallow-repository)" == false ] || die failed "the checkout is shallow; fetch the full history"
  [ -z "$(git status --porcelain)" ] || die failed "the checkout has uncommitted changes"
  summary "### Keycloak nightly update"

  if [ -n "${GITHUB_ACTIONS:-}" ] && [ -n "${GH_TOKEN:-}" ]; then
    local header
    header=$(printf 'x-access-token:%s' "$GH_TOKEN" | base64 -w0)
    echo "::add-mask::$header"
    export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0="http.${GITHUB_SERVER_URL:-https://github.com}/.extraheader" GIT_CONFIG_VALUE_0="AUTHORIZATION: basic $header"
  fi

  git fetch --quiet --no-tags origin "+refs/heads/$base:refs/remotes/origin/$base" || die failed "the base branch $base could not be fetched"
  local base_sha branch_sha='' listing rc=0
  base_sha=$(git rev-parse "refs/remotes/origin/$base")
  pr_template > /dev/null
  listing=$(git ls-remote --heads origin "refs/heads/$branch") || rc=$?
  [ "$rc" -eq 0 ] || die failed "the remote branches could not be listed"
  if [ -n "$listing" ]; then
    git fetch --quiet --no-tags origin "+refs/heads/$branch:refs/remotes/origin/$branch" || die failed "the branch $branch could not be fetched"
    branch_sha=$(git rev-parse "refs/remotes/origin/$branch")
    [ "$branch_sha" == "${listing%%[[:space:]]*}" ] || die failed "the branch $branch moved while it was fetched"
  fi

  local prs pr='' count
  prs=$(api_get "repos/$repo/pulls?state=open&head=${repo%%/*}:$branch&per_page=100")
  count=$(jq -r 'if type == "array" then length else "x" end' <<< "$prs")
  [[ "$count" =~ ^[0-9]+$ ]] || die invalid "GitHub's list of pull requests is not a list"
  [ "$count" -le 1 ] || die failed "more than one open pull request has the head $branch; close the extra ones"
  if [ "$count" -eq 1 ]; then
    pr=$(jq -c '.[0]' <<< "$prs")
    jq -e --arg r "$repo" --arg b "$branch" --arg base "$base" --arg bot "$bot_login" --arg m "$marker" '
      (.number | type == "number") and .user.login == $bot and .head.repo.full_name == $r and .head.ref == $b and .base.ref == $base
      and (.body // "" | split("\n")[1] // "" | rtrimstr("\r") == $m) and (.html_url | type == "string")' <<< "$pr" > /dev/null 2>&1 \
      || die failed "the open pull request for $branch is not this workflow's (its author, repository, base or body differs); it is left untouched"
    seal_valid "$(jq -r .title <<< "$pr")" "$(jq -r '.body // ""' <<< "$pr")" \
      || die failed "the title or the body of the open pull request for $branch was edited by a person; it is left untouched, so close it or restore its text"
    [ -n "$branch_sha" ] && [ "$(jq -r .head.sha <<< "$pr")" == "$branch_sha" ] \
      || die failed "the head of the pull request changed while the update ran; nothing was pushed, so run it again"
  fi
  [ -z "$branch_sha" ] || check_owned "$base_sha" "$branch_sha"

  # the new commit goes on top of the branch, or on the base when the branch is new, behind the base or already merged
  local start=$base_sha
  if [ -n "$branch_sha" ]; then
    if git merge-base --is-ancestor "$branch_sha" "$base_sha"; then
      start=$base_sha
    elif git merge-base --is-ancestor "$base_sha" "$branch_sha"; then
      start=$branch_sha
    else
      git switch --quiet --detach "$branch_sha"
      git -c user.name="$bot_name" -c user.email="$bot_email" merge --quiet --no-ff --signoff -m "Merge $base into $branch" "$base_sha" \
        || { git merge --abort 2> /dev/null || true; die failed "the base $base cannot be merged into $branch without a conflict; close the pull request and delete the branch"; }
      start=$(git rev-parse HEAD)
    fi
  fi
  git switch --quiet --detach "$start"
  local old head
  old=$(pin_at "$start")
  if [ "$(pin_value "$old" image.digest)" == "$digest" ]; then
    if [ "$start" == "$base_sha" ]; then
      note "**unchanged**: the base already pins \`$digest\`; no pull request is needed."
      return 0
    fi
    head=$start
  else
    cmd_apply pom.xml "$proposal"
    [ "$(git diff --name-only)" == pom.xml ] && [ "$(git show "$start:pom.xml" | strip_pin)" == "$(strip_pin < pom.xml)" ] \
      || die failed "the update changes more than the pin"
    git add pom.xml
    git -c user.name="$bot_name" -c user.email="$bot_email" commit --quiet -s -m "$(pr_title "$digest")" -m "The nightly index changes from $(pin_value "$old" image.digest) to $digest.
The matched image platforms, test providers and artifacts come from run $(get "$proposal" source.run) of $source_repo ($(get "$proposal" source.run.url))." \
      || die failed "the commit failed"
    head=$(git rev-parse HEAD)
    "$here/dco.sh" "$start" "$head" > /dev/null || die failed "the update commit is not signed off"
  fi

  if [ "$head" != "$branch_sha" ]; then
    local out
    out=$(git push --quiet origin "$head:refs/heads/$branch" 2>&1) || {
      if grep -qiE 'denied|permission|403|not allowed|protected' <<< "$out"; then
        die blocked "the token cannot push $branch: ${out:0:300}"
      fi
      die failed "the push to $branch was rejected, so someone changed it; nothing was overwritten: ${out:0:300}"
    }
    listing=$(git ls-remote --heads origin "refs/heads/$branch") || die failed "the pushed branch could not be listed"
    [ "${listing%%[[:space:]]*}" == "$head" ] || die failed "the branch $branch is not at the pushed commit $head; someone changed it meanwhile"
  fi
  note "The branch \`$branch\` is at \`$head\`."

  local body response pr_url number expected
  git fetch --quiet --no-tags origin "+refs/heads/$base:refs/remotes/origin/$base" || die failed "the base branch $base could not be fetched"
  "$here/dco.sh" "$base_sha" "$head" > /dev/null || die failed "a commit of the branch is not signed off"
  local title
  title=$(pr_title "$digest")
  body=$(seal_body "$title" "$(pr_body "$old" "$proposal" "")")
  if [ -n "$pr" ]; then
    number=$(jq -r .number <<< "$pr")
    expected=$(jq -r '.body // ""' <<< "$pr")
    revalidate_pr "$repo" "$number" "$head" "$expected" "$(jq -r .title <<< "$pr")"
    response=$(gh_write PATCH "repos/$repo/pulls/$number" "$(jq -n --arg t "$title" --arg b "$body" '{title: $t, body: $b}')")
  else
    response=$(gh_write POST "repos/$repo/pulls" "$(jq -n --arg t "$title" --arg h "$branch" --arg b "$base" --arg body "$body" '{title: $t, head: $h, base: $b, body: $body, draft: true}')")
  fi
  jq -e --arg h "$head" '(.number | type == "number") and .head.sha == $h and (.html_url | type == "string")' <<< "$response" > /dev/null 2>&1 \
    || die failed "GitHub's answer for the pull request does not show the pushed head $head"
  pr=$response
  number=$(jq -r .number <<< "$pr")
  pr_url=$(jq -r .html_url <<< "$pr")
  expected=$(jq -r '.body // ""' <<< "$pr")
  title=$(jq -r .title <<< "$pr")
  note "The pull request is $pr_url, created as a draft; a maintainer marks it ready for review before merging it."

  local run_link
  revalidate_pr "$repo" "$number" "$head" "$expected" "$title"
  run_link=$(dispatch_verification "$repo" "$head" "$digest") || exit 1
  revalidate_pr "$repo" "$number" "$head" "$expected" "$title"
  note "The read-only verification of \`$head\` was dispatched: $run_link. This run does not wait for it; its result is only in that run and in the pull request's checks."
  response=$(gh_write PATCH "repos/$repo/pulls/$number" "$(jq -n --arg b "$(seal_body "$title" "$(pr_body "$old" "$proposal" "$run_link")")" '{body: $b}')")
  jq -e --arg h "$head" '.head.sha == $h' <<< "$response" > /dev/null 2>&1 || die failed "the pull request does not show the head $head after its body was updated"

  report_approval "$repo" "$head" "$pr_url"
  note "**pending**: a maintainer merges $pr_url after the nightly verification and the required checks pass for \`$head\`; the workflow does not merge, enable auto-merge or bypass a protection."
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    {
      echo "pull-request=$pr_url"
      echo "head=$head"
      echo "run=$run_link"
    } >> "$GITHUB_OUTPUT"
  fi
}

# the pull request still is this workflow's, open, at the exact head and with the body this run last saw
revalidate_pr() { # repo number head body title
  local current tip
  current=$(api_get "repos/$1/pulls/$2")
  jq -e --arg r "$1" --arg b "$branch" --arg base "$base" --arg bot "$bot_login" --arg h "$3" --arg body "$4" --arg title "$5" --argjson n "$2" '
    .number == $n and .state == "open" and .user.login == $bot and .head.repo.full_name == $r and .head.ref == $b and .base.ref == $base
    and .head.sha == $h and (.body // "") == $body and .title == $title' <<< "$current" > /dev/null 2>&1 \
    || die failed "pull request $2 is no longer this workflow's open pull request at head $3 with the body this run saw; someone changed it, so nothing more was changed"
  tip=$(git ls-remote --heads origin "refs/heads/$branch") || die failed "the remote branch could not be listed"
  [ "${tip%%[[:space:]]*}" == "$3" ] || die failed "the branch $branch moved from $3 while the pull request was updated"
}

# a write through the REST API; a refusal for permissions is reported as blocked
gh_write() { # method path json
  local out
  out=$(gh api --method "$1" "$2" --input - <<< "$3" 2>&1) || {
    if grep -qiE 'not permitted to create or approve pull requests|Resource not accessible by integration|HTTP 403' <<< "$out"; then
      die blocked "GitHub refused $1 $2: $(printf '%s' "${out:0:300}" | tr '\n' ' ') Enable **Allow GitHub Actions to create and approve pull requests** under Settings > Actions > General, or give the workflow the permission; this workflow does not change settings"
    fi
    die failed "GitHub rejected $1 $2: ${out:0:300}"
  }
  printf '%s\n' "$out"
}

# starts the verification for the pushed head, or reuses a live or green run for it, and prints the run's URL
dispatch_verification() { # repo head digest
  local repo=$1 head=$2 digest=$3 existing response run_id run
  existing=$(api_get "repos/$repo/actions/workflows/$verification/runs?head_sha=$head&event=workflow_dispatch&per_page=20")
  run=$(jq -r --arg h "$head" --arg b "$branch" --arg r "$repo" --arg w ".github/workflows/$verification" '[.workflow_runs[]?
      | select(.head_sha == $h and .head_branch == $b and .event == "workflow_dispatch" and .repository.full_name == $r and (.path // "" | startswith($w))
        and (.html_url | type == "string") and (.status != "completed" or .conclusion == "success"))][0].html_url // empty' <<< "$existing") \
    || die invalid "GitHub's list of verification runs is malformed"
  if [ -n "$run" ]; then
    echo "$run"
    return 0
  fi
  response=$(gh_write POST "repos/$repo/actions/workflows/$verification/dispatches" \
    "$(jq -n --arg b "$branch" --arg h "$head" --arg d "$digest" '{ref: $b, inputs: {head: $h, digest: $d}, return_run_details: true}')") \
    || exit 1
  run_id=$(jq -er '.workflow_run_id | select(type == "number" and . > 0 and . == floor) | tostring' <<< "$response" 2> /dev/null) \
    || die failed "GitHub did not return the ID of the verification run for $head"
  run=$(api_get "repos/$repo/actions/runs/$run_id")
  jq -e --arg h "$head" --arg b "$branch" --arg r "$repo" --arg w ".github/workflows/$verification" '.head_sha == $h and .head_branch == $b
    and .event == "workflow_dispatch" and .repository.full_name == $r and (.path | startswith($w)) and (.html_url | type == "string")' <<< "$run" > /dev/null 2>&1 \
    || die failed "the verification run $run_id does not test the pushed head $head (the branch may have moved); its result is not used"
  jq -r .html_url <<< "$run"
}

# pull request checks that GitHub holds back for approval are reported as pending
report_approval() { # repo head pr-url
  local runs held
  for _ in $(seq 1 "${NIGHTLY_UPDATE_POLLS:-6}"); do
    runs=$(api_get "repos/$1/actions/runs?head_sha=$2&event=pull_request&per_page=20")
    held=$(jq -r '[.workflow_runs[]? | select(.conclusion == "action_required") | .html_url] | join(" ")' <<< "$runs") || die invalid "GitHub's list of pull request runs is malformed"
    if [ -n "$held" ]; then
      note "**pending**: the pull request's checks wait for a maintainer's approval: $held"
      return 0
    fi
    [ "$(jq -r '[.workflow_runs[]?] | length' <<< "$runs")" -eq 0 ] || return 0
    sleep "${NIGHTLY_UPDATE_SLEEP:-10}"
  done
  note "**pending**: no check of the pull request $3 is visible yet; if none starts, a maintainer approves its workflow runs or runs the verification by hand."
}

case "${1:-}" in
  resolve) shift; cmd_resolve "$@" ;;
  apply) shift; cmd_apply "$@" ;;
  propose) shift; cmd_propose "$@" ;;
  seal) shift; [ $# -eq 1 ] || die failed "Usage: nightly-update.sh seal <title> < body"; seal_body "$1" "$(cat)" ;;
  *) die failed "Usage: nightly-update.sh resolve|apply|propose ..." ;;
esac
