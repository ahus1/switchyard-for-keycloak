#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The Git side of a release, which the jobs hand over as a Git bundle (R-REL-1, R-REL-2, R-REL-7, A-88, D-325):
#   select <base-commit>: in a fresh main checkout, checks that the full commit ID is still on the fetched main and switches to it.
#   create <version> <base-commit> <bundle>: in the checkout of the selected commit, makes the signed-off version commit on the temporary branch
#     release/<version> and the annotated tag v<version> without any credential or push, and writes both into the bundle; prints the version commit.
#   verify <version> <base-commit> <commit> <bundle> <sha256> <repository>: checks the bundle against its recorded checksum, the expected refs
#     (exactly the branch and the annotated tag), the expected version commit, its parent, its sign-off and that it changes only pom.xml files,
#     and unpacks it into the new bare <repository>.
#   push <repository> <version> <remote>: pushes the verified branch and tag in one atomic step that succeeds only while neither ref exists,
#     also when one is created after the check, and succeeds only when git reports both refs as newly created (an up-to-date ref was
#     made by someone else); the caller records that this run created the branch only after it succeeded.
#   cleanup <version> <commit> <remote>: deletes the branch that this run created (the caller proves that), and only while it still points
#     to the expected commit; the tag keeps the commit.
# RELEASE_MVNW overrides ./mvnw for the tests.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)

usage() {
  echo "Usage: release-bundle.sh select <base-commit> | create <version> <base-commit> <bundle> | verify <version> <base-commit> <commit> <bundle> <sha256> <repository>" >&2
  echo "       release-bundle.sh push <repository> <version> <remote> | cleanup <version> <commit> <remote>" >&2
  exit 2
}
fail() { echo "$1" >&2; exit 1; }
check_version() { [[ $1 =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || fail "The version $1 is not <major>.<minor>.<patch>."; }
check_commit() { [[ $1 =~ ^[0-9a-f]{40}$ ]] || fail "The commit $1 is not a full commit ID."; }

[ $# -ge 1 ] || usage
command=$1
shift

case "$command" in
  select)
    [ $# = 1 ] || usage
    base=$1
    check_commit "$base"
    git merge-base --is-ancestor "$base" refs/remotes/origin/main \
      || fail "The commit $base is not on the fetched main."
    git switch -q --detach "$base"
    ;;
  create)
    [ $# = 3 ] || usage
    version=$1 base=$2 bundle=$3
    check_version "$version"
    check_commit "$base"
    [ ! -e "$bundle" ] && [ ! -L "$bundle" ] || fail "Refusing to overwrite the existing $bundle"
    [ "$(git rev-parse HEAD)" = "$base" ] || fail "The checkout is not at the selected commit $base."
    [ -z "$(git status --porcelain)" ] || fail "The checkout has changes."
    ! git rev-parse -q --verify "refs/heads/release/$version" > /dev/null || fail "The branch release/$version exists."
    ! git rev-parse -q --verify "refs/tags/v$version" > /dev/null || fail "The tag v$version exists."
    # only the version commit goes to the original stdout, as callers capture it; Maven and Git write to stderr
    exec 3>&1 1>&2
    git switch -q -c "release/$version"
    "${RELEASE_MVNW:-./mvnw}" -B -q versions:set -DnewVersion="$version" -DgenerateBackupPoms=false
    identity=(-c user.name=github-actions[bot] -c user.email=41898282+github-actions[bot]@users.noreply.github.com)
    git "${identity[@]}" commit -q -s -a -m "Release $version"
    git "${identity[@]}" tag -a "v$version" -m "Switchyard for Keycloak $version"
    git bundle create -q "$bundle" "refs/heads/release/$version" "refs/tags/v$version"
    git rev-parse HEAD >&3
    ;;
  verify)
    [ $# = 6 ] || usage
    version=$1 base=$2 commit=$3 bundle=$4 sha=$5 repository=$6
    check_version "$version"
    check_commit "$base"
    check_commit "$commit"
    "$here/verify-artifact.sh" "$bundle" "$sha"
    [ ! -e "$repository" ] && [ ! -L "$repository" ] || fail "Refusing to reuse the existing $repository"
    git bundle verify -q "$bundle" > /dev/null 2>&1 || fail "The Git bundle is not valid."
    refs=$(git bundle list-heads "$bundle" | cut -d' ' -f2 | sort | tr '\n' ' ')
    [ "$refs" = "refs/heads/release/$version refs/tags/v$version " ] || fail "The Git bundle holds unexpected refs: $refs"
    git init -q --bare "$repository"
    git --git-dir="$repository" fetch -q "$(realpath "$bundle")" "+refs/heads/release/$version:refs/heads/release/$version" "+refs/tags/v$version:refs/tags/v$version"
    git="git --git-dir=$repository"
    [ "$($git rev-parse "refs/heads/release/$version")" = "$commit" ] || fail "The branch of the bundle is not the expected version commit $commit."
    [ "$($git cat-file -t "refs/tags/v$version")" = tag ] || fail "The tag v$version is not annotated."
    [ "$($git rev-parse "refs/tags/v$version^{commit}")" = "$commit" ] || fail "The tag v$version does not point to the version commit."
    [ "$($git rev-list --parents -n 1 "$commit" | cut -d' ' -f2- )" = "$base" ] || fail "The version commit is not a single commit on the selected commit $base."
    [ "$($git log -1 --format=%s "$commit")" = "Release $version" ] || fail "The version commit has an unexpected subject."
    $git log -1 --format=%B "$commit" | grep -q -E '^Signed-off-by: .+ <.+>$' || fail "The version commit is not signed off."
    changed=$($git diff --name-only "$base" "$commit")
    [ -n "$changed" ] || fail "The version commit changes nothing."
    ! grep -v -E '(^|/)pom\.xml$' <<< "$changed" > /dev/null || fail "The version commit changes more than pom.xml files."
    echo "The Git bundle holds the version commit $commit and the tag v$version."
    ;;
  push)
    [ $# = 3 ] || usage
    repository=$1 version=$2 remote=$3
    check_version "$version"
    existing=$(git --git-dir="$repository" ls-remote "$remote" "refs/heads/release/$version" "refs/tags/v$version") || fail "The remote cannot be read."
    [ -z "$existing" ] || fail "The remote has the branch release/$version or the tag v$version already: $existing"
    result=$(git --git-dir="$repository" push --porcelain --atomic "--force-with-lease=refs/heads/release/$version:" "--force-with-lease=refs/tags/v$version:" "$remote" "refs/heads/release/$version:refs/heads/release/$version" "refs/tags/v$version:refs/tags/v$version") || { echo "$result" >&2; fail "The push failed."; }
    # git reports a ref that a concurrent writer created with the very value pushed as up to date and still succeeds; this run owns neither then
    grep -q -E "^\*	refs/heads/release/$version:refs/heads/release/$version	\[new branch\]" <<< "$result" \
      || fail "The branch release/$version was not created by this push: $result"
    grep -q -E "^\*	refs/tags/v$version:refs/tags/v$version	\[new tag\]" <<< "$result" \
      || fail "The tag v$version was not created by this push, so the publication is partial: $result"
    echo "Pushed release/$version and v$version."
    ;;
  cleanup)
    [ $# = 3 ] || usage
    version=$1 commit=$2 remote=$3
    check_version "$version"
    check_commit "$commit"
    mkdir -p "$(dirname "$0")/../../dev/.generated"
    work=$(mktemp -d "$(dirname "$0")/../../dev/.generated/release-cleanup.XXXXXX")
    trap 'rm -rf "$work"' EXIT
    git init -q --bare "$work/repository"
    current=$(git --git-dir="$work/repository" ls-remote "$remote" "refs/heads/release/$version") || fail "The remote cannot be read."
    if [ -z "$current" ]; then
      echo "No branch release/$version."
    elif [ "${current%%[[:space:]]*}" != "$commit" ]; then
      echo "::warning::The branch release/$version is not the one of this run, and stays."
    else
      git --git-dir="$work/repository" push -q "--force-with-lease=refs/heads/release/$version:$commit" "$remote" ":refs/heads/release/$version"
      echo "Deleted the branch release/$version of this run."
    fi
    ;;
  *) usage ;;
esac
