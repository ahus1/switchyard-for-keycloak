#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the security respin's image inventory (check-security-respin.sh, security_respin.py; R-REL-27 to R-REL-31, R-REL-33, R-REL-34)
# without a registry, a container or an RPM database: the release selection against a fake gh, and the pinning, label checks, extraction, comparison
# and cleanup against fake docker and rpm commands on the PATH. The fake docker refuses to start or run anything. They need python3 and jq.
# Usage: test-security-respin.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
root=$(mktemp -d dev/.generated/test-security-respin.XXXXXX)
root=$PWD/$root
trap 'rm -rf "$root"' EXIT
script=$PWD/.github/scripts/check-security-respin.sh
failures=0

mkdir -p "$root/bin"
cat > "$root/bin/docker" <<'SH'
#!/usr/bin/env bash
# fake docker: answers from the fixture directory $FIX and logs every call
set -u
echo "$*" >> "$FIX/docker.log"
key() { echo "${1//[\/:@]/_}"; }
case "$1 $2" in
  "buildx imagetools") f="$FIX/manifest/$(key "$4")"; [ "$6" = '{{json .Manifest}}' ] || f="$FIX/config/${4##*@}.json"
    [ -f "$f" ] && cat "$f" || exit 1 ;;
  "pull --quiet") [ ! -e "$FIX/fail-pull" ] ;;
  "create --platform") [ ! -e "$FIX/fail-create" ] || exit 1
    name="test-${4##*:}"; echo "$4" > "$FIX/container-$name"; echo "$name" ;;
  "cp "*) name=${2%%:*}; digest=$(cat "$FIX/container-$name" | sed 's/.*@//'); [ ! -e "$FIX/fail-cp" ] || exit 1
    case "$2" in *rpm*) cp -r "$FIX/db/$digest/rpm/." "$3" ;; *) cp "$FIX/db/$digest/os-release" "$3" ;; esac ;;
  "rm "*) rm -f "$FIX/container-$2" ;;
  *) echo "unexpected docker call: $*" >&2; exit 99 ;;
esac
SH
cat > "$root/bin/rpm" <<'SH'
#!/usr/bin/env bash
# fake rpm: the "database" is the query output itself
[ "$1" = --dbpath ] && [ "$3" = -qa ] || exit 2
grep -q UNREADABLE "$2/rpmdb.sqlite" && exit 1
cat "$2/rpmdb.sqlite"
SH
cat > "$root/bin/gh" <<'SH'
#!/usr/bin/env bash
[ ! -e "$FIX/gh-fail" ] || exit 1
cat "$FIX/releases.json"
[ ! -e "$FIX/gh-page-fail" ] || exit 1
SH
chmod +x "$root/bin/"*

# mkfix DIR [option...]: fixture of a release 1.2.3 whose image is built on an older base
# options: no-arm64, dup-amd64, label-name, label-split, unchanged, empty-db, unreadable-db, not-hummingbird, no-db, present-image
mkfix() {
  local dir=$1
  shift
  mkdir -p "$dir"
  python3 - "$dir" "$@" <<'PY'
import hashlib, json, os, sys
d, opts = sys.argv[1], set(sys.argv[2:])
dig = lambda s: "sha256:" + hashlib.sha256(s.encode()).hexdigest()
os.makedirs(d + "/manifest"); os.makedirs(d + "/config"); os.makedirs(d + "/present")
key = lambda r: r.replace("/", "_").replace(":", "_").replace("@", "_")
def write(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    open(path, "w").write(data)
def index(name, archs):
    manifests = [{"mediaType": "application/vnd.oci.image.manifest.v1+json", "digest": dig(f"{name}-{a}-{i}"), "platform": {"os": "linux", "architecture": a}}
                 for i, a in enumerate(archs)]
    return {"mediaType": "application/vnd.oci.image.index.v1+json", "digest": dig(name + "-index"), "manifests": manifests}
rel_archs = ["amd64", "amd64", "arm64"] if "dup-amd64" in opts else ["amd64"] if "no-arm64" in opts else ["amd64", "arm64"]
rel, base = index("released", rel_archs), index("base", ["amd64", "arm64"])
rr, br = "example.invalid/switchyard", "example.invalid/hi/openjdk"
for ref, idx in ((f"{rr}:1.2.3", rel), (f"{rr}@{rel['digest']}", rel), (f"{br}:21-runtime", base), (f"{br}@{base['digest']}", base)):
    write(f"{d}/manifest/{key(ref)}", json.dumps(idx))
label_base = base["digest"] if "unchanged" in opts else dig("old-base")
for m in rel["manifests"]:
    a = m["platform"]["architecture"]
    labels = {"org.opencontainers.image.base.name": "wrong" if "label-name" in opts and a == "arm64" else "registry.access.redhat.com/hi/openjdk:21-runtime",
              "org.opencontainers.image.base.digest": dig("other") if "label-split" in opts and a == "arm64" else label_base}
    write(f"{d}/config/{m['digest']}.json", json.dumps({"os": "linux", "architecture": a, "config": {"Labels": labels}}))
def rpmdb(side, a):
    a = {"amd64": "x86_64", "arm64": "aarch64"}[a]
    rows = [("glibc", 0, "2.39", "1" if side == "released" else "2", a), ("pam-libs", 0, "1.7.2", "4.2.hum1" if side == "base" else "4.1.hum1", a),
            ("tzdata", 0, "2026a", "1", "noarch"), ("gpg-pubkey", 0, "abc", "123", a)]
    if side == "base":
        rows.append(("new-lib", 1, "1.0", "1", a)); rows[2] = ("tzdata", 0, "2026b", "1", "noarch")
    else:
        rows.append(("old-lib", 0, "1.0", "1", a))
    return "".join("\t".join(map(str, r)) + "\n" for r in rows)
for side, idx, r in (("released", rel, rr), ("base", base, br)):
    for m in idx["manifests"]:
        a = m["platform"]["architecture"]
        data = "UNREADABLE\n" if "unreadable-db" in opts else "gpg-pubkey\t0\tabc\t123\t" + a + "\n" if "empty-db" in opts else rpmdb(side, a)
        if "no-db" not in opts:
            write(f"{d}/db/{m['digest']}/rpm/rpmdb.sqlite", data)
        else:
            os.makedirs(f"{d}/db/{m['digest']}/rpm", exist_ok=True)
        write(f"{d}/db/{m['digest']}/os-release", 'ID=fedora\nNAME="Hummingbird OS"\n' if "not-hummingbird" in opts else 'ID="hummingbird"\n')
        if "present-image" in opts:
            open(f"{d}/present/{key(r + '@' + m['digest'])}", "w").close()
PY
}

run() { # run FIXTURE ARGS...: the script with the fakes on the PATH
  local fix=$1 fakes="$root/bin:"
  shift
  [ -z "${real_rpm:-}" ] || fakes=
  FIX=$fix PATH="$fakes$PATH" SECURITY_RESPIN_IMAGE=example.invalid/switchyard SECURITY_RESPIN_BASE=example.invalid/hi/openjdk:21-runtime \
    "$script" "$@"
}

check() { # check NAME CONDITION-COMMAND...
  local name=$1
  shift
  if "$@" > /dev/null; then echo "ok   $name"; else echo "FAIL $name" >&2; failures=$((failures + 1)); fi
}

expect_fail() { # expect_fail NAME PATTERN FIXTURE ARGS...
  local name=$1 pattern=$2 out
  shift 2
  if out=$(run "$@" 2>&1); then echo "FAIL $name: succeeded" >&2; failures=$((failures + 1))
  elif ! grep -q -E "$pattern" <<< "$out"; then echo "FAIL $name: no '$pattern' in: $out" >&2; failures=$((failures + 1))
  else echo "ok   $name"; fi
}

no_leftovers() { # every container that the run created is gone, and nothing was started
  [ -z "$(ls "$1"/container-* 2> /dev/null)" ] && ! grep -q -E '^(start|run|exec|restart) ' "$1/docker.log"
}

# --- release selection
fix=$root/releases
mkdir -p "$fix"
echo '[[{"tag_name":"v0.9.0","draft":false,"prerelease":false}],[{"tag_name":"v0.10.0","draft":false,"prerelease":false},{"tag_name":"v1.0.0","draft":true,"prerelease":false},{"tag_name":"v2.0.0-rc1","draft":false,"prerelease":true},{"tag_name":"nightly","draft":false,"prerelease":true}]]' > "$fix/releases.json"
check "the highest stable release is selected numerically" test "$(run "$fix" release)" = 0.10.0
touch "$fix/gh-page-fail"
expect_fail "a later page failure fails" "cannot be listed" "$fix" release
rm "$fix/gh-page-fail"
echo '[[{"tag_name":"nightly","draft":false,"prerelease":true}]]' > "$fix/releases.json"
expect_fail "no stable release fails" "no published stable release" "$fix" release
touch "$fix/gh-fail"
expect_fail "a failing listing fails" "cannot be listed" "$fix" release
rm "$fix/gh-fail"

# --- the inspection
fix=$root/changed
mkfix "$fix"
out=$root/out-changed
if run "$fix" inspect 1.2.3 "$out" > "$root/log" 2>&1; then
  check "a changed base is compared" test "$(cat "$out/result")" = unchanged=false
  check "pins record the index digests" grep -q '^base_index=sha256:' "$out/pins"
  for arch in amd64 arm64; do
    # shellcheck disable=SC2016 # the jq program's variables
    check "$arch: changed, added and removed packages, noarch included" \
      jq -e --arg a "$arch" '.architecture == $a
        and ([.changed[] | .name] | sort) == ["glibc", "pam-libs", "tzdata"]
        and ([.changed[] | select(.name == "tzdata") | .arch] == ["noarch"])
        and ([.added[].name] == ["new-lib"]) and ([.removed[].name] == ["old-lib"])
        and ([.changed[] | select(.name == "pam-libs") | .old.release, .new.release] == ["4.1.hum1", "4.2.hum1"])' "$out/changes-$arch.json"
  done
  check "the signing key is not an ordinary package" bash -c "! grep -q gpg-pubkey '$out/released-amd64.json'"
  check "containers are removed and nothing is started" no_leftovers "$fix"
  check "the shared image cache is left alone" bash -c "! grep -q '^rmi ' '$fix/docker.log'"
else
  echo "FAIL a changed base is compared: $(cat "$root/log")" >&2
  failures=$((failures + 1))
fi
out2=$root/out-changed-again
run "$fix" inspect 1.2.3 "$out2" > /dev/null 2>&1
check "a second run gives the same result" diff -r "$out" "$out2"
expect_fail "an existing output directory is refused" "Refusing to overwrite" "$fix" inspect 1.2.3 "$out"
expect_fail "an invalid version is refused" "not <major>" "$fix" inspect 1.2 "$root/out-x"

fix=$root/unchanged
mkfix "$fix" unchanged
run "$fix" inspect 1.2.3 "$root/out-unchanged" > /dev/null
check "unchanged is recorded" test "$(cat "$root/out-unchanged/result")" = unchanged=true
check "no image is pulled for an unchanged base" bash -c "! grep -q '^pull' '$fix/docker.log'"
check "no inventory is written for an unchanged base" test ! -e "$root/out-unchanged/changes-amd64.json"

fix=$root/no-arm64
mkfix "$fix" no-arm64
expect_fail "a missing platform fails" "0 linux/arm64 manifests" "$fix" inspect 1.2.3 "$root/out-a"
fix=$root/dup
mkfix "$fix" dup-amd64
expect_fail "a duplicate platform fails" "2 linux/amd64 manifests" "$fix" inspect 1.2.3 "$root/out-b"
fix=$root/label-name
mkfix "$fix" label-name
expect_fail "an unexpected base name fails" "base name" "$fix" inspect 1.2.3 "$root/out-c"
fix=$root/label-split
mkfix "$fix" label-split
expect_fail "different base digests fail" "different base digests" "$fix" inspect 1.2.3 "$root/out-d"
check "labels are checked before any image is pulled" bash -c "! grep -q '^pull' '$fix/docker.log'"
fix=$root/nohum
mkfix "$fix" not-hummingbird
expect_fail "a foreign OS fails" "not a Hummingbird image" "$fix" inspect 1.2.3 "$root/out-e"
check "cleanup after a failed check" no_leftovers "$fix"
fix=$root/unreadable
mkfix "$fix" unreadable-db
expect_fail "an unreadable database fails" "cannot be read" "$fix" inspect 1.2.3 "$root/out-f"
check "cleanup after an unreadable database" no_leftovers "$fix"
fix=$root/empty
mkfix "$fix" empty-db
expect_fail "an inventory without ordinary packages fails" "no valid inventory" "$fix" inspect 1.2.3 "$root/out-g"
fix=$root/nodb
mkfix "$fix" no-db
expect_fail "a missing database fails" "no SQLite RPM database" "$fix" inspect 1.2.3 "$root/out-h"
check "cleanup after a missing database" no_leftovers "$fix"
fix=$root/fail-cp
mkfix "$fix"
touch "$fix/fail-cp"
expect_fail "a failed copy fails" "cannot be copied" "$fix" inspect 1.2.3 "$root/out-i"
check "cleanup after a failed copy removes the container" no_leftovers "$fix"
check "cleanup leaves the shared image cache alone" bash -c "! grep -q '^rmi ' '$fix/docker.log'"
fix=$root/fail-create
mkfix "$fix"
touch "$fix/fail-create"
expect_fail "a failed create fails" "cannot be created" "$fix" inspect 1.2.3 "$root/out-j"
check "cleanup after a failed create does not remove unowned containers" bash -c "! grep -q '^rm ' '$fix/docker.log'"
fix=$root/present
mkfix "$fix" present-image
touch "$fix/fail-cp"
expect_fail "a failed copy of present images fails" "cannot be copied" "$fix" inspect 1.2.3 "$root/out-k"
check "images that existed before are kept" bash -c "! grep -q '^rmi ' '$fix/docker.log'"
fix=$root/fail-pull
mkfix "$fix"
touch "$fix/fail-pull"
expect_fail "a failed pull fails" "cannot be pulled" "$fix" inspect 1.2.3 "$root/out-l"
check "no output directory after a failure" test ! -e "$root/out-l/result"

# --- the advisory step
run "$root/unchanged" advisories "$root/out-unchanged" > "$root/log"
check "an unchanged base has no fixes and makes no request" test "$(jq -c . "$root/out-unchanged/fixes.json")" = '{"fixes":[],"ignored":[]}'
expect_fail "an existing fixes file is refused" "Refusing to overwrite" "$root/unchanged" advisories "$root/out-unchanged"
expect_fail "a directory without a result fails" "no inspection result" "$root/unchanged" advisories "$root/nowhere"

# --- the advisory step against a fake loopback API that serves the captured real RHSA-2026:105294 and an advisory of another product
testdata=$PWD/.github/scripts/security-respin-testdata
serve_api() { # serve_api MODE: starts the fake API, sets api_pid and api_url
  rm -f "$root/api.port"
  python3 - "$testdata" "$1" "$root/api.port" "$root/api.log" > /dev/null 2>&1 <<'PY' &
import http.server, json, sys, urllib.parse
data, mode, portfile, logfile = sys.argv[1:5]
load = lambda n: json.load(open(f"{data}/{n}"))
other = {"document": {"tracking": {"id": "RHSA-2026:2"}}, "vulnerabilities": [{"cve": "CVE-2026-5001", "product_status": {"fixed": ["AppStream-10.0:pam-libs-0:1.6.1-8.el10_0.1.x86_64"]}}],
         "product_tree": {"branches": [], "relationships": []}}
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        url = urllib.parse.urlsplit(self.path)
        query = urllib.parse.parse_qs(url.query)
        open(logfile, "a").write(self.path + "\n")
        path = urllib.parse.unquote(url.path)
        if path == "/csaf.json":
            body = (load("search-pam-libs.json") + [{"RHSA": "RHBA-2026:3", "released_packages": ["pam-libs-0:1.7.2-4.2.hum1@x86_64"]},
                                                       {"RHSA": "RHSA-2026:2", "released_packages": ["pam-libs-0:1.6.1-8.el10_0.1.x86_64", "pam-libs-0:1.7.2-4.2.hum1@x86_64"]},
                                                       {"RHSA": "RHSA-2026:4", "released_packages": ["pam-libs-0:1.6.1-8.el10_0.1.x86_64"]}]) if query["page"] == ["1"] else []
        elif path == "/cve.json":
            body = load("cve-137898.json") if query["page"] == ["1"] else []
        elif path == "/csaf/RHSA-2026:105294.json":
            body = load("RHSA-2026_105294.csaf.json")
        elif path == "/csaf/RHSA-2026:2.json" and mode == "ok":
            body = other
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps(body).encode())
    def log_message(self, *args):
        pass
server = http.server.HTTPServer(("127.0.0.1", 0), H)
open(portfile, "w").write(str(server.server_port))
server.serve_forever()
PY
  api_pid=$!
  for _ in $(seq 50); do [ -s "$root/api.port" ] && break; sleep 0.1; done
  api_url=http://127.0.0.1:$(cat "$root/api.port")
}
trap 'kill "${api_pid:-}" 2> /dev/null || true; rm -rf "$root"' EXIT
real_rpm=1 # the version comparison needs the real rpm, not the fake one
serve_api ok
export SECURITY_RESPIN_API=$api_url
run "$root/changed" advisories "$out" > "$root/log" 2>&1 || { echo "FAIL advisories: $(cat "$root/log")" >&2; failures=$((failures + 1)); }
check "the changed packages' qualifying fix is found for both architectures" \
  jq -e '(.fixes | map([.package, .architecture, .rpm_arch, .old, .new, .advisory, .cve, .severity]) | sort)
    == [["pam-libs", "amd64", "x86_64", "0:1.7.2-4.1.hum1", "0:1.7.2-4.2.hum1", "RHSA-2026:105294", "CVE-2026-137898", "important"],
        ["pam-libs", "arm64", "aarch64", "0:1.7.2-4.1.hum1", "0:1.7.2-4.2.hum1", "RHSA-2026:105294", "CVE-2026-137898", "important"]]
    and .ignored == []' "$out/fixes.json"
check "advisories with hardened packages are read in full, including another product's" \
  bash -c "grep -q 'csaf/RHSA-2026%3A105294.json' '$root/api.log' && grep -q 'csaf/RHSA-2026%3A2.json' '$root/api.log'"
check "other products' package lists and bug fix advisories are not read" bash -c "! grep -q 'RHBA\\|RHSA-2026%3A4' '$root/api.log'"
check "only the fake API was asked" bash -c "! grep -q 'access.redhat.com' '$root/api.log'"
kill "$api_pid"
wait "$api_pid" 2> /dev/null || true
cp -r "$out" "$root/out-failing"
rm "$root/out-failing/fixes.json"
serve_api missing-document
export SECURITY_RESPIN_API=$api_url
expect_fail "an advisory that cannot be read fails instead of meaning no fix" "answered 404" "$root/changed" advisories "$root/out-failing"
check "no fixes file after a failure" test ! -e "$root/out-failing/fixes.json"
kill "$api_pid"
wait "$api_pid" 2> /dev/null || true
rm -rf "$root/out-failing"
unset SECURITY_RESPIN_API

# --- the pure checks
check "the helper's unit tests pass" python3 -B .github/scripts/test_security_respin.py

if [ "$failures" != 0 ]; then echo "$failures check(s) failed." >&2; exit 1; fi
echo "All security respin checks passed."
