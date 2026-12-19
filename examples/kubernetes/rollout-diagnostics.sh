#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Called by ci.sh while the rollout request Job is still running.
# shellcheck disable=SC2154 # ns is supplied by ci.sh

rollout_diagnostics() {
  local host="proxy.$ns.svc.cluster.local" pod ips ip resolve_ip count=0
  echo "$(date -u +%FT%TZ) rollout diagnostics:"
  diagnostic_kc get pods -l app=proxy -o wide || true
  diagnostic_kc get endpointslices -l kubernetes.io/service-name=proxy -o yaml || true
  pod="$(diagnostic_kc get pods -l job-name=rollout-requests -o jsonpath='{.items[0].metadata.name}')" || pod=
  if [ -z "$pod" ]; then
    echo "The rollout request pod is unavailable for connectivity diagnostics."
    return
  fi
  echo "DNS from $pod:"
  diagnostic_kc exec "$pod" -- getent hosts "$host" || true
  ips="$(diagnostic_kc get pods -l app=proxy -o jsonpath='{range .items[*]}{.status.podIP}{"\n"}{end}')" || ips=
  for ip in $ips; do
    if [ "$count" -ge 4 ]; then
      echo "Skipping remaining proxy pods after four direct probes."
      break
    fi
    count=$((count + 1))
    resolve_ip="$ip"
    [[ "$ip" != *:* ]] || resolve_ip="[$ip]"
    echo "Direct HTTPS from $pod to proxy pod $ip:"
    diagnostic_kc exec "$pod" -- curl -sS -o /dev/null --max-time 3 --cacert /ca/ca.pem \
      --resolve "$host:8443:$resolve_ip" -w 'http=%{http_code} ip=%{remote_ip} connect=%{time_connect}s tls=%{time_appconnect}s total=%{time_total}s error=%{errormsg}\n' \
      "https://$host:8443/realms/demo/.well-known/openid-configuration" || true
  done
}

watch_rollout() {
  local logs
  for _ in $(seq 210); do
    logs="$(diagnostic_kc logs job/rollout-requests 2>/dev/null)" || logs=
    if [[ "$logs" == *"request failed:"* ]]; then
      echo "A rollout request failed; collecting diagnostics while the Job is running."
      rollout_diagnostics || true
      return
    fi
    if [[ "$logs" == *" failed requests"* ]]; then
      return 1
    fi
    sleep 3
  done
  return 1
}

# The overlapping replacement of the proxies and the controller (R-TST-28, R-SBX-32).
# ci.sh supplies evidence_dir, follow_pod_logs and the log_followers array; every wait is bounded and reads the observed Pod state.
original_proxies=
original_uids=
original_controller_uid=
terminating_name=
terminating_uid=

# The Pods' name and UID, and their deletion time while they terminate, one Pod per line.
pod_lines() {
  diagnostic_kc get pods -l "$1" -o jsonpath='{range .items[*]}{.metadata.name} {.metadata.uid} {.metadata.deletionTimestamp}{"\n"}{end}'
}

# Notes the original proxies' names and UIDs before the replacement, starts keeping their logs, and checks the default grace period.
capture_original_proxies() {
  local name uid grace
  mkdir -p "$evidence_dir" || return 1
  original_proxies="$(pod_lines app=proxy)" || { echo "Could not list the proxy Pods before the replacement." >&2; return 1; }
  original_uids="$(awk 'NF >= 2 { print $2 }' <<< "$original_proxies")"
  original_controller_uid="$(pod_lines app=controller | awk 'NF >= 2 { print $2; exit }')" || original_controller_uid=
  if [ -z "$original_uids" ] || [ -z "$original_controller_uid" ]; then
    echo "No original proxy Pod or controller Pod to replace: proxies='$original_proxies' controller='$original_controller_uid'" >&2
    return 1
  fi
  while read -r name uid _; do
    [ -n "$name" ] || continue
    diagnostic_kc get pod "$name" -o yaml > "$evidence_dir/$name.yaml" 2>&1 || true
    grace="$(diagnostic_kc get pod "$name" -o jsonpath='{.spec.terminationGracePeriodSeconds}')" || grace=
    if [ "$grace" != 30 ]; then
      echo "Proxy Pod $name has a termination grace period of '$grace' seconds, not the default 30." >&2
      return 1
    fi
    follow_pod_logs "$name"
    echo "Original proxy Pod $name has UID $uid."
  done <<< "$original_proxies"
}

# The proxy and controller Pods, one per line as "app|name|uid|deletion time|container start time"; the start time is empty unless a container runs.
observe_pods() {
  diagnostic_kc get pods -l 'app in (proxy,controller)' \
    -o jsonpath='{range .items[*]}{.metadata.labels.app}|{.metadata.name}|{.metadata.uid}|{.metadata.deletionTimestamp}|{.status.containerStatuses[*].state.running.startedAt}{"\n"}{end}'
}

# Sets proxy_state and controller_state from the listing ($1) for the Pod with UID $2 and the original controller:
# missing, running (no deletion time), terminating (deletion time and a running container) or stopped (deletion time and no running container).
classify_pods() {
  local app name uid ts running
  proxy_state=missing
  controller_state=missing
  proxy_ts=
  controller_ts=
  while IFS='|' read -r app name uid ts running; do
    if [ "$app" = proxy ] && [ "$uid" = "$2" ]; then
      proxy_ts="$ts"
      proxy_state="$(pod_condition "$ts" "$running")"
    elif [ "$app" = controller ] && [ "$uid" = "$original_controller_uid" ]; then
      controller_ts="$ts"
      controller_state="$(pod_condition "$ts" "$running")"
    fi
  done <<< "$1"
}

pod_condition() {
  if [ -z "$1" ]; then
    [ -n "$2" ] && echo running || echo starting
  else
    [ -n "$2" ] && echo terminating || echo stopped
  fi
}

# Waits until an original proxy Pod is terminating with a running container, and the original controller Pod, which has not been touched, runs.
# Only then may the controller replacement start, so that its shutdown cannot have happened before the proxy's.
wait_for_terminating_proxy() {
  local lines app name uid ts running
  terminating_uid=
  for _ in $(seq 120); do
    lines="$(observe_pods)" || lines=
    while IFS='|' read -r app name uid ts running; do
      if [ "$app" = proxy ] && [ -n "$ts" ] && [ -n "$running" ] && grep -qxF "$uid" <<< "$original_uids"; then
        terminating_name="$name"
        terminating_uid="$uid"
        break
      fi
    done <<< "$lines"
    if [ -n "$terminating_uid" ]; then
      classify_pods "$lines" "$terminating_uid"
      if [ "$proxy_state" != terminating ] || [ "$controller_state" != running ]; then
        echo "Before the controller replacement, proxy Pod $terminating_name is $proxy_state and the original controller Pod $original_controller_uid is $controller_state; the shutdowns cannot be shown to overlap." >&2
        return 1
      fi
      printf '%s\n' "$lines" > "$evidence_dir/before-restart.txt"
      diagnostic_kc get pod "$terminating_name" -o yaml > "$evidence_dir/$terminating_name.terminating.yaml" 2>&1 || true
      echo "Original proxy Pod $terminating_name ($terminating_uid) terminates since $proxy_ts with a running container, and the original controller Pod $original_controller_uid runs."
      return 0
    fi
    sleep 1
  done
  echo "No original proxy Pod was observed terminating with a running container, so the shutdowns cannot overlap." >&2
  return 1
}

# After the controller replacement started: the original controller Pod, observed running before, terminates, while the same proxy Pod still terminates with a running container.
# A Pod that is gone or a proxy that stopped proves no overlap.
confirm_overlap() {
  local lines
  for _ in $(seq 100); do
    lines="$(observe_pods)" || lines=
    if [ -n "$lines" ]; then
      classify_pods "$lines" "$terminating_uid"
      if [ "$proxy_state" = terminating ] && [ "$controller_state" = terminating ] && [[ ! "$proxy_ts" > "$controller_ts" ]]; then
        printf '%s\n' "$lines" > "$evidence_dir/overlap.txt"
        echo "$(date -u +%FT%TZ) Overlap observed: proxy Pod $terminating_name terminates since $proxy_ts with a running container while the original controller Pod terminates since $controller_ts."
        return 0
      fi
      if [ "$proxy_state" != terminating ] || [ "$controller_state" = missing ] || [ "$controller_state" = stopped ]; then
        break
      fi
    fi
    sleep 0.2
  done
  printf '%s\n' "$lines" > "$evidence_dir/overlap.txt"
  echo "The shutdowns were not observed to overlap: proxy Pod $terminating_name is $proxy_state, the original controller Pod is $controller_state." >&2
  return 1
}

# Waits until the API server no longer lists any original proxy Pod, which it does after the kubelet confirmed that the containers stopped.
wait_for_old_proxies_gone() {
  local name uid ts remaining
  for _ in $(seq 60); do
    remaining=
    while read -r name uid ts; do
      [ -n "$uid" ] || continue
      if grep -qxF "$uid" <<< "$original_uids"; then
        remaining="$remaining $name"
        diagnostic_kc get pod "$name" -o yaml > "$evidence_dir/$name.last.yaml" 2>&1 || true
      fi
    done < <(pod_lines app=proxy || echo "unavailable")
    if [ -z "$remaining" ] && pod_lines app=proxy > /dev/null; then
      return 0
    fi
    sleep 2
  done
  echo "Original proxy Pods still exist:$remaining" >&2
  return 1
}

# Prints "STATE APPLIED_VERSION" of the proxy with UID $1 from the controller's status on stdin; nothing when the status does not list it.
proxy_state() {
  python3 -c 'import json, sys
uid = sys.argv[1]
def walk(o):
    if isinstance(o, dict):
        if o.get("instanceId") == uid and "state" in o:
            yield o
        for v in o.values():
            yield from walk(v)
    elif isinstance(o, list):
        for v in o:
            yield from walk(v)
try:
    for p in walk(json.load(sys.stdin)):
        print(p["state"], p.get("appliedVersion", "none"))
        break
except ValueError:
    pass' "$1"
}

# Succeeds when the status ($1) records each original proxy as CLOSED, and each other running proxy as ACTIVE with an applied version.
departures_recorded() {
  local uid state current
  for uid in $original_uids; do
    [ "$(proxy_state "$uid" <<< "$1" | cut -d' ' -f1)" = CLOSED ] || return 1
  done
  current="$(pod_lines app=proxy | awk 'NF >= 2 { print $2 }')" || return 1
  [ -n "$current" ] || return 1
  for uid in $current; do
    grep -qxF "$uid" <<< "$original_uids" && return 1
    state="$(proxy_state "$uid" <<< "$1")"
    [[ "$state" == "ACTIVE "[0-9]* ]] || return 1
  done
}

# Keeps what the failed check needs: the evidence files' logs, the Pods' events and the rollout diagnostics.
overlap_failure() {
  local f uid
  echo "$(date -u +%FT%TZ) overlap evidence in $evidence_dir:"
  for f in "$evidence_dir"/*.log; do
    [ -f "$f" ] || continue
    echo "--- last lines of ${f##*/}"
    tail -n 40 "$f" || true
  done
  for uid in $original_uids; do
    echo "--- events of Pod $uid"
    diagnostic_kc get events --field-selector "involvedObject.uid=$uid" > "$evidence_dir/events-$uid.txt" 2>&1 || true
    cat "$evidence_dir/events-$uid.txt" 2>/dev/null || true
  done
  for f in before-restart.txt overlap.txt; do
    [ ! -f "$evidence_dir/$f" ] || { echo "--- $f"; cat "$evidence_dir/$f"; }
  done
  rollout_diagnostics || true
}
