#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the nightly's job boundaries (nightly.yml, report-failure.sh; R-CI-9, R-CI-16, R-REL-19 to R-REL-24, D-324, D-325)
# without GitHub, a registry or a build: the permissions, credentials, artifacts and gates of the jobs, which jobs run when a check fails,
# when a run is stale, nothing is new, or a publisher fails (the previous snapshot is replaced only by publish-github, after every check), the failure
# report with fake gh, and the removal of the old one-step image helpers. They need python3 and jq.
# Usage: test-nightly.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
root=$(mktemp -d dev/.generated/test-nightly.XXXXXX)
root=$PWD/$root
trap 'rm -rf "$root"' EXIT
scripts=$PWD/.github/scripts
failures=0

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

check() {
  if "${@:2}"; then echo "ok   $1"; else echo "FAIL $1" >&2; failures=$((failures + 1)); fi
}

# the workflow is read as text, in the layout that this repository writes (jobs two spaces in, steps six), so that no YAML library is needed
check "the nightly jobs have the permissions, credentials, artifacts and gates they need" python3 - <<'PY'
import re
text = open(".github/workflows/nightly.yml").read()
assert re.search(r"^permissions:\n  contents: read$", text, re.M), "the workflow default must be read-only"
head, _, body = text.partition("\njobs:\n")
parts = re.split(r"^  ([a-z-]+):$", body, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
expected = {"find", "test", "build", "scan", "preflight", "publish-github", "publish-image", "report"}
assert set(jobs) == expected, f"unexpected jobs {sorted(jobs)}"
trusted_ref = "github.repository == 'ahus1/switchyard-for-keycloak' && github.ref == 'refs/heads/main'"
assert re.search(r"^    if: " + re.escape(trusted_ref) + r"$", jobs["find"], re.M), "off-main dispatches must stop before any downstream job"
find_code = "\n".join(l for l in jobs["find"].splitlines() if not l.lstrip().startswith("#"))
assert 'main=$(gh api "repos/$GITHUB_REPOSITORY/git/ref/heads/main" -q .object.sha)' in find_code, "Nightly must resolve the current main head"
assert '"$GITHUB_SHA" != "$main"' in find_code, "a stale run must stop"
assert '"$GITHUB_SHA" == "$current"' in find_code and '"$GITHUB_SHA" == "$previous"' in find_code
assert 'echo "needed=true" >> "$GITHUB_OUTPUT"' in find_code

def needs(job):
    m = re.search(r"^    needs: (\[([a-z, -]+)\]|[a-z-]+)$", jobs[job], re.M)
    return set() if not m else set((m.group(2) or m.group(1)).replace(" ", "").split(","))

def perms(job):
    m = re.search(r"^    permissions:\n((?:      (?:# .*|[a-z-]+: [a-z]+)\n)+)", jobs[job], re.M)
    assert m, f"{job} has no permissions"
    return dict(re.findall(r"^      ([a-z-]+): ([a-z]+)$", m.group(1), re.M))

for name, job in jobs.items():
    if name == "test":
        continue  # the reusable CI workflow has its own checks
    if "uses: actions/checkout@" in job:
        assert job.count("uses: actions/checkout@") == job.count("persist-credentials: false"), f"{name} persists credentials"
    elif name != "find":
        raise AssertionError(f"{name} does not check out")
    assert ("${{ secrets.QUAY" in job) == (name == "publish-image"), f"{name} and the Quay secrets"
    assert bool(re.search(r"^    environment: quay$", job, re.M)) == (name == "publish-image"), f"{name} and the quay environment"
    assert not re.findall(r"secrets\.(?!QUAY_USERNAME|QUAY_PASSWORD)\w+", job.replace("scan-secrets.sh", "")), f"{name} uses another secret"
    for action in re.findall(r"uses: ([^\s]+)", job):
        assert re.fullmatch(r"[\w./-]+@[0-9a-f]{40}", action), f"{name} does not pin {action}"
    writes = {k for k, v in perms(name).items() if v == "write"}
    assert writes == ({"contents"} if name == "publish-github" else {"issues"} if name == "report" else set()), f"{name} has write access to {writes}"
    code = "\n".join(l for l in job.splitlines() if not l.lstrip().startswith("#"))
    assert not re.search(r"gh release (create|delete)|git push", code) or name == "publish-github", f"{name} publishes"
assert perms("publish-github") == {"contents": "write"}
assert perms("publish-image") == {"contents": "read"}

assert needs("build") == {"find", "test"} and needs("scan") == {"build"} and needs("preflight") == {"build"}
gates = {"build", "scan", "preflight"}
assert gates <= needs("publish-github") and gates <= needs("publish-image"), "a publisher is not gated on the checks"
assert "publish-github" not in needs("publish-image") and "publish-image" not in needs("publish-github")
assert needs("report") == expected - {"report"}, "the failure report misses a job"
assert all("needs.find.outputs.sha" not in job for job in jobs.values())
assert "uses: ./.github/workflows/ci.yml" in jobs["test"] and "all: true" in jobs["test"]
ci = open(".github/workflows/ci.yml").read()
checkouts = re.findall(r"^      - uses: actions/checkout@[^\n]*\n((?:(?!      - |  [a-z-]+:).*\n)*)", ci, re.M)
assert checkouts and all(not re.search(r"^\s+ref:", step, re.M) for step in checkouts), "CI must check out the caller's commit"
for name in ("build", "publish-github"):
    assert "SHA: ${{ github.sha }}" in jobs[name], f"{name} must use the run commit"

# the publishers download the original artifacts by ID and check their recorded checksums; the scanners download the image only
def downloads(job):
    return re.findall(r"uses: actions/download-artifact@.*\n(?:\s+.*\n)*?\s+artifact-ids: (.*)", jobs[job])
assert downloads("scan") == downloads("preflight") == downloads("publish-image") == ["${{ needs.build.outputs.image-id }}"]
assert downloads("publish-github") == ["${{ needs.build.outputs.files-id }},${{ needs.build.outputs.notes-id }}"]
for name in ("scan", "preflight", "publish-image"):
    assert "image-sha256" in jobs[name], f"{name} does not use the image checksum"
for token in ("release-files.tar\" \"$FILES_SHA256", "notes.md\" \"$NOTES_SHA256"):
    assert token in jobs["publish-github"], f"publish-github does not verify {token}"
assert "publish-image.sh" in jobs["publish-image"] and "quay.io/ahus1/switchyard:nightly" in jobs["publish-image"]
for tool in ("build-image.sh", "mvnw", "trivy", "preflight.sh", "scan-secrets"):
    assert tool not in jobs["publish-image"].lower(), f"publish-image runs {tool}"
    assert tool not in jobs["publish-github"].lower(), f"publish-github runs {tool}"
assert "scan-secrets.sh files" in jobs["build"] and "build-image.sh --export" in jobs["build"] and "login-action" not in jobs["build"]
build = jobs["build"]
assert build.count("uses: actions/checkout@") == 2, "build must check out helpers and selected source separately"
assert re.search(r"ref: \$\{\{ github.sha \}\}\n          path: src", build), "the run commit must be in src"
assert "sparse-checkout: |\n            .github/scripts\n            .github/tools.env" in build, "workflow helpers must be checked out"
assert 'check-licenses.sh "$GITHUB_WORKSPACE/src"' in build
assert 'scan-secrets.sh files "$GITHUB_WORKSPACE/src/switchyard-dist/target/release"' in build
assert '"$GITHUB_WORKSPACE/src/switchyard-proxy/target/image"' in build
assert jobs["build"].index("scan-secrets.sh files") < jobs["build"].index("upload-artifact"), "the files are uploaded before their scan"
assert "scan-secrets.sh oci" in jobs["scan"] and "preflight.sh --oci" in jobs["preflight"]
assert "gh release delete" in jobs["publish-github"] and "gh release" not in jobs["build"]
PY

# a model of the jobs that run: a job runs when every job it needs succeeded, unless it is the report, which runs when one failed
check "a failed check leaves the snapshot and the image unchanged, and the report runs; a skip runs nothing" python3 - <<'PY'
import re
text = open(".github/workflows/nightly.yml").read()
body = text.partition("\njobs:\n")[2]
parts = re.split(r"^  ([a-z-]+):$", body, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
def needs(job):
    m = re.search(r"^    needs: (\[([a-z, -]+)\]|[a-z-]+)$", jobs[job], re.M)
    return [] if not m else (m.group(2) or m.group(1)).replace(" ", "").split(",")
cond = {j: re.search(r"^    if: (.*)$", jobs[j], re.M) for j in jobs}
order = ["find", "test", "build", "scan", "preflight", "publish-github", "publish-image", "report"]

def run(new, failing, main=True):
    result = {}
    for job in order:
        c = cond[job].group(1) if cond[job] else None
        deps = needs(job)
        if job == "find" and not main:
            result[job] = "skipped"
        elif c == "failure()":
            result[job] = "success" if any(result[d] == "failure" for d in deps) else "skipped"
        else:
            if c == "needs.find.outputs.needed == 'true'" and not new:
                result[job] = "skipped"
            elif any(result[d] != "success" for d in deps):
                result[job] = "skipped"
            else:
                result[job] = "failure" if job in failing else "success"
    return result

ok = run(True, set())
assert all(ok[j] == "success" for j in order if j != "report") and ok["report"] == "skipped", ok
for failing in ("test", "build", "scan", "preflight"):
    r = run(True, {failing})
    assert r["publish-github"] == r["publish-image"] == "skipped", f"{failing} still publishes: {r}"
    assert r["report"] == "success", f"{failing} is not reported: {r}"
for failing in ("publish-github", "publish-image"):
    r = run(True, {failing})
    assert r["report"] == "success", f"{failing} is not reported"
    assert r["publish-github" if failing == "publish-image" else "publish-image"] == "success", "one publisher blocks the other"
skip = run(False, set())
assert all(v == "skipped" for j, v in skip.items() if j not in ("find", "report")) and skip["report"] == "skipped", skip
assert skip["publish-github"] == skip["publish-image"] == "skipped"
off_main = run(True, set(), main=False)
assert all(v == "skipped" for v in off_main.values()), f"an off-main dispatch still runs a job: {off_main}"
PY

# Run the workflow's actual find script against fake GitHub responses.
mkdir "$root/find-bin"
cat > "$root/find-bin/gh" <<'SH'
#!/usr/bin/env bash
echo "$*" >> "$FAKE_GH_LOG"
case "$1 $2" in
  "api repos/test/repo/git/ref/heads/main")
    [[ "${FAKE_MAIN_FAIL:-}" != true ]] || exit 1
    echo "$FAKE_MAIN" ;;
  "api repos/test/repo/git/ref/tags/nightly")
    [[ -n "$FAKE_CURRENT" ]] || exit 1
    echo "$FAKE_CURRENT" ;;
  "run list") echo "$FAKE_PREVIOUS" ;;
  *) exit 1 ;;
esac
SH
chmod +x "$root/find-bin/gh"
check "find refuses stale runs and preserves snapshot and scheduled retry rules" python3 - "$root" <<'PY'
import os
from pathlib import Path
import re
import subprocess
import sys
import textwrap

root = Path(sys.argv[1])
workflow = Path(".github/workflows/nightly.yml").read_text()
find = workflow.partition("\n  find:\n")[2].partition("\n  # every job")[0]
script = re.search(r"        run: \|\n((?:          .*\n|\n)+)", find).group(1)
script = textwrap.dedent(script)

def run(name, event, main="a", current="", previous="", main_fail=False):
    output = root / "find-output"
    log = root / "find-gh.log"
    output.write_text("")
    log.write_text("")
    env = dict(os.environ, PATH=f"{root}/find-bin:{os.environ['PATH']}",
               GITHUB_REPOSITORY="test/repo", GITHUB_SHA="a", GITHUB_RUN_ID="42",
               GITHUB_OUTPUT=str(output), FAKE_GH_LOG=str(log), FAKE_MAIN=main,
               FAKE_CURRENT=current, FAKE_PREVIOUS=previous,
               FAKE_MAIN_FAIL=str(main_fail).lower(), EVENT=event)
    result = subprocess.run(["bash", "-e", "-o", "pipefail", "-c", script],
                            env=env, text=True, capture_output=True)
    return result, output.read_text(), log.read_text()

result, output, log = run("stale", "workflow_dispatch", main="b")
assert result.returncode == 0 and output == "needed=false\n" and "no longer the head" in result.stdout
assert "tags/nightly" not in log and "run list" not in log, log
for event in ("schedule", "workflow_dispatch"):
    result, output, log = run("new", event)
    assert result.returncode == 0 and output == "needed=true\n", (event, result.stderr, output)
    assert log.count("git/ref/heads/main") == 1
    result, output, _ = run("published", event, current="a")
    assert result.returncode == 0 and output == "needed=false\n", (event, result.stderr, output)
result, output, _ = run("previous", "schedule", previous="a")
assert result.returncode == 0 and output == "needed=false\n"
result, output, log = run("manual retry", "workflow_dispatch", previous="a")
assert result.returncode == 0 and output == "needed=true\n" and "run list" not in log
result, output, log = run("main unavailable", "schedule", main_fail=True)
assert result.returncode != 0 and output == "" and "tags/nightly" not in log
PY

# --- the failure report names each failed new job and ignores skipped ones

mkdir "$root/bin"
cat > "$root/bin/gh" <<'SH'
#!/usr/bin/env bash
echo "gh $*" >> "$FAKE_GH_LOG"
if [ "$1 $2" = "issue list" ]; then exit 0; fi
SH
chmod +x "$root/bin/gh"
export FAKE_GH_LOG=$root/gh.log
needs='{"find":{"result":"success"},"test":{"result":"success"},"build":{"result":"success"},"scan":{"result":"failure"},"preflight":{"result":"failure"},"publish-github":{"result":"skipped"},"publish-image":{"result":"skipped"}}'
PATH="$root/bin:$PATH" "$scripts/report-failure.sh" Nightly https://example.org/run "$needs" > /dev/null
check "the report opens an issue for the failed scan" grep -q "issue create.*Nightly: scan fails" "$FAKE_GH_LOG"
check "the report opens an issue for the failed Preflight" grep -q "issue create.*Nightly: preflight fails" "$FAKE_GH_LOG"
check "the report ignores skipped publishers" bash -c "! grep -q publish- $FAKE_GH_LOG"
: > "$FAKE_GH_LOG"
PATH="$root/bin:$PATH" "$scripts/report-failure.sh" Nightly https://example.org/run '{"publish-image":{"result":"failure"},"publish-github":{"result":"failure"}}' > /dev/null
check "the report names a failed publisher" grep -q "issue create.*Nightly: publish-image fails" "$FAKE_GH_LOG"
check "the report names the other failed publisher" grep -q "issue create.*Nightly: publish-github fails" "$FAKE_GH_LOG"

# --- the one-step image helpers are gone, so only the checked archive path remains

expect_fail "build-image.sh needs --export" "Usage: build-image.sh --export" "$scripts/build-image.sh" ctx abc 1 quay.io/example/image:tag
expect_fail "scan-secrets.sh has no build-and-scan mode" "Usage: scan-secrets.sh files" "$scripts/scan-secrets.sh" image ctx
expect_fail "preflight.sh has no build-and-check mode" "Usage: preflight.sh --oci" "$scripts/preflight.sh" ctx

if [ "$failures" -gt 0 ]; then
  echo "$failures nightly check(s) failed" >&2
  exit 1
fi
echo "All nightly checks passed"
