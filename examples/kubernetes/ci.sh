#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Deploys the Kubernetes example on a minikube cluster with the images of the
# current build, runs the smoke test as a Job (R-K8S-2), replaces the proxies with a rolling update while requests keep coming
# and the controller with Recreate (R-K8S-3); the CI job and a developer run the same script.
# Usage: ci.sh [collect DIRECTORY]
# Builds the modules it needs. Needs the Java of the build, Docker or Podman, kubectl, python3, timeout and minikube on the PATH.
# It starts the minikube profile named by MINIKUBE_PROFILE (default switchyard) unless it runs, so a developer's cluster is reused,
# and runs kubectl in that profile's context only, whatever the current context, which it leaves as it is.
# "collect" writes the cluster's logs and events, and the evidence of the overlapping replacement.
# It deletes the namespace of an earlier run first, so each run starts from new images and an empty database.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
ns=switchyard
host="proxy.$ns.svc.cluster.local"
generated="$here/.generated"
profile="${MINIKUBE_PROFILE:-switchyard}"
evidence_pointer="$generated/rollout-evidence-$profile.path"
kubectl() { command kubectl --context "$profile" "$@"; }
kc() { kubectl -n "$ns" "$@"; }
diagnostic_kc() { timeout 8s kubectl --context "$profile" -n "$ns" --request-timeout=5s "$@"; }
# shellcheck source=examples/kubernetes/rollout-diagnostics.sh
source "$here/rollout-diagnostics.sh"

if [ "${1:-}" = collect ]; then
  dir="${2:?Usage: $0 collect DIRECTORY}"
  mkdir -p "$dir"
  kc get all,keycloaks,keycloakrealmimports,pvc -o wide > "$dir/resources.txt" 2>&1 || true
  kc get events --sort-by=.lastTimestamp > "$dir/events.txt" 2>&1 || true
  kc describe pods > "$dir/describe-pods.txt" 2>&1 || true
  kc get endpointslices -l kubernetes.io/service-name=proxy -o yaml > "$dir/proxy-endpointslices.yaml" 2>&1 || true
  # the pointer names the directory of the latest run of this profile; earlier runs' directories stay
  evidence_dir="$(cat "$evidence_pointer" 2>/dev/null)" || evidence_dir=
  if [[ "$evidence_dir" == "$generated"/rollout-evidence.* && -d "$evidence_dir" ]]; then
    cp -r "$evidence_dir" "$dir/rollout-evidence" 2>/dev/null || true
  fi
  for pod in $(kc get pods -o name 2>/dev/null); do
    kc logs --all-containers --prefix "$pod" > "$dir/${pod#pod/}.log" 2>&1 || true
  done
  exit 0
fi

# the images' names and versions come from the manifests, so there is one place to change them
image_of() { sed -n 's/^  image: //p' "$here/keycloak-$1.yaml"; }
proxy_tag="$(sed -n 's/^ *newTag: //p' "$here/kustomization.yaml")"
proxy_image="quay.io/ahus1/switchyard:$proxy_tag"

if ! minikube -p "$profile" status >/dev/null 2>&1; then
  echo "Starting minikube …"
  minikube -p "$profile" start --driver=docker --memory=no-limit --cpus=no-limit --wait=all --keep-context
fi

echo "Building the modules …"
(cd "$repo" && ./mvnw -B package -DskipTests -Dquarkus.otel.traces.exporter=none -pl switchyard-spi,switchyard-proxy -am)

echo "Deleting the namespace $ns of an earlier run …"
kubectl delete namespace "$ns" --ignore-not-found --wait=true

echo "Building the images …"
docker build -q -t "$proxy_image" "$repo/switchyard-proxy/target/image"
for cluster in blue green; do
  image="$(image_of "$cluster")"
  docker build -q -f "$repo/examples/compose/keycloak/Dockerfile" -t "$image" \
    --build-arg "KEYCLOAK_VERSION=${image##*:}" --build-arg "CLUSTER=$cluster" --build-arg "SWITCHYARD_VERSION=$proxy_tag" \
    --build-arg TRACING_ENABLED=true --build-arg TRACING_EXPORTER=none "$repo"
done
docker build -q -t switchyard-example/setup:latest "$repo/examples/compose/setup"
# minikube keeps an image of the same tag that a pod of an earlier run still uses, so remove it first and check that it is gone;
# the IDs of Docker and minikube are not compared, because Docker's containerd image store names an image by its manifest
loaded() { minikube -p "$profile" image ls --format json | IMAGE="$1" python3 -c 'import json, os, sys
name = os.environ["IMAGE"]
sys.exit(0 if any(name in i["repoTags"] or "docker.io/" + name in i["repoTags"] for i in json.load(sys.stdin)) else 1)'; }
for image in "$proxy_image" "$(image_of blue)" "$(image_of green)"; do
  minikube -p "$profile" image rm "$image" >/dev/null 2>&1 || true
  if loaded "$image"; then
    echo "minikube still holds an earlier $image; delete the namespace $ns, which uses it, and run again" >&2
    exit 1
  fi
  minikube -p "$profile" image load "$image"
  if ! loaded "$image"; then
    echo "minikube did not load $image" >&2
    exit 1
  fi
done

echo "Creating the certificates and the secrets for $host …"
mkdir -p "$generated"
docker run --rm -e "SWITCHYARD_HOST=$host" -v "$generated:/generated:Z" switchyard-example/setup:latest
value() { grep -h "^$1=" "$generated"/*.env | head -n 1 | cut -d= -f2-; }
apply() { kubectl apply -f -; }
kubectl create namespace "$ns" --dry-run=client -o yaml | apply
kc create secret generic postgres --from-literal=username=keycloak --from-literal=password="$(value KC_DB_PASSWORD)" --dry-run=client -o yaml | apply
kc create secret generic switchyard-keycloak --from-literal=secret="$(value SWITCHYARD_SECRET)" \
  --from-literal=encryption-key="$(value KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY)" \
  --from-literal=client-secret="$(value CLIENT_SECRET)" --dry-run=client -o yaml | apply
kc create secret generic switchyard-proxy --from-literal=secret="$(value SWITCHYARD_SECRET)" --dry-run=client -o yaml | apply
kc create secret generic switchyard-controller --from-literal=secret="$(value SWITCHYARD_SECRET)" --dry-run=client -o yaml | apply
kc create secret generic ca --from-file=ca.pem="$generated/certs/ca.pem" --dry-run=client -o yaml | apply
kc create secret generic proxy-tls --from-file="$generated/certs/proxy.pem" --from-file="$generated/certs/proxy-key.pem" \
  --from-file="$generated/certs/truststore.p12" --dry-run=client -o yaml | apply
kc create secret generic controller-tls --from-file="$generated/certs/controller.pem" --from-file="$generated/certs/controller-key.pem" \
  --from-file="$generated/certs/truststore.p12" --dry-run=client -o yaml | apply
for cluster in blue green; do
  kc create secret tls "kc-$cluster-tls" --cert="$generated/certs/kc-$cluster.pem" --key="$generated/certs/kc-$cluster-key.pem" --dry-run=client -o yaml | apply
done

echo "Applying the manifests …"
kubectl apply --server-side -k "$here/operator"
kubectl wait --for=condition=Established crd/keycloaks.k8s.keycloak.org crd/keycloakrealmimports.k8s.keycloak.org crd/keycloakoidcclients.k8s.keycloak.org crd/keycloaksamlclients.k8s.keycloak.org --timeout=60s
kubectl kustomize "$repo/examples/kubernetes-ci" | apply
kc wait --for=condition=Available deployment/keycloak-operator --timeout=300s
kc wait --for=condition=Available deployment/controller deployment/proxy --timeout=300s
kc rollout status statefulset/postgres --timeout=300s

# the controller's port stays inside the cluster, so the script reaches it through a port forward; the certificate names localhost
forward=
start_forward() {
  if [ -n "$forward" ]; then
    kill "$forward" 2>/dev/null || true
    # the old forward holds the port until it exits
    wait "$forward" 2>/dev/null || true
  fi
  # kubectl itself, not a function, so that $! is the process that holds the port
  command kubectl --context "$profile" -n "$ns" port-forward service/controller 9443:8443 > /dev/null &
  forward=$!
  sleep 2
}
start_forward
rollout_monitor=
log_followers=()
# kubectl itself, not a function, so that $! is the process that follows the log; it ends with the container
follow_pod_logs() {
  command kubectl --context "$profile" -n "$ns" logs -f "$1" >> "$evidence_dir/$1.log" 2>&1 &
  log_followers+=($!)
}
cleanup() {
  local follower
  for follower in ${log_followers[@]+"${log_followers[@]}"}; do
    kill "$follower" 2>/dev/null || true
  done
  if [ -n "$rollout_monitor" ]; then
    kill "$rollout_monitor" 2>/dev/null || true
    wait "$rollout_monitor" 2>/dev/null || true
  fi
  kill "$forward" 2>/dev/null || true
}
trap cleanup EXIT
secret="$(value SWITCHYARD_SECRET)"
manage() {
  curl -sS --max-time 20 --cacert "$generated/certs/ca.pem" -H @<(printf 'Authorization: Bearer %s\n' "$secret") "$@"
}
ready() {
  for _ in $(seq 240); do
    if manage "https://localhost:9443/q/switchyard/status" 2>/dev/null | tr -d '\n ' | grep -q "\"$1\":{[^}]*\"ready\":true"; then
      return 0
    fi
    sleep 5
  done
  echo "$1 did not become ready" >&2
  return 1
}

kc wait --for=condition=Ready keycloak/kc-blue --timeout=600s
kc wait --for=condition=Done keycloakrealmimport/demo --timeout=300s
ready BLUE

# one node per cluster, which records once the capture state is stored
echo "Waking Switchyard …"
# a node's report that arrives late, such as the first after its start, refuses the wake until its next report (R-PRE-17)
for attempt in $(seq 1 10); do
  answer="$(manage -w '\n%{http_code}' -X POST -H 'Content-Type: application/json' -d '{"state":"RECORDING"}' https://localhost:9443/q/switchyard/capture)"
  echo "$answer"
  code="${answer##*$'\n'}"
  if [ "${code:0:1}" = 2 ]; then
    break
  fi
  if [ "$code" != 409 ] || ! grep -q '"CLOCK_DIFFERS"' <<<"$answer" || [ "$attempt" = 10 ]; then
    echo "the wake was refused" >&2
    exit 1
  fi
  sleep 3
done
# a clone taken before the database is marked ready to clone never receives changes (R-CAP-27)
for _ in $(seq 1 150); do
  manage "https://localhost:9443/q/switchyard/status" 2>/dev/null | tr -d '\n ' | grep -q '"cloneReady":true' && break
  sleep 2
done
if ! manage "https://localhost:9443/q/switchyard/status" 2>/dev/null | tr -d '\n ' | grep -q '"cloneReady":true'; then
  echo "the database of BLUE was not ready to clone after 300 seconds" >&2
  exit 1
fi

echo "Cloning the database and starting GREEN …"
kc delete job clone --ignore-not-found
kc apply -f "$here/clone-job.yaml"
kc wait --for=condition=Complete job/clone --timeout=300s
kubectl kustomize --load-restrictor LoadRestrictionsNone "$repo/examples/kubernetes-ci/green" | apply
kc wait --for=condition=Ready keycloak/kc-green --timeout=600s
ready GREEN

echo "Running the smoke test …"
kc delete job smoke-test --ignore-not-found
kc create configmap smoke-test --from-file="$repo/examples/smoke-test.sh" --dry-run=client -o yaml | apply
kc apply -f "$here/smoke-test-job.yaml"
for _ in $(seq 240); do
  if [ -n "$(kc get job smoke-test -o jsonpath='{.status.succeeded}')" ] || [ -n "$(kc get job smoke-test -o jsonpath='{.status.failed}')" ]; then
    break
  fi
  sleep 5
done
kc logs job/smoke-test
[ "$(kc get job smoke-test -o jsonpath='{.status.succeeded}')" = 1 ]

echo "Putting Switchyard to sleep, replacing the proxies with a rolling update and, while an old proxy terminates, the controller with Recreate …"
manage -X POST -H 'Content-Type: application/json' -d '{"state":"SLEEPING"}' https://localhost:9443/q/switchyard/capture
echo
kc delete job rollout-requests --ignore-not-found
kc apply -f - <<'YAML'
apiVersion: batch/v1
kind: Job
metadata:
  name: rollout-requests
spec:
  backoffLimit: 0
  activeDeadlineSeconds: 600
  template:
    spec:
      restartPolicy: Never
      containers:
        - name: requests
          image: registry.access.redhat.com/ubi9/ubi-minimal
          imagePullPolicy: IfNotPresent
          # a request every 200 ms for 180 seconds, each on a new connection; any failure fails the Job, so the proxies serve while they and the controller restart
          command:
            - /bin/bash
            - -c
            - |
              set -u
              failed=0
              watch_connections() {
                while :; do
                  sockets=$(awk '$4 == "02" && $3 ~ /:20FB$/ { print $2, $3, $6, $7 }' /proc/net/tcp /proc/net/tcp6 2>/dev/null)
                  if [ -n "$sockets" ]; then
                    printf '%s pending TCP sockets (local remote timer retransmits):\n%s\n' "$(date -u +%FT%T.%3NZ)" "$sockets"
                  fi
                  sleep 1
                done
              }
              watch_connections &
              watcher=$!
              trap 'kill "$watcher" 2>/dev/null; wait "$watcher" 2>/dev/null' EXIT
              for attempt in $(seq 900); do
                curl_exit=0
                trace_id=$(tr -d '-' < /proc/sys/kernel/random/uuid)
                started=$(date -u +%FT%T.%3NZ)
                result=$(curl -sS -o /dev/null -w '%{http_code} ip=%{remote_ip} local_ip=%{local_ip} local_port=%{local_port} dns=%{time_namelookup}s connect=%{time_connect}s tls=%{time_appconnect}s total=%{time_total}s error=%{errormsg}' \
                  -H "traceparent: 00-$trace_id-${trace_id:0:16}-01" \
                  --max-time 10 --cacert /ca/ca.pem \
                  https://proxy.switchyard.svc.cluster.local:8443/realms/demo/.well-known/openid-configuration) || curl_exit=$?
                status=${result%% *}
                ended=$(date -u +%FT%T.%3NZ)
                if [ "$status" != 200 ]; then
                  echo "$ended request failed: attempt=$attempt trace_id=$trace_id started=$started curl_exit=$curl_exit $result"
                  failed=$((failed + 1))
                else
                  echo "$ended request completed: attempt=$attempt trace_id=$trace_id started=$started curl_exit=$curl_exit $result"
                fi
                sleep 0.2
              done
              echo "$failed failed requests"
              [ "$failed" = 0 ]
          volumeMounts:
            - name: ca
              mountPath: /ca
      volumes:
        - name: ca
          secret:
            secretName: ca
YAML
# the Job creates its pod a moment after the apply, and a wait on a selector without a match fails at once
for _ in $(seq 60); do
  [ -n "$(kc get pod -l job-name=rollout-requests -o name)" ] && break
  sleep 1
done
kc wait --for=condition=Ready pod -l job-name=rollout-requests --timeout=120s
# the evidence of each original proxy stays here, as its Pod disappears with the rollout; each run has its own directory, which stays for the diagnosis
evidence_dir="$(mktemp -d "$generated/rollout-evidence.XXXXXX")"
printf '%s\n' "$evidence_dir" > "$evidence_pointer"
echo "Keeping the evidence of the replacement in $evidence_dir"
capture_original_proxies || { overlap_failure; exit 1; }
watch_rollout &
rollout_monitor=$!
sleep 5
kc rollout restart deployment/proxy
# an old proxy Pod must be observed terminating with a running container, next to an untouched controller, before the controller is replaced, and the controller must be observed terminating next to it; a finished rollout proves neither
wait_for_terminating_proxy || { overlap_failure; exit 1; }
# a Recreate stops the controller before it starts the new one; the proxies keep serving meanwhile, and the new controller reads the state file
kc rollout restart deployment/controller
confirm_overlap || { overlap_failure; exit 1; }
kc rollout status deployment/proxy --timeout=300s
kc rollout status deployment/controller --timeout=300s
for _ in $(seq 120); do
  if [ -n "$(kc get job rollout-requests -o jsonpath='{.status.succeeded}')" ] || [ -n "$(kc get job rollout-requests -o jsonpath='{.status.failed}')" ]; then
    break
  fi
  sleep 5
done
probe_log="$(kc logs job/rollout-requests)"
printf '%s\n' "$probe_log"
if [ "$(kc get job rollout-requests -o jsonpath='{.status.succeeded}')" != 1 ]; then
  for _ in $(seq 30); do
    kill -0 "$rollout_monitor" 2>/dev/null || break
    sleep 1
  done
  if kill -0 "$rollout_monitor" 2>/dev/null; then
    kill "$rollout_monitor" 2>/dev/null || true
  fi
  diagnostics_collected=true
  wait "$rollout_monitor" 2>/dev/null || diagnostics_collected=false
  rollout_monitor=
  if [ "$diagnostics_collected" = false ]; then
    rollout_diagnostics || true
  fi
  exit 1
fi
last_trace="$(sed -n 's/.*request completed:.*trace_id=\([0-9a-f]*\) .*/\1/p' <<< "$probe_log" | tail -n 1)"
if [ -z "$last_trace" ] || ! kc logs -l app=proxy --all-containers=true --prefix --tail=-1 --max-log-requests=10 | grep -F "traceparent=00-$last_trace-" > /dev/null \
  || ! kc logs kc-blue-0 --all-containers=true --prefix | grep -F "traceparent=00-$last_trace-" > /dev/null; then
  echo "The final rollout request's trace ID was not found as a single traceparent in both the proxy and BLUE access logs: $last_trace" >&2
  exit 1
fi
kill "$rollout_monitor" 2>/dev/null || true
wait "$rollout_monitor" 2>/dev/null || true
rollout_monitor=

# the old proxies stopped for real, which the API server shows by no longer listing their Pods
wait_for_old_proxies_gone || { overlap_failure; exit 1; }

# the new controller read the state file that the old one wrote, and each running proxy is known by its Pod's UID
start_forward
expected="$(kc get pods -l app=proxy -o jsonpath='{range .items[*]}{.metadata.uid}{"\n"}{end}')"
for _ in $(seq 60); do
  status="$(manage https://localhost:9443/q/switchyard/status | tr -d '\n ')" || status=
  complete=true
  for uid in $expected; do
    grep -q "\"instanceId\":\"$uid\"[^}]*\"state\":\"ACTIVE\"" <<< "$status" || complete=false
  done
  departures_recorded "$status" || complete=false
  [ "$complete" = true ] && break
  sleep 5
done
if ! grep -q '"mode":"BLUE"' <<< "$status" || ! grep -q '"capture":"SLEEPING"' <<< "$status" || [ "$complete" != true ] \
  || [ "$(grep -o '"state":"ACTIVE"' <<< "$status" | wc -l)" != "$(wc -w <<< "$expected")" ]; then
  echo "the controller did not keep the mode and capture state, did not record the departure of each original proxy Pod ($original_uids), or not every running proxy is registered by its Pod UID $expected and has applied a state: $status" >&2
  overlap_failure
  exit 1
fi
echo "PASS: overlapping rolling update of the proxies and Recreate of the controller, with the departure of each old proxy recorded and without a failed request"
