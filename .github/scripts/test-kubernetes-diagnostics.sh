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
    printf '%s' "$PROBE_RESULT"
    return "$PROBE_EXIT"
  }
  seq() { echo 1; }
  sleep() { :; }
  export -f curl seq sleep
  PROBE_RESULT='000 ip= dns=0.005s connect=0s tls=0s total=10s error=Connection timed out' \
    PROBE_EXIT=28 bash -s <<< "$probe"
)" || probe_status=$?
[[ "$probe_status" = 1 && "$probe_output" == *"request failed: attempt=1 curl_exit=28 000 ip= dns=0.005s"* \
  && "$probe_output" == *"error=Connection timed out"* && "$probe_output" == *"1 failed requests"* ]]

probe_status=0
probe_output="$(
  curl() { printf '200 ip=10.0.0.1 dns=0s connect=0s tls=0s total=0s error='; }
  seq() { echo 1; }
  sleep() { :; }
  export -f curl seq sleep
  bash -s <<< "$probe"
)" || probe_status=$?
[[ "$probe_status" = 0 && "$probe_output" == "0 failed requests" ]]

# The existing Job judges the HTTP status, even if curl exits nonzero after a 200 response.
probe_status=0
probe_output="$(
  curl() { printf '200 ip=10.0.0.1 dns=0s connect=0s tls=0s total=0s error=partial'; return 18; }
  seq() { echo 1; }
  sleep() { :; }
  export -f curl seq sleep
  bash -s <<< "$probe"
)" || probe_status=$?
[[ "$probe_status" = 0 && "$probe_output" == "0 failed requests" ]]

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
finish="$(sed -n '/^kc logs job\/rollout-requests$/,/^# the new controller/{ /^# the new controller/d; p; }' examples/kubernetes/ci.sh)"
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
echo "Kubernetes rollout diagnostics fixtures passed"
