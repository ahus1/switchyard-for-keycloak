#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the read-only Keycloak nightly verification of a pin-update pull request and of an explicit dispatch
# (keycloak-nightly.yml, the nightly job and summary of ci.yml, nightly-pin.sh; R-CI-11, R-CI-23, R-CI-25, D-336)
# without GitHub, a registry or a build: which pin changes need the check, what a head, digest and provider JAR must show, how the two
# suites' evidence is compared, what the CI summary does with a failed, skipped, cancelled or missing check, and the jobs' permissions.
# They need git and python3.
# Usage: test-keycloak-nightly.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
root=$(mktemp -d dev/.generated/test-keycloak-nightly.XXXXXX)
root=$PWD/$root
trap 'rm -rf "$root"' EXIT
pin=$PWD/.github/scripts/nightly-pin.sh
failures=0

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

expect_out() {
  local name=$1 expected=$2 out
  shift 2
  out=$("$@" 2>&1) || true
  if [ "$out" == "$expected" ]; then echo "ok   $name"; else
    echo "FAIL $name: '$out' is not '$expected'" >&2
    failures=$((failures + 1))
  fi
}

# --- fixtures: a pom with the pin, and a repository with its history

index=sha256:$(printf '1%.0s' {1..64})
other=sha256:$(printf '2%.0s' {1..64})
jar=$root/provider.jar
echo provider > "$jar"
jarsha=$(sha256sum "$jar" | cut -d' ' -f1)

write_pom() { # file index providers-sha providers-version private services extra
  cat > "$1" <<POM
<project>
    <properties>
        <keycloak.latest.version>26.8.2</keycloak.latest.version>
        <keycloak.nightly.image.digest>$2</keycloak.nightly.image.digest>
        <keycloak.nightly.platform.amd64.digest>sha256:$(printf 'a%.0s' {1..64})</keycloak.nightly.platform.amd64.digest>
        <keycloak.nightly.platform.arm64.digest>sha256:$(printf 'b%.0s' {1..64})</keycloak.nightly.platform.arm64.digest>
        <keycloak.nightly.providers.version>$4</keycloak.nightly.providers.version>
        <keycloak.nightly.providers.sha256>$3</keycloak.nightly.providers.sha256>
        <keycloak.nightly.private.version>$5</keycloak.nightly.private.version>
        <keycloak.nightly.services.version>$6</keycloak.nightly.services.version>
        $7
    </properties>
</project>
POM
}
v1=999.0.0-20261216.112505-168
p1=999.0.0-20261216.112505-21
s1=999.0.0-20261216.112505-513

repo=$root/repo
mkdir "$repo"
git -C "$repo" init -q
git -C "$repo" config user.email test@example.org
git -C "$repo" config user.name test
commit() { git -C "$repo" add -A && git -C "$repo" commit -q -m "$1" && git -C "$repo" rev-parse HEAD; }
write_pom "$repo/pom.xml" "$index" "$jarsha" $v1 $p1 $s1 ""
base=$(commit base)
write_pom "$repo/pom.xml" "$index" "$jarsha" $v1 $p1 $s1 "<other.version>1</other.version>"
unrelated=$(commit unrelated)
sed -i 's/26.8.2/26.8.3/' "$repo/pom.xml"
latest=$(commit latest)
write_pom "$repo/pom.xml" "$other" "$jarsha" $v1 $p1 $s1 ""
newimage=$(commit image)
write_pom "$repo/pom.xml" "$other" "$jarsha" 999.0.0-20261217.100000-170 $p1 $s1 ""
newprovider=$(commit provider)
write_pom "$repo/pom.xml" "$other" "$jarsha" 999.0.0-20261217.100000-170 999.0.0-20261217.100000-22 $s1 ""
newprivate=$(commit private)
write_pom "$repo/pom.xml" "$other" "$jarsha" 999.0.0-20261217.100000-170 999.0.0-20261217.100000-22 999.0.0-20261217.100000-514 ""
newservices=$(commit services)
rm "$repo/pom.xml"
nopom=$(commit nopom)
git -C "$repo" checkout -q "$newservices"
cd "$repo"

# --- which pull requests need the nightly check

expect_out "an unrelated pom change does not need the check" false "$pin" changed "$base" "$unrelated"
expect_out "another version property does not need the check" false "$pin" changed "$unrelated" "$latest"
expect_out "a new image digest needs the check" true "$pin" changed "$latest" "$newimage"
expect_out "a new provider snapshot needs the check" true "$pin" changed "$newimage" "$newprovider"
expect_out "a new private API artifact needs the check" true "$pin" changed "$newprovider" "$newprivate"
expect_out "a new services artifact needs the check" true "$pin" changed "$newprivate" "$newservices"
expect_out "a missing pom needs the check, so it cannot hide a pin change" true "$pin" changed "$newservices" "$nopom"
expect_out "an unusable base needs the check" true "$pin" changed 0000000000000000000000000000000000000000 "$newservices"

# --- the pin, the head and the digest

pom=$repo/pom.xml
git -C "$repo" checkout -q "$newimage"
head=$(git -C "$repo" rev-parse HEAD)
digest=$other
out=$("$pin" resolve workflow_dispatch "$head" "" "" "$pom")
check_out() { if grep -qxF -- "$2" <<< "$1"; then echo "ok   $3"; else echo "FAIL $3: '$2' not in: $1" >&2; failures=$((failures + 1)); fi; }
check_out "$out" "head=$head" "a dispatch tests its own commit"
check_out "$out" "digest=$digest" "the head's image digest is reported"
check_out "$out" "providers-sha256=$jarsha" "the head's provider identity is reported"
expect_ok "a dispatch may repeat its commit and the digest it pins" "$pin" resolve workflow_dispatch "$head" "$head" "$digest" "$pom"
expect_ok "a pull request call tests the requested head" "$pin" resolve pull_request "$base" "$head" "$digest" "$pom"
expect_fail "a dispatch for another head fails" "not the dispatched commit" "$pin" resolve workflow_dispatch "$head" "$base" "" "$pom"
expect_fail "a pull request call without a head fails" "not a full SHA" "$pin" resolve pull_request "$base" "" "" "$pom"
expect_fail "a short head fails" "not a full SHA" "$pin" resolve pull_request "$base" "${head:0:10}" "" "$pom"
expect_fail "a pull request head that moved fails" "not the head" "$pin" resolve pull_request "$base" "$base" "" "$pom"
expect_fail "another expected digest fails" "not the expected" "$pin" resolve workflow_dispatch "$head" "" "$index" "$pom"
expect_fail "a dispatch from a short commit fails" "not a full SHA" "$pin" resolve workflow_dispatch abc "" "" "$pom"
sed 's/<keycloak.nightly.providers.sha256>[0-9a-f]*/<keycloak.nightly.providers.sha256>XYZ/' "$pom" > "$root/bad.xml"
expect_fail "a malformed provider hash fails" "providers.sha256 .*malformed" "$pin" resolve workflow_dispatch "$head" "" "" "$root/bad.xml"
sed '/private.version/d' "$pom" > "$root/missing.xml"
expect_fail "a missing private API pin fails" "private.version .*missing" "$pin" read "$root/missing.xml"
sed 's/-513</-5x</' "$pom" > "$root/bad-services.xml"
expect_fail "a malformed services pin fails" "services.version .*malformed" "$pin" read "$root/bad-services.xml"
sed 's/<keycloak.nightly.image.digest>sha256:/&0/' "$pom" > "$root/long.xml"
expect_fail "a malformed image digest fails" "image.digest .*malformed" "$pin" read "$root/long.xml"
expect_fail "a pom that is not there fails" "no " "$pin" read "$root/none.xml"

# --- the provider JAR, downloaded once and checked in every job

expect_ok "the pinned provider JAR passes" "$pin" verify-jar "$jar" "$pom"
echo changed > "$root/other.jar"
expect_fail "another provider JAR fails" "not the pinned" "$pin" verify-jar "$root/other.jar" "$pom"
expect_fail "a missing provider JAR fails" "no provider JAR" "$pin" verify-jar "$root/none.jar" "$pom"

# --- the evidence of both suites

# written like Java's Properties.store, which escapes the colon of a digest
evidence() { # file index platform version sha [architecture]
  printf '#Inputs of a Keycloak nightly run (R-TST-25)\n#Wed Dec 16 22:09:55 CET 2026\nimage.index=%s\nimage.platform=%s\nimage.platform.architecture=%s\nimage.platform.source=pinned platform digest of the pinned index; Docker resolves the index itself\nproviders.sha256=%s\nproviders.version=%s\n' \
    "${2//:/\\:}" "${3//:/\\:}" "${6:-amd64}" "$5" "$4" > "$1"
}
amd64=sha256:$(printf 'a%.0s' {1..64})
arm64=sha256:$(printf 'b%.0s' {1..64})
v2=999.0.0-20261217.100000-170
evidence "$root/default.properties" "$digest" "$amd64" "$v1" "$jarsha"
cp "$root/default.properties" "$root/extended.properties"
expect_ok "both suites on the pinned inputs pass" "$pin" compare "$pom" "$root/default.properties" "$root/extended.properties"
evidence "$root/arm.properties" "$digest" "$arm64" "$v1" "$jarsha" aarch64
expect_ok "both suites on the pinned arm64 image pass" "$pin" compare "$pom" "$root/arm.properties" "$root/arm.properties"
expect_fail "suites on different platforms fail" "differ in image.platform" "$pin" compare "$pom" "$root/default.properties" "$root/arm.properties"
evidence "$root/old.properties" "$index" "$amd64" "$v1" "$jarsha"
expect_fail "a suite on another image than the pin fails" "not the pinned index" "$pin" compare "$pom" "$root/default.properties" "$root/old.properties"
evidence "$root/provider.properties" "$digest" "$amd64" "$v1" "$(printf 'c%.0s' {1..64})"
expect_fail "a suite on another provider JAR fails" "not the pinned one" "$pin" compare "$pom" "$root/provider.properties" "$root/extended.properties"
evidence "$root/version.properties" "$digest" "$amd64" "$v2" "$jarsha"
expect_fail "a suite on another provider version fails" "not the pinned version" "$pin" compare "$pom" "$root/default.properties" "$root/version.properties"
evidence "$root/platform.properties" "$digest" "$arm64" "$v1" "$jarsha"
expect_fail "a platform image of another architecture than declared fails" "not the pinned amd64 image" "$pin" compare "$pom" "$root/default.properties" "$root/platform.properties"
evidence "$root/unknown.properties" "$digest" "$amd64" "$v1" "$jarsha" riscv64
expect_fail "an unknown architecture fails" "not amd64 or arm64" "$pin" compare "$pom" "$root/unknown.properties" "$root/unknown.properties"
for key in image.index image.platform image.platform.architecture providers.version providers.sha256; do
  grep -v "^$key=" "$root/default.properties" > "$root/no-$key.properties"
  expect_fail "a missing $key fails" "$key is missing" "$pin" compare "$pom" "$root/no-$key.properties" "$root/no-$key.properties"
  sed "s/^$key=.*/$key=/" "$root/default.properties" > "$root/empty-$key.properties"
  expect_fail "an empty $key fails" "$key is missing" "$pin" compare "$pom" "$root/empty-$key.properties" "$root/empty-$key.properties"
done
{ cat "$root/default.properties"; echo "image.platform=$amd64"; } > "$root/repeated.properties"
expect_fail "a repeated key fails" "repeated" "$pin" compare "$pom" "$root/repeated.properties" "$root/extended.properties"
expect_fail "a missing suite evidence fails" "no evidence" "$pin" compare "$pom" "$root/default.properties" "$root/none.properties"
# --- the result: every check must succeed

gate() { "$pin" gate "$head" "$digest" "$jarsha" https://example.org/run "$@"; }
good=(pin=success providers=success default=success extended=success "same inputs=success")
expect_ok "all checks succeeding pass" gate "${good[@]}"
for state in failure skipped cancelled ""; do
  for name in pin providers default extended "same inputs"; do
    args=()
    for item in "${good[@]}"; do
      if [ "${item%%=*}" == "$name" ]; then args+=("$name=$state"); else args+=("$item"); fi
    done
    expect_fail "$name '${state:-missing}' fails" "\\| $name \\| ${state:-missing} \\|" gate "${args[@]}"
  done
done
expect_fail "a result without a head fails" "unknown" "$pin" gate "" "$digest" "$jarsha" https://example.org/run "${good[@]}"
expect_fail "a result without an image digest fails" "unknown" "$pin" gate "$head" "" "$jarsha" https://example.org/run "${good[@]}"
expect_fail "a result without a provider identity fails" "unknown" "$pin" gate "$head" "$digest" "" https://example.org/run "${good[@]}"
report=$(gate "${good[@]}")
check_out "$report" "- Run: https://example.org/run" "the result links the run"
check_out "$report" "- Head: \`$head\`" "the result names the head"
check_out "$report" "- Image index: \`$digest\`" "the result names the image"
check_out "$report" "- Provider JAR SHA-256: \`$jarsha\`" "the result names the provider JAR"

cd - > /dev/null

# --- the workflows, read as text in the layout that this repository writes

check() {
  if "${@:2}"; then echo "ok   $1"; else echo "FAIL $1" >&2; failures=$((failures + 1)); fi
}

check "the nightly verification is read-only, pinned, bound to one head and uses one provider artifact" python3 - <<'PY'
import re
text = open(".github/workflows/keycloak-nightly.yml").read()
assert re.search(r"^permissions:\n  contents: read$", text, re.M), "the workflow default must be read-only"
on = text.partition("\njobs:\n")[0]
assert "workflow_dispatch:" in on and "workflow_call:" in on and "pull_request" not in on and "schedule:" not in on
assert not re.search(r"^\s+(pull_request_target|issue_comment|workflow_run):", on, re.M)
body = text.partition("\njobs:\n")[2]
parts = re.split(r"^  ([a-z-]+):$", body, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
assert set(jobs) == {"pin", "providers", "default", "extended", "result"}, sorted(jobs)
assert "permissions:" not in body, "no job may widen the read-only permissions"
assert not re.search(r"secrets\.|GITHUB_TOKEN|github\.token|gh |git push|environment:", body), "a test job could get a credential or write"
for name, job in jobs.items():
    assert job.count("uses: actions/checkout@") == job.count("persist-credentials: false") >= 1, f"{name} persists credentials"
    for action in re.findall(r"uses: ([^\s]+)", job):
        assert re.fullmatch(r"[\w./-]+@[0-9a-f]{40}", action), f"{name} does not pin {action}"

def needs(job):
    m = re.search(r"^    needs: (\[([a-z, -]+)\]|[a-z-]+)$", jobs[job], re.M)
    return set() if not m else set((m.group(2) or m.group(1)).replace(" ", "").split(","))
assert needs("providers") == {"pin"} and needs("default") == needs("extended") == {"pin", "providers"}
assert needs("result") == {"pin", "providers", "default", "extended"} and "if: always()" in jobs["result"]
assert "resolve" in jobs["pin"] and "nightly-pin.sh resolve" in jobs["pin"]
for name, job in jobs.items():
    assert "ref: ${{ github.event.pull_request.head.sha || github.sha }}" in job, f"{name} does not check out the event commit"
    assert job.count("ref: ${{ github.event.pull_request.head.sha || github.sha }}") == job.count("uses: actions/checkout@")
    assert "ref: ${{ needs." not in job and "ref: ${{ inputs." not in job, f"{name} selects a checkout from an output or input"
jar = "keycloak-test-framework-remote-providers-999.0.0-SNAPSHOT.jar"
assert jobs["providers"].count("upload-artifact@") == 1 and "name: keycloak-nightly-provider" in jobs["providers"] and jar in jobs["providers"]
assert "nightly-pin.sh verify-jar" in jobs["providers"], "the provider JAR is not checked where it is fetched"
for name in ("default", "extended"):
    job = jobs[name]
    assert "download-artifact@" in job and "name: keycloak-nightly-provider" in job, f"{name} does not take the shared provider"
    assert job.count("nightly-pin.sh verify-jar") == 2, f"{name} must check the JAR before and after the tests"
    assert job.index("download-artifact@") < job.index("verify-jar") < job.index("mvnw") < job.rindex("verify-jar")
    assert "-Pkeycloak-nightly" in job
    assert f"name: keycloak-nightly-{name}-inputs" in job
assert "-Pextended" in jobs["extended"] and "-Pextended" not in jobs["default"]
res = jobs["result"]
assert re.search(r"- id: gate\n        if: always\(\)\n", res), "the gate must run when the comparison fails"
assert re.search(r"- id: compare\n        if: steps.download.outcome == 'success'\n", res) and "continue-on-error" not in res
assert "nightly-pin.sh compare" in jobs["result"] and "nightly-pin.sh gate" in jobs["result"]
for part in ("PIN: ${{ needs.pin.result }}", "DEFAULT: ${{ needs.default.result }}", "EXTENDED: ${{ needs.extended.result }}",
             "PROVIDER_JOB: ${{ needs.providers.result }}", "COMPARE: ${{ steps.compare.outcome }}", "GITHUB_STEP_SUMMARY"):
    assert part in jobs["result"], f"the result misses {part}"
for output in ("head", "digest", "result"):
    assert f"value: ${{{{ jobs.result.outputs.{output} }}}}" in text
PY

check "CI runs the nightly check read-only for a pin change in a pull request and the summary requires it" python3 - <<'PY'
import re
text = open(".github/workflows/ci.yml").read()
body = text.partition("\njobs:\n")[2]
parts = re.split(r"^  ([a-z-]+):$", body, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
n = jobs["nightly"]
assert "uses: ./.github/workflows/keycloak-nightly.yml" in n
assert "needs: changes" in n and "github.event_name == 'pull_request'" in n and "needs.changes.outputs.nightly == 'true'" in n
assert "head: ${{ github.event.pull_request.head.sha }}" in n, "the check is not bound to the pull request head"
assert re.search(r"permissions:\n      contents: read\n", n) and "write" not in n and "secrets" not in n
assert "nightly-pin.sh changed" in jobs["changes"] and "nightly: ${{ steps.nightly.outputs.nightly }}" in jobs["changes"]
needs = re.search(r"needs: \[([^\]]+)\]", jobs["summary"]).group(1).replace(" ", "").split(",")
assert "nightly" in needs and "changes" in needs
PY

# the summary's script runs as written, with each result of the nightly check
summary=$root/summary.sh
python3 - "$summary" <<'PY'
import re, sys
text = open(".github/workflows/ci.yml").read()
job = text.partition("\n  summary:\n")[2]
script = re.search(r"        run: \|\n((?:          .*\n|\n)+)", job).group(1)
open(sys.argv[1], "w").write("set -euo pipefail\n" + "\n".join(l[10:] for l in script.splitlines()) + "\n")
PY
summarize() { # event required nightly-result failed
  local dependency_review=skipped
  [ "$1" != pull_request ] || dependency_review=success
  EVENT=$1 DEPENDENCY_REVIEW=$dependency_review NIGHTLY_REQUIRED=$2 NIGHTLY=$3 FAILED=${4:-false} bash "$summary"
}
expect_ok "a pull request with a passing pin check is green" summarize pull_request true success
expect_fail "a failed pin check fails the summary" "required" summarize pull_request true failure
expect_fail "a skipped pin check fails the summary" "'skipped'" summarize pull_request true skipped
expect_fail "a cancelled pin check fails the summary" "'cancelled'" summarize pull_request true cancelled
expect_fail "a missing pin check fails the summary" "missing" summarize pull_request true ""
expect_fail "an unknown pin change fails the summary" "unknown" summarize pull_request "" ""
expect_ok "an unrelated pull request needs no nightly check" summarize pull_request false skipped
expect_ok "a push needs no nightly check" summarize push false skipped
expect_ok "the nightly's run of CI needs no nightly check" summarize schedule "" skipped
expect_fail "other failed jobs still fail the summary" "failed or was cancelled" summarize pull_request false skipped true

if [ "$failures" -gt 0 ]; then
  echo "$failures Keycloak nightly check(s) failed" >&2
  exit 1
fi
echo "All Keycloak nightly checks passed"
