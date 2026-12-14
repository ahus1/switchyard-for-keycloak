#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the OCI image helpers (build-image.sh --export, scan-secrets.sh oci, preflight.sh --oci, publish-image.sh; R-REL-19, R-REL-20, R-REL-23, D-324)
# on small generated image archives: both platforms, a missing, a duplicate and an unexpected platform, a clean image, a synthetic secret in each platform,
# scanner and Preflight failures, a checksum mismatch, digest-preserving publication to a local registry and the cleanup of what the checks create.
# They need skopeo and the Trivy that .github/tools.env pins on the PATH or in dev/.generated/tools, Docker for the registry,
# and, with TEST_IMAGE_BUILD=1, Docker Buildx for an export of a real two-platform build. Usage: test-image-oci.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated/tools
PATH="$PWD/dev/.generated/tools:$PATH"
root=$(mktemp -d dev/.generated/test-image-oci.XXXXXX)
root=$PWD/$root
run=oci-test-$$-$RANDOM
failures=0
containers=()
builder=
cleanup() {
  local c
  for c in "${containers[@]}"; do docker rm -f "$c" > /dev/null 2>&1 || true; done
  [ -z "$builder" ] || docker buildx rm "$builder" > /dev/null 2>&1 || true
  rm -rf "$root"
}
trap cleanup EXIT

scripts=.github/scripts

# a docker wrapper that notes the IDs of the containers that this test's runs create, so cleanup is checked on those only
real_docker=$(command -v docker)
mkdir -p "$root/bin-docker"
cat > "$root/bin-docker/docker" <<SH
#!/usr/bin/env bash
"$real_docker" "\$@" || exit \$?
if [ "\${1:-}" = run ]; then
  for a in "\$@"; do
    [ "\$prev" = --cidfile ] && [ -s "\$a" ] && [[ \$a == */registry.cid ]] && cat "\$a" >> "$root/created.ids" && echo >> "$root/created.ids"
    prev=\$a
  done
fi
SH
chmod +x "$root/bin-docker/docker"
PATH="$root/bin-docker:$PATH"

# expect_fail NAME PATTERN COMMAND...: the command must fail and its output must match the pattern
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

# expect_ok NAME COMMAND...
expect_ok() {
  local name=$1 out
  shift
  if out=$("$@" 2>&1); then
    echo "ok   $name"
  else
    echo "FAIL $name: $out" >&2
    failures=$((failures + 1))
  fi
}

# image NAME PLATFORMS [SECRET_PLATFORM]: an OCI image archive $root/NAME.tar whose index holds the space-separated platforms, in the order given,
# each with one layer, and a synthetic private key in the layer of the secret platform
image() {
  python3 - "$root/$1.tar" "$2" "${3:-}" <<'PY'
import hashlib, io, json, os, sys, tarfile, base64
dest, platforms, secret = sys.argv[1], sys.argv[2].split(), sys.argv[3]
blobs = {}
def add(data):
    d = hashlib.sha256(data).hexdigest()
    blobs[d] = data
    return d, len(data)
def layer(content):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as t:
        info = tarfile.TarInfo("app/data.txt"); info.size = len(content); t.addfile(info, io.BytesIO(content))
    return buf.getvalue()
manifests = []
for i, p in enumerate(platforms):
    os_, arch = p.split("/")
    content = b"hello " + p.encode()
    if p == secret:
        body = base64.b64encode(os.urandom(900)).decode()
        content = ("-----BEGIN RSA PRIVATE KEY-----\n" + "\n".join(body[j:j+64] for j in range(0, len(body), 64)) + "\n-----END RSA PRIVATE KEY-----\n").encode()
    lt = layer(content)
    ld, ls = add(lt)
    cfg = json.dumps({"architecture": arch, "os": os_, "config": {}, "rootfs": {"type": "layers", "diff_ids": ["sha256:" + hashlib.sha256(lt).hexdigest()]}}).encode()
    cd, cs = add(cfg)
    m = json.dumps({"schemaVersion": 2, "mediaType": "application/vnd.oci.image.manifest.v1+json",
        "config": {"mediaType": "application/vnd.oci.image.config.v1+json", "digest": "sha256:" + cd, "size": cs},
        "layers": [{"mediaType": "application/vnd.oci.image.layer.v1.tar", "digest": "sha256:" + ld, "size": ls}]}).encode()
    md, ms = add(m)
    manifests.append({"mediaType": "application/vnd.oci.image.manifest.v1+json", "digest": "sha256:" + md, "size": ms, "platform": {"architecture": arch, "os": os_}})
idx = json.dumps({"schemaVersion": 2, "mediaType": "application/vnd.oci.image.index.v1+json", "manifests": manifests}).encode()
xd, xs = add(idx)
with tarfile.open(dest, "w") as t:
    def put(name, data):
        info = tarfile.TarInfo(name); info.size = len(data); t.addfile(info, io.BytesIO(data))
    put("oci-layout", b'{"imageLayoutVersion":"1.0.0"}')
    put("index.json", json.dumps({"schemaVersion": 2, "manifests": [{"mediaType": "application/vnd.oci.image.index.v1+json", "digest": "sha256:" + xd, "size": xs}]}).encode())
    for d, data in blobs.items():
        put("blobs/sha256/" + d, data)
PY
  sha256sum "$root/$1.tar" | cut -d' ' -f1 > "$root/$1.sha"
}
sum() { cat "$root/$1.sha"; }

image clean "linux/amd64 linux/arm64"
image missing "linux/amd64"
image duplicate "linux/amd64 linux/amd64 linux/arm64"
image unexpected "linux/amd64 linux/arm64 linux/s390x"
image secret-arm "linux/amd64 linux/arm64" linux/arm64
image secret-amd "linux/amd64 linux/arm64" linux/amd64

# shellcheck source=.github/scripts/image-oci.sh
. "$scripts/image-oci.sh"
trivy_ok() { oci_require_trivy; }
expect_ok "the pinned Trivy is on the PATH" trivy_ok

expect_ok "a clean image passes both platform scans" "$scripts/scan-secrets.sh" oci "$root/clean.tar" "$(sum clean)"
expect_fail "a missing platform is rejected" "holds platforms" "$scripts/scan-secrets.sh" oci "$root/missing.tar" "$(sum missing)"
expect_fail "a duplicate platform is rejected" "holds platforms" "$scripts/scan-secrets.sh" oci "$root/duplicate.tar" "$(sum duplicate)"
expect_fail "an unexpected platform is rejected" "holds platforms" "$scripts/scan-secrets.sh" oci "$root/unexpected.tar" "$(sum unexpected)"
expect_fail "a secret in arm64 is found" "PRIVATE KEY|SECRET|Secret" "$scripts/scan-secrets.sh" oci "$root/secret-arm.tar" "$(sum secret-arm)"
expect_fail "a secret in amd64 is found" "PRIVATE KEY|SECRET|Secret" "$scripts/scan-secrets.sh" oci "$root/secret-amd.tar" "$(sum secret-amd)"
expect_fail "a wrong checksum is rejected" "Checksum of" "$scripts/scan-secrets.sh" oci "$root/clean.tar" "$(printf '0%.0s' {1..64})"
expect_fail "a malformed checksum is rejected" "Invalid SHA-256" "$scripts/scan-secrets.sh" oci "$root/clean.tar" "abc"
expect_fail "a missing archive is rejected" "does not exist" "$scripts/scan-secrets.sh" oci "$root/absent.tar" "$(sum clean)"

mkdir -p "$root/bin-fail" "$root/bin-old"
pinned=$(sed -n 's/^TRIVY_VERSION=//p' .github/tools.env)
# shellcheck disable=SC2016
printf '#!/usr/bin/env bash\n[ "$1" != --version ] || { echo "Version: %s"; exit 0; }\necho "scanner broke" >&2\nexit 2\n' "$pinned" > "$root/bin-fail/trivy"
printf '#!/usr/bin/env bash\necho "Version: 0.1.0"\n' > "$root/bin-old/trivy"
chmod +x "$root/bin-fail/trivy" "$root/bin-old/trivy"
expect_fail "a scanner error fails the scan" "scanner broke" env "PATH=$root/bin-fail:$PATH" "$scripts/scan-secrets.sh" oci "$root/clean.tar" "$(sum clean)"
expect_fail "a Trivy other than the pinned one is rejected" "expected the pinned" env "PATH=$root/bin-old:$PATH" "$scripts/scan-secrets.sh" oci "$root/clean.tar" "$(sum clean)"

expect_fail "a missing checksum is rejected by the scan" "Invalid SHA-256" "$scripts/scan-secrets.sh" oci "$root/clean.tar"
expect_fail "a missing checksum is rejected by Preflight" "Invalid SHA-256" "$scripts/preflight.sh" --oci "$root/clean.tar" ""
expect_fail "a missing checksum is rejected by publication" "Invalid SHA-256" "$scripts/publish-image.sh" "$root/clean.tar" "" "127.0.0.1:1/switchyard:x"
expect_fail "the platform set cannot be changed from the environment" "holds platforms" env OCI_PLATFORMS=linux/amd64 "$scripts/scan-secrets.sh" oci "$root/missing.tar" "$(sum missing)"

# unsafe NAME KIND: a tar archive $root/NAME.tar that has a valid layout plus one entry of the kind, which comes last after COUNT harmless blobs
unsafe() {
  python3 - "$root/$1.tar" "$2" "${3:-0}" <<'PY'
import io, sys, tarfile
dest, kind, count = sys.argv[1], sys.argv[2], int(sys.argv[3])
with tarfile.open(dest, "w") as t:
    def add(name, data=b"{}", type=tarfile.REGTYPE, link=""):
        i = tarfile.TarInfo(name); i.type = type; i.linkname = link
        i.size = len(data) if type == tarfile.REGTYPE else 0
        t.addfile(i, io.BytesIO(data) if type == tarfile.REGTYPE else None)
    add("oci-layout"); add("index.json")
    for n in range(count):
        add("blobs/sha256/%064x" % n)
    bad = {"absolute": lambda: add("/etc/evil"), "traversal": lambda: add("blobs/../../evil"),
           "symlink": lambda: add("blobs/sha256/" + "a" * 64, type=tarfile.SYMTYPE, link="/etc/passwd"),
           "hardlink": lambda: add("blobs/sha256/" + "b" * 64, type=tarfile.LNKTYPE, link="index.json"),
           "fifo": lambda: add("blobs/sha256/" + "c" * 64, type=tarfile.FIFOTYPE),
           "duplicate": lambda: add("index.json"), "unexpected": lambda: add("extra.txt")}
    bad[kind]()
PY
}
for kind in absolute traversal symlink hardlink fifo duplicate unexpected; do
  unsafe "unsafe-$kind" "$kind"
  expect_fail "an archive with a $kind entry is rejected" "unsafe entry|links or special|duplicate" "$scripts/scan-secrets.sh" oci "$root/unsafe-$kind.tar" "$(sha256sum "$root/unsafe-$kind.tar" | cut -d' ' -f1)"
done
unsafe unsafe-large symlink 40000
expect_fail "an unsafe entry after a large listing is still rejected" "links or special" "$scripts/scan-secrets.sh" oci "$root/unsafe-large.tar" "$(sha256sum "$root/unsafe-large.tar" | cut -d' ' -f1)"
unsafe unsafe-large-dup duplicate 40000
expect_fail "a duplicate after a large listing is still rejected" "duplicate" "$scripts/scan-secrets.sh" oci "$root/unsafe-large-dup.tar" "$(sha256sum "$root/unsafe-large-dup.tar" | cut -d' ' -f1)"
if [ -e "$root/evil" ] || [ -e "$root/../evil" ]; then echo "FAIL an unsafe archive was extracted" >&2; failures=$((failures + 1)); fi

echo precious > "$root/existing.tar"
expect_fail "an export refuses an existing archive" "Refusing to overwrite" "$scripts/build-image.sh" --export "$root/existing.tar" "$root/context-none" abc 1
[ "$(cat "$root/existing.tar")" = precious ] || { echo "FAIL the existing archive was changed" >&2; failures=$((failures + 1)); }
echo precious > "$root/existing2.tar.sha256"
expect_fail "an export refuses an existing checksum file" "Refusing to overwrite" "$scripts/build-image.sh" --export "$root/existing2.tar" "$root/context-none" abc 1

# preflight_stub NAME BODY: a fake preflight on the PATH that runs BODY
preflight_stub() {
  mkdir -p "$root/bin-$1"
  printf '#!/usr/bin/env bash\n%s\n' "$2" > "$root/bin-$1/preflight"
  chmod +x "$root/bin-$1/preflight"
}
preflight_stub pass 'echo "Preflight result: PASSED"'
preflight_stub pass-fail-exit 'echo "Preflight result: PASSED"; exit 1'
preflight_stub zero-failed 'echo "check result=FAILED"; echo "Preflight result: FAILED"'
preflight_stub mixed 'echo "check result=FAILED"; echo "Preflight result: PASSED"'
preflight_stub zero-silent 'echo nothing'
expect_ok "Preflight passes on the exported image" env "PATH=$root/bin-pass:$PATH" "$scripts/preflight.sh" --oci "$root/clean.tar" "$(sum clean)"
expect_fail "Preflight exiting nonzero fails even after PASSED" "Preflight failed" env "PATH=$root/bin-pass-fail-exit:$PATH" "$scripts/preflight.sh" --oci "$root/clean.tar" "$(sum clean)"
expect_fail "Preflight exiting zero with FAILED fails" "Preflight failed" env "PATH=$root/bin-zero-failed:$PATH" "$scripts/preflight.sh" --oci "$root/clean.tar" "$(sum clean)"
expect_fail "Preflight with a FAILED check and a PASSED verdict fails" "Preflight failed" env "PATH=$root/bin-mixed:$PATH" "$scripts/preflight.sh" --oci "$root/clean.tar" "$(sum clean)"
expect_fail "Preflight without a verdict fails" "Preflight failed" env "PATH=$root/bin-zero-silent:$PATH" "$scripts/preflight.sh" --oci "$root/clean.tar" "$(sum clean)"
expect_fail "Preflight rejects an archive without amd64 and arm64" "holds platforms" env "PATH=$root/bin-pass:$PATH" "$scripts/preflight.sh" --oci "$root/missing.tar" "$(sum missing)"

owned=$(grep -c . "$root/created.ids" 2>/dev/null || true)
leaked=0
while read -r id; do
  [ -z "$id" ] || ! "$real_docker" inspect "$id" > /dev/null 2>&1 || leaked=$((leaked + 1))
done < "$root/created.ids"
if [ "${owned:-0}" -gt 0 ] && [ "$leaked" = 0 ]; then echo "ok   the $owned registry containers that Preflight started are removed"; else echo "FAIL Preflight created $owned containers, $leaked remain" >&2; failures=$((failures + 1)); fi

"$real_docker" run -d --rm --name "switchyard-$run" --cidfile "$root/registry.cid" -p 127.0.0.1::5000 mirror.gcr.io/library/registry:2 > /dev/null
containers+=("$(cat "$root/registry.cid")") # recorded only after the container exists, by ID
address=$(docker port "${containers[0]}" 5000/tcp | head -1)
for _ in $(seq 1 30); do curl -sf "http://$address/v2/" > /dev/null && break; sleep 1; done
export PUBLISH_TLS_VERIFY=false

layout=$root/layout
oci_unpack "$root/clean.tar" "$layout"
index=$(oci_index_digest "$layout")
expect_ok "a checked archive is published under both tags" "$scripts/publish-image.sh" "$root/clean.tar" "$(sum clean)" "$address/switchyard:1.0-0" "$address/switchyard:1.0"
for tag in 1.0-0 1.0; do
  got=sha256:$(skopeo inspect --raw --tls-verify=false "docker://$address/switchyard:$tag" | sha256sum | cut -d' ' -f1)
  if [ "$got" = "$index" ]; then echo "ok   tag $tag holds the checked index digest"; else echo "FAIL tag $tag holds $got, not $index" >&2; failures=$((failures + 1)); fi
done
for platform in $oci_platforms; do
  digest=$(oci_platform_digest "$layout" "$platform")
  expect_ok "the $platform image is retained by digest" skopeo inspect --raw --tls-verify=false "docker://$address/switchyard@$digest"
done
expect_fail "publication rejects a wrong checksum" "Checksum of" "$scripts/publish-image.sh" "$root/clean.tar" "$(sum secret-arm)" "$address/switchyard:never"
expect_fail "publication rejects a missing platform" "holds platforms" "$scripts/publish-image.sh" "$root/missing.tar" "$(sum missing)" "$address/switchyard:never"
expect_fail "publication rejects credentials in a destination" "must be registry/repository:tag" "$scripts/publish-image.sh" "$root/clean.tar" "$(sum clean)" "user:pass@$address/switchyard:never"
expect_fail "the unpublished tag is absent" "manifest unknown|404|not found" skopeo inspect --raw --tls-verify=false "docker://$address/switchyard:never"

# publication to a registry that is not there fails instead of reporting success
expect_fail "an unavailable registry fails publication" "." "$scripts/publish-image.sh" "$root/clean.tar" "$(sum clean)" "127.0.0.1:1/switchyard:x"

if [ "${TEST_IMAGE_BUILD:-}" = 1 ]; then
  docker buildx create --name "switchyard-$run" --driver docker-container --driver-opt image=mirror.gcr.io/moby/buildkit:buildx-stable-1 > /dev/null
  builder=switchyard-$run # recorded only after the creation succeeded
  export BUILDX_BUILDER=$builder
  mkdir -p "$root/context"
  printf "ARG BASE_IMAGE\nFROM \${BASE_IMAGE}\nCOPY data /data\n" > "$root/context/Dockerfile"
  expect_ok "a two-platform build exports one checked OCI archive" env SWITCHYARD_BASE_IMAGE=mirror.gcr.io/library/alpine:3.22 \
    "$scripts/build-image.sh" --export "$root/built.tar" "$root/context" abc123 9.9.9
  mkdir -p "$root/real-context"
  cp switchyard-proxy/src/main/docker/Dockerfile LICENSE.txt NOTICE "$root/real-context/"
  echo notice > "$root/real-context/THIRD-PARTY.txt"
  echo jar > "$root/real-context/switchyard.jar"
  expect_ok "the proxy's Dockerfile exports as a two-platform archive" "$scripts/build-image.sh" --export "$root/real.tar" "$root/real-context" abc123 9.9.9
  if [ -f "$root/built.tar.sha256" ] && [ -f "$root/real.tar.sha256" ]; then
    expect_ok "the export's checksum file matches" bash -c "cd '$root' && sha256sum -c built.tar.sha256"
    pinned_preflight=$(sed -n 's/^PREFLIGHT_VERSION=//p' .github/tools.env)
    expect_ok "the Preflight on the PATH is the pinned $pinned_preflight and has --platform" bash -c "preflight --version | grep -q '$pinned_preflight' && preflight check container --help | grep -q -- '--platform'"
    expect_ok "the real Preflight passes on a real built image" "$scripts/preflight.sh" --oci "$root/real.tar" "$(cut -d' ' -f1 "$root/real.tar.sha256")"
    expect_ok "the exported archive passes the platform scans" "$scripts/scan-secrets.sh" oci "$root/built.tar" "$(cut -d' ' -f1 "$root/built.tar.sha256")"
  fi
fi

if [ "$failures" != 0 ]; then
  echo "$failures image helper check(s) failed" >&2
  exit 1
fi
echo "All image helper checks passed"
