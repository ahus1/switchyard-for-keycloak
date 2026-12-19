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
