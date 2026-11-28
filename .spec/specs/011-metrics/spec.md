# 011 Metrics

Status: accepted; frozen.

The requirements now live in the [observability capability](../../capabilities/observability.md); this spec is history, with the review's decisions.

## Goal

Operators measure how much Switchyard sends and how far each target lags behind, on the metrics endpoints they already scrape, so they can size the queue before they wake Switchyard and see during an upgrade when the target falls behind.
This is Milestone 2h (`D-125`, `D-209`), widened from the extension's capture metrics to the proxy's queue and delivery, because once the proxy answers the extension when a batch is queued ([009](../009-hardening/spec.md), `D-67`), Keycloak's log no longer shows a slow or failing target.

Personas: the [administrator](../../personas.md#administrator-new-to-switchyard), who sizes the queue before the first wake, and the [on-call SRE](../../personas.md#on-call-sre), who watches an upgrade and its alerts.

## Scope

In scope: Micrometer metrics of the extension on Keycloak's metrics endpoint and of the proxy on its management interface, their names and tags, and the operations guide's section on them, with the queue sizing and example alerts; dashboards in the distribution, which the sandbox shows with Prometheus.

Out of scope:

- The counters on the status page and in the status JSON ([009](../009-hardening/spec.md)), which need no metrics stack.
- Tracing, which 2c added.
- Prometheus and dashboards in the Compose and Kubernetes examples, which show mainly the TLS setup.
- The spill of a target's queue to local files, and its metrics ([018](../018-queue-spill/spec.md)).

## Requirements

### Names and tags

- **R-MET-1** THE extension and the proxy SHALL name their metrics as Keycloak names its own, as Micrometer meters with the prefix `switchyard.`, which Prometheus shows as `switchyard_`, such as `switchyard_capture_items_total`.
- **R-MET-2** THE metrics SHALL carry only tags with a small, fixed set of values, such as the target cluster, the item type, the capture state, the outcome and whether a switch drains, and no tag for the realm; a tag value that names a value of Switchyard keeps its spelling, such as `GREEN`, `RECORDING` or `USER_UPSERT`, and other values are lower case.

### Extension

- **R-MET-3** THE extension SHALL count the items each node sends, per type and capture state, such as `switchyard_capture_items_total{type="USER_UPSERT",state="RECORDING"}`; WHILE asleep, it SHALL count the items it would send without reading snapshots or encrypting, with the merge of a transaction's items by user, session and key, so it counts what recording would send (`D-125`).
- **R-MET-4** WHILE recording, THE extension SHALL measure the JSON size of the batches it sends as a sum and a count, such as `switchyard_capture_batch_bytes_sum` and `_count`, without buckets (`D-125`); the `_max` series that Micrometer adds stays unused.
- **R-MET-5** THE extension SHALL measure how long each send to the proxy takes, as a histogram with six fixed buckets around the default dispatch timeout, `300ms`: 25, 50, 100, 200, 300 and 1,000 milliseconds, which are not configurable and do not follow the option.
- **R-MET-6** WHEN a send does not succeed, THE extension SHALL count it in one counter with the tag `outcome` of `timeout`, `failed` or `rejected`, which is the failure counter of `R-SPI-12` and the number that its `DEBUG` line shows.
- **R-MET-7** THE extension SHALL measure the wait for the race guard's lock (`CA-12`) as a sum and a count without buckets; the `_max` series that Micrometer adds stays unused.
- **R-MET-8** THE extension SHALL count the batches it applies in one counter with the tag `outcome` of `applied` or `rejected`, next to the existing `switchyard_apply_skipped_events_total`.

### Proxy

- **R-MET-9** THE proxy SHALL expose its metrics at `/q/metrics` on its management port, `9000` by default, next to the status page and the health endpoints, without the shared secret, and with the proxy's TLS settings for the port.
- **R-MET-10** THE proxy SHALL report per target, for the whole queue, the number of pending batches, their JSON size in bytes as the queue counts it against its limit, the age of the oldest one and the queue's limit, `switchyard.queue.max-size`; and SHALL count the batches it receives in one counter with the tag `outcome` of `accepted` or `rejected`, because the queue is full, its delivery attempts in one counter with the tag `outcome` of `delivered`, `retried` or `failed`, where a batch given up after the maximum retry time (`R-DLV-5`) counts as `failed`, and the items it drops because a logout overtook them.
- **R-MET-11** THE proxy SHALL measure per target the replication lag, the time from accepting a batch to its apply at the target, with a tag whether a switch drains, only for batches that found no batch of that target waiting for delivery when the proxy accepted them; batches in delivery, and batches that the claim rules hold back only behind one of the same user or session in delivery (`D-25`), SHALL NOT count as waiting.
  THE proxy SHALL report it as a histogram with six fixed buckets around the default forward timeout, `200ms`: 25, 50, 100, 200, 500 and 1,000 milliseconds, which are not configurable and do not follow the option.
- **R-MET-12** THE proxy SHALL count per target the seconds that delivery slots are in use, summed over all slots and added when a delivery ends, such as `switchyard_delivery_slot_seconds_total{target="GREEN"}`, and report the configured concurrency, `switchyard.delivery.concurrency`, as a gauge.
- **R-MET-13** THE proxy SHALL count the requests it holds per target in one counter with the tag `outcome` of `released` or `timeout` (`R-PRX-19`).
- **R-MET-14** THE proxy SHALL report its mode, the desired capture state, and each cluster's readiness and capture state as gauges that are `1` for the current value of the tag `state` and `0` for the others.
- **R-MET-15** WHEN the proxy refuses a write during the freeze ([015](../015-security-gaps/spec.md)), it SHALL count it in one counter tagged with the name of the rule that refused it, or the key of an unknown write (`R-LOG-4`).
- **R-MET-16** WHEN the proxy forwards an unknown write while Switchyard sleeps (`R-PRX-57`), it SHALL count it tagged with its key, within the bound of the status JSON, 1,000 keys and `other` (`R-LOG-4`); the counters of `R-MET-15` and `R-MET-16` SHALL have no tag for the status code or the reference.
- **R-MET-17** THE proxy SHALL expose the JVM's metrics, such as heap, garbage collection, threads and uptime, and SHALL NOT expose metrics per HTTP path of the public traffic, unless their path tag is bounded to a fixed set.
- **R-MET-18** THE extension and the proxy SHALL each report a gauge `switchyard_build_info` of value `1` with the tag `version`.

### Cost and exposure

- **R-MET-19** WHEN Keycloak's metrics are off, THE extension SHALL work as before and take no measurable time for its metrics; WHILE they are on, it SHALL create its meters once for the fixed sets of their tags, so the capture hooks look up nothing by name.
- **R-MET-20** THE proxy's metrics SHALL contain no secret, no token, no user or session ID and no path of a request (`R-LOG-6`).

### Dashboards and alerts

- **R-MET-21** THE distribution SHALL ship one combined dashboard for the extension, the proxy and the effect on Keycloak's requests, as Grafana JSON in a folder of its own, with the data source and the target as variables.
  Its top row SHALL show the mode, each cluster's readiness, the age of the oldest queued batch and the queued bytes against the queue's limit; the rows below SHALL show the extension's capture and sends, the proxy's delivery and replication lag, and the freeze.
  It SHALL show Keycloak's request latency of the login and token endpoints as a heatmap with the mode next to it (`R-PRX-12`), which needs Keycloak's `--http-metrics-histograms-enabled=true`, and the panel SHALL say so where the histogram is missing.
- **R-MET-22** THE distribution SHALL ship example alerts as a Prometheus rules file, with thresholds as starting points that the operator tunes:
  - page: the oldest queued batch older than 60 seconds for 5 minutes; the queued bytes above 80% of the queue's limit for 5 minutes; any rejected batch; failed deliveries; any batch lost to an unreadable line ([018](../018-queue-spill/spec.md));
  - warn: more than 1% of the extension's sends timing out for 10 minutes; rejected applies; the mode draining for 15 minutes; delivery slots saturated, with a queue that grows, for 10 minutes; a cluster not ready while the mode needs it;
  - info: a restart of the proxy, from the JVM's uptime, which loses the queue (`L-4`); more than one version within a cluster for 30 minutes; refused writes during the freeze, per rule.

### Sandbox

- **R-SBX-24** THE sandbox SHALL run Prometheus, from `quay.io/prometheus/prometheus`, scraping Keycloak's nodes and the proxy and loading the rules file of `R-MET-22`, and Grafana, from `mirror.gcr.io/grafana/grafana`, which loads the distribution's dashboards by provisioning (`D-137`), each on a fixed host port that the sandbox prints with its URL next to the other components', `8089` for Prometheus and `8090` for Grafana with the default public URL; the nodes of the sandbox and of the end-to-end tests SHALL start with `--http-metrics-histograms-enabled=true`.
- **R-SBX-25** THE sandbox's test without interaction (`R-SBX-9`) SHALL smoke-test Prometheus and Grafana only: both answer as ready, and Grafana lists the distribution's dashboards; the end-to-end tests SHALL NOT start them, though they share the sandbox's environment (`R-SBX-1`).

### Tests

- **R-TST-5** THE tests SHALL check that every query of the dashboards and every expression of the rules file names only metrics that the extension or the proxy exposes, or one of the few of Keycloak and the JVM that a list in the test names.
- **R-TST-6** THE tests SHALL check that the reference's list of metrics (`R-DOC-46`) and the metrics that the extension and the proxy expose match.

### Documentation

- **R-DOC-45** THE operations guide SHALL say in one or two sentences, with a query, how to sum the nodes of a cluster, as each node's metrics endpoint reports only its own.
- **R-DOC-46** THE reference SHALL list every metric of the extension and the proxy with its type, unit, tags and meaning.
- **R-DOC-47** THE feedback page SHALL ask operators which variables, panels and alert thresholds they would change after an upgrade.
- **R-DOC-48** THE operations guide SHALL say how to turn the metrics on in Keycloak (`--metrics-enabled=true`, and `--http-metrics-histograms-enabled=true` for the dashboard's latency) and in the proxy, which interface and port serve them, and show a Prometheus scrape configuration for the nodes of both clusters and the proxy, the one the sandbox uses.
- **R-DOC-49** THE operations guide SHALL say how to derive the queue limit from the capture metrics before the first wake, with its sizes per item type, and say what each alert of the rules file means and what to do, quoting the file instead of keeping a second copy.
- **R-DOC-50** THE threat model SHALL say that the metrics give the alert threshold for a flooded queue that its residual lacks today.

### Restated and withdrawn from earlier specs

- **R-SPI-12** (restated) IF the dispatch fails, times out or is rejected, THEN THE SPI SHALL let the end-user request complete normally, log one `WARN` line with batch ID, realm and item identifiers (no credential material), and count it in the counter of `R-MET-6` (`C-5`).

## Assumptions

- **A-74** Keycloak's `http_server_requests_seconds` histogram and its `uri` tag are the same across the supported minors, and the tag usually has no realm ID.
- **A-75** The sandbox's Keycloak nodes start with `--metrics-enabled=true` and expose the management port `9000` on the network of the environment, with the aliases `kc-blue` and `kc-green`, as does the proxy with `switchyard-proxy`, all over plain HTTP; `--http-metrics-histograms-enabled` is a start option, not a build option, which the plan checks.

## Open questions

None.

## Decisions from the review

- A realm tag waits until someone shows the need (`R-MET-2`): a deployment can have many realms, and each would multiply the series of every metric.
- While asleep, each capture hook knows its item type before it reads anything: the events, the wrapped user provider, the listener on session rows and the single-use records; the merge of a transaction's items needs only the keys (`R-MET-3`).
  The sizes are known only while recording, since they need the snapshot and its JSON; the operations guide turns the counts into bytes with its sizes per type.
- The batch size is a sum and a count (`R-MET-4`): the queue's size is the sum of the batches, and the sum's rate gives the bytes per second that sizing needs; one large batch does not change the sizing, so a maximum tells nothing.
- The send time's buckets show how close the sends come to the timeout, which caps them, and whether a raised timeout would help (`R-MET-5`); Micrometer's automatic buckets add about 70 series per histogram.
  The buckets are fixed: they need no option and no code that follows one; a raised timeout still shows in the last bucket and the `+Inf` count, and the buckets move with the timeouts only if operators show the need.
- One counter with an outcome tag serves the log and the metric (`R-MET-6`, `R-MET-8`, `R-MET-10`, `R-MET-13`).
- The lock's wait is a sum and a count (`R-MET-7`): the mean wait shows whether the lock adds to the delay, the timeout caps the wait, and a second histogram would add series for a question the send time's buckets already answer.
- The proxy's metrics need no secret (`R-MET-9`), as the status page (`D-84`) and the health endpoints (`R-PRX-49`): the port stays on the internal network, the metrics hold no secret (`R-MET-20`), and Prometheus sends no bearer token; Prometheus trusts the port's certificate as it trusts Keycloak's.
- The queue's size and limit are both in bytes, so a dashboard draws the queued bytes against the limit, as gauges that need no state beyond the queue's own count (`R-MET-10`).
  They cover the whole queue, so the spill of [018](../018-queue-spill/spec.md), which keeps the limit as the bound of memory and file together, adds only the metrics of the file and changes none of these.
- The replication lag counts only batches that found no backlog (`R-MET-11`): with no queue, the lag shows how fresh the other cluster is, the main signal once the proxy answers the extension when a batch is queued (`D-67`); while a switch drains, the proxy applies before it answers, so the lag adds to Keycloak's requests and the forward timeout caps it.
  A batch behind a backlog measures only the backlog, which the queued batches and the age of the oldest one already show, and would push the percentiles to hours.
  It is a histogram, as an alert asks how many batches took longer than a threshold, and percentiles need buckets; fixed buckets act as objectives that alerts can name.
  It starts when the proxy accepts the batch, not at the source's commit, so it needs no timestamp of the source and does not depend on the clocks agreeing; the extension's send has its own metric.
- The slots' time in use is a counter (`R-MET-12`): its rate is the average number of deliveries in flight, and delivery is saturated when it reaches the concurrency, 8 by default; a scrape every 15 or 30 seconds would sample a gauge of the deliveries in flight and miss the short peaks.
  The forward timeout bounds a delivery, so a scrape sees the time in use with at most a short delay; the wait for a free slot is not exposed, as the queued batches and the age of the oldest one already show it.
- The state gauges (`R-MET-14`) let an alert tell an expected state from an unexpected one; there is no alert on the mode differing from the expected one, as the proxy cannot know what the operator expects.
- The freeze's counters carry the rule or the key (`R-MET-15`, `R-MET-16`), which determines the status code and the reference, so these would add series and no information; a caller's reference leads to its rule or key in the log line of that run (`R-LOG-8`), and the reference changes at each start (`D-207`, withdrawn).
  A key names its method and provider segment with placeholders, never a realm, and the bound keeps writes to made-up paths from adding series without limit.
- The JVM's metrics come with Quarkus' Micrometer extension at no cost (`R-MET-17`), so operators check the heap against the queue's maximum per target, and an alert on the uptime tells that a restart lost the queue (`L-4`) without a metric of its own; its HTTP server metrics would tag every distinct path, which carries realm names and IDs, and multiply the series as a realm tag would.
- The build info (`R-MET-18`) shows which version each node and the proxy run, such as an extension that differs between the nodes of one cluster during a rolling restart.
- One dashboard (`R-MET-21`): an upgrade is one story across the extension, the proxy and the requests, and a single dashboard needs no switching during it.
  Grafana's format, as Keycloak's documentation ships its dashboards as Grafana JSON, so operators add Switchyard's next to Keycloak's, and Perses imports them with `percli migrate`, while Grafana cannot show a Perses dashboard.
  JSON files and not dashboards as code with an SDK: a few dashboards need no build step, and the sandbox and the tests read the same files.
  It assumes one proxy, so the mode and the queue need no selector for a proxy; a selector waits until a deployment runs more than one.
- The alerts ship as a rules file (`R-MET-22`) that the sandbox loads, so the operator copies the alerts that the sandbox exercises, and the thresholds stay as the starting points above.
- Prometheus and Grafana run only in the sandbox (`R-SBX-24`, `R-SBX-25`), unlike Jaeger, which the tests start as well: they serve operators exploring Switchyard, not its correctness, and an integration test of panels and scrapes would cost CI time for little.
  Prometheus scrapes `kc-blue:9000/metrics`, `kc-green:9000/metrics` and `switchyard-proxy:9000/q/metrics` (`A-75`); the extra nodes of the tests, `kc-blue-2` and `kc-green-2`, are not scraped.
- The variables and the thresholds are first guesses that operators' feedback refines (`R-DOC-47`).

## Known limitations

This spec changes no limitation; it gives the threat model's residual for a flooded queue an alert threshold (`R-DOC-50`).

## Traceability

| Constitution | Requirements |
|---|---|
| `C-2` | `A-74` |
| `C-5` | `R-MET-6`, `R-MET-19`, `R-SPI-12` |
| `C-11` | `R-MET-9`, `R-MET-17`, `R-MET-20` |
| `C-15` | `R-SBX-25`, `R-TST-5`, `R-TST-6` |

## Sources

- The roadmap's Milestone 2h (`D-125`, `D-209`) and the threat model's residual for a flooded queue.
- Keycloak's metrics and its Grafana dashboards in its documentation; Quarkus' Micrometer extension.
