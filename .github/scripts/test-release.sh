#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the release's job boundaries and helpers (release.yml, release-bundle.sh, release-publish.sh, verify-artifact.sh;
# R-REL-1, R-REL-2, R-REL-4, R-REL-7, R-REL-19 to R-REL-24, D-324, D-325, D-327) without a registry, a build or GitHub:
# the permissions, credentials, artifacts and gates of the jobs, the Git bundle of the version commit and tag against local repositories
# (invalid inputs, mismatches, a push over existing refs, the cleanup of only this run's branch), and the publication order with fake
# skopeo and publisher commands (an existing -0 tag, an unavailable registry, a failing alias). They need git, python3 and sha256sum.
# Usage: test-release.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
root=$(mktemp -d dev/.generated/test-release.XXXXXX)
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

# expect_ok NAME PATTERN COMMAND...: the command must succeed and print the pattern
expect_ok() {
  local name=$1 pattern=$2 out
  shift 2
  if ! out=$("$@" 2>&1); then
    echo "FAIL $name: $out" >&2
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

# --- the workflow's job boundaries

# the workflow is read as text, in the layout that this repository writes (jobs two spaces in, steps six), so that no YAML library is needed;
# a layout that it does not understand fails the check
check "the release jobs have the permissions, credentials, artifacts and gates they need" python3 - <<'PY'
import re
text = open(".github/workflows/release.yml").read()
assert re.search(r"^permissions: \{\}$", text, re.M), "the workflow default must grant nothing"
head, _, body = text.partition("\njobs:\n")
parts = re.split(r"^  ([a-z-]+):$", body, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
expected = {"check", "build", "notes", "scan", "preflight", "publish-github", "publish-image", "cleanup"}
assert set(jobs) == expected, f"unexpected jobs {sorted(jobs)}"
trusted_ref = "github.repository == 'ahus1/switchyard-for-keycloak' && github.ref == 'refs/heads/main'"
assert re.search(r"^    if: " + re.escape(trusted_ref) + r"$", jobs["check"], re.M), "off-main dispatches must stop before any downstream job"

def needs(job):
    m = re.search(r"^    needs: (\[([a-z, -]+)\]|[a-z-]+)$", jobs[job], re.M)
    return set() if not m else set((m.group(2) or m.group(1)).replace(" ", "").split(","))

def depends_on_check(job):
    return job == "check" or any(depends_on_check(dep) for dep in needs(job))

for publisher in ("publish-github", "publish-image"):
    assert depends_on_check(publisher), f"{publisher} is not gated by the trusted-ref check"

def perms(job):
    m = re.search(r"^    permissions:\n((?:      (?:# .*|[a-z-]+: [a-z]+)\n)+)", jobs[job], re.M)
    assert m, f"{job} has no permissions"
    return dict(re.findall(r"^      ([a-z-]+): ([a-z]+)$", m.group(1), re.M))

for name, job in jobs.items():
    assert "uses: actions/checkout@" in job, f"{name} does not check out"
    assert job.count("uses: actions/checkout@") == job.count("persist-credentials: false"), f"{name} persists credentials"
    assert ("${{ secrets.QUAY" in job) == (name == "publish-image"), f"{name} and the Quay secrets"
    assert bool(re.search(r"^    environment: quay$", job, re.M)) == (name == "publish-image"), f"{name} and the quay environment"
    assert not re.findall(r"secrets\.(?!QUAY_USERNAME|QUAY_PASSWORD)\w+", job.replace("scan-secrets.sh", "")), f"{name} uses another secret"
    for action in re.findall(r"uses: ([^\s]+)", job):
        assert re.fullmatch(r"[\w./-]+@[0-9a-f]{40}", action), f"{name} does not pin {action}"
    writes = {k for k, v in perms(name).items() if v == "write"}
    assert writes == ({"contents"} if name in ("publish-github", "cleanup") else set()), f"{name} has write access to {writes}"
    assert not re.search(r"git push|gh release|gh api -X", "\n".join(l for l in job.splitlines() if not l.lstrip().startswith("#"))
                         .replace("release-bundle.sh push", "")) or name == "publish-github", f"{name} publishes"

assert perms("notes").get("issues") == "read" and all("issues" not in perms(n) for n in jobs if n != "notes")
assert needs("build") == {"check"} and needs("notes") == {"check"}
assert needs("scan") == {"build"} and needs("preflight") == {"build"}
gates = {"build", "scan", "preflight"}
assert gates <= needs("publish-github") and gates <= needs("publish-image"), "a publisher is not gated on the checks"
assert "notes" in needs("publish-github") and "notes" in needs("publish-image"), "both publishers must wait for the notes job's commit check"
assert "check" in needs("publish-github")
assert "publish-github" not in needs("publish-image") and "publish-image" not in needs("publish-github")
assert needs("cleanup") == {"build", "publish-github"}
assert re.search(r"^    if: always\(\) && needs\.publish-github\.outputs\.branch-created == 'true'$", jobs["cleanup"], re.M)
# the ownership proof is written only after the push step's push, as the last command, and nowhere else
push = re.search(r"- id: push\n(?:.*\n)*?        run: \|\n((?:          .*\n)+)", jobs["publish-github"]).group(1).strip().splitlines()
assert push[-1].strip() == 'echo "branch-created=true" >> "$GITHUB_OUTPUT"' and any("release-bundle.sh push" in l for l in push[:-1])
assert jobs["publish-github"].count("branch-created=true") == 1 and "branch-created: ${{ steps.push.outputs.branch-created }}" in jobs["publish-github"]
assert jobs["publish-github"].index("id: push") < jobs["publish-github"].index("gh release create")

# the publishers download the original artifacts by ID and check their recorded checksums; the scanners download the image only
def downloads(job):
    return re.findall(r"uses: actions/download-artifact@.*\n(?:\s+.*\n)*?\s+artifact-ids: (.*)", jobs[job])
assert downloads("scan") == downloads("preflight") == downloads("publish-image") == ["${{ needs.build.outputs.image-id }}"]
assert downloads("publish-github") == ["${{ needs.build.outputs.bundle-id }},${{ needs.build.outputs.files-id }},${{ needs.notes.outputs.artifact-id }}"]
for name in ("scan", "preflight", "publish-image"):
    assert "image-sha256" in jobs[name], f"{name} does not check the image checksum"
for token in ("release-files.tar\" \"$FILES_SHA256", "notes.md\" \"$NOTES_SHA256", "release-bundle.sh verify"):
    assert token in jobs["publish-github"], f"publish-github does not verify {token}"
assert "release-publish.sh" in jobs["publish-image"] and "build-image.sh" not in jobs["publish-image"] and "mvnw" not in jobs["publish-image"]
assert "trivy" not in jobs["publish-image"].lower() and "preflight.sh" not in jobs["publish-image"] and "scan-secrets" not in jobs["publish-image"]
assert "scan-secrets.sh files" in jobs["build"] and "build-image.sh --export" in jobs["build"]
assert re.search(r"release-bundle\.sh\" create", jobs["build"]) and "login-action" not in jobs["build"]
assert "release-bundle.sh cleanup" in jobs["cleanup"] and 'COMMIT: ${{ needs.build.outputs.commit }}' in jobs["cleanup"]
for name in ("build", "notes"):
    job = jobs[name]
    assert re.search(r"ref: main\n          path: src\n          fetch-depth: 0", job), f"{name} must fetch main with its history"
    assert 'BASE: ${{ needs.check.outputs.sha }}' in job
    assert 'release-bundle.sh" select "$BASE"' in job, f"{name} must independently check the selected commit"
    assert "ref: ${{ needs.check.outputs.sha }}" not in job
    assert job.index('release-bundle.sh" select "$BASE"') < job.index('release-bundle.sh" create' if name == "build" else 'release-notes.sh"')
PY

# --- the artifact checksum

echo content > "$root/artifact"
sum=$(sha256sum "$root/artifact" | cut -d' ' -f1)
expect_ok "an artifact with its recorded checksum passes" "" "$scripts/verify-artifact.sh" "$root/artifact" "$sum"
expect_fail "an artifact that differs from the checksum is rejected" "does not match" "$scripts/verify-artifact.sh" "$root/artifact" "$(printf 'a%.0s' {1..64})"
expect_fail "an empty checksum is rejected" "not a SHA-256" "$scripts/verify-artifact.sh" "$root/artifact" ""
expect_fail "a missing artifact is rejected" "missing" "$scripts/verify-artifact.sh" "$root/absent" "$sum"

# --- the version commit, tag and bundle

git_() { git -c user.name=Tester -c user.email=tester@example.org -c init.defaultBranch=main "$@"; }

# --- each release consumer selects only a commit on its freshly fetched main

git_ init -q "$root/select"
echo first > "$root/select/file"
git_ -C "$root/select" add file
git_ -C "$root/select" commit -q -m first
first=$(git_ -C "$root/select" rev-parse HEAD)
echo second > "$root/select/file"
git_ -C "$root/select" commit -q -am second
second=$(git_ -C "$root/select" rev-parse HEAD)
git_ -C "$root/select" update-ref refs/remotes/origin/main "$second"
git_ -C "$root/select" switch -q -c side "$first"
echo side > "$root/select/file"
git_ -C "$root/select" commit -q -am side
side=$(git_ -C "$root/select" rev-parse HEAD)
git_ -C "$root/select" switch -q main
select_commit() { (cd "$root/select" && "$scripts/release-bundle.sh" select "$1"); }
expect_ok "a tested older main commit can be selected" "" select_commit "$first"
check "the selected commit is checked out" test "$(git_ -C "$root/select" rev-parse HEAD)" = "$first"
expect_ok "the current main commit can be selected" "" select_commit "$second"
expect_fail "a malformed selected commit is rejected" "not a full commit ID" select_commit abc
expect_fail "a commit outside main is rejected" "not on the fetched main" select_commit "$side"
check "a rejected commit does not change the checkout" test "$(git_ -C "$root/select" rev-parse HEAD)" = "$second"
git_ -C "$root/select" update-ref refs/remotes/origin/main "$first"
expect_fail "a commit removed by a main rewrite is rejected" "not on the fetched main" select_commit "$second"
git_ -C "$root/select" update-ref -d refs/remotes/origin/main
expect_fail "a missing fetched main is rejected" "not on the fetched main" select_commit "$first"

cat > "$root/mvnw" <<'SH'
#!/usr/bin/env bash
# fake versions:set; FAKE_TOUCH names another file that it changes, FAKE_NOOP makes it change nothing, FAKE_NOISE writes to stdout like Maven
for arg in "$@"; do case "$arg" in -DnewVersion=*) version=${arg#-DnewVersion=} ;; esac; done
[ -z "${FAKE_NOISE:-}" ] || printf '\033[0m[INFO] noise\n'
[ -z "${FAKE_NOOP:-}" ] || exit 0
find . -name pom.xml -not -path './.git/*' -exec sed -i "s#<version>.*</version>#<version>$version</version>#" {} +
[ -z "${FAKE_TOUCH:-}" ] || echo changed >> "$FAKE_TOUCH"
SH
chmod +x "$root/mvnw"
export RELEASE_MVNW=$root/mvnw

new_source() {
  rm -rf "$root/src"
  git_ init -q "$root/src"
  mkdir "$root/src/sub"
  echo "<version>1.0.0-SNAPSHOT</version>" > "$root/src/pom.xml"
  echo "<version>1.0.0-SNAPSHOT</version>" > "$root/src/sub/pom.xml"
  echo readme > "$root/src/README.md"
  git_ -C "$root/src" add -A
  git_ -C "$root/src" commit -q -m initial
  base=$(git_ -C "$root/src" rev-parse HEAD)
}
rel() { (cd "$root/src" && "$scripts/release-bundle.sh" "$@"); }
v=1.2.3
sha() { sha256sum "$1" | cut -d' ' -f1; }

new_source
expect_fail "an invalid version is rejected" "is not <major>" rel create 1.2 "$base" "$root/b0.bundle"
expect_fail "a commit that is not a full ID is rejected" "not a full commit" rel create $v abc123 "$root/b0.bundle"
expect_fail "another checked-out commit is rejected" "not at the selected commit" rel create $v "$(printf 'b%.0s' {1..40})" "$root/b0.bundle"
echo dirty >> "$root/src/README.md"
expect_fail "a changed checkout is rejected" "has changes" rel create $v "$base" "$root/b0.bundle"
git_ -C "$root/src" checkout -q README.md
FAKE_NOOP=1 expect_fail "a version that changes nothing creates no commit" "nothing to commit|no changes" rel create $v "$base" "$root/b0.bundle"
new_source
echo existing > "$root/exists.bundle"
expect_fail "an existing bundle is not overwritten" "Refusing to overwrite" rel create $v "$base" "$root/exists.bundle"
git_ -C "$root/src" tag v$v
expect_fail "an existing tag is rejected" "tag v$v exists" rel create $v "$base" "$root/b0.bundle"

new_source
commit=$(FAKE_NOISE=1 rel create $v "$base" "$root/good.bundle" 2> /dev/null)
check "only the version commit is printed, whatever Maven writes" test "$(git_ -C "$root/src" rev-parse HEAD)" = "$commit" -a "${#commit}" = 40
check "the created commit is the version commit on the selected commit" test "$(git_ -C "$root/src" rev-parse HEAD)" = "$commit" -a "$(git_ -C "$root/src" rev-parse HEAD^)" = "$base"
check "main stays unchanged" test "$(git_ -C "$root/src" rev-parse main)" = "$base"
good=$(sha "$root/good.bundle")
verify() { rel verify "$v" "$base" "$commit" "$root/good.bundle" "$good" "$root/repo-$RANDOM"; }
expect_ok "a matching bundle is accepted" "holds the version commit" verify
expect_fail "a bundle that differs from its checksum is rejected" "does not match" rel verify $v "$base" "$commit" "$root/good.bundle" "$(printf 'c%.0s' {1..64})" "$root/repo-x"
expect_fail "another expected version commit is rejected" "not the expected version commit" rel verify $v "$base" "$base" "$root/good.bundle" "$good" "$root/repo-y"
expect_fail "another selected commit is rejected" "not a single commit on the selected" rel verify $v "$commit" "$commit" "$root/good.bundle" "$good" "$root/repo-z"
expect_fail "another version is rejected" "unexpected refs" rel verify 1.2.4 "$base" "$commit" "$root/good.bundle" "$good" "$root/repo-w"
expect_fail "an existing repository directory is not reused" "Refusing to reuse" rel verify $v "$base" "$commit" "$root/good.bundle" "$good" "$root"
printf 'not a bundle' > "$root/junk.bundle"
expect_fail "a file that is no bundle is rejected" "not valid" rel verify $v "$base" "$commit" "$root/junk.bundle" "$(sha "$root/junk.bundle")" "$root/repo-v"

# mismatch NAME PATTERN SETUP: SETUP builds a bad bundle and prints its commit, which is verified against the real expectations
mismatch() { # NAME PATTERN SETUP... builds a bad bundle and verifies it against the real expectations
  local name=$1 pattern=$2 setup=$3
  new_source
  local c
  c=$("$setup")
  expect_fail "$name" "$pattern" rel verify $v "$base" "$c" "$root/m.bundle" "$(sha "$root/m.bundle")" "$root/repo-$RANDOM"
  rm -f "$root/m.bundle"
}
make() { # makes the branch and tag by hand: $1 commit message, $2 tag kind, $3 extra ref, $4 extra file
  git_ -C "$root/src" switch -q -c release/$v
  echo "<version>$v</version>" > "$root/src/pom.xml"
  [ -z "${4:-}" ] || echo x > "$root/src/$4"
  git_ -C "$root/src" add -A
  git_ -C "$root/src" commit -q ${SIGN:+-s} -m "${1:-Release $v}"
  if [ "${2:-annotated}" = annotated ]; then git_ -C "$root/src" tag -a v$v -m release; else git_ -C "$root/src" tag v$v; fi
  [ -z "${3:-}" ] || git_ -C "$root/src" branch "$3"
  git_ -C "$root/src" bundle create -q "$root/m.bundle" refs/heads/release/$v refs/tags/v$v ${3:+refs/heads/$3}
  git_ -C "$root/src" rev-parse HEAD
}
unsigned() { make; }
signed_other_subject() { SIGN=1 make "Something else"; }
lightweight() { SIGN=1 make "Release $v" lightweight; }
extra_ref() { SIGN=1 make "Release $v" annotated other; }
other_file() { SIGN=1 make "Release $v" annotated "" README.md; }
signed_ok() { SIGN=1 make; }
mismatch "a version commit without a sign-off is rejected" "not signed off" unsigned
mismatch "a version commit with another subject is rejected" "unexpected subject" signed_other_subject
mismatch "a lightweight tag is rejected" "not annotated" lightweight
mismatch "a bundle with an extra ref is rejected" "unexpected refs" extra_ref
mismatch "a version commit that changes more than the poms is rejected" "more than pom.xml" other_file
new_source
c=$(signed_ok)
expect_ok "a hand-made version commit that follows the rules passes" "holds the version commit" rel verify $v "$base" "$c" "$root/m.bundle" "$(sha "$root/m.bundle")" "$root/repo-ok"
rm -f "$root/m.bundle"

# the actual Maven wrapper on a copy of this repository's HEAD; it needs a JDK and the plugin in the local Maven repository, so it is opt-in
if [ "${RELEASE_TEST_REAL_MAVEN:-}" = 1 ]; then
  rm -rf "$root/real"
  mkdir "$root/real"
  git archive HEAD | tar -x -C "$root/real"
  git_ init -q "$root/real"
  git_ -C "$root/real" add -A
  git_ -C "$root/real" commit -q -m initial
  real_base=$(git_ -C "$root/real" rev-parse HEAD)
  real_commit=$(cd "$root/real" && env -u RELEASE_MVNW MAVEN_ARGS="${MAVEN_ARGS:--o}" "$scripts/release-bundle.sh" create 9.9.9 "$real_base" "$root/real.bundle" 2> /dev/null)
  check "the real versions:set prints only the version commit" test "${#real_commit}" = 40 -a "$(git_ -C "$root/real" rev-parse HEAD)" = "$real_commit"
  expect_ok "the real versions:set commit passes the verification" "holds the version commit" "$scripts/release-bundle.sh" verify 9.9.9 "$real_base" "$real_commit" "$root/real.bundle" "$(sha "$root/real.bundle")" "$root/real-repo"
fi

# --- the push and the cleanup of this run's branch

git_ init -q --bare "$root/remote.git"
remote=file://$root/remote.git
rm -f "$root/good.bundle"
new_source
commit=$(rel create $v "$base" "$root/good.bundle")
good=$(sha "$root/good.bundle")
rm -rf "$root/repo"
rel verify $v "$base" "$commit" "$root/good.bundle" "$good" "$root/repo" > /dev/null
refs() { git_ --git-dir="$root/remote.git" for-each-ref --format='%(refname)' | tr '\n' ' '; }
expect_ok "the branch and the tag are pushed" "Pushed" "$scripts/release-bundle.sh" push "$root/repo" $v "$remote"
check "the remote holds the branch and the annotated tag" test "$(refs)" = "refs/heads/release/$v refs/tags/v$v "
check "the remote branch is the version commit" test "$(git_ --git-dir="$root/remote.git" rev-parse refs/heads/release/$v)" = "$commit"
expect_fail "a second push over the existing refs fails" "already" "$scripts/release-bundle.sh" push "$root/repo" $v "$remote"
# a git wrapper that creates a ref in the remote right after the push's check read it, as a concurrent writer would
mkdir -p "$root/gitbin"
real_git=$(command -v git)
cat > "$root/gitbin/git" <<SH
#!/usr/bin/env bash
"$real_git" "\$@"
status=\$?
if [[ " \$* " == *" ls-remote "* ]] && [ -n "\${RACE_REF:-}" ]; then
  "$real_git" --git-dir="\$RACE_REMOTE" update-ref "\$RACE_REF" "\$RACE_COMMIT"
fi
exit \$status
SH
chmod +x "$root/gitbin/git"
git_ init -q --bare "$root/race.git"
git_ --git-dir="$root/race.git" fetch -q --no-tags "$root/good.bundle" "+refs/heads/release/$v:refs/tmp/objects" # only for the objects of the selected commit
git_ --git-dir="$root/race.git" update-ref -d refs/tmp/objects
git_ --git-dir="$root/race.git" fetch -q --no-tags "$root/good.bundle" "+refs/tags/v$v:refs/tmp/tag" # the tag object, for a race with the same tag
git_ --git-dir="$root/race.git" update-ref -d refs/tmp/tag
tag_object=$(git_ --git-dir="$root/repo" rev-parse "refs/tags/v$v")
race_refs() { git_ --git-dir="$root/race.git" for-each-ref --format='%(refname)=%(objectname)' | tr '\n' ' '; }
race_push() { env "PATH=$root/gitbin:$PATH" RACE_REMOTE="$root/race.git" "RACE_REF=$1" "RACE_COMMIT=$2" "$scripts/release-bundle.sh" push "$root/repo" $v "file://$root/race.git"; }
expect_fail "a branch created at an ancestor after the check is not fast-forwarded" "rejected|failed|stale" race_push refs/heads/release/$v "$base"
check "the raced branch is untouched and no tag was pushed" test "$(race_refs)" = "refs/heads/release/$v=$base "
git_ --git-dir="$root/race.git" update-ref -d refs/heads/release/$v
expect_fail "a tag created after the check fails the push" "rejected|failed|stale" race_push refs/tags/v$v "$base"
check "no branch is pushed when the tag raced" test "$(race_refs)" = "refs/tags/v$v=$base "
git_ --git-dir="$root/race.git" update-ref -d refs/tags/v$v
# a ref that another writer created with exactly the pushed value is up to date for git, so the push must not claim the creation
expect_fail "a branch created at the version commit after the check is not claimed" "branch release/1.2.3 was not created by this push" race_push refs/heads/release/$v "$commit"
git_ --git-dir="$root/race.git" update-ref -d refs/heads/release/$v
git_ --git-dir="$root/race.git" update-ref -d refs/tags/v$v 2> /dev/null || true
expect_fail "a tag created as the same tag object after the check is not claimed" "tag v1.2.3 was not created by this push" race_push refs/tags/v$v "$tag_object"
git_ --git-dir="$root/race.git" update-ref -d refs/tags/v$v
git_ --git-dir="$root/race.git" update-ref -d refs/heads/release/$v 2> /dev/null || true
expect_fail "an unreadable remote fails the push" "cannot be read" "$scripts/release-bundle.sh" push "$root/repo" $v "file://$root/absent.git"

git_ --git-dir="$root/remote.git" update-ref refs/heads/release/$v "$base"
expect_ok "a changed branch is left" "stays" "$scripts/release-bundle.sh" cleanup $v "$commit" "$remote"
check "the changed branch exists" test "$(git_ --git-dir="$root/remote.git" rev-parse refs/heads/release/$v)" = "$base"
git_ --git-dir="$root/remote.git" update-ref refs/heads/release/$v "$commit"
expect_fail "a cleanup of an unreadable remote fails" "cannot be read" "$scripts/release-bundle.sh" cleanup $v "$commit" "file://$root/absent.git"
expect_fail "a cleanup with an invalid commit fails" "not a full commit" "$scripts/release-bundle.sh" cleanup $v abc "$remote"
expect_ok "the branch of this run is deleted" "Deleted" "$scripts/release-bundle.sh" cleanup $v "$commit" "$remote"
check "only the tag stays and keeps the commit" test "$(refs)" = "refs/tags/v$v " -a "$(git_ --git-dir="$root/remote.git" rev-parse "refs/tags/v$v^{commit}")" = "$commit"
expect_ok "a missing branch is no error" "No branch" "$scripts/release-bundle.sh" cleanup $v "$commit" "$remote"
git_ --git-dir="$root/remote.git" update-ref refs/heads/release/9.9.9 "$base"
expect_ok "the cleanup of another version leaves its branch" "No branch" "$scripts/release-bundle.sh" cleanup 1.2.4 "$commit" "$remote"
check "a branch of another release stays" test "$(git_ --git-dir="$root/remote.git" rev-parse refs/heads/release/9.9.9)" = "$base"

# --- the image publication

mkdir -p "$root/bin"
cat > "$root/bin/skopeo" <<'SH'
#!/usr/bin/env bash
case "${FAKE_SKOPEO:-missing}" in
  missing) echo "FATA[0000] reading manifest 1.2.3-0 in example/switchyard: manifest unknown" >&2; exit 1 ;;
  present) echo '{}'; exit 0 ;;
  denied) echo "FATA[0000] requested access to the resource is denied" >&2; exit 1 ;;
  unavailable) echo "FATA[0000] dial tcp 127.0.0.1:1: connect: connection refused" >&2; exit 1 ;;
esac
SH
cat > "$root/bin/publisher" <<'SH'
#!/usr/bin/env bash
echo "$3" >> "$PUBLISH_LOG"
[ -z "${FAIL_TAG:-}" ] || [[ $3 != *":$FAIL_TAG" ]] || { echo "publication of $3 failed" >&2; exit 1; }
SH
chmod +x "$root/bin/skopeo" "$root/bin/publisher"
export RELEASE_PUBLISH_IMAGE=$root/bin/publisher PUBLISH_LOG=$root/publish.log
repo=registry.example/switchyard
zeros=$(printf 'a%.0s' {1..64})

publish() { : > "$PUBLISH_LOG"; env "PATH=$root/bin:$PATH" "$@" "$scripts/release-publish.sh" "$root/archive.tar" "$zeros" "${V:-1.2.3}" "${LATEST:-true}" "$repo"; }
expect_published() {
  local got
  got=$(tr '\n' ' ' < "$PUBLISH_LOG")
  if [ "$got" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1: published '$got'" >&2; failures=$((failures + 1)); fi
}

expect_ok "a release publishes <version>-0, the version and latest" "Published the release image" publish FAKE_SKOPEO=missing
expect_published "the numbered tag is published before its aliases" "$repo:1.2.3-0 $repo:1.2.3 $repo:latest "
LATEST=false publish FAKE_SKOPEO=missing > /dev/null
expect_published "latest stays when the release is not the highest" "$repo:1.2.3-0 $repo:1.2.3 "
expect_fail "an existing -0 tag is not replaced" "exists already" publish FAKE_SKOPEO=present
expect_published "nothing is published over an existing tag" ""
expect_fail "an authorization error is not read as a missing tag" "cannot be told" publish FAKE_SKOPEO=denied
expect_fail "an unavailable registry is not read as a missing tag" "cannot be told" publish FAKE_SKOPEO=unavailable
expect_published "nothing is published when the tag state is unknown" ""
expect_fail "an alias failure reports the partial publication" "Partial publication: .*1.2.3-0 is published" publish FAKE_SKOPEO=missing FAIL_TAG=1.2.3
expect_published "latest is not moved after a failed version alias" "$repo:1.2.3-0 $repo:1.2.3 "
expect_fail "a failing numbered push publishes no alias" "publication of .* failed" publish FAKE_SKOPEO=missing FAIL_TAG=1.2.3-0
expect_published "no alias moves when the numbered tag fails" "$repo:1.2.3-0 "
expect_fail "a failing latest update reports the partial publication" "Partial publication: .*latest is not updated" publish FAKE_SKOPEO=missing FAIL_TAG=latest
expect_fail "an invalid version is rejected" "is not <major>" env V=1.2 "$scripts/release-publish.sh" a "$zeros" 1.2 true
expect_fail "a non-boolean latest is rejected" "true or false" "$scripts/release-publish.sh" a "$zeros" 1.2.3 maybe
expect_fail "an empty auth file is refused" "auth file" env REGISTRY_AUTH_FILE="$root/absent.json" "$scripts/release-publish.sh" a "$zeros" 1.2.3 true

if [ "$failures" != 0 ]; then
  echo "$failures release check(s) failed" >&2
  exit 1
fi
echo "All release checks passed"
