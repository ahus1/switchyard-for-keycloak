#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Exercises the rollout probe and failure diagnostics without a Kubernetes cluster.
# shellcheck disable=SC2329 # fixture functions are invoked by the sourced script or a child bash
set -euo pipefail
cd "$(dirname "$0")/../.."

probe="$(sed -n '/^              set -u$/,/^          volumeMounts:$/p' examples/kubernetes/ci.sh | sed '$d; s/^              //')"
probe_status=0
probe_output="$(
  curl() {
    local header=
    for arg in "$@"; do
      [[ "$arg" != traceparent:* ]] || header="$arg"
    done
    [[ "$header" =~ ^traceparent:\ 00-([0-9a-f]{32})-([0-9a-f]{16})-01$ ]] || return 1
    printf '%s header_trace_id=%s' "$PROBE_RESULT" "${BASH_REMATCH[1]}"
    return "$PROBE_EXIT"
  }
  seq() { echo 1; }
  sleep() { :; }
  export -f curl seq sleep
  PROBE_RESULT='000 ip= dns=0.005s connect=0s tls=0s total=10s error=Connection timed out' \
    PROBE_EXIT=28 bash -s <<< "$probe"
)" || probe_status=$?
[[ "$probe_status" = 1 && "$probe_output" == *"request failed: attempt=1 trace_id="*" curl_exit=28 000 ip= dns=0.005s"* \
  && "$probe_output" == *"error=Connection timed out"* && "$probe_output" == *"1 failed requests"* ]]
[[ "$probe_output" =~ trace_id=([0-9a-f]{32}).*header_trace_id=([0-9a-f]{32}) ]]
[[ "${BASH_REMATCH[1]}" = "${BASH_REMATCH[2]}" ]]

probe_status=0
probe_output="$(
  curl() { printf '200 ip=10.0.0.1 dns=0s connect=0s tls=0s total=0s error='; }
  seq() { printf '1\n2\n'; }
  sleep() { :; }
  export -f curl seq sleep
  bash -s <<< "$probe"
)" || probe_status=$?
[[ "$probe_status" = 0 && "$probe_output" == *"request completed: attempt=1 trace_id="* && "$probe_output" == *"0 failed requests"* ]]
[[ "$(grep -o 'trace_id=[0-9a-f]\{32\} started=' <<< "$probe_output" | sort -u | wc -l)" = 2 ]]

# The existing Job judges the HTTP status, even if curl exits nonzero after a 200 response.
probe_status=0
probe_output="$(
  curl() { printf '200 ip=10.0.0.1 dns=0s connect=0s tls=0s total=0s error=partial'; return 18; }
  seq() { echo 1; }
  sleep() { :; }
  export -f curl seq sleep
  bash -s <<< "$probe"
)" || probe_status=$?
[[ "$probe_status" = 0 && "$probe_output" == *"request completed: attempt=1 trace_id="* && "$probe_output" == *"0 failed requests"* ]]

ns=switchyard
# shellcheck source=examples/kubernetes/rollout-diagnostics.sh
source examples/kubernetes/rollout-diagnostics.sh
diagnostic_kc() {
  case "$*" in
    "logs job/rollout-requests") echo "request failed: attempt=1" ;;
    "get pods -l app=proxy -o wide") echo "proxy pod snapshot" ;;
    "get endpointslices "*) echo "EndpointSlice snapshot"; return 1 ;;
    "get pods -l job-name=rollout-requests "*) echo "request-pod" ;;
    "get pods -l app=proxy -o jsonpath="*) printf '10.0.0.1\n2001:db8::1\n10.0.0.3\n10.0.0.4\n10.0.0.5\n' ;;
    "exec request-pod -- getent "*) echo "getent unavailable"; return 127 ;;
    "exec request-pod -- curl "*) echo "direct probe $*"; return 28 ;;
    *) return 1 ;;
  esac
}
output="$(watch_rollout)"
[[ "$output" == *"proxy pod snapshot"* && "$output" == *"EndpointSlice snapshot"* \
  && "$output" == *"getent unavailable"* && "$output" == *"--resolve proxy.switchyard.svc.cluster.local:8443:10.0.0.1"* \
  && "$output" == *"--resolve proxy.switchyard.svc.cluster.local:8443:[2001:db8::1]"* \
  && "$output" == *"Skipping remaining proxy pods after four direct probes."* && "$output" != *"10.0.0.5"* ]]

diagnostic_kc() { return 1; }
output="$(rollout_diagnostics)"
[[ "$output" == *"rollout request pod is unavailable"* ]]

diagnostic_kc() { echo "0 failed requests"; }
status=0
watch_rollout || status=$?
[[ "$status" = 1 ]]

# The Job still fails when the monitor or diagnostics cannot obtain evidence.
# shellcheck disable=SC2016 # Match the literal shell expressions in ci.sh.
finish="$(sed -n '/^probe_log="$(kc logs job\/rollout-requests)"$/,/^# the old proxies stopped/{ /^# the old proxies stopped/d; p; }' examples/kubernetes/ci.sh)"
status=0
output="$(
  kc() { [ "$1" != logs ] || echo "request failed: attempt=1"; }
  rollout_diagnostics() { echo "diagnostics attempted"; return 1; }
  sleep() { command sleep 0.01; }
  export -f kc rollout_diagnostics sleep
  (exit 1) &
  rollout_monitor=$!
  export rollout_monitor
  bash -s <<< "$finish"
)" || status=$?
[[ "$status" = 1 && "$output" == *"diagnostics attempted"* ]]

# shellcheck disable=SC2016 # Match the literal variable in ci.sh.
tracecheck="$(sed -n '/^last_trace=/,/^kill "\$rollout_monitor"/{ /^kill "\$rollout_monitor"/d; p; }' examples/kubernetes/ci.sh)"
probe_log="request completed: attempt=1 trace_id=0123456789abcdef0123456789abcdef started=now"
export probe_log
kc() {
  if [[ "$*" == *"kc-blue-0"* && "${MISSING_BLUE:-}" = true ]]; then
    echo "traceId=0123456789abcdef0123456789abcdef"
  elif [[ "$*" == *"kc-blue-0"* && "${DUPLICATE_BLUE:-}" = true ]]; then
    echo "traceparent=[00-0123456789abcdef0123456789abcdef-0123456789abcdef-01, 00-0123456789abcdef0123456789abcdef-abcdef0123456789-01]"
  else
    echo "traceparent=00-0123456789abcdef0123456789abcdef-0123456789abcdef-01"
  fi
}
export -f kc
bash -s <<< "$tracecheck"
if MISSING_BLUE=true bash -s <<< "$tracecheck" 2>/dev/null; then
  echo "trace correlation accepted a missing BLUE access log" >&2
  exit 1
fi
if DUPLICATE_BLUE=true bash -s <<< "$tracecheck" 2>/dev/null; then
  echo "trace correlation accepted duplicate BLUE trace headers" >&2
  exit 1
fi

# The overlapping replacement judges observed Pod state, not the rollout's completion.
mkdir -p dev/.generated
evidence_dir="$(mktemp -d dev/.generated/test-kubernetes-evidence.XXXXXX)"
seq() { echo 1; }
sleep() { :; }
followed=
follow_pod_logs() { followed="$followed $1"; }
proxy_pods=$'proxy-a uidA \nproxy-b uidB '
controller_pods=$'controller-old uidC '
pod_grace=30
diagnostic_kc() {
  case "$*" in
    "get pods -l app=proxy -o jsonpath="*) printf '%s\n' "$proxy_pods" ;;
    "get pods -l app=controller -o jsonpath="*) printf '%s\n' "$controller_pods" ;;
    "get pods -l app in (proxy,controller) -o jsonpath="*) printf '%s\n' "$both_pods" ;;
    "get pod "*"jsonpath="*) printf "%s" "$pod_grace" ;;
    "get pod "*) echo "pod yaml" ;;
    *) return 1 ;;
  esac
}
fails() { ! ( "$@" ) 2>/dev/null; }

capture_original_proxies > /dev/null
[[ "$original_uids" == $'uidA\nuidB' && "$original_controller_uid" = uidC && "$followed" = " proxy-a proxy-b" && -f "$evidence_dir/proxy-a.yaml" ]]
pod_grace=40
fails capture_original_proxies
pod_grace=30
proxy_pods=
fails capture_original_proxies
proxy_pods=$'proxy-a uidA \nproxy-b uidB '
original_uids=$'uidA\nuidB'
original_controller_uid=uidC

# the replacement starts only next to a proxy that terminates with a running container and a controller that has not been touched
running=2026-01-01T00:00:00Z
both_pods="proxy|proxy-a|uidA|2026-01-01T00:00:00Z|$running
proxy|proxy-b|uidB||$running
controller|controller-old|uidC||$running"
wait_for_terminating_proxy > /dev/null
[[ "$terminating_uid" = uidA && -f "$evidence_dir/before-restart.txt" && -f "$evidence_dir/proxy-a.terminating.yaml" ]]
# a new Pod, a running original or a stopped container is not a terminating original proxy
both_pods="proxy|proxy-a|uidA||$running
proxy|proxy-new|uidN|2026-01-01T00:00:00Z|$running
proxy|proxy-b|uidB|2026-01-01T00:00:00Z|
controller|controller-old|uidC||$running"
fails wait_for_terminating_proxy
# a controller that is already terminating, gone or replaced does not qualify
for controller in "controller|controller-old|uidC|2026-01-01T00:00:00Z|$running" "controller|controller-new|uidD||$running" "controller|controller-old|uidC||"; do
  both_pods="proxy|proxy-a|uidA|2026-01-01T00:00:00Z|$running
$controller"
  fails wait_for_terminating_proxy
done

terminating_name=proxy-a
terminating_uid=uidA
both_pods="proxy|proxy-a|uidA|2026-01-01T00:00:00Z|$running
controller|controller-old|uidC|2026-01-01T00:00:01Z|$running
controller|controller-new|uidD||$running"
confirm_overlap > /dev/null
[ -f "$evidence_dir/overlap.txt" ]
# a gone or replaced controller, a controller that still runs, a stopped or gone proxy, or a controller that terminated first is no overlap
for case in "proxy|proxy-a|uidA|2026-01-01T00:00:00Z|$running
controller|controller-new|uidD||$running" \
  "proxy|proxy-a|uidA|2026-01-01T00:00:00Z|$running
controller|controller-old|uidC||$running" \
  "proxy|proxy-a|uidA|2026-01-01T00:00:00Z|
controller|controller-old|uidC|2026-01-01T00:00:01Z|$running" \
  "proxy|proxy-b|uidB||$running
controller|controller-old|uidC|2026-01-01T00:00:01Z|$running" \
  "proxy|proxy-a|uidA|2026-01-01T00:00:02Z|$running
controller|controller-old|uidC|2026-01-01T00:00:01Z|$running" \
  "proxy|proxy-a|uidA|2026-01-01T00:00:00Z|$running
controller|controller-old|uidC|2026-01-01T00:00:01Z|"; do
  both_pods="$case"
  fails confirm_overlap
done
both_pods=

# a Pod that is still listed has not stopped, and an unavailable API server proves nothing
proxy_pods=$'proxy-a uidA 2026-01-01T00:00:00Z\nproxy-new uidN '
fails wait_for_old_proxies_gone
proxy_pods=$'proxy-new uidN '
wait_for_old_proxies_gone
diagnostic_kc() { return 1; }
fails wait_for_old_proxies_gone

# the controller's status proves a departure only as CLOSED, and a replacement only as ACTIVE with an applied version
diagnostic_kc() { printf 'proxy-new uidN \n'; }
status='{"proxies":[{"instanceId":"uidA","state":"CLOSED","appliedVersion":3},{"instanceId":"uidB","state":"CLOSED"},{"instanceId":"uidN","state":"ACTIVE","connection":"CONNECTED","appliedVersion":4,"counters":{"x":{}}}]}'
departures_recorded "$status"
fails departures_recorded "${status/uidA\",\"state\":\"CLOSED/uidA\",\"state\":\"ACTIVE}"
fails departures_recorded "${status/,\"appliedVersion\":4/}"
fails departures_recorded '{"proxies":[{"instanceId":"uidN","state":"ACTIVE","appliedVersion":4}]}'
fails departures_recorded 'not json'

# the failure keeps the retained logs
echo "old proxy log line" > "$evidence_dir/proxy-a.log"
rollout_diagnostics() { echo "diagnostics attempted"; }
output="$(overlap_failure)"
[[ "$output" == *"old proxy log line"* && "$output" == *"diagnostics attempted"* ]]
rm -rf "$evidence_dir"

# The script's entry runs "collect" with a profile and a fake kubectl, on a copy of the scripts so that it touches no real .generated directory.
entry="$(mktemp -d dev/.generated/test-kubernetes-collect.XXXXXX)"
mkdir -p "$entry/examples/kubernetes" "$entry/bin"
cp examples/kubernetes/ci.sh examples/kubernetes/rollout-diagnostics.sh "$entry/examples/kubernetes/"
fake_kubectl="$entry/bin/kubectl"
# shellcheck disable=SC2016 # the fake's lines expand when it runs
printf '%s\n' '#!/usr/bin/env bash' 'echo "$*" >> "$KUBECTL_CALLS"' \
  'case "$*" in *"get pods -o name"*) echo pod/proxy-a ;; esac' 'echo "output of $*"' > "$fake_kubectl"
chmod +x "$fake_kubectl"
collect() {
  KUBECTL_CALLS="$entry/calls" MINIKUBE_PROFILE=fixture PATH="$PWD/$entry/bin:$PATH" bash "$entry/examples/kubernetes/ci.sh" collect "$entry/$1"
}
collected="$entry/examples/kubernetes/.generated"
mkdir -p "$collected"

collect without-evidence
[[ ! -e "$entry/without-evidence/rollout-evidence" && -f "$entry/without-evidence/resources.txt" && -f "$entry/without-evidence/proxy-a.log" ]]
grep -q -- "--context fixture -n switchyard get all" "$entry/calls"

mkdir -p "$collected/rollout-evidence.abc123" "$collected/rollout-evidence.other"
echo kept > "$collected/rollout-evidence.abc123/proxy-a.log"
echo other > "$collected/rollout-evidence.other/proxy-a.log"
printf '%s\n' "$PWD/$collected/rollout-evidence.abc123" > "$collected/rollout-evidence-fixture.path"
printf '%s\n' "$PWD/$collected/rollout-evidence.other" > "$collected/rollout-evidence-another.path"
collect with-evidence
[[ "$(cat "$entry/with-evidence/rollout-evidence/proxy-a.log")" = kept ]]

# a pointer to a directory outside of .generated is not followed
printf '%s\n' "$PWD/$entry" > "$collected/rollout-evidence-fixture.path"
collect outside
[[ ! -e "$entry/outside/rollout-evidence" ]]
rm -rf "$entry"
echo "Kubernetes rollout diagnostics fixtures passed"
