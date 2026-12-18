#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the workflow that proposes the current Keycloak nightly as the pin (keycloak-nightly-update.yml, nightly-update.sh;
# R-CI-21 to R-CI-26, D-335, D-336) with a fake registry, a fake GitHub API and a local Git remote, never with a live service or a push:
# changed and unchanged digests, malformed and failed responses, the match of the image and the artifacts, branch and pull request ownership,
# DCO, head races, dispatch failures, pending approval, blocked permissions, and the workflow's triggers, permissions and merge behavior.
# They need git, jq and python3.
# Usage: test-nightly-update.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
root=$(mktemp -d dev/.generated/test-nightly-update.XXXXXX)
root=$PWD/$root
trap 'rm -rf "$root"' EXIT
export GITHUB_STEP_SUMMARY=$root/summary
update=$PWD/.github/scripts/nightly-update.sh
failures=0

check() {
  if "${@:2}"; then echo "ok   $1"; else echo "FAIL $1" >&2; failures=$((failures + 1)); fi
}

expect_ok() {
  local name=$1 out
  shift
  if out=$("$@" 2>&1); then echo "ok   $name"; else
    echo "FAIL $name: failed: $out" >&2
    failures=$((failures + 1))
  fi
}

expect_fail() {
  local name=$1 pattern=$2 out
  shift 2
  if out=$("$@" 2>&1); then
    echo "FAIL $name: succeeded" >&2
    failures=$((failures + 1))
  elif ! grep -q -E "$pattern" <<< "$out"; then
    echo "FAIL $name: no '$pattern' in: $out" >&2
    failures=$((failures + 1))
  else
    echo "ok   $name"
  fi
}

# --- the fakes: a registry, GitHub's API and the download of artifacts

mkdir "$root/bin"
cat > "$root/bin/skopeo" <<'SH'
#!/usr/bin/env bash
[ ! -e "$FIX/skopeo-fail" ] || { echo "registry unavailable" >&2; exit 1; }
all="$*"
case "$all" in
  "inspect --raw docker://quay.io/keycloak/keycloak:nightly") cat "$FIX/index.json" ;;
  "inspect --config docker://quay.io/keycloak/keycloak@"*) cat "$FIX/config-${all##*@}.json" ;;
  *) echo "unexpected: $*" >&2; exit 2 ;;
esac
SH
cat > "$root/bin/curl" <<'SH'
#!/usr/bin/env bash
out=
args=("$@")
for ((i = 0; i < ${#args[@]}; i++)); do
  case "${args[i]}" in
    -K) cat > /dev/null ;;
    -o) out=${args[i + 1]} ;;
  esac
done
url=${args[${#args[@]} - 1]}
echo "$url" >> "$FIX/curl.log"
emit() { if [ -n "$out" ]; then cat > "$out"; else cat; fi; }
case "$url" in
  */actions/jobs/*/logs) id=${url%/logs}; cat "$FIX/log-${id##*/}.txt" ;;
  *.jar.sha1)
    jar=$FIX/files/$(basename "${url%.sha1}")
    if [ -e "$FIX/sha1-bad" ]; then echo 0000000000000000000000000000000000000000; else sha1sum "$jar" | cut -d' ' -f1; fi ;;
  *.jar) [ -f "$FIX/files/$(basename "$url")" ] || exit 22; cat "$FIX/files/$(basename "$url")" | emit ;;
  *) exit 22 ;;
esac
SH
cat > "$root/bin/gh" <<'SH'
#!/usr/bin/env bash
echo "$*" >> "$FIX/gh.log"
[ "$1" == api ] || exit 2
shift
method=GET path= input=
while [ $# -gt 0 ]; do
  case $1 in
    --method) method=$2; shift 2 ;;
    --input) input=$2; shift 2 ;;
    *) path=$1; shift ;;
  esac
done
body=
[ "$input" != - ] || body=$(cat)
[ ! -e "$FIX/gh-fail" ] || { echo "HTTP 500: server error" >&2; exit 1; }
respond() { if [ -f "$FIX/$1" ]; then cat "$FIX/$1"; else echo "HTTP 404: no $1" >&2; exit 1; fi; }
respond_or() { if [ -f "$FIX/$1" ]; then cat "$FIX/$1"; else echo "$2"; fi; }
tip() { git ls-remote "$REMOTE" refs/heads/automation/keycloak-nightly-pin | cut -f1; }
r=repos/ahus1/switchyard-for-keycloak
# the pull request of the fixture; its head follows the branch, as GitHub's does, unless pr-head-sha fixes it
pr_init() { [ -f "$FIX/pr.json" ] || jq '.[0]' "$FIX/pulls.json" > "$FIX/pr.json"; }
pr_out() {
  local sha; sha=$(tip); [ ! -e "$FIX/pr-head-sha" ] || sha=$(cat "$FIX/pr-head-sha")
  jq --arg s "$sha" '.head.sha = $s | .state //= "open" | .number //= 7' "$FIX/pr.json"
}
# The production caller captures both streams; callback diagnostics need a separate log.
case "$method $path" in
  "GET repos/keycloak-rel/keycloak-rel/actions/runs?head_sha="*) respond src-runs.json ;;
  "GET repos/keycloak-rel/keycloak-rel/actions/runs/"*/jobs*) id=${path#*runs/}; respond "src-jobs-${id%%/*}.json" ;;
  "GET repos/keycloak-rel/keycloak-rel/actions/runs/"*) respond "src-run-${path##*/}.json" ;;
  "GET $r/pulls?"*) [ ! -x "$FIX/on-pulls" ] || "$FIX/on-pulls" >> "$FIX/callback.log" 2>&1; respond_or pulls.json '[]' ;;
  "POST $r/pulls")
    echo "$body" > "$FIX/pr-create.json"
    if [ -e "$FIX/pr-create-fail" ]; then cat "$FIX/pr-create-fail" >&2; exit 1; fi
    jq -n --argjson b "$body" '{number: 7, state: "open", html_url: "https://github.com/ahus1/switchyard-for-keycloak/pull/7", user: {login: "github-actions[bot]"},
      head: {ref: $b.head, repo: {full_name: "ahus1/switchyard-for-keycloak"}}, base: {ref: $b.base}, body: $b.body, title: $b.title, draft: $b.draft}' > "$FIX/pr.json"
    pr_out ;;
  "PATCH $r/pulls/"*)
    jq -c . <<< "$body" >> "$FIX/pr-patch.log"
    pr_init
    jq --argjson b "$body" '. + $b' "$FIX/pr.json" > "$FIX/pr.tmp" && mv "$FIX/pr.tmp" "$FIX/pr.json"
    pr_out ;;
  "GET $r/pulls/7")
    n=$(($(cat "$FIX/get-count" 2> /dev/null || echo 0) + 1)); echo "$n" > "$FIX/get-count"
    pr_init
    [ ! -x "$FIX/on-pr-get" ] || "$FIX/on-pr-get" "$n" >> "$FIX/callback.log" 2>&1
    pr_out ;;
  "GET $r/actions/workflows/keycloak-nightly.yml/runs?"*) respond_or verif-runs.json '{"workflow_runs":[]}' ;;
  "POST $r/actions/workflows/keycloak-nightly.yml/dispatches")
    echo "$body" > "$FIX/dispatch.json"
    if [ -e "$FIX/dispatch-fail" ]; then cat "$FIX/dispatch-fail" >&2; exit 1; fi
    respond_or dispatch-response.json '{"workflow_run_id":99,"html_url":"https://github.com/ahus1/switchyard-for-keycloak/actions/runs/99"}' ;;
  "GET $r/actions/runs/99")
    sha=$(tip); [ ! -e "$FIX/run-head" ] || sha=$(cat "$FIX/run-head")
    jq -n --arg s "$sha" '{head_sha: $s, head_branch: "automation/keycloak-nightly-pin", event: "workflow_dispatch", path: ".github/workflows/keycloak-nightly.yml",
      repository: {full_name: "ahus1/switchyard-for-keycloak"}, html_url: "https://github.com/ahus1/switchyard-for-keycloak/actions/runs/99"}' ;;
  "GET $r/actions/runs?head_sha="*) respond_or pr-runs.json '{"workflow_runs":[]}' ;;
  *) echo "unexpected: $method $path" >&2; exit 2 ;;
esac
SH
chmod +x "$root/bin/"*

# --- fixtures of the registry and the keycloak-rel run

sha() { local i; for i in {1..64}; do : "$i"; printf '%s' "$1"; done; }
amd64=sha256:$(sha a)
arm64=sha256:$(sha b)
revision=$(printf '3%.0s' {1..40})
stamp=20261217.100000
new_providers=999.0.0-$stamp-170
new_private=999.0.0-$stamp-22
new_services=999.0.0-$stamp-514
maven=https://central.sonatype.com/repository/maven-snapshots

upload_lines() { # artifact-path artifact version
  for suffix in .jar .jar.asc -sources.jar -javadoc.jar .pom; do
    echo "2026-12-17T10:20:30.1234567Z [INFO] Uploaded to keycloak-publish: $maven/$1/$2/999.0.0-SNAPSHOT/$2-$3$suffix (17 kB at 17 kB/s)"
  done
}

# mkfix DIR: a registry with one new nightly, its run and its artifacts
mkfix() {
  local d=$1 digest
  mkdir -p "$d/files"
  jq -n --arg a "$amd64" --arg b "$arm64" '{schemaVersion: 2, mediaType: "application/vnd.oci.image.index.v1+json", manifests: [
    {digest: $a, platform: {architecture: "amd64", os: "linux"}}, {digest: $b, platform: {architecture: "arm64", os: "linux"}},
    {digest: ("sha256:" + ("c" * 64)), platform: {architecture: "ppc64le", os: "linux"}},
    {digest: ("sha256:" + ("d" * 64)), platform: {architecture: "unknown", os: "unknown"},
     annotations: {"vnd.docker.reference.type": "attestation-manifest", "vnd.docker.reference.digest": $a}}]}' > "$d/index.json"
  digest=sha256:$(sha256sum "$d/index.json" | cut -d' ' -f1)
  echo "$digest" > "$d/digest"
  local digest_ref
  for digest_ref in "$amd64" "$arm64"; do
    jq -n --arg r "$revision" '{config: {Labels: {version: "999.0.0-SNAPSHOT", "org.opencontainers.image.version": "nightly",
      "org.opencontainers.image.source": "https://github.com/keycloak-rel/keycloak-rel", "org.opencontainers.image.revision": $r}}}' > "$d/config-$digest_ref.json"
  done
  jq -n --arg r "$revision" '{workflow_runs: [{id: 555, name: "Release Nightly", status: "completed", conclusion: "success", head_sha: $r,
    repository: {full_name: "keycloak-rel/keycloak-rel"}}]}' > "$d/src-runs.json"
  jq -n '{jobs: [{id: 1001, name: "Keycloak / release", conclusion: "success"}, {id: 1002, name: "Keycloak Container / release", conclusion: "success"}]}' > "$d/src-jobs-555.json"
  jq -n '{html_url: "https://github.com/keycloak-rel/keycloak-rel/actions/runs/555", created_at: "2026-12-17T09:55:00Z", updated_at: "2026-12-17T11:30:00Z"}' > "$d/src-run-555.json"
  {
    echo "2026-12-17T10:00:00.0Z noise"
    upload_lines org/keycloak/testframework keycloak-test-framework-remote-providers "$new_providers"
    upload_lines org/keycloak keycloak-server-spi-private "$new_private"
    upload_lines org/keycloak keycloak-services "$new_services"
    # a different artifact whose name ends like another, with its own build number
    upload_lines org/keycloak keycloak-model-storage-services 999.0.0-$stamp-519
  } > "$d/log-1001.txt"
  {
    echo "2026-12-17T10:50:00.1Z #46 exporting manifest list $digest done"
    echo "2026-12-17T10:50:10.1Z #46 pushing manifest for quay.io/keycloak/keycloak:nightly@$digest 5.0s done"
  } > "$d/log-1002.txt"
  printf 'PK providers' > "$d/files/keycloak-test-framework-remote-providers-$new_providers.jar"
  printf 'PK private' > "$d/files/keycloak-server-spi-private-$new_private.jar"
  printf 'PK services' > "$d/files/keycloak-services-$new_services.jar"
}

# the pom of the repository, with a chosen pin
write_pom() { # file image providers-version providers-sha private services
  cat > "$1" <<POM
<project>
    <properties>
        <keycloak.latest.version>26.8.2</keycloak.latest.version>
        <!-- the pin -->
        <keycloak.nightly.image.digest>$2</keycloak.nightly.image.digest>
        <keycloak.nightly.platform.amd64.digest>sha256:$(sha 1)</keycloak.nightly.platform.amd64.digest>
        <keycloak.nightly.platform.arm64.digest>sha256:$(sha 2)</keycloak.nightly.platform.arm64.digest>
        <keycloak.nightly.providers.version>$3</keycloak.nightly.providers.version>
        <keycloak.nightly.providers.sha256>$4</keycloak.nightly.providers.sha256>
        <keycloak.nightly.private.version>$5</keycloak.nightly.private.version>
        <keycloak.nightly.services.version>$6</keycloak.nightly.services.version>
        <other.version>1</other.version>
    </properties>
</project>
POM
}
old_index=sha256:$(sha 9)
old_v=999.0.0-20261216.112505
write_pom "$root/old-pom.xml" "$old_index" "$old_v-168" "$(sha 4 | cut -c1-64)" "$old_v-21" "$old_v-513"
sed -i "s/<keycloak.nightly.providers.sha256>.*</<keycloak.nightly.providers.sha256>$(sha 4)</" "$root/old-pom.xml"

# run_resolve FIXDIR POM OUTDIR
run_resolve() {
  rm -f "$1/curl.log" "$1/gh.log"
  FIX=$1 PATH="$root/bin:$PATH" GITHUB_STEP_SUMMARY=$1/summary GH_TOKEN=token "$update" resolve "$2" "$3"
}

base_fix=$root/fix
mkfix "$base_fix"
new_index=$(cat "$base_fix/digest")
fix() { # fix NAME: a copy of the fixture to change
  rm -rf "$root/fix-$1"
  cp -r "$base_fix" "$root/fix-$1"
  echo "$root/fix-$1"
}

# --- changed and unchanged digests

out=$(run_resolve "$base_fix" "$root/old-pom.xml" "$root/out1" 2> "$root/resolve.err" || { cat "$root/resolve.err" >&2; false; })
check "a changed digest is reported with the new index" grep -qx "changed=true" <<< "$out"
check "the output names the digest for the later job" grep -qx "digest=$new_index" <<< "$out"
prop=$root/out1/proposal.properties
check "the proposal has the index, both platforms, the providers JAR, the API and the services artifacts" bash -c "
  grep -qx 'image.digest=$new_index' '$prop' && grep -qx 'platform.amd64=$amd64' '$prop' && grep -qx 'platform.arm64=$arm64' '$prop'
  grep -qx 'providers.version=$new_providers' '$prop' && grep -qx 'private.version=$new_private' '$prop' && grep -qx 'services.version=$new_services' '$prop'
  grep -qx 'providers.sha256=$(sha256sum "$base_fix/files/keycloak-test-framework-remote-providers-$new_providers.jar" | cut -d' ' -f1)' '$prop'"
check "the snapshot build numbers stay independent: no number is taken from another artifact" bash -c "
  [ '$new_providers' != '$new_private' ] && ! grep -q -- '-519' '$prop'"
check "the proposal names the run that built the image and published the artifacts" bash -c "
  grep -qx 'source.run=555' '$prop' && grep -qx 'source.revision=$revision' '$prop'"
check "no model or latest lookup is used: the artifacts are taken from the run's log by their exact versions" bash -c "
  grep -c 'maven-metadata' '$base_fix/curl.log' | grep -qx 0 && grep -q 'keycloak-services-$new_services.jar' '$base_fix/curl.log'"

write_pom "$root/new-pom.xml" "$new_index" "$new_providers" "$(sha 4)" "$new_private" "$new_services"
sed -i "s/platform.amd64.digest>sha256:[0-9a-f]*/platform.amd64.digest>$amd64/; s/platform.arm64.digest>sha256:[0-9a-f]*/platform.arm64.digest>$arm64/" "$root/new-pom.xml"
f=$(fix unchanged)
out=$(run_resolve "$f" "$root/new-pom.xml" "$root/out2" 2> /dev/null)
check "an unchanged digest reports no change" grep -qx "changed=false" <<< "$out"
check "an unchanged digest writes no proposal and looks at no run or artifact" bash -c "[ ! -e '$root/out2/proposal.properties' ] && [ ! -e '$f/curl.log' ] && [ ! -e '$f/gh.log' ]"
check "an unchanged digest is visible in the summary" grep -q "unchanged" "$f/summary"
sed -i "s/platform.arm64.digest>sha256:[0-9a-f]*/platform.arm64.digest>sha256:$(sha 5)/" "$root/new-pom.xml"
expect_fail "the current index with other pinned platform images is invalid" "other platform images" run_resolve "$f" "$root/new-pom.xml" "$root/out2"
sed '/private.version/d' "$root/old-pom.xml" > "$root/bad-pom.xml"
expect_fail "a malformed pin is invalid" "pin in .* cannot be read" run_resolve "$f" "$root/bad-pom.xml" "$root/out2"

# --- malformed and failed registry and GitHub responses

resolve_fail() { # name pattern fixture-dir
  expect_fail "$1" "$2" run_resolve "$3" "$root/old-pom.xml" "$root/outf"
}
f=$(fix registry-down); touch "$f/skopeo-fail"
resolve_fail "a registry that does not answer fails" "did not answer for quay.io" "$f"
f=$(fix not-json); echo 'not json' > "$f/index.json"
resolve_fail "a registry answer that is not JSON is invalid" "not an image index" "$f"
f=$(fix not-index); jq '.mediaType = "application/vnd.oci.image.manifest.v1+json"' "$f/index.json" > "$f/x" && mv "$f/x" "$f/index.json"
resolve_fail "a single image where an index is expected is invalid" "not an image index" "$f"
f=$(fix no-arm); jq '.manifests |= map(select(.platform.architecture != "arm64"))' "$f/index.json" > "$f/x" && mv "$f/x" "$f/index.json"
resolve_fail "an index without an arm64 image is invalid" "no single valid linux/arm64" "$f"
f=$(fix dup-amd); jq '.manifests += [.manifests[0]]' "$f/index.json" > "$f/x" && mv "$f/x" "$f/index.json"
resolve_fail "an index with two amd64 images is invalid" "no single valid linux/amd64" "$f"
f=$(fix bad-digest); jq '.manifests[0].digest = "sha256:xyz"' "$f/index.json" > "$f/x" && mv "$f/x" "$f/index.json"
resolve_fail "a platform digest that is not a digest is invalid" "no single valid linux/amd64" "$f"
f=$(fix github-down); touch "$f/gh-fail"
resolve_fail "a GitHub API failure fails" "did not answer" "$f"
f=$(fix runs-not-json); echo '<html>' > "$f/src-runs.json"
resolve_fail "a GitHub answer that is not JSON is invalid" "is not JSON" "$f"

# --- the image and the artifacts must belong together

f=$(fix no-label); jq 'del(.config.Labels["org.opencontainers.image.revision"])' "$f/config-$amd64.json" > "$f/x" && mv "$f/x" "$f/config-$amd64.json"
resolve_fail "an image without a revision label is invalid" "revision label" "$f"
f=$(fix other-source); jq '.config.Labels["org.opencontainers.image.source"] = "https://github.com/someone/else"' "$f/config-$arm64.json" > "$f/x" && mv "$f/x" "$f/config-$arm64.json"
resolve_fail "an image from another source repository is invalid" "not a nightly of keycloak-rel" "$f"
f=$(fix two-revisions); jq --arg r "$(printf '4%.0s' {1..40})" '.config.Labels["org.opencontainers.image.revision"] = $r' "$f/config-$arm64.json" > "$f/x" && mv "$f/x" "$f/config-$arm64.json"
resolve_fail "platform images of different revisions are invalid" "different revisions" "$f"
f=$(fix no-run); echo '{"workflow_runs":[]}' > "$f/src-runs.json"
resolve_fail "a revision without a run is invalid" "no single successful" "$f"
f=$(fix failed-run); jq '.workflow_runs[0].conclusion = "failure"' "$f/src-runs.json" > "$f/x" && mv "$f/x" "$f/src-runs.json"
resolve_fail "a failed run is not used" "no single successful" "$f"
f=$(fix other-workflow); jq '.workflow_runs[0].name = "CI"' "$f/src-runs.json" > "$f/x" && mv "$f/x" "$f/src-runs.json"
resolve_fail "a run of another workflow is not used" "no single successful" "$f"
f=$(fix other-index); sed -i "s/$new_index/sha256:$(sha 7)/g" "$f/log-1002.txt"
resolve_fail "a run that pushed another index does not match the image" "no single successful" "$f"
f=$(fix push-missing); sed -i '/pushing manifest/d' "$f/log-1002.txt"
resolve_fail "a run whose log does not show the push does not match" "no single successful" "$f"
f=$(fix two-runs); jq '.workflow_runs += [.workflow_runs[0] | .id = 556]' "$f/src-runs.json" > "$f/x" && mv "$f/x" "$f/src-runs.json"
cp "$f/src-jobs-555.json" "$f/src-jobs-556.json"; cp "$f/src-run-555.json" "$f/src-run-556.json"
resolve_fail "two runs that pushed the index are ambiguous" "found: 555 556" "$f"
f=$(fix no-container-job); jq '.jobs |= map(select(.name != "Keycloak Container / release"))' "$f/src-jobs-555.json" > "$f/x" && mv "$f/x" "$f/src-jobs-555.json"
resolve_fail "a run without the container job does not match" "no single successful" "$f"
f=$(fix log-gone); rm "$f/log-1002.txt"
resolve_fail "an unreadable log fails" "could not be read" "$f"
f=$(fix no-services); sed -i '/keycloak-services\/999/d' "$f/log-1001.txt"
resolve_fail "a run that did not publish the services artifact is invalid" "single published keycloak-services" "$f"
f=$(fix two-builds); upload_lines org/keycloak keycloak-services keycloak-services 999.0.0-$stamp-515 >> /dev/null; upload_lines org/keycloak keycloak-services "999.0.0-$stamp-515" >> "$f/log-1001.txt"
resolve_fail "two published builds of one artifact are ambiguous" "single published keycloak-services" "$f"
f=$(fix other-stamp); sed -i "s/keycloak-server-spi-private-999.0.0-$stamp-22/keycloak-server-spi-private-999.0.0-20261217.100001-22/g" "$f/log-1001.txt"
resolve_fail "artifacts from different snapshot timestamps are not combined" "different snapshot timestamps" "$f"
f=$(fix late-run); jq '.created_at = "2026-12-17T09:20:00Z" | .updated_at = "2026-12-17T09:30:00Z"' "$f/src-run-555.json" > "$f/x" && mv "$f/x" "$f/src-run-555.json"
resolve_fail "artifacts published outside the run are not used" "outside the run" "$f"
f=$(fix not-a-jar); echo html > "$f/files/keycloak-test-framework-remote-providers-$new_providers.jar"
resolve_fail "a download that is not a JAR is invalid" "is not a JAR" "$f"
f=$(fix sha1); touch "$f/sha1-bad"
resolve_fail "a JAR that does not match its published SHA-1 is invalid" "SHA-1" "$f"
f=$(fix missing-jar); rm "$f/files/keycloak-services-$new_services.jar"
resolve_fail "a missing artifact fails the download" "could not be downloaded" "$f"

# --- the pin edit

cp "$root/old-pom.xml" "$root/apply-pom.xml"
expect_ok "the proposal is applied" "$update" apply "$root/apply-pom.xml" "$prop"
check "only the pin lines change" bash -c "[ \"\$(diff '$root/old-pom.xml' '$root/apply-pom.xml' | grep -c '^>')\" = 7 ] && diff '$root/old-pom.xml' '$root/apply-pom.xml' | grep '^>' | grep -vc 'keycloak.nightly' | grep -qx 0"
check "the new pin reads back as the proposal" bash -c "'$PWD/.github/scripts/nightly-pin.sh' read '$root/apply-pom.xml' | grep -qx 'services.version=$new_services'"
sed 's/^image.digest=.*/image.digest=sha256:xyz/' "$prop" > "$root/bad.properties"
cp "$root/old-pom.xml" "$root/apply-pom2.xml"
expect_fail "a malformed proposal fails" "malformed" "$update" apply "$root/apply-pom2.xml" "$root/bad.properties"
check "a malformed proposal changes nothing" cmp -s "$root/old-pom.xml" "$root/apply-pom2.xml"
grep -v '^services.version=' "$prop" > "$root/short.properties"
expect_fail "a proposal without a value fails" "no single services.version" "$update" apply "$root/apply-pom2.xml" "$root/short.properties"
check "an incomplete proposal changes nothing" cmp -s "$root/old-pom.xml" "$root/apply-pom2.xml"
check "invalid proposals report to the fixture summary" grep -q 'no single services.version' "$GITHUB_STEP_SUMMARY"

# --- the branch, the pull request and the dispatch

branch=automation/keycloak-nightly-pin
repo=ahus1/switchyard-for-keycloak
bot='41898282+github-actions[bot]@users.noreply.github.com'
git_in() { git -C "$1" -c user.name=test -c user.email=test@example.org "${@:2}"; }

# mkgit DIR: a remote and a checkout of main with the old pin
mkgit() {
  mkdir -p "$1"
  git init -q --bare -b main "$1/remote.git"
  git clone -q "$1/remote.git" "$1/work" 2> /dev/null
  write_pom "$1/work/pom.xml" "$old_index" "$old_v-168" "$(sha 4)" "$old_v-21" "$old_v-513"
  echo hello > "$1/work/README.md"
  mkdir -p "$1/work/.github"
  cp "$PWD/.github/pull_request_template.md" "$1/work/.github/pull_request_template.md"
  git_in "$1/work" add -A
  git_in "$1/work" commit -q -s -m "main"
  git_in "$1/work" push -q origin main 2> /dev/null
}

# the environment of one propose run; $G is the repository fixture, $F the API fixture
run_propose() { # extra args: the proposal and digest default to the first new nightly
  local result=0
  (cd "$G/work" && rm -f "$F/summary" "$F/output" "$F/callback.log" \
    && FIX=$F REMOTE=$G/remote.git PATH="$root/bin:$PATH" GITHUB_REPOSITORY=$repo GITHUB_REF=${REF:-refs/heads/main} NIGHTLY_UPDATE_BASE=main \
      NIGHTLY_UPDATE_SLEEP=0 NIGHTLY_UPDATE_POLLS=2 GITHUB_STEP_SUMMARY=$F/summary GITHUB_OUTPUT=$F/output \
      "$update" propose "${PROPOSAL:-$prop}" "${DIGEST:-$new_index}" https://example.org/update-run) || result=$?
  [ ! -f "$F/callback.log" ] || cat "$F/callback.log" >&2
  return "$result"
}
remote_tip() { git --git-dir="$G/remote.git" rev-parse --verify -q "refs/heads/$branch"; }
set_pulls() { # head-sha [login] [raw-body] [title]: without a body, the pull request is sealed as the workflow writes it
  rm -f "$F/pr.json" "$F/get-count"
  local title=${4:-Update the pinned Keycloak nightly to sha256:aaaaaaaaaaaa} text=${3:-} first
  first=$(sed -n 1p "$PWD/.github/pull_request_template.md")
  if [ -z "$text" ]; then
    text=$(printf '%s\n<!-- keycloak-nightly-update -->\nbody\n' "$first" | "$update" seal "$title")
  fi
  jq -n --arg s "$1" --arg l "${2:-github-actions[bot]}" --arg b "$text" --arg t "$title" --arg r "$repo" --arg br "$branch" '[{number: 7, title: $t, html_url: "https://github.com/ahus1/switchyard-for-keycloak/pull/7", user: {login: $l},
    head: {sha: $s, ref: $br, repo: {full_name: $r}}, base: {ref: "main"}, body: $b}]' > "$F/pulls.json"
}
newer_proposal() { # a later nightly for the same branch
  sed "s/$new_index/sha256:$(sha 6)/; s/$new_services/999.0.0-20261218.100000-600/; s/run=555/run=556/" "$prop" > "$root/newer.properties"
}
setup() { # setup NAME: a fresh repository and API fixture
  G=$root/git-$1
  mkgit "$G"
  F=$(fix "api-$1")
  rm -f "$F/pulls.json"
}

# creation of the update
setup create
expect_ok "a changed digest creates the branch and the pull request" run_propose
head=$(remote_tip)
check "the branch has one commit on top of main" bash -c "[ \"\$(git --git-dir='$G/remote.git' rev-list --count main..$branch)\" = 1 ]"
check "the commit changes only pom.xml and only the pin lines" bash -c "
  [ \"\$(git --git-dir='$G/remote.git' diff --name-only main $branch)\" = pom.xml ]
  git --git-dir='$G/remote.git' diff -U0 main $branch -- pom.xml | grep '^[-+] ' | grep -vc 'keycloak.nightly' | grep -qx 0"
check "the commit is the bot's and shows the new digest" bash -c "
  [ \"\$(git --git-dir='$G/remote.git' log -1 --format=%ae $branch)\" = '$bot' ] && git --git-dir='$G/remote.git' log -1 --format=%s $branch | grep -q 'Update the pinned Keycloak nightly to sha256:'"
check "the commit is signed off for the DCO check" bash -c "cd '$G/work' && git fetch -q origin && '$PWD/.github/scripts/dco.sh' origin/main origin/$branch && git log -1 --format=%B origin/$branch | grep -q ^Signed-off-by:"
check "the pull request is created for this repository's branch against main" bash -c "
  jq -e '.head == \"$branch\" and .base == \"main\" and (.body | split(\"\\n\")[1] == \"<!-- keycloak-nightly-update -->\")' '$F/pr-create.json'"
check "the pull request is created as a draft and its body tells the maintainer to mark it ready" bash -c "
  jq -e '.draft == true' '$F/pr-create.json' && jq -r .body '$F/pr-create.json' | grep -q 'Mark this draft pull request ready for review'"
check "the pull request body names the old and new digest, the run and the maintainer steps" bash -c "
  jq -r .body '$F/pr-create.json' > '$F/body.md'; grep -q '$old_index' '$F/body.md' && grep -q '$new_index' '$F/body.md' && grep -q 'actions/runs/555' '$F/body.md' && grep -q 'Merge only when' '$F/body.md'"
check "the verification is dispatched on the branch for the pushed head and digest, with run details requested" bash -c "
  jq -e '. == {\"ref\":\"$branch\",\"inputs\":{\"head\":\"$head\",\"digest\":\"$new_index\"},\"return_run_details\":true}' '$F/dispatch.json'"
check "the pull request then shows the verification run" bash -c "tail -1 '$F/pr-patch.log' | jq -r .body | grep -q 'actions/runs/99'"
check "the summary reports the pending maintainer merge" grep -q "pending" "$F/summary"
check "the outputs name the pull request, head and run" bash -c "grep -qx 'head=$head' '$F/output' && grep -q 'pull-request=.*pull/7' '$F/output' && grep -q 'run=.*runs/99' '$F/output'"
check "the workflow never merges, enables auto-merge or force-pushes" bash -c "! grep -iE 'merge|auto[-_]merge' '$F/gh.log' && ! grep -E 'git push' '$update' | grep -qE ' -f|force|\\+'"

# the body follows the pull request template and tells the truth about its checkboxes
printf 'Spec: .spec/specs/030-event-type-compatibility/spec.md %s\n' "$(sed -n 's/^Spec: //p' "$PWD/.github/pull_request_template.md")" > "$root/spec-line"
check "the body keeps the template's comment first, then the marker, the spec path with the template's own comment, the no-issue statement and both checklist items" bash -c "
  jq -r .body '$F/pr-create.json' > '$F/body.md'
  [ \"\$(sed -n 1p '$F/body.md')\" = \"\$(sed -n 1p '$PWD/.github/pull_request_template.md')\" ] && [ \"\$(sed -n 2p '$F/body.md')\" = '<!-- keycloak-nightly-update -->' ]
  grep -qxFf '$root/spec-line' '$F/body.md' && grep -q '^No issue is linked: ' '$F/body.md' && ! grep -q '^Closes #' '$F/body.md'
  grep -q '^- \[ \] The change needs a line in the coming release notes.* Not needed: ' '$F/body.md'
  grep -q '^- \[x\] Each commit is signed off (\`git commit -s\`)\.' '$F/body.md'"
check "the pin evidence follows the template" bash -c "awk '/^- \[x\] Each commit/ {t=1} /^## Pinned Keycloak nightly/ && t {e=1} END {exit !e}' '$F/body.md'"
check "the final body, with the run link, still follows the template" bash -c "jq -rs '.[-1].body' '$F/pr-patch.log' | { read -r first; read -r second; [ \"\$second\" = '<!-- keycloak-nightly-update -->' ] && grep -q '^- \[x\] Each commit' ; }"
# the same nightly again, a later nightly, and the pending approval
set_pulls "$head"
printf '{"workflow_runs":[{"status":"in_progress","conclusion":null,"head_sha":"%s","head_branch":"%s","event":"workflow_dispatch","path":".github/workflows/keycloak-nightly.yml@refs/heads/%s","repository":{"full_name":"%s"},"html_url":"https://github.com/%s/actions/runs/99"}]}' "$head" "$branch" "$branch" "$repo" "$repo" > "$F/verif-runs.json"
printf '{"workflow_runs":[{"conclusion":"action_required","html_url":"https://github.com/%s/actions/runs/50"}]}' "$repo" > "$F/pr-runs.json"
rm -f "$F/gh.log" "$F/dispatch.json" "$F/pr-create.json"
expect_ok "the same nightly again is idempotent" run_propose
check "it pushes no new commit and creates no second pull request" bash -c "[ \"\$(git --git-dir='$G/remote.git' rev-parse $branch)\" = '$head' ] && [ ! -e '$F/pr-create.json' ]"
check "it does not dispatch again for a head whose run is live" test ! -e "$F/dispatch.json"
check "a pull request check that waits for approval is reported as pending" grep -q "wait for a maintainer's approval" "$F/summary"

newer_proposal
newer_digest=sha256:$(sha 6)
rm -f "$F/pr-runs.json" "$F/verif-runs.json" "$F/dispatch.json" "$F/pr.json" "$F/get-count"
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_ok "a later nightly adds a commit to the owned branch" run_propose
head2=$(remote_tip)
check "the later commit fast-forwards the branch without rewriting it" bash -c "[ \"\$(git --git-dir='$G/remote.git' rev-list --count main..$branch)\" = 2 ] && git --git-dir='$G/remote.git' merge-base --is-ancestor '$head' '$head2'"
check "the pull request is updated, not recreated" bash -c "[ ! -e '$F/pr-create.json' ] && grep -q '$newer_digest' '$F/pr-patch.log'"
check "the later head is verified" bash -c "jq -e '.inputs.head == \"$head2\"' '$F/dispatch.json'"
check "the later commit is signed off" bash -c "cd '$G/work' && git fetch -q origin && git log -1 --format=%B origin/$branch | grep -q ^Signed-off-by:"

setup template-gone
git_in "$G/work" rm -q .github/pull_request_template.md && git_in "$G/work" commit -q -s -m "no template" && git_in "$G/work" push -q origin main 2> /dev/null
expect_fail "a base without the template fails instead of using another body" "pull_request_template" run_propose
check "nothing is pushed without the template" test -z "$(remote_tip)"
setup template-changed
sed -i 's/^Closes #$/Fixes #/' "$G/work/.github/pull_request_template.md" && git_in "$G/work" commit -q -s -am "template" && git_in "$G/work" push -q origin main 2> /dev/null
expect_fail "a template that no longer has the filled lines fails" "no longer has the lines" run_propose

# races on the pull request: every mutation and the dispatch revalidate repository, branch, head and body
hook() { # NAME COUNT COMMAND: runs COMMAND at the COUNTth read of the pull request
  # shellcheck disable=SC2016 # the script written is meant to expand $1 itself
  printf '#!/usr/bin/env bash\n[ "$1" = %s ] || exit 0\necho "fixture callback diagnostic"\n%s\n' "$2" "$3" > "$F/on-pr-get"
  chmod +x "$F/on-pr-get"
}
setup race-body-before-patch
run_propose > /dev/null 2>&1
b1=$(remote_tip)
set_pulls "$b1"
rm -f "$F/pr.json" "$F/get-count" "$F/pr-patch.log" "$F/dispatch.json"
hook x 1 "jq '.body = \"a human rewrote this\"' '$F/pr.json' > '$F/pr.tmp' && mv '$F/pr.tmp' '$F/pr.json'"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a body changed by a human before the update is not overwritten" "no longer this workflow's open pull request" run_propose
check "no pull request update and no dispatch follow" bash -c "[ ! -e '$F/pr-patch.log' ] && [ ! -e '$F/dispatch.json' ]"
setup race-body-before-dispatch
hook x 1 "jq '.body = \"a human rewrote this\"' '$F/pr.json' > '$F/pr.tmp' && mv '$F/pr.tmp' '$F/pr.json'"
expect_fail "a body changed by a human before the dispatch stops the run" "no longer this workflow's open pull request" run_propose
check "nothing is dispatched after the change" test ! -e "$F/dispatch.json"
setup race-body-after-dispatch
hook x 2 "jq '.body = \"a human rewrote this\"' '$F/pr.json' > '$F/pr.tmp' && mv '$F/pr.tmp' '$F/pr.json'"
expect_fail "a body changed by a human after the dispatch is not patched over" "no longer this workflow's open pull request" run_propose
check "the run link is not written into the human's body" test ! -s "$F/pr-patch.log"
setup race-closed
hook x 1 "jq '.state = \"closed\"' '$F/pr.json' > '$F/pr.tmp' && mv '$F/pr.tmp' '$F/pr.json'"
expect_fail "a pull request closed meanwhile is not dispatched for" "no longer this workflow's open pull request" run_propose
check "nothing is dispatched for a closed pull request" test ! -e "$F/dispatch.json"
setup race-head
hook x 1 "git -C '$G/work' switch -q -c late-human && echo late > '$G/work/LATE.md' && git -C '$G/work' add -A && git -C '$G/work' -c user.name=h -c user.email=h@example.org commit -q -s -m late && git -C '$G/work' push -q origin late-human:$branch"
expect_fail "a branch moved after the pull request was opened is not dispatched for" "no longer this workflow's open pull request|moved" run_propose
check "nothing is dispatched for the moved branch" test ! -e "$F/dispatch.json"
check "callback diagnostics are retained outside the API response" grep -qx "fixture callback diagnostic" "$F/callback.log"
setup race-repo
hook x 1 "jq '.head.repo.full_name = \"someone/fork\"' '$F/pr.json' > '$F/pr.tmp' && mv '$F/pr.tmp' '$F/pr.json'"
expect_fail "a pull request from another repository is not used" "no longer this workflow's open pull request" run_propose

# a reused run must itself match the repository, branch, head, workflow and event
setup reuse
run_propose > /dev/null 2>&1
head=$(remote_tip)
set_pulls "$head"
rm -f "$F/pr.json" "$F/dispatch.json"
for variant in '.head_branch = "other"' '.event = "push"' '.path = ".github/workflows/ci.yml@refs/heads/main"' '.repository.full_name = "someone/fork"'; do
  jq -n --arg h "$head" "{workflow_runs: [{status: \"in_progress\", conclusion: null, head_sha: \$h, head_branch: \"$branch\", event: \"workflow_dispatch\",
    path: \".github/workflows/keycloak-nightly.yml@refs/heads/$branch\", repository: {full_name: \"$repo\"}, html_url: \"https://github.com/$repo/actions/runs/77\"} | $variant]}" > "$F/verif-runs.json"
  rm -f "$F/dispatch.json" "$F/pr.json" "$F/get-count"
  expect_ok "a run that differs by $variant is not reused" run_propose
  check "a new verification is dispatched instead" test -e "$F/dispatch.json"
done
jq -n --arg h "$head" "{workflow_runs: [{status: \"in_progress\", conclusion: null, head_sha: \$h, head_branch: \"$branch\", event: \"workflow_dispatch\",
  path: \".github/workflows/keycloak-nightly.yml@refs/heads/$branch\", repository: {full_name: \"$repo\"}, html_url: \"https://github.com/$repo/actions/runs/77\"}]}" > "$F/verif-runs.json"
rm -f "$F/dispatch.json" "$F/pr.json" "$F/get-count"
expect_ok "a matching live run is reused" run_propose
check "nothing is dispatched for a matching live run" test ! -e "$F/dispatch.json"
check "the summary says that the verification is dispatched and its result unknown, not passed" bash -c "grep -q 'does not wait for it' '$F/summary' && ! grep -qi 'verified\|passed' '$F/summary'"

# a branch that is behind main or already merged
setup behind
run_propose > /dev/null 2>&1
b1=$(remote_tip)
git_in "$G/work" switch -q main
echo more >> "$G/work/README.md"
git_in "$G/work" commit -q -s -am "unrelated" && git_in "$G/work" push -q origin main 2> /dev/null
set_pulls "$b1"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_ok "a branch behind main gets the base merged without rewriting it" run_propose
check "the new head contains the old branch head and main" bash -c "
  git --git-dir='$G/remote.git' merge-base --is-ancestor '$b1' $branch && git --git-dir='$G/remote.git' merge-base --is-ancestor main $branch"
check "the merge commit is the bot's and signed off" bash -c "
  git --git-dir='$G/remote.git' log -3 --format='%ae %s' $branch | grep -q 'Merge main into' && git --git-dir='$G/remote.git' log --merges -1 --format=%B $branch | grep -q '^Signed-off-by:'"
setup merged
run_propose > /dev/null 2>&1
git -C "$G/work" fetch -q origin
git_in "$G/work" switch -q main
git_in "$G/work" merge -q --no-edit "origin/$branch" 2> /dev/null
git_in "$G/work" push -q origin main 2> /dev/null
rm -f "$F/pulls.json" "$F/pr-create.json"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_ok "a branch that main already merged is continued on top of main" run_propose
check "the merged branch is fast-forwarded to a descendant of main, and a new pull request is created" bash -c "
  git --git-dir='$G/remote.git' merge-base --is-ancestor main $branch && [ \"\$(git --git-dir='$G/remote.git' rev-parse $branch)\" != \"\$(git --git-dir='$G/remote.git' rev-parse main)\" ] && [ -e '$F/pr-create.json' ]"
setup conflict
run_propose > /dev/null 2>&1
b1=$(remote_tip)
git_in "$G/work" switch -q main
sed -i 's|<keycloak.nightly.services.version>.*<|<keycloak.nightly.services.version>999.0.0-20261201.000000-1<|' "$G/work/pom.xml"
git_in "$G/work" commit -q -s -am "someone edits the pin on main" && git_in "$G/work" push -q origin main 2> /dev/null
set_pulls "$b1"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a conflict with main is reported and nothing is pushed" "cannot be merged" run_propose
check "the branch is unchanged after a conflict" test "$(remote_tip)" = "$b1"

# no change, and the base already pinning the proposal
setup nochange
write_pom "$G/work/pom.xml" "$new_index" "$new_providers" "$(sha 4)" "$new_private" "$new_services"
git_in "$G/work" commit -q -s -am "the pin is already the proposal" && git_in "$G/work" push -q origin main 2> /dev/null
expect_ok "a base that already pins the digest needs no pull request" run_propose
check "nothing is pushed, created or dispatched" bash -c "! remote=\$(git --git-dir='$G/remote.git' rev-parse $branch 2> /dev/null) && [ ! -e '$F/pr-create.json' ] && [ ! -e '$F/dispatch.json' ]"
check "the summary reports it as unchanged" grep -q "unchanged" "$F/summary"

# ownership: human work is never overwritten
setup human
run_propose > /dev/null 2>&1
b1=$(remote_tip)
git_in "$G/work" switch -q -c fix "$b1"
echo human > "$G/work/NOTES.md"
git_in "$G/work" add -A && git_in "$G/work" commit -q -s -m "a maintainer fixes something"
git_in "$G/work" push -q origin "fix:$branch" 2> /dev/null
b2=$(remote_tip)
set_pulls "$b2"
newer_proposal
rm -f "$F/dispatch.json"
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a branch with a maintainer's commit is left alone" "did not make" run_propose
check "the maintainer's work is untouched and nothing is dispatched" bash -c "[ \"\$(git --git-dir='$G/remote.git' rev-parse $branch)\" = '$b2' ] && [ ! -e '$F/dispatch.json' ]"
setup botfile
run_propose > /dev/null 2>&1
b1=$(remote_tip)
git_in "$G/work" switch -q -c fix "$b1"
echo extra > "$G/work/NOTES.md"
git_in "$G/work" add -A && git -C "$G/work" -c user.name='github-actions[bot]' -c user.email="$bot" commit -q -s -m "Update the pinned Keycloak nightly to something"
git_in "$G/work" push -q origin "fix:$branch" 2> /dev/null
b2=$(remote_tip)
set_pulls "$b2"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a branch whose bot commit changes more than pom.xml is left alone" "changes more than pom.xml" run_propose
setup botpom
run_propose > /dev/null 2>&1
b1=$(remote_tip)
git_in "$G/work" switch -q -c fix "$b1"
sed -i 's|<other.version>1<|<other.version>2<|' "$G/work/pom.xml"
git -C "$G/work" -c user.name='github-actions[bot]' -c user.email="$bot" commit -q -s -am "Update the pinned Keycloak nightly to something"
git_in "$G/work" push -q origin "fix:$branch" 2> /dev/null
set_pulls "$(remote_tip)"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a branch whose bot commit changes more than the pin is left alone" "more than the pin" run_propose
for case in "login:someone" "body:a human rewrote the description"; do
  setup "pr-${case%%:*}"
  run_propose > /dev/null
  b1=$(remote_tip)
  if [ "${case%%:*}" == login ]; then set_pulls "$b1" someone; else set_pulls "$b1" github-actions[bot] "${case#*:}"; fi
  newer_proposal
  PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a pull request with another ${case%%:*} is left alone" "not this workflow's" run_propose
  check "the branch stays where it was" test "$(remote_tip)" = "$b1"
done
# edits made by a person before this run reads the pull request are refused; the seal is no lock against a later race
for case in "text" "title" "unsealed"; do
  setup "pre-edit-$case"
  run_propose > /dev/null 2>&1
  b1=$(remote_tip)
  title="Update the pinned Keycloak nightly to sha256:aaaaaaaaaaaa"
  first=$(sed -n 1p "$PWD/.github/pull_request_template.md")
  case "$case" in
    text) set_pulls "$b1" github-actions[bot] "$(printf '%s\n<!-- keycloak-nightly-update -->\nbody\n' "$first" | "$update" seal "$title" | sed '$ s/$/ and a human note/')" ;;
    title) set_pulls "$b1" github-actions[bot] "" "A person's better title"
           jq --arg b "$(printf '%s\n<!-- keycloak-nightly-update -->\nbody\n' "$first" | "$update" seal "$title")" '.[0].body = $b' "$F/pulls.json" > "$F/p.tmp" && mv "$F/p.tmp" "$F/pulls.json" ;;
    unsealed) set_pulls "$b1" github-actions[bot] "$(printf '%s\n<!-- keycloak-nightly-update -->\nbody\n' "$first")" ;;
  esac
  rm -f "$F/pr-patch.log" "$F/dispatch.json" "$F/pr-create.json"
  newer_proposal
  PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a pull request whose $case a person edited before the run is refused" "edited by a person" run_propose
  check "nothing is pushed, patched or dispatched after the $case edit" bash -c "[ \"\$(git --git-dir='$G/remote.git' rev-parse $branch)\" = '$b1' ] && [ ! -e '$F/pr-patch.log' ] && [ ! -e '$F/dispatch.json' ]"
done
setup two-prs
run_propose > /dev/null 2>&1
b1=$(remote_tip)
set_pulls "$b1"
jq '. + .' "$F/pulls.json" > "$F/x" && mv "$F/x" "$F/pulls.json"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "two open pull requests for the branch are refused" "more than one open" run_propose
setup pr-stale
run_propose > /dev/null 2>&1
b1=$(remote_tip)
set_pulls "$(sha e | cut -c1-40)"
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a pull request head that differs from the fetched branch is a head race" "head of the pull request changed" run_propose

# head races: a push between the checks and ours is rejected, never forced
setup race
run_propose > /dev/null 2>&1
b1=$(remote_tip)
set_pulls "$b1"
git_in "$G/work" switch -q -c human "$b1"
echo late > "$G/work/LATE.md"
git_in "$G/work" add -A && git_in "$G/work" commit -q -s -m "a late human commit"
cat > "$F/on-pulls" <<SH
#!/usr/bin/env bash
git -C "$G/work" push -q origin human:$branch 2> /dev/null
SH
chmod +x "$F/on-pulls"
late=$(git -C "$G/work" rev-parse human)
newer_proposal
PROPOSAL=$root/newer.properties DIGEST=$newer_digest expect_fail "a human push after the fetch makes our push fail instead of overwriting it" "rejected" run_propose
check "the late human commit is still the branch head" test "$(remote_tip)" = "$late"
setup race-run
printf '%s' "$(printf '5%.0s' {1..40})" > "$F/run-head"
expect_fail "a verification run for another head is not counted" "does not test the pushed head" run_propose
check "the pull request is not told that the other head was verified" bash -c "! grep -q 'actions/runs/99' '$F/pr-patch.log' 2> /dev/null"

# failures and permissions
setup nopr
echo "GitHub Actions is not permitted to create or approve pull requests. (HTTP 403)" > "$F/pr-create-fail"
expect_fail "a refused pull request is reported as blocked with the action needed" "blocked.*Allow GitHub Actions to create and approve pull requests" run_propose
check "a refused pull request does not dispatch or claim success" bash -c "[ ! -e '$F/dispatch.json' ] && grep -q blocked '$F/summary' && ! grep -q pending '$F/summary'"
setup nodispatch
echo "HTTP 403: Resource not accessible by integration" > "$F/dispatch-fail"
expect_fail "a dispatch the token may not make is reported as blocked" "blocked" run_propose
check "the pull request exists and the failed dispatch is in the summary" bash -c "[ -e '$F/pr-create.json' ] && grep -q 'blocked' '$F/summary'"
setup dispatch500
echo "HTTP 500: server error" > "$F/dispatch-fail"
expect_fail "a failed dispatch fails the run" "rejected" run_propose
setup badresponse
echo '{}' > "$F/dispatch-response.json"
expect_fail "a dispatch answer without a run ID fails" "did not return the ID" run_propose
setup push-denied
cat > "$G/remote.git/hooks/pre-receive" <<'SH'
#!/bin/sh
echo "remote: Permission to push is denied" >&2
exit 1
SH
chmod +x "$G/remote.git/hooks/pre-receive"
expect_fail "a push the token may not make is reported as blocked" "blocked" run_propose
check "nothing is created after a denied push" test ! -e "$F/pr-create.json"
setup wrong-head
echo 'sha' > "$F/pr-head-sha"
expect_fail "a pull request whose head is not the pushed commit fails" "does not show the pushed head" run_propose
setup api-down
touch "$F/gh-fail"
expect_fail "a GitHub API failure before any write fails closed" "did not answer" run_propose
check "no branch is pushed when the API fails" test -z "$(remote_tip || true)"

# the call's own guards
setup guards
REF=refs/heads/test expect_fail "a run from another branch refuses to write" "default branch main" run_propose
check "nothing is pushed from another branch" test -z "$(remote_tip || true)"
DIGEST=sha256:$(sha 8) expect_fail "a proposal for another digest than the resolved one fails" "not for the resolved index" run_propose
echo dirty >> "$G/work/README.md"
expect_fail "a checkout with uncommitted changes fails" "uncommitted" run_propose
git -C "$G/work" checkout -q README.md
grep -v '^source.run=' "$prop" > "$root/no-source.properties"
PROPOSAL=$root/no-source.properties expect_fail "a proposal without its source run fails" "no single source.run" run_propose

# pull request approval and visibility
setup visibility
expect_ok "a pull request without visible checks is pending, not failed" run_propose
check "the missing checks are reported as pending" grep -q "no check of the pull request" "$F/summary"
check "the maintainer-merge fallback is stated in the summary" grep -q "does not merge, enable auto-merge or bypass" "$F/summary"

# --- the workflow, read as text

check "the workflow runs daily and by hand only, writes only in one job, and never runs a pull request's code" python3 - <<'PY'
import re
text = open(".github/workflows/keycloak-nightly-update.yml").read()
head, _, body = text.partition("\njobs:\n")
assert re.search(r"^  schedule:\n    - cron: '[0-9 *]+'$", head, re.M), "no daily schedule"
assert "workflow_dispatch:" in head
assert not re.search(r"pull_request|workflow_run|issue_comment|push:", re.sub(r"#.*", "", head.split("on:")[1].split("permissions:")[0])), "a trigger runs on pull requests"
assert re.search(r"^permissions: \{\}$", head, re.M), "the default must be no permission"
assert re.search(r"group: keycloak-nightly-update\n  cancel-in-progress: false", head)
parts = re.split(r"^  ([a-z-]+):$", body, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
assert set(jobs) == {"resolve", "propose"}, sorted(jobs)
perms = {n: re.search(r"permissions:\n((?:      .*\n)+)", j).group(1) for n, j in jobs.items()}
def granted(text): return dict(re.findall(r"^      ([a-z-]+): (read|write)$", text, re.M))
assert granted(perms["resolve"]) == {"contents": "read"}, "the resolving job must be read-only"
assert granted(perms["propose"]) == {"contents": "write", "pull-requests": "write", "actions": "write"}, granted(perms["propose"])
assert "needs: resolve" in jobs["propose"] and "needs.resolve.outputs.changed == 'true'" in jobs["propose"]
assert "github.ref == format('refs/heads/{0}', github.event.repository.default_branch)" in jobs["propose"], "the write job must run only from the default branch"
assert "ref: ${{ github.event.repository.default_branch }}" in jobs["propose"], "the write job must check out the default branch"
assert not re.search(r"pull_request|github\.head_ref|event\.pull_request", body), "a job reads a pull request"
for name, job in jobs.items():
    assert job.count("uses: actions/checkout@") == job.count("persist-credentials: false") >= 1, f"{name} persists credentials"
    for action in re.findall(r"uses: ([^\s]+)", job):
        assert re.fullmatch(r"[\w./-]+@[0-9a-f]{40}", action), f"{name} does not pin {action}"
assert not re.search(r"secrets\.|PERSONAL|_PAT|private[_-]key|environment:|registry|quay|docker login", body, re.I), "a credential other than GITHUB_TOKEN"
assert body.count("GH_TOKEN: ${{ github.token }}") == 2 and "github.token" not in body.replace("GH_TOKEN: ${{ github.token }}", "")
assert "nightly-update.sh resolve" in jobs["resolve"] and "nightly-update.sh propose" in jobs["propose"]
assert not re.search(r"mvnw|mvn |gh pr merge|--auto|auto-merge|git push|--force", re.sub(r"#.*", "", body)), "the workflow merges, builds or pushes by itself"
assert "issues" not in body, "the workflow must not write issues"
PY

check "the update script does not merge, auto-merge, force, change settings or use another credential" bash -c "
  ! grep -vE '^ *#' '$update' | grep -qE 'pr merge|enable_auto_merge|auto_merge|\"merge\"|--force|--force-with-lease|branches/.*/protection|actions/permissions|secrets|\\bPAT\\b'"
check "the script uses no indirect parameter expansion, which this environment prohibits" bash -c "! grep -F '\${!' '$update'"
check "the script pushes only the one branch, by a plain push" bash -c "grep -c 'git push' '$update' | grep -qx 1 && grep 'git push' '$update' | grep -q 'refs/heads/\$branch'"

if [ "$failures" -gt 0 ]; then
  echo "$failures nightly update check(s) failed" >&2
  exit 1
fi
echo "All nightly update checks passed"
