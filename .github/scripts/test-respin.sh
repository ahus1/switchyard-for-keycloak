#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the respin helpers (respin-context.sh, respin-tags.sh, respin-publish.sh; R-REL-10, R-REL-25, R-REL-26) without a registry or a build:
# the context from a released JAR and ZIP, the numbering against a local mock of the Quay tag API (paginated, old and new releases, errors,
# malformed answers), and the publication order with fake skopeo and publisher commands: a conflicting tag, an unavailable registry, a stale number
# and a failing alias. They need python3, curl, jq and unzip. Usage: test-respin.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
root=$(mktemp -d dev/.generated/test-respin.XXXXXX)
root=$PWD/$root
server=
cleanup() {
  [ -z "$server" ] || kill "$server" 2> /dev/null || true
  rm -rf "$root"
}
trap cleanup EXIT
scripts=.github/scripts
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

# expect_out NAME EXPECTED COMMAND...: the command must succeed and print exactly the expected output
expect_out() {
  local name=$1 expected=$2 out
  shift 2
  if ! out=$("$@" 2>&1); then
    echo "FAIL $name: $out" >&2
    failures=$((failures + 1))
  elif [ "$out" != "$expected" ]; then
    echo "FAIL $name: got '$out', expected '$expected'" >&2
    failures=$((failures + 1))
  else
    echo "ok   $name"
  fi
}

expect_ok() {
  local name=$1 out
  shift
  if out=$("$@" 2>&1); then echo "ok   $name"; else echo "FAIL $name: $out" >&2; failures=$((failures + 1)); fi
}

# --- the workflow's job boundaries

# the workflow is read as text, in the layout that this repository writes (jobs two spaces in, steps six), so that no YAML library is needed;
# a layout that it does not understand fails the check
expect_ok "the respin jobs have the permissions, credentials and dependencies they need" python3 - <<'PY'
import re
text = open(".github/workflows/respin.yml").read()
assert re.search(r"^permissions: \{\}$", text, re.M), "the workflow default must grant nothing"
head, _, body = text.partition("\njobs:\n")
assert body, "no jobs"
parts = re.split(r"^  ([a-z]+):$", body, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
assert set(jobs) == {"prepare", "build", "scan", "publish"}, f"unexpected jobs {sorted(jobs)}"

def needs(job):
    m = re.search(r"^    needs: (\[([a-z, ]+)\]|[a-z]+)$", jobs[job], re.M)
    return set() if not m else set((m.group(2) or m.group(1)).replace(" ", "").split(","))

for name, job in jobs.items():
    steps = re.split(r"^      - ", job, flags=re.M)[1:]
    assert steps, f"{name} has no steps"
    checkouts = [st for st in steps if re.match(r"(?:name: .*\n\s+)?uses: actions/checkout@", st)]
    assert checkouts, f"{name} does not check out"
    for st in checkouts:
        assert re.search(r"^\s+persist-credentials: false$", st, re.M), f"{name} persists credentials"
    # a private repository needs contents: read to check out, and nothing else is granted
    m = re.search(r"^    permissions:\n((?:      [a-z-]+: [a-z]+\n)+)", job, re.M)
    assert m and m.group(1) == "      contents: read\n", f"{name} must have exactly contents: read"
    assert ("${{ secrets.QUAY" in job) == (name == "publish"), f"{name} and the Quay secrets"
    assert bool(re.search(r"^    environment: quay$", job, re.M)) == (name == "publish"), f"{name} and the quay environment"
    assert not re.findall(r"secrets\.(?!QUAY_USERNAME|QUAY_PASSWORD)\w+", job.replace("scan-secrets.sh", "")), f"{name} uses another secret"

assert needs("prepare") == set() and needs("build") == {"prepare"}
assert needs("scan") == {"build"}
assert needs("publish") == {"prepare", "build", "scan"}
for name in ("scan", "publish"):
    downloads = re.findall(r"uses: actions/download-artifact@.*\n(?:\s+.*\n)*?\s+artifact-ids: (.*)", jobs[name])
    assert downloads == ["${{ needs.build.outputs.artifact-id }}"], f"{name} must download the build artifact by ID"
    assert jobs[name].count("download-artifact@") == 1, f"{name} downloads more than the build artifact"
PY

# --- the context of a release

v=1.2.3
release=$root/release
mkdir -p "$release" "$root/zip/switchyard-$v/licenses"
echo jar > "$release/switchyard-$v.jar"
echo licence > "$root/zip/switchyard-$v/LICENSE.txt"
echo notice > "$root/zip/switchyard-$v/NOTICE"
echo third > "$root/zip/switchyard-$v/licenses/switchyard-proxy-THIRD-PARTY.txt"
(cd "$root/zip" && python3 -c "
import shutil; shutil.make_archive('$release/switchyard-$v', 'zip', '.')")
for f in "switchyard-$v.jar" "switchyard-$v.zip"; do (cd "$release" && sha256sum "$f" > "$f.sha256"); done
echo "FROM scratch" > "$root/Dockerfile"

ctx() { "$scripts/respin-context.sh" "$v" "${1:-$release}" "$root/Dockerfile" "$root/ctx-$RANDOM-$2"; }
expect_ok "the context holds the released files" bash -c "'$scripts/respin-context.sh' $v '$release' '$root/Dockerfile' '$root/ctx'"
for pair in Dockerfile:"FROM scratch" switchyard.jar:jar LICENSE.txt:licence NOTICE:notice THIRD-PARTY.txt:third; do
  if [ "$(cat "$root/ctx/${pair%%:*}")" = "${pair#*:}" ]; then echo "ok   context file ${pair%%:*}"; else echo "FAIL context file ${pair%%:*}" >&2; failures=$((failures + 1)); fi
done
expect_fail "an existing context is refused" "Refusing to reuse" "$scripts/respin-context.sh" $v "$release" "$root/Dockerfile" "$root/ctx"

cp -r "$release" "$root/bad-jar"
echo tampered > "$root/bad-jar/switchyard-$v.jar"
expect_fail "a JAR that does not match its checksum is rejected" "does not match" ctx "$root/bad-jar" a
cp -r "$release" "$root/bad-zip"
echo tampered >> "$root/bad-zip/switchyard-$v.zip"
expect_fail "a ZIP that does not match its checksum is rejected" "does not match" ctx "$root/bad-zip" b
cp -r "$release" "$root/no-sum"
rm "$root/no-sum/switchyard-$v.zip.sha256"
expect_fail "a missing checksum is rejected" "lacks" ctx "$root/no-sum" c
cp -r "$release" "$root/other-name"
sed 's/switchyard-1.2.3.jar/other.jar/' "$release/switchyard-$v.jar.sha256" > "$root/other-name/switchyard-$v.jar.sha256"
expect_fail "a checksum for another file is rejected" "malformed" ctx "$root/other-name" d
rm -rf "$root/zip/switchyard-$v/NOTICE" "$root/nonotice"
mkdir "$root/nonotice"
cp "$release"/switchyard-$v.jar* "$root/nonotice/"
(cd "$root/zip" && python3 -c "
import shutil; shutil.make_archive('$root/nonotice/switchyard-$v', 'zip', '.')")
(cd "$root/nonotice" && sha256sum "switchyard-$v.zip" > "switchyard-$v.zip.sha256")
expect_fail "a ZIP without the notice is rejected" "exactly once" ctx "$root/nonotice" e

# --- the numbering against a mock of the Quay tag API

cat > "$root/mock.py" <<'PY'
import http.server, json, sys, urllib.parse
config = sys.argv[1]
class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        page = q.get("page", ["1"])[0]
        with open(config) as f:
            pages = json.load(f)
        status, body = pages.get(page, [404, "{}"])
        data = body.encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
    def log_message(self, *args):
        pass
server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
print(server.server_address[1], flush=True)
server.serve_forever()
PY
echo '{}' > "$root/pages.json"
python3 "$root/mock.py" "$root/pages.json" > "$root/port" &
server=$!
for _ in $(seq 1 50); do [ -s "$root/port" ] && break; sleep 0.1; done
RESPIN_TAGS_API="http://127.0.0.1:$(cat "$root/port")/tag/"
export RESPIN_TAGS_API

# pages NAME...: the answers of the mock, one per page; a name is a JSON array of tags, or ERROR:<status>, or RAW:<body>
pages() {
  python3 - "$root/pages.json" "$@" <<'PY'
import json, sys
out, items = sys.argv[1], sys.argv[2:]
result = {}
for i, item in enumerate(items, 1):
    if item.startswith("ERROR:"):
        result[str(i)] = [int(item[6:]), "{}"]
    elif item.startswith("RAW:"):
        result[str(i)] = [200, item[4:]]
    else:
        names = json.loads(item)
        result[str(i)] = [200, json.dumps({"page": i, "has_additional": i < len(items), "tags": [{"name": n} for n in names]})]
json.dump(result, open(out, "w"))
PY
}
next() { "$scripts/respin-tags.sh" next "$1"; }

pages '[]'
expect_out "a release without numbered tags starts at 1" 1 next 1.2.3
pages '["1.2.3","latest","1.2.3-0"]'
expect_out "an initial -0 image is followed by -1" 1 next 1.2.3
pages '["1.2.3","1.2.3-1","1.2.3-2"]'
expect_out "the next respin follows the highest number" 3 next 1.2.3
pages '["1.2.3-1","1.2.3-9"]' '["1.2.3-10","1.2.30-50","11.2.3-40","1.2.3-x","1.2.3-5-rc"]' '["1.2.3-2"]'
expect_out "the highest number is found across pages and compared numerically" 11 next 1.2.3
pages '["1.2.3-1"]' '[]' '["1.2.3-7"]'
expect_out "a tag on a later page after an empty page counts" 8 next 1.2.3
pages '["1.2.3-1"]' 'ERROR:500'
expect_fail "an error on a later page fails" "HTTP 500" next 1.2.3
pages 'ERROR:401'
expect_fail "an authorization error fails" "HTTP 401" next 1.2.3
pages 'ERROR:404'
expect_fail "a missing listing is an error, not an empty release" "HTTP 404" next 1.2.3
pages 'RAW:not json'
expect_fail "a non-JSON answer fails" "malformed" next 1.2.3
pages 'RAW:{"tags":"x","has_additional":false}'
expect_fail "an answer without a tag list fails" "malformed" next 1.2.3
pages 'RAW:{"tags":[{"name":"1.2.3-1"}]}'
expect_fail "an answer without the continuation flag fails" "malformed" next 1.2.3
pages 'RAW:{"tags":[{"id":1}],"has_additional":false}'
expect_fail "a tag without a name fails" "malformed" next 1.2.3
pages 'RAW:{"tags":[],"has_additional":true,"page":1}' 'RAW:{"tags":[],"has_additional":false,"page":1}'
expect_fail "a page that repeats an earlier one fails" "malformed" next 1.2.3
echo '{"1":[200,"{\"tags\":[],\"has_additional\":true}"],"2":[200,"{\"tags\":[],\"has_additional\":true}"]}' > "$root/pages.json"
expect_fail "an endless listing fails" "more than|malformed|HTTP" env RESPIN_TAGS_API="http://127.0.0.1:$(cat "$root/port")/tag/" "$scripts/respin-tags.sh" next 1.2.3
expect_fail "an unavailable API fails" "unavailable" env RESPIN_TAGS_API=http://127.0.0.1:1/tag/ "$scripts/respin-tags.sh" next 1.2.3
expect_fail "an invalid version is rejected" "is not <major>" next 1.2

# --- the publication

mkdir -p "$root/bin"
cat > "$root/bin/skopeo" <<'SH'
#!/usr/bin/env bash
case "${FAKE_SKOPEO:-missing}" in
  missing) echo "FATA[0000] reading manifest 1.2.3-1 in example/switchyard: manifest unknown" >&2; exit 1 ;;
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
export RESPIN_PUBLISH_IMAGE=$root/bin/publisher PUBLISH_LOG=$root/publish.log
repo=registry.example/switchyard

publish() { : > "$PUBLISH_LOG"; env "PATH=$root/bin:$PATH" "$@" "$scripts/respin-publish.sh" "$root/archive.tar" "$(printf 'a%.0s' {1..64})" "${V:-1.2.3}" "${N:-1}" "${LATEST:-true}" "$repo"; }
expect_published() {
  local got
  got=$(tr '\n' ' ' < "$PUBLISH_LOG")
  if [ "$got" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1: published '$got'" >&2; failures=$((failures + 1)); fi
}

pages '["1.2.3"]'
expect_ok "a respin of an older release publishes the numbered tag, the version and latest" publish FAKE_SKOPEO=missing
expect_published "the numbered tag is published before its aliases" "$repo:1.2.3-1 $repo:1.2.3 $repo:latest "
LATEST=false publish FAKE_SKOPEO=missing > /dev/null
expect_published "latest stays when the release is not the highest" "$repo:1.2.3-1 $repo:1.2.3 "
expect_fail "an existing numbered tag is not replaced" "exists already" publish FAKE_SKOPEO=present
expect_published "nothing is published over an existing tag" ""
expect_fail "an authorization error is not read as a missing tag" "cannot be told" publish FAKE_SKOPEO=denied
expect_fail "an unavailable registry is not read as a missing tag" "cannot be told" publish FAKE_SKOPEO=unavailable
expect_published "nothing is published when the tag state is unknown" ""
pages '["1.2.3-1","1.2.3-2"]'
expect_fail "a stale number is refused" "not the planned 1" publish FAKE_SKOPEO=missing
expect_published "nothing is published with a stale number" ""
pages 'ERROR:503'
expect_fail "an unavailable tag API stops the publication" "HTTP 503" publish FAKE_SKOPEO=missing
expect_published "nothing is published without the tag listing" ""
pages '["1.2.3-1","1.2.3-2"]'
N=3 expect_ok "a later respin continues after the existing ones" publish FAKE_SKOPEO=missing
pages '["1.2.3-1"]'
N=2 expect_fail "an alias failure reports the partial publication" "Partial publication: .*1.2.3-2 is published" publish FAKE_SKOPEO=missing FAIL_TAG=1.2.3
expect_published "latest is not moved after a failed version alias" "$repo:1.2.3-2 $repo:1.2.3 "
N=2 expect_fail "a failing numbered push publishes no alias" "publication of .* failed" publish FAKE_SKOPEO=missing FAIL_TAG=1.2.3-2
expect_published "no alias moves when the numbered tag fails" "$repo:1.2.3-2 "
expect_fail "an empty auth file is refused" "auth file" env REGISTRY_AUTH_FILE="$root/absent.json" "$scripts/respin-publish.sh" a "$(printf 'a%.0s' {1..64})" 1.2.3 2 true
expect_fail "a zero number is refused" "positive integer" "$scripts/respin-publish.sh" a "$(printf 'a%.0s' {1..64})" 1.2.3 0 true

if [ "$failures" != 0 ]; then
  echo "$failures respin helper check(s) failed" >&2
  exit 1
fi
echo "All respin helper checks passed"
