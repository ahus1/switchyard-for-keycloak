#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Reads, compares and binds the pinned Keycloak nightly (the keycloak.nightly.* properties of pom.xml) for the read-only nightly
# verification of a pin-update pull request and of an explicit dispatch (R-CI-11, R-CI-23, R-CI-25, D-335, D-336).
# It needs git and sha256sum, and no credentials.
# Usage:
#   nightly-pin.sh read <pom>                      prints the validated pin as key=value lines
#   nightly-pin.sh changed <base> <head>           prints true when the pin lines of pom.xml differ between two commits, else false
#   nightly-pin.sh resolve <event> <sha> <head> <digest> <pom>
#                                                  prints the verified head and pin as key=value lines for $GITHUB_OUTPUT
#   nightly-pin.sh verify-jar <jar> <pom>          fails unless the provider JAR is the pinned one
#   nightly-pin.sh compare <pom> <default> <extended>
#                                                  fails unless both runs' evidence files show the pinned image and provider
#   nightly-pin.sh gate <head> <digest> <providers-sha> <run-url> <name=result>...
#                                                  prints the result as Markdown and fails unless every result is success
set -euo pipefail

fail() {
  echo "nightly-pin.sh: $*" >&2
  exit 1
}

prop() {
  local pom=$1 name=$2
  sed -n "s|^ *<keycloak\\.nightly\\.$name>\\(.*\\)</keycloak\\.nightly\\.$name> *\$|\\1|p" "$pom"
}

pin_lines() {
  grep -E '^ *<keycloak\.nightly\.[a-z.0-9]+>' || true
}

# the pin as key=value lines; a missing, duplicated or malformed value fails
read_pin() {
  local pom=$1 name key pattern value
  [ -f "$pom" ] || fail "no $pom"
  local sha='sha256:[0-9a-f]{64}'
  local snapshot='999\.0\.0-[0-9]{8}\.[0-9]{6}-[0-9]+'
  # output name, property name, pattern
  while read -r name key pattern; do
    value=$(prop "$pom" "$key")
    [ -n "$value" ] && [ "$(wc -l <<< "$value")" -eq 1 ] || fail "the pin $key in $pom is missing or not unique"
    [[ "$value" =~ ^$pattern$ ]] || fail "the pin $key in $pom is malformed: $value"
    echo "$name=$value"
  done <<LIST
image.digest image.digest $sha
platform.amd64 platform.amd64.digest $sha
platform.arm64 platform.arm64.digest $sha
providers.version providers.version $snapshot
providers.sha256 providers.sha256 [0-9a-f]{64}
private.version private.version $snapshot
services.version services.version $snapshot
LIST
}

value_of() {
  sed -n "s/^$2=//p" <<< "$1"
}

# the value of a key in a file that Java's Properties.store wrote, with its escapes undone; a missing, repeated or empty value fails
evidence() {
  local file=$1 key=$2 values
  values=$(sed -n "s/^${key//./\\.}=//p" "$file")
  [ -n "$values" ] && [ "$(wc -l <<< "$values")" -eq 1 ] || fail "$file: $key is missing, empty or repeated"
  sed -e 's/\\\([:=#! ]\)/\1/g' -e 's/\\\\/\\/g' <<< "$values"
}

case "${1:-}" in
  read)
    [ $# -eq 2 ] || fail "Usage: nightly-pin.sh read <pom>"
    read_pin "$2"
    ;;
  changed)
    [ $# -eq 3 ] || fail "Usage: nightly-pin.sh changed <base> <head>"
    base=$2
    head=$3
    # an unusable base or head counts as a change, so that the required checks apply
    if [[ "$base" =~ ^0*$ ]] || ! before=$(git show "$base:pom.xml" 2>/dev/null) || ! after=$(git show "$head:pom.xml" 2>/dev/null); then
      echo true
    elif [ "$(pin_lines <<< "$before")" == "$(pin_lines <<< "$after")" ]; then
      echo false
    else
      echo true
    fi
    ;;
  resolve)
    [ $# -eq 6 ] || fail "Usage: nightly-pin.sh resolve <event> <sha> <head> <digest> <pom>"
    event=$2 sha=$3 head=$4 digest=$5 pom=$6
    [[ "$sha" =~ ^[0-9a-f]{40}$ ]] || fail "the run's commit is not a full SHA: $sha"
    if [ "$event" == workflow_dispatch ]; then
      # a dispatched run tests the commit that GitHub started it on
      [ -z "$head" ] || [ "$head" == "$sha" ] || fail "the requested head $head is not the dispatched commit $sha"
      head=$sha
    fi
    [[ "$head" =~ ^[0-9a-f]{40}$ ]] || fail "the head to test is missing or not a full SHA: $head"
    actual=$(git rev-parse HEAD)
    [ "$actual" == "$head" ] || fail "the checkout is $actual, not the head $head"
    pin=$(read_pin "$pom")
    pinned=$(value_of "$pin" image.digest)
    [ -z "$digest" ] || [ "$digest" == "$pinned" ] || fail "the head pins the image $pinned, not the expected $digest"
    echo "head=$head"
    echo "digest=$pinned"
    echo "providers-version=$(value_of "$pin" providers.version)"
    echo "providers-sha256=$(value_of "$pin" providers.sha256)"
    echo "private-version=$(value_of "$pin" private.version)"
    echo "services-version=$(value_of "$pin" services.version)"
    ;;
  verify-jar)
    [ $# -eq 3 ] || fail "Usage: nightly-pin.sh verify-jar <jar> <pom>"
    [ -f "$2" ] || fail "no provider JAR $2"
    expected=$(value_of "$(read_pin "$3")" providers.sha256)
    actual=$(sha256sum "$2" | cut -d' ' -f1)
    [ "$actual" == "$expected" ] || fail "the provider JAR $2 has SHA-256 $actual, not the pinned $expected"
    echo "$actual"
    ;;
  compare)
    [ $# -eq 4 ] || fail "Usage: nightly-pin.sh compare <pom> <default> <extended>"
    pin=$(read_pin "$2")
    for file in "$3" "$4"; do
      [ -f "$file" ] || fail "no evidence $file"
      [ "$(evidence "$file" image.index)" == "$(value_of "$pin" image.digest)" ] || fail "$file: the tested image is not the pinned index"
      [ "$(evidence "$file" providers.version)" == "$(value_of "$pin" providers.version)" ] || fail "$file: the tested providers are not the pinned version"
      [ "$(evidence "$file" providers.sha256)" == "$(value_of "$pin" providers.sha256)" ] || fail "$file: the tested provider JAR is not the pinned one"
      case "$(evidence "$file" image.platform.architecture)" in
        amd64 | x86_64) arch=amd64 ;;
        arm64 | aarch64) arch=arm64 ;;
        *) fail "$file: the platform architecture is not amd64 or arm64" ;;
      esac
      [ "$(evidence "$file" image.platform)" == "$(value_of "$pin" "platform.$arch")" ] || fail "$file: the platform image is not the pinned $arch image"
    done
    for key in image.index image.platform image.platform.architecture providers.version providers.sha256; do
      first=$(evidence "$3" "$key") || exit 1
      second=$(evidence "$4" "$key") || exit 1
      [ "$first" == "$second" ] || fail "the default and extended runs differ in $key"
    done
    ;;
  gate)
    [ $# -ge 6 ] || fail "Usage: nightly-pin.sh gate <head> <digest> <providers-sha> <run-url> <name=result>..."
    head=$2 digest=$3 providers=$4 url=$5
    shift 5
    bad=0
    {
      echo "### Keycloak nightly compatibility"
      echo
      echo "- Run: $url"
      echo "- Head: \`${head:-unknown}\`"
      echo "- Image index: \`${digest:-unknown}\`"
      echo "- Provider JAR SHA-256: \`${providers:-unknown}\`"
      echo
      echo "| Check | Result |"
      echo "|---|---|"
      for item in "$@"; do
        result=${item#*=}
        [ "$result" == success ] || bad=1
        echo "| ${item%%=*} | ${result:-missing} |"
      done
    }
    [ -n "$head" ] && [ -n "$digest" ] && [ -n "$providers" ] || bad=1
    [ "$bad" -eq 0 ] || exit 1
    ;;
  *)
    fail "Usage: nightly-pin.sh read|changed|resolve|verify-jar|compare|gate ..."
    ;;
esac
