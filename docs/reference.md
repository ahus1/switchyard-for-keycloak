# Reference

This page is for administrators and on-call SREs who look up an option, an endpoint, a status field or a log message while they install or run Switchyard: it lists them all in one place.
The [operations guide](operations.md) explains when and why you use them.

## Options of the extension

The Switchyard extension reads these options of Keycloak; as environment variables, they are `KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER` and so on.

| Option | Value |
|---|---|
| `--spi-events-listener--switchyard--cluster` | `BLUE` or `GREEN`, the name of this cluster. |
| `--spi-events-listener--switchyard--controller-url` | The base URL of the controller's regular interface, such as `https://<controller>:8080`, without a path; the extension appends the paths of the endpoints it calls. |
| `--spi-events-listener--switchyard--secret` | The shared secret, the same as the proxy's, at least 32 bytes in UTF-8. |
| `--spi-events-listener--switchyard--encryption-key` | The [encryption key](operations.md#the-encryption-key), a base64-encoded 256-bit key, the same on both clusters and unknown to the proxy. |
| `--spi-events-listener--switchyard--dispatch-timeout` | How long a Keycloak request waits after its commit for the lock of the [race guard](architecture.md#the-race-guard), and then for the controller or the direct peer; default `300ms`. |
| `--spi-events-listener--switchyard--resync-max-entries` | The maximum number of users, sessions, revoked tokens and stored events in one resync request; default `100`. |
| `--spi-events-listener--switchyard--capture-refresh-interval` | How often each node checks the capture state again, in case it missed a change; default `60s`. |
| `--spi-events-listener--switchyard--outbox-send-timeout` | How long a node may take to send a change from its outbox, including the wait for the lock of the race guard; default `5s`. |
| `--spi-events-listener--switchyard--outbox-max-retry-time` | How long a change in the outbox may keep failing while its destination is ready, before it becomes a dead letter; default `1h`. |
| `--spi-events-listener--switchyard--peer-url` | The other cluster's internal base URL, not the proxy listener; set it to enable direct routing and peer checks. |
| `--spi-events-listener--switchyard--direct-apply-window` | The time added to the send time for `Switchyard-Apply-By` on direct sends; default `5s`. |

## Options of the proxy

The proxy is a Quarkus application; each option is a property or an environment variable.
The proxy refuses to start with a property `switchyard.*` or a variable `SWITCHYARD_*` that is not one of these options, apart from the variables that Kubernetes sets for a Service named `switchyard` or `switchyard-*`.

Each process runs in exactly one role, set with `switchyard.role`; the proxy refuses to start without it, or with a value other than `proxy` or `controller`.
The `controller` role keeps the mode, the capture state, the queue and the state file, serves the [endpoints for operators](#for-operators) and receives the extension's batches, on its regular port, and its readiness reports whether it has read its state and decided its initial write freeze.
The `proxy` role serves the public traffic, keeps no state file, spill or queue on disk, and takes its mode, capture state and rules from the controller; its readiness reports whether it applied the controller's first state.
The proxy role needs `switchyard.controller.url` and `switchyard.instance-id`.
Options of the other role are read and ignored: the proxy role ignores, for example, `switchyard.state.*`, `switchyard.queue.*`, `switchyard.delivery.*` and `switchyard.drain.time`, and the controller role ignores `switchyard.trusted-proxies`, `switchyard.proxy-headers`, `switchyard.token-body-limit`, `switchyard.hold.max-requests` and `switchyard.freeze.message`.

| Property | Environment variable | Value |
|---|---|---|
| `switchyard.role` | `SWITCHYARD_ROLE` | The process's role, `proxy` or `controller`; there is no default. |
| `switchyard.controller.url` | `SWITCHYARD_CONTROLLER_URL` | The controller's URL for the proxy, the base of its regular port, for example `https://switchyard-controller.internal:8080`; it needs a scheme `http` or `https` and a host. The proxy role does not start without it; the controller role ignores it. |
| `switchyard.instance-id` | `SWITCHYARD_INSTANCE_ID` | The name that identifies this proxy to the controller, unique among the proxies and stable across restarts, for example the pod name; at most 256 characters. The proxy role does not start without it; the controller role ignores it. |
| `switchyard.secret` | `SWITCHYARD_SECRET` | The shared secret, at least 32 bytes in UTF-8; the proxy does not start without it. |
| `switchyard.clusters.blue.url` | `SWITCHYARD_CLUSTERS_BLUE_URL` | `BLUE`'s URL for the proxy: a load balancer on the internal network that routes only to `BLUE`'s ready nodes, for example `https://keycloak-blue.internal:8443`; see [A load balancer in front of each cluster](operations.md#a-load-balancer-in-front-of-each-cluster). |
| `switchyard.clusters.green.url` | `SWITCHYARD_CLUSTERS_GREEN_URL` | `GREEN`'s URL for the proxy, as for `BLUE`, for example `https://keycloak-green.internal:8443`. |
| `switchyard.initial-mode` | `SWITCHYARD_INITIAL_MODE` | The mode after a start; default `BLUE`. |
| `switchyard.forward-timeout` | `SWITCHYARD_FORWARD_TIMEOUT` | How long the controller tries to apply a batch on the peer before it answers the extension during a switch; otherwise it answers once the batch is queued. Default `200ms`, shorter than the extension's dispatch timeout. |
| `switchyard.delivery.concurrency` | `SWITCHYARD_DELIVERY_CONCURRENCY` | Concurrent deliveries per target; default `8`. |
| `switchyard.delivery.request-timeout` | `SWITCHYARD_DELIVERY_REQUEST_TIMEOUT` | How long one delivery of a queued batch may take before the controller retries it; default `30s`. The cluster must apply the batch 5 seconds before this time ends, or half of it for a timeout shorter than 10 seconds, and answers `503` after that. |
| `switchyard.delivery.initial-backoff` | `SWITCHYARD_DELIVERY_INITIAL_BACKOFF` | The wait before the first retry of a batch whose delivery failed with an error, a timeout or a status other than `200` and `422`; it doubles with each attempt; default `100ms`. A rejected batch, with `422`, is not retried, nor is a batch that the cluster returns with `409` and `CROSSING_CHANGE` or `missing_reference`, which its source settles or sends again. |
| `switchyard.delivery.max-retry-time` | `SWITCHYARD_DELIVERY_MAX_RETRY_TIME` | How long a batch may keep failing before the controller stops retrying it, counts it as failed and logs it with its outbox entries; only the time while the cluster is ready counts; default `5m`. |
| `switchyard.delivery.max-backoff` | `SWITCHYARD_DELIVERY_MAX_BACKOFF` | The longest wait between two retries of a batch; default `10s`. Until the batch applies, later batches of the same users and sessions wait too. |
| `switchyard.delivery.poll-interval` | `SWITCHYARD_DELIVERY_POLL_INTERVAL` | How often the delivery looks for batches to deliver, besides when a batch arrives or a cluster turns ready; default `1s`. |
| `switchyard.token-body-limit` | `SWITCHYARD_TOKEN_BODY_LIMIT` | The largest token request body the proxy reads to route a code, and while draining the largest token, revocation, introspection or logout request body it reads to [hold](operations.md#the-hold) a request, and the largest SAML message it reads to route a single logout; default `64K`. |
| `switchyard.connection.max-lifetime` | `SWITCHYARD_CONNECTION_MAX_LIFETIME` | How long a pooled connection to a cluster stays open, for public traffic and deliveries, before the proxy closes it once its requests have finished, so a node that restarts or joins gets requests; default `2m`. |
| `switchyard.hold.timeout` | `SWITCHYARD_HOLD_TIMEOUT` | On a proxy, bounds each request hold; on the controller, bounds its hold response and the closing step's wait for reported in-flight requests after the drain deadline, see [Cutover](operations.md#cutover) and [The hold](operations.md#the-hold). Each process reads its own value; default `2s`. Missing proxy reports or acknowledgements, a target that is not ready, and queued batches can still delay a switch. |
| `switchyard.hold.max-requests` | `SWITCHYARD_HOLD_MAX_REQUESTS` | The most requests held per target; further requests are forwarded without a hold; default `1000`. |
| `switchyard.drain.time` | `SWITCHYARD_DRAIN_TIME` | How long a switch drains when the request names no `drain`, as a duration such as `60s` or `5m`; default `60s`. |
| `switchyard.drain.max-backlog` | `SWITCHYARD_DRAIN_MAX_BACKLOG` | The most outstanding outbox entries, pending and dead letters together, that a cluster may hold when a switch starts; above it the controller refuses the switch with `BACKLOG_TOO_LARGE`, unless the request has `"force": true`; `0` or more, default `100000`; keep it at most about `1000000`, as a larger backlog takes longer to count than a switch may take to begin, see [Size the outbox](operations.md#size-the-outbox). |
| `switchyard.readiness.interval` | `SWITCHYARD_READINESS_INTERVAL` | How often the proxy reads each cluster's capture endpoint, which tells whether the cluster is ready; default `1s`. |
| `switchyard.readiness.timeout` | `SWITCHYARD_READINESS_TIMEOUT` | How long one read of the capture endpoint may take before the cluster counts as not ready; default `2s`. |
| `switchyard.trusted-proxies` | `SWITCHYARD_TRUSTED_PROXIES` | Upstream proxies whose forwarding headers name the client, as IP literals or CIDR ranges; none by default, so the peer is the client. |
| `switchyard.proxy-headers` | `SWITCHYARD_PROXY_HEADERS` | The type of forwarding headers that the proxy reads from a trusted proxy and sends to the clusters, which must match Keycloak's `--proxy-headers`, see [Trusted proxies](operations.md#trusted-proxies): `forwarded` (default) reads and sends `Forwarded`; `xforwarded` reads `X-Forwarded-For`, `-Proto`, `-Host`, `-Port`, `-Ssl` and `-Prefix`, and sends `X-Forwarded-For`, `-Proto`, `-Host` and, from a trusted proxy, `-Prefix`. It replaces `switchyard.trusted-proxy-headers`, with which the proxy refuses to start. |
| `switchyard.queue.max-size` | `SWITCHYARD_QUEUE_MAX_SIZE` | The most the queue for one cluster takes, its batches' JSON in memory and its spill files on disk together, so the spill directory needs no more; default `2G`. With the spill on, the controller keeps 16 MiB of it free for the read-back, so it rejects a batch 16 MiB before the limit. A full queue refuses further batches until its bytes fall below three quarters of the limit, and a batch larger than the limit is refused with `413` and `BATCH_TOO_LARGE`, see [Failed dispatches and resync](operations.md#failed-dispatches-and-resync). With the spill off the controller ignores it and `switchyard.queue.memory-size` bounds the queue. |
| `switchyard.queue.memory-size` | `SWITCHYARD_QUEUE_MEMORY_SIZE` | The bytes of the queued batches that the controller keeps in memory per cluster; default `64M`, at least `1K`. |
| `switchyard.queue.spill-directory` | `SWITCHYARD_QUEUE_SPILL_DIRECTORY` | The directory for the queued batches that do not fit in memory, relative to the controller's working directory; empty by default, also in the container image, which turns the spill off. The controller refuses to start when it cannot write the directory, deletes the files of a previous run at start, and logs a `WARN` line when the free space is below `switchyard.queue.max-size`. |
| `switchyard.rules-file` | `SWITCHYARD_RULES_FILE` | The path of a YAML [rules file](#the-rules-file) with rules that classify writes to custom endpoints as open or frozen, ahead of the built-in rules; none by default. The controller reads the file, logs its path and SHA-256 hash at start, and does not start with an invalid file. |
| `switchyard.freeze.message` | `SWITCHYARD_FREEZE_MESSAGE` | What a [refused write](#refused-writes) tells its caller, before its reference; default `This change is paused while Keycloak is being upgraded; try again later or contact your administrator`. The proxy does not start with a blank message. |
| `switchyard.state.directory` | `SWITCHYARD_STATE_DIRECTORY` | The directory of the [state file](operations.md#the-state-file), relative to the working directory; default `data`. |
| `switchyard.state.enabled` | `SWITCHYARD_STATE_ENABLED` | Whether the controller keeps its mode and capture state in the state file; default `true`, and `false` in the Quarkus `dev` and `test` profiles. |
| `switchyard.status.require-secret` | `SWITCHYARD_STATUS_REQUIRE_SECRET` | Whether the status page shows in full only with the shared secret as a bearer token; without it, the page shows only the name Switchyard, the logo and that the proxy runs; default `false`. |
| `quarkus.http.port` | `QUARKUS_HTTP_PORT` | The regular port: the public port of the proxy role, and the controller role's port for the operators, the extension and the proxies; default `8080`. |
| `quarkus.management.port` | `QUARKUS_MANAGEMENT_PORT` | The management port of both roles, with health and metrics, and on the proxy an identification page at `/`; default `9000`. |
| `quarkus.shutdown.delay` | `QUARKUS_SHUTDOWN_DELAY` | How long the process reports not ready and keeps serving after it is asked to stop, see [Health and shutdown](operations.md#health-and-shutdown); default `1s` for the controller and `5s` for the proxy, and `0s` in the Quarkus `dev` and `test` profiles. |
| `quarkus.shutdown.timeout` | `QUARKUS_SHUTDOWN_TIMEOUT` | How long the process then waits for the requests in flight before it stops; default `5s` for the controller and `20s` for the proxy. |

### Quarkus options Switchyard relies on

The proxy takes its TLS settings from Quarkus; the [TLS section](operations.md#tls) of the operations guide says how to set them.

- `quarkus.http.ssl.certificate.files` and `quarkus.http.ssl.certificate.key-files` (`QUARKUS_HTTP_SSL_CERTIFICATE_FILES`, `QUARKUS_HTTP_SSL_CERTIFICATE_KEY_FILES`): the certificate and key of the public port, which then serves HTTPS on `8443`, see the [Quarkus HTTP reference](https://quarkus.io/guides/http-reference#ssl).
- `quarkus.http.insecure-requests` (`QUARKUS_HTTP_INSECURE_REQUESTS`): `disabled` to answer on HTTPS only.
- `quarkus.management.ssl.certificate.files` and `quarkus.management.ssl.certificate.key-files` (`QUARKUS_MANAGEMENT_SSL_CERTIFICATE_FILES`, `QUARKUS_MANAGEMENT_SSL_CERTIFICATE_KEY_FILES`): the certificate and key of the management port, see the [Quarkus management interface reference](https://quarkus.io/guides/management-interface-reference).

The proxy turns off Quarkus' metrics of its HTTP server, its HTTP client, Vert.x and Netty with `quarkus.micrometer.binder.http-server.enabled`, `quarkus.micrometer.binder.http-client.enabled`, `quarkus.micrometer.binder.vertx.enabled` and `quarkus.micrometer.binder.netty.enabled` set to `false`, as their tags would carry the paths of the public traffic with realm names and IDs; don't turn them on.

The container image sets `SWITCHYARD_STATE_DIRECTORY` to `/home/build/data`, the directory to mount a persistent volume at, see [The state file](operations.md#the-state-file).

## Endpoints of the proxy

The regular port, `8080` by default, is the proxy role's public port and serves all traffic to Keycloak.
It answers `404` for `/realms/*/switchyard` and `/admin/realms/*/switchyard` and everything below them, without contacting a cluster, in every form Keycloak resolves to them, such as percent-encoded characters, dot segments, repeated slashes and path parameters, and `400` for a path that does not decode as UTF-8 percent-encoding.
The proxy role serves no endpoint under `/q/switchyard/`: a request for one is public traffic and goes to the cluster, which does not know it.

The controller role serves the endpoints below under `/q/switchyard/` on its regular port, `8080` by default, and routes no public traffic.
Each of them needs the shared secret as a bearer token and answers `401` without it; the status page at `/` needs none unless `switchyard.status.require-secret` is `true`.
The controller also serves the page's static images without credentials: `/switchyard-compact.svg` for the full page's header, `/switchyard.svg` for the existing logo, and `/favicon.svg` for the tab icon, each cached for a day.

The management port, `9000` by default, serves the health endpoints and the metrics of either role, and nothing under `/q/switchyard/`; they need no secret.
The proxy's management port also answers `GET /` with a fixed page that says it is a Switchyard proxy and needs no secret.
The page shows no version, status or control, and the proxy sends it with `Cache-Control: no-store`, a `Content-Security-Policy` that forbids scripts and framing, and `X-Content-Type-Options: nosniff`.
The controller's management port serves no such page; its status page is on its regular port.

### For operators

| Endpoint | Purpose | Answers |
|---|---|---|
| `GET /q/switchyard/status` | The [status JSON](#the-status-json). | `200`. |
| `POST /q/switchyard/proxies/fence` with `{"instanceId":"<instance>","incarnationId":"<incarnation>","registrationCounter":123,"externallyFenced":true}` | Reports a proxy as safely gone after you have externally fenced it so it cannot serve or resume serving. Copy the identifiers and counter from `controller.proxies` in the status; they protect a replacement against a delayed request. | `200` with `outcome: "OK"` and the controller's counter, also for a repeated fence; `400` for malformed or missing identifiers, an invalid counter or a non-boolean confirmation; `409` with `NOT_CONFIRMED`, `UNKNOWN_MEMBER`, `PRIOR_INCARNATION`, `STALE` or `CLOSED` when the confirmation or the matching active registration is absent; `413` if the body exceeds 16 KiB; `503` if the controller cannot persist the fence, so the member stays active. |
| `POST /q/switchyard/cutover` with the JSON body `{"mode": "<mode>", "drain": "<duration>", "force": true}`, of which `drain` and `force` are optional | Requests `BLUE` or `GREEN`. The controller waits up to 10 seconds for batches already queued for the new cluster, starts `DRAINING_TO_<cluster>` for `drain` or `switchyard.drain.time`, and then closes the drain. A new request for the target moves the deadline; a request for the original mode returns to it. `"force": true` skips the entry wait and the closing queue wait, not the proxy acknowledgement barrier, see [Force a cutover](operations.md#force-a-cutover). The query parameters `?mode=<mode>&drain=<duration>&force=true` without a body still work until 1.0, with a `WARN` line. | `200` with the `mode` and, when starting or moving a drain, `drainDeadline` as a UTC time; `400` for a malformed body, invalid fields or draining mode, or body and query parameters together; `409` with the reason and next step, see [Refusals](#refusals); `503` when the controller cannot write its state file, and the mode stays. |
| `POST /q/switchyard/capture` with `{"state":"RECORDING"}` or `{"state":"SLEEPING"}` | Sets the capture state of both clusters. | `200` with the desired state and what each cluster reports; `400` for a missing or unknown state; `202` with `pending`, the `target` state and the `blockers` that it waits for, while a known proxy or a cluster has not yet applied or confirmed the change; the controller finishes the change by itself once they have; `409` while draining, with `PROXY_NOT_APPLIED` while a known proxy has not applied the state the step needs, or with the reason and the next step when a node's extension comes from another Switchyard release, see [Refusals](#refusals); `503` when the controller cannot write its state file, and the state stays. |
| `POST /q/switchyard/route` with `{"route":"direct"}` or `{"route":"proxy"}` | Chooses the route that the nodes of both clusters send captured changes by: `proxy`, the default through the controller, or `direct`, to the other cluster. The controller keeps the choice in its state file and writes it to the capture record of both clusters, where Switchyard records, so the nodes learn it as they learn the capture state; it never changes the chosen route on its own. `direct` is accepted only while both clusters are ready and every node of both has reported that it reaches the other cluster; the request then waits, up to 10 seconds, until every live node reports `direct`, see [The route of replication](operations.md#the-route-of-replication). | `200` with the chosen `route` and what each cluster reports; `400` for a missing or unknown route; `409` with `ROUTE_NOT_READY` and the `nodes` that do not meet this, or with `ROUTE_NOT_CONFIRMED` or `ROUTE_CHANGE_RUNNING`, see [Refusals](#refusals); `503` when the controller cannot write its state file, and the route stays. |
| `POST /q/switchyard/preflight` | Runs the [preflight check](#preflight-checks) against both clusters, as it runs before every wake and cutover. | `200` with the time and each check as `code`, `status` (`OK`, `WARN` or `ERROR`), `cluster`, `detail` and, unless `OK`, `next`; `401` without the secret. |
| `POST /q/switchyard/queue/purge` with `{"target":"BLUE"}` or `{"target":"GREEN"}` | Removes the batches queued for a cluster that will not return, those spilled to disk included, and deletes the cluster's spill files. | `200` with the number of batches and their `seqId` range; `400` for a missing or unknown target; `409` with the reason, see [Refusals](#refusals). |
| `POST /q/switchyard/rules/reload` | Reads the [rules file](#the-rules-file) again and uses it if it is valid; the counts of refused writes stay, and the logged lines of refused and unknown writes start again at once. | `200` with `sha256` and the lists `added`, `removed` and `changed` of rule names, empty for an unchanged file; `400` with the rule and the error when the file is invalid or unreadable, and the rules in use stay; `409` when the option is not set, see [Refusals](#refusals). |
| `POST /q/switchyard/timeline/clear` | Starts a new [timeline](#the-status-json) whose first entry records the clearing and your address; nothing else clears it. During a drain, the new timeline also keeps the entry of the drain, so a forced drain stays forced and shown. | `200` with the new timeline; `503` when the controller cannot write its state file, and the timeline stays. |
| `GET /` | The read-only status page for a browser: an overview of desired routing, proxy acknowledgements, capture, the next migration step, blockers and cluster summaries. `?view=diagnostics` adds the full cluster URLs, queue and spill counters, routes, peer reachability, outboxes, per-proxy refused and unknown writes and holds, preflight findings and commands. Both views keep the existing exposure limits: no node names, peer URLs, entry details, write paths, realms or keys. `refresh=off` pauses automatic refresh; view navigation and refresh links preserve both settings. It needs no secret unless `switchyard.status.require-secret` is `true`, and then a request without it gets only the name, the logo and that the proxy runs. | `200`. |
| `GET /q/health/ready` | Readiness, for a load balancer or a Kubernetes probe; it needs no secret. A public proxy is ready after applying its first controller state and stays ready if it later loses contact; this does not say whether the clusters are ready. The controller is ready after reading its state, deciding its initial write freeze and serving its endpoints; without a state file, it waits until each cluster has answered or failed its first capture report. | `200` with `UP`; `503` with `DOWN` before the role is ready and while it stops. |
| `GET /q/metrics` | The [metrics](#metrics) in the Prometheus text format, for Prometheus to scrape; it needs no secret. | `200`. |
| `GET /q/health/live` and `GET /q/health/started` | Liveness and startup, for Kubernetes probes; they need no secret. | `200` with `UP`; `503` with `DOWN`. |

### Internal to Switchyard

The extension and the proxies call these endpoints of the controller; don't call them yourself.
They are listed so you can allow them in network policies and the rules of other proxies, from the Keycloak nodes and the proxies only.
All of them need the shared secret as a bearer token and answer `401` with `WWW-Authenticate: Bearer` without it, before they read a body.

| Endpoint | Purpose | Answers |
|---|---|---|
| `POST /q/switchyard/events` | The extension sends its batches here. | `202` with the batch's `seqId` and its outcome `queued`; `400` for a malformed batch; `409` for a batch of another recording epoch, after its accept-by time, or for another queue than the current one, see [Refusals](#refusals); `413` for a body larger than the limit, or with the code `BATCH_TOO_LARGE` for a batch larger than the limit of the queue for the other cluster; `503` when that queue refuses batches because it is full, until its bytes fall below three quarters of its limit. |
| `GET /q/switchyard/admission?source=` | The extension asks, with `source` the cluster that sends, whether the queue toward the other cluster accepts batches, before it sends a batch; the controller reads no body, stores nothing and counts nothing. | `200` with `accepting` (whether the queue accepts batches, as it refuses them until its bytes fall below three quarters of its limit) and `peerReady` (whether the controller's delivery finds the other cluster ready); `400` for a missing or unknown `source`. |
| `POST /q/switchyard/releases` | A node, on the proxy route, releases up to 100 obligations that the other cluster confirmed, with `source`, `realm`, `recordingEpoch` and `obligationIds`; the controller passes the release to the other cluster's extension and stores nothing. | `204` once the other cluster acknowledged it; `400` for a malformed release; `502` when the other cluster did not acknowledge it, so the node sends the release again. |
| `POST /q/switchyard/proxy/counter`, `register`, `session` and `depart` | A proxy asks for its registration counter, registers with it, confirms its session and announces its departure, with its `instanceId` and `incarnationId`. | `200` with the result; `400` for a body that is not valid JSON or lacks a field; `401`; `413` for a body larger than 16 KiB; `503` when the controller cannot write its state file. |
| `POST /q/switchyard/proxy/poll` | A proxy reports what it applied, with its `instanceId`, `incarnationId`, `session`, `sampleCounter`, `appliedVersion`, `applied` and the requests `inFlight` per cluster, and waits for a state that differs from the one it applied; the controller answers with its mode, capture state, freeze and rules, and `controllerShuttingDown`, which is `true` once the controller has begun to stop and then answers at once. | `200` with the desired state, or after the long poll without a change, one second during draining or closing and 10 seconds in a stable mode; `400` for a body that is not valid JSON, an `applied` that does not parse or a field that is missing or negative; `401`; `413` for a body larger than 6 MiB and 16 KiB, as announced or as streamed. |
| `POST /q/switchyard/proxy/hold` | A proxy asks the controller to hold a request of a draining switch until the queued batches for its keys are applied, with the `target` cluster and the `keys`, and sends the trace context of the request. | `200` with the `outcome`: `NONE`, `OVERFLOW`, `REFUSED`, `RELEASED` or `TIMEOUT`; `400` for a malformed body; `401`; `413` for a body larger than 1 MiB. |
| `POST /q/switchyard/nodes` | Each node sends its report here every capture refresh interval; the controller keeps the latest report of each node in memory and answers with the ID of the queue the node's batches go to, and whether that queue's target is ready and idle. A report marked `departing` removes the matching node process's report; a departure for an absent or replaced process changes nothing. | `200` with the reply, `204` for a departure; `400` for a report that lacks its cluster, node name, capture state or a positive refresh interval, or a departure without a process incarnation; `401` without the secret; `413` for a body larger than 64 KiB. |

## Endpoints of the extension

The extension adds these endpoints to each cluster; reach them on the internal network, not through the controller's public port.

### For operators

| Endpoint | Purpose | Answers |
|---|---|---|
| `POST /admin/realms/<realm>/switchyard/resync` | An administrator records users, sessions, revoked tokens and stored events in the cluster's outbox, which sends them again, see [Failed dispatches and resync](operations.md#failed-dispatches-and-resync). | See the next table. |
| `GET /admin/realms/<realm>/switchyard/outbox` | An administrator with `manage-users` in the realm lists the cluster's outbox entries of the realm, the changes that wait to be sent and the dead letters, oldest first, with the entity, the type, the last error and the times, never the data; `max`, at most 1000, sets how many, 100 by default. | `200` with `pending`, `deadLetters` and `truncated`, which is `true` when there may be more; `401` and `403` as for the resync; `503` when the extension is not configured. |
| `POST /admin/realms/<realm>/switchyard/outbox/requeue` | Makes the entries that `id` names, repeated for more than one, or with `all=true` every dead letter of the realm, wait to be sent again, with their retry time restarted. | `200` with `requeued`, the number of entries; `400` unless the request names entries or `all=true`, not both; the other answers as for the list. |
| `DELETE /admin/realms/<realm>/switchyard/outbox` | Removes the entries that `id` names, or with `all=true` every dead letter of the realm, which the other cluster then never receives. | `200` with `removed`, the number of entries; the other answers as for the requeue. |

The resync endpoint answers:

| Response | Meaning |
|---|---|
| `202` | The extension recorded the resync in the cluster's outbox; the body shows the number of entries it `recorded`, and the outbox sends them like every other change. |
| `400` | The body is not a valid resync request. |
| `401`, `403` | The token is missing or expired, or the administrator lacks `manage-users` in the realm. |
| `409` | With the error `sleeping`, Switchyard sleeps on this node and records nothing. |
| `503` | The extension is not configured on this cluster. |

### Internal to Switchyard

The controller calls these endpoints; don't call them yourself, and set the capture state through the controller.
They are listed so you can allow them in network policies and the rules of other proxies, from the controller and, for the direct route, the other cluster's nodes.

| Endpoint | Purpose | Answers |
|---|---|---|
| `POST /realms/<realm>/switchyard/apply` | The controller delivers a batch, with the shared secret as a bearer token, and the header `Switchyard-Apply-By` with the time in epoch milliseconds after which the cluster must not apply it. | `200` when applied, with a body that lists, for each applied item, the attempts of this cluster's own changes of the same user, session or record that are still on their way to the other cluster, which then refuses them; a copy of a batch that was applied already answers `200` with the same list <!-- R-APL-42 -->; `400` for a malformed batch or header; `401` for a wrong secret, or when the extension is not configured; `409` with the error `apply_retry` and the reason when Keycloak refused a change for a reason that may pass on a later attempt, such as a concurrent change, which the controller and the outbox relay retry; `409` with the error `CROSSING_CHANGE` and the refused updates, each with the obligations or the confirmed item that refuse it, when an update crosses a change of this cluster that the other cluster has not confirmed, such as a sign-out, a deletion or a used single-use record, or, while this cluster serves users, its own change of the same user, session or record; the batch then changes nothing <!-- R-APL-40, R-APL-41, R-APL-43 -->; `409` with the error `missing_reference`, the `item`, and the `kind` and `name` of the object it names that this cluster lacks, such as a role, a client or a user that has not arrived yet, which the source sends again later; a client role is named `<clientId>/<role>` and a group of an organization `<alias><path>`; the batch then changes nothing <!-- R-APL-7 -->; `422` with the reason when the batch does not apply, for example because an email it sets belongs to another user; `503` with the error `apply_too_late` when the batch could not lock its users and sessions and apply before the time of `Switchyard-Apply-By`, which the controller retries; a batch checks that time again after it locked the single-use keys it names, so one that runs past the time does not commit after the controller delivered a later batch of the same key. <!-- R-APL-45 --> |
| `GET` and `POST /realms/master/switchyard/capture` | The controller reads and sets the capture state and, with `"route":"proxy"` or `"route":"direct"` beside the state, the route, with the shared secret as a bearer token. | `200` with the capture report, which has `outbox`, the counts of the cluster's outbox, `pending`, `deadLetters`, `oldestCreatedAt` and `oldestPendingCreatedAt`, counted in the database at each call; `400` for a missing or unknown state or route; `401` for a wrong secret, or when the extension is not configured; `404` in a realm other than `master`; `503` when the count of the outbox fails, so the controller takes the cluster as not ready. |
| `POST /realms/<realm>/switchyard/outcomes` | The controller reports to the cluster that recorded the changes whether the other cluster applied the batches it delivered, with the shared secret as a bearer token; the cluster stores each outcome before it answers, and drops what was applied, retries what may still apply and keeps the rest as dead letters. | `204` when stored, also for an outcome the cluster already stored or no longer waits for; `400` for a malformed body, or one for another realm or for changes the other cluster recorded; `401` for a wrong secret, or when the extension is not configured; `503` with the error `outcomes_not_stored` when the cluster could not store them, which the controller retries. |
| `POST /realms/<realm>/switchyard/releases` | A node of the other cluster, on the direct route, or the controller, on the proxy route, releases up to 100 obligations that the other cluster recorded and this cluster confirmed, with the shared secret as a bearer token, and the `source`, `realm`, `recordingEpoch` and `obligationIds` in the body; this cluster deletes their receipts and the lists stored with them in one transaction. <!-- R-APL-44 --> | `204` when deleted, also for obligations without a receipt; `400` for a malformed body, more than 100 obligations, another realm, or obligations that this cluster recorded itself; `401` for a wrong secret, or when the extension is not configured. |
| `GET` and `POST /realms/master/switchyard/decision`, `POST /realms/master/switchyard/decision/fence?generation=<n>` | The controller reads, commits and copies its routing decision, with the shared secret as a bearer token; before it resolves a commit whose outcome it does not know, it fences that generation, so the cluster refuses the commit should it still arrive, and reads the stored decision in the same transaction. | `200` with the stored decision, `409` with the decision the cluster holds when it refuses a commit, `404` with `no_decision` when the cluster stores none, `400` for an invalid request |
| `POST /realms/master/switchyard/clone-barrier?epoch=<epoch>`, `POST /realms/master/switchyard/clone-marker?epoch=<epoch>` | After a wake, the controller checks whether the transactions from before the wake have ended and then stores the mark that the cluster's database is ready to clone, with the shared secret as a bearer token; a barrier that still waits stores nothing. | `200` with the barrier's phase, `WAITING`, `OPEN` or, on a database other than PostgreSQL, `UNVERIFIED`; `400` without an epoch; `401` for a wrong secret, or when the extension is not configured; `404` in a realm other than `master`; `409` when the cluster does not record the epoch as the cluster that serves users, or already holds the mark of another. |
| `POST /realms/master/switchyard/cut?epoch=<epoch>&maxBacklog=<n>`, `GET` and `POST /realms/master/switchyard/cut/<cut>` | At a switch, the controller takes a fixed cut of the changes the cluster has not delivered yet, reads which of them its queue has not accepted, page by page, and completes or invalidates the cut once the switch committed or ended, with the shared secret as a bearer token. | `200` with the cut or a page of it; `204` when closed; `400` for a missing epoch or queue, a negative backlog limit, a page size out of range or an unknown outcome; `401` for a wrong secret, or when the extension is not configured; `404` in a realm other than `master`; `409` when the cluster does not record the epoch or holds more outstanding changes than the backlog limit, or the cut is no longer open; `503` with `outbox_unavailable` when the outbox cannot be read. |
| `GET /realms/master/switchyard/preflight` | The controller reads the facts that the cluster's database holds for its preflight check, with the shared secret as a bearer token; the read changes nothing. | `200` with the database's vendor and version, and each realm that allows user-managed access or has an enabled workflow with a delayed step, a `schedule.after` or scheduled steps, with those workflows and why; `401` for a wrong secret, or when the extension is not configured; `404` in a realm other than `master`. |

## Refusals

The controller answers `409` or `503` with one of these reasons, and changes nothing.
Every `409` and `503` of the controller has a JSON body with a stable code, the reason and the next step, for example:

```json
{"code":"BACKLOG","reason":"3 of the 12 batches queued for GREEN at the request were not applied within 10 seconds","next":"read the status for the queue of GREEN, wait until its queue shrinks, then request again, or force the cutover with \"force\": true"}
```

A script matches the code; the reason and the next step are free text that can change between releases.
The first column names the code, see [Codes](#codes).
A refused write on the public listener is the exception: its caller learns only that the change is blocked, as [Refused writes](#refused-writes) shows, and the codes `STRUCTURAL_FREEZE`, `UMA_FREEZE` and `UNKNOWN_WRITE` appear only in the proxy's log and in `controller.proxies[].counters.refused` of the status JSON.

| Code | Reason | Fix |
|---|---|---|
| `TRANSITION_NOT_ALLOWED` | `transition BLUE -> GREEN is not allowed` | Request the other cluster's mode: from `BLUE` request `GREEN`, from `GREEN` request `BLUE`; while a switch drains, request its target or the mode it left. |
| `CLUSTER_NOT_READY` | `cluster GREEN is not ready: …`, or `cluster GREEN did not answer the entry: …` when it did not answer the switch's cut within the entry step's 10 seconds. | The reason names the cause: the cluster does not answer at its URL, its capture endpoint answers `401` because the extension has another secret, `404` because the cluster runs without the extension or the URL does not lead to Keycloak, or another status because Keycloak is starting. Fix the cause and wait until the status shows the cluster ready. |
| `CLUSTER_NOT_RECORDING` | `cluster GREEN reports the capture state SLEEPING, not RECORDING`; for a request that starts a switch also `no recording epoch is established`, or `cluster GREEN does not record the established epoch`, when the cluster refuses the switch's cut. | [Wake Switchyard](operations.md#wake-before-an-upgrade) and wait one capture refresh interval, or until all nodes of the cluster record. |
| `CLOCK_DIFFERS` | `the clocks of these nodes differ from the proxy's: green-1 (at least 3 s behind)`, or `(at least 3 s ahead)`; answered for a wake and for a request that starts a switch, while a node's report proves that its clock differs from the proxy's by more than 2 seconds: it arrived more than 2 seconds before the time the node stamped on it, or the node received the proxy's answer more than 2 seconds before the time the proxy stamped on that answer. | Synchronize the clocks of the nodes and of the proxy, for example with NTP, then request again. |
| `SESSIONS_IN_BATCHES` | `nodes that write user sessions in batches: green-1`; answered for a wake and for a request that starts a switch, while a node of Keycloak 26.6 runs with `--spi-user-sessions--infinispan--use-batches`. | Remove the option and restart the named nodes, see [Keep online sessions in the database](operations.md#keep-online-sessions-in-the-database). |
| `VERSION_MISMATCH` | `the extension of GREEN runs Switchyard 1.0.0, the proxy 1.1.0`; answered for a wake, for a request that starts a switch, and for a batch whose `Switchyard-Version` header differs from the proxy's; the extension logs the reason with the failed dispatch. | Run the same Switchyard release in the proxy and on every node, then request again; the cluster's outbox keeps a refused batch and sends it again. |
| `NODE_NOT_RECORDING` | `cluster GREEN has nodes that do not record or do not report: a, b`; answered for a request that starts a switch while a member of a reported view of either cluster does not report `RECORDING` or has not reported. | Wake Switchyard on the cluster, start or fix the named nodes, wait until they report `RECORDING`, then request again. |
| `OUTBOX_NOT_ACCEPTED` | `the outbox entry "…" of realm "people" on cluster GREEN has not reached the controller (DEAD_LETTER) within 10 seconds`, or `cluster GREEN has more outstanding outbox entries than the entry reads within 10 seconds`; answered for a request that starts a switch, after its entry step waited 10 seconds. When a switch starts, each cluster takes a fixed cut of the changes it recorded but has not delivered, and the controller waits until its queue has accepted each of them; an entry that waits in the outbox, a dead letter or one accepted by a queue the controller has since replaced holds the switch, and changes made after the cut do not. An outbox with entries the controller has already accepted holds nothing. | Read the named cluster's log and its connection to the controller: a pending entry is sent again on its own, and a dead letter needs a fix of its cause and a requeue or removal, see [Dead letters](operations.md#dead-letters); then request again. To switch anyway, request again with `"force": true`, which delivers the entries later and keeps their IDs in `forcedCutover`, see [Force a cutover](operations.md#force-a-cutover). |
| `FAILURE_NOT_ACKNOWLEDGED` | `cluster GREEN has 2 failed deliveries that it has not acknowledged yet`; answered for a request that starts a switch, forced or not, while the controller has told a cluster that changes it sent failed and the cluster has not confirmed it holds them again. | Wait while the cluster sends them again and acknowledges the failures; read the controller's log for why they failed, then request again. |
| `BACKLOG` | `3 of the 12 batches queued for GREEN at the request were not applied within 10 seconds`; answered for a request that starts a switch, after its entry step waited 10 seconds. | Check that `GREEN` is healthy and has no failing batches, wait until the queue shrinks, then request again, or [force the cutover](operations.md#force-a-cutover). |
| `BACKLOG_TOO_OLD` | `a batch queued for GREEN was accepted more than 10 seconds ago, 12 batches are pending`; answered at once for a request that starts a switch. | As for `BACKLOG`: the queue is not being delivered. |
| `BACKLOG_TOO_LARGE` | `cluster BLUE has 120000 outstanding entries in its outbox, more than switchyard.drain.max-backlog of 100000`; answered at once for a request that starts a cutover or a rollback, before any node leaves the direct route; `more than 100000` when the cluster's report counted only up to the limit. The controller checks the counts the nodes reported, and the cluster counts its outbox exactly before it takes the switch's cut. A backlog that large already points to a problem, such as a cluster that cannot reach the other. | Read the status for the cluster's `capture.outbox` and the cause, such as a target that is not ready or dead letters, and request again once the backlog has shrunk. To switch anyway, request again with `"force": true`, which skips the limit and delivers the entries after the switch, see [Force a cutover](operations.md#force-a-cutover). |
| `STANDBY_NOT_ELIGIBLE` | `cluster GREEN records the recording epoch, but was cloned before Switchyard marked the database of BLUE ready to clone, so it gets no changes`; answered at once for a request that starts a switch, forced or not. | Rebuild the cluster from a new clone of the serving cluster's database, taken once the status shows `cloneReady` `true`, see [Wake before an upgrade](operations.md#wake-before-an-upgrade), then request again. |
| `BACKLOG_SPILLED` | `cluster GREEN has 120 spilled batches`; answered at once for a request that starts a switch while a cluster has batches in its spill. | Wait until the status shows no spill for the cluster, then request again; read `targets.<cluster>.spill`. |
| `SPILL_FAULT` | `the spill of cluster GREEN cannot be read: …`; answered at once for a request that starts a switch, forced or not, while a record of the cluster's spill could not be read. | See [An unreadable spill](operations.md#an-unreadable-spill): correct the cause and restart the controller, then request again. |
| `ENTRY_STEP_RUNNING` | `the entry step of another cutover request toward GREEN is running`; answered for every other cutover request, forced or not, while one waits in its entry step. | Wait for the other request to answer, read the status, then request again. |
| `MODE_CHANGED_CONCURRENTLY` | `the mode changed concurrently, now …`; also answered for a request that waited in its entry step when the mode changed meanwhile. | Another request changed the mode; read the status and decide again. |
| `CAPTURE_CHANGE_WHILE_DRAINING` | `the capture state cannot be changed while the mode is DRAINING_TO_GREEN` | Finish the switch, or return to the mode you came from, first. |
| `QUEUE_FULL` (switch) | `the queue toward GREEN refuses batches until it falls below three quarters of its limit, so a switch would keep waiting for it`; answered with `409` at once for a request without `force` that starts a switch, before `BACKLOG_TOO_OLD`; the traffic stays on the cluster that serves. | Wait until the queue accepts batches again, see `targets.<cluster>.admission`, then request again, or force the switch. |
| `PROXY_NOT_APPLIED` | `known proxies have not applied the latest state`: a known proxy has not applied the freeze, the release or the return from a drain that the step needs. | Wait until `controller.proxies` shows them applied, or repair or fence the proxy. |
| `ROUTE_NOT_READY` | `the direct route needs both clusters ready and every node reaching the other cluster`, with `nodes` naming each cluster that is not ready, each cluster without a node report, and each node that does not report, has no peer URL configured, has not checked the other cluster yet or does not reach it; answered for a request for the route `direct`. | Check that the `peer-url` of each cluster leads to the other cluster's Keycloak, wait for the next node reports, and request again; the route `proxy` is always accepted. |
| `ROUTE_NOT_CONFIRMED` | `the nodes did not report the route direct within 10 seconds: node blue-1 of cluster BLUE still reports the route proxy`; answered for a request for the route `direct` after the controller sent it to both clusters; the controller sends `proxy` again, and the route stays `proxy`. | Check that both capture endpoints and their nodes are reachable and that each node reports, then request again. |
| `ROUTE_CHANGE_RUNNING` | `a choice of the route direct waits for the queues and the nodes`; answered for a request for a route and for a cutover request while a request for the route `direct` waits. | Wait for that request to answer, read the status, then request again. |
| `ROUTE_NOT_PROXY` | `the route was not confirmed on every capture record and live node within 10 seconds: node blue-1 of cluster BLUE still reports the route direct`, or `the capture record of cluster BLUE names the route direct, not proxy`; answered for a request that starts a switch. While the chosen route is `direct`, the request first has the nodes of both clusters send to the proxy and waits within the entry step for every live node to report `proxy`, without waiting for the outboxes to empty; an unreachable capture report or a node that stopped reporting also blocks the entry, and the chosen route returns when the switch ends or the drain is reverted. | Check that both clusters and their capture endpoints are ready and every live node reports the route `proxy`, then request again. |
| `PURGE_WHILE_DRAINING` | `the queue cannot be purged while the mode is DRAINING_TO_GREEN` | Finish the switch first. |
| `PURGE_ROUTED_TARGET` | `the queue of GREEN cannot be purged while the mode GREEN routes to it` | Purge only the queue of a cluster that the mode does not route to. |
| `PURGE_READY_TARGET` | `cluster BLUE is ready` | Stop the cluster and wait until the status shows it as not ready. |
| `STATE_FILE_NOT_WRITABLE` | The controller cannot write its state file; answered with `503`, and the previous mode or capture state stays. | Make the state directory writable and request again. |
| `DECISION_NOT_COMMITTED` | `GREEN refused routing generation 7, as it holds generation 8`, or `the outcome of the commit on GREEN is unknown; the controller resolves it by reading it again`; answered with `503` for a cutover, a rollback, a move of the drain's deadline and a cancellation of a drain. The controller stores each change of the route or of the capture state on the cluster that it concerns before any proxy follows it, and that cluster did not confirm it, so the previous mode stays and traffic does not change. A wake or a sleep that the cluster does not confirm stays pending, and the controller tries again. | Check that the cluster named in the reason is ready and reachable from the controller, then request again. To return from a drain while its target is unavailable, request the mode of the cluster that served before, which the controller stores on that cluster. |
| `EPOCH_MISMATCH` | `the batch from BLUE does not belong to the controller's established recording epoch`; answered with `409` to the extension, which keeps the batch in its log, for a batch recorded in another recording epoch than the one the controller established, also while it has established none. | None; the extension sends the batch again once it follows the current epoch, and a batch of an ended epoch is not delivered. |
| `ACCEPT_BY_PASSED` | `the batch from BLUE has no valid Switchyard-Accept-By deadline or arrived after it`, the time until which its node waits for the controller's answer; answered with `409`, and the controller does not queue it. | None; the extension sends the batch again. When it repeats, check the clocks and the latency between the nodes and the controller. |
| `QUEUE_CHANGED` | `the batch from BLUE expected another queue of GREEN than the current one`, as the queue was purged or the controller restarted with an empty queue; answered with `409`, whose body names the current queue in `queueId`. For a request that starts a switch: `the queue toward GREEN was replaced during the entry`. | None; the extension sends the batch again to the current queue, or resyncs when the queue was purged. For a switch, read the status and request again. |
| `BATCH_TOO_LARGE` | The batch is larger than the limit of the queue of the cluster, `switchyard.queue.max-size`, or `switchyard.queue.memory-size` for a queue that cannot spill, less 16 MiB while it may spill; answered with `413`, and the reason names the batch's size, the option and its value. The controller does not count it as a refusal for lack of room. | Raise the limit and restart the controller; the source's outbox keeps the batch and sends it again. |
| `QUEUE_FULL` | The queue of the cluster is full; it refuses batches until its bytes fall below three quarters of its limit, and answers `503` to the extension, which keeps the batch in its outbox. | Make the cluster ready or purge its queue; the source's outbox keeps the batch and sends it again. |
| `RULES_INVALID` | The reason names the rule and the error of the rules file, such as `rule 2 ("POST,… /realms/{realm}/custom/{thing}"): names an unknown response "…"`; answered with `400`, and the rules in use stay. | Fix the file and reload again. |
| `RULES_FILE_NOT_SET` | `the option switchyard.rules-file is not set, so the proxy has no rules file to read` | Set the option and restart the proxy, then reload after each edit. |
| `STRUCTURAL_FREEZE` | A write to the public listener that Switchyard does not replicate, refused by a rule while Switchyard records; answered with `409`, or the status of the rule. | Make the edit after Switchyard sleeps, or on both clusters directly if it is urgent. |
| `UMA_FREEZE` | As `STRUCTURAL_FREEZE`, for the UMA resources, permissions and policies of users. | As for `STRUCTURAL_FREEZE`. |
| `UNKNOWN_WRITE` | A write to the public listener that no rule classifies, refused while Switchyard records; answered with `409`. | Add a rule for the endpoint, or make the edit after Switchyard sleeps, or on both clusters directly if it is urgent. |

### Refused writes

A refused write answers in the format that Keycloak uses for its own errors at that endpoint, with the [configured message](#options-of-the-proxy) or the message of the rule, and a reference, and with `Cache-Control: no-store`:

```json
{"errorMessage":"This change is paused while Keycloak is being upgraded; try again later or contact your administrator (reference 3f9a2c1d)"}
```

Dynamic client registration, the UMA protection API and the stream management of SSF answer `{"error":"temporarily_unavailable","error_description":"…"}` with the same text.
A rule with its own media type and body answers that body, with each `{reference}` in it replaced by the reference.
The reference stands for the rule, or for the key of an unknown write, and changes when the proxy restarts: search the proxy's log for it to find the rule, and turn on `DEBUG` for the category `org.keycloak.switchyard.proxy.freeze.WriteGate` to see each refused request with its method, path and caller.

## The rules file

The option `switchyard.rules-file` names a YAML file with rules that classify writes, `POST`, `PUT`, `PATCH` and `DELETE`, under `/admin/` and `/realms/{realm}/` as open or frozen.
The proxy reads the operator's rules first and the [built-in rules](#built-in-rules) second, and the first rule that matches decides; a write that no rule matches is unknown.
The [operations guide](operations.md#the-freeze) describes when the proxy refuses which writes.

```yaml
responses:
  settings-frozen:
    status: 403
    message: The settings of my-extension are frozen during the upgrade
rules:
  - path: /realms/{realm}/my-extension/**
    methods: [POST, PUT]
    category: open
  - path: /admin/realms/{realm}/my-extension/settings
    category: frozen
    response: settings-frozen
  - path: /admin/realms/{realm}/my-extension/reports/{report}
    methods: [DELETE]
    category: frozen
    mediaType: application/json
    body: '{"error":"paused","ref":"{reference}"}'
```

| Key | Meaning |
|---|---|
| `responses` | Optional; a mapping of names to responses, each with the optional fields `status`, `message`, `mediaType` and `body` of a rule, so several rules share one. |
| `rules` | Required; the list of rules in the order the proxy tries them, which may be empty. |
| `path` | Required; the path from the root, starting with `/`. A segment `{name}` matches any one segment, and `**`, allowed only alone as the last segment, matches the rest of the path, also nothing; every other segment matches itself, case-sensitive. |
| `methods` | Optional; a list of `POST`, `PUT`, `PATCH` and `DELETE`; all four by default. |
| `category` | Required; `open` forwards the write, `frozen` refuses it while Switchyard records. |
| `response` | Optional, for a frozen rule; the name of a response of `responses`. |
| `status` | Optional, for a frozen rule; the status of the refusal, from `400` to `599`; `409` by default. |
| `message` | Optional, for a frozen rule; replaces `switchyard.freeze.message` in the refusal. |
| `mediaType`, `body` | Optional, for a frozen rule, and only together; the proxy answers this body with this media type instead of the [refusal's JSON](#refused-writes), with each `{reference}` replaced by the reference. |

The proxy matches a rule against the path as Keycloak resolves it, without the query, matrix parameters, empty segments and `.` segments, and with `..` resolved, and against the path decoded before and after it is split into segments; a write is frozen when any of these forms is frozen, and unknown when any is unknown and none is frozen.
A frozen rule of the operator refuses with the code `STRUCTURAL_FREEZE`.
The proxy names each rule by its methods and path, such as `POST,PUT /realms/{realm}/my-extension/**`, in its log lines, its status JSON and its errors.

The controller does not start with an invalid file, and a [reload](#endpoints-of-the-proxy) of an invalid file keeps the rules in use; the error names the rule.
A file is invalid when it is larger than 1 MiB, does not parse, uses YAML anchors or aliases, has a field that the table does not list, or has a rule that:

- has the same path and methods as another rule;
- has a path that does not start with `/`, has an empty segment, or has `**` anywhere but alone as its last segment;
- has an unknown category or method;
- is open and sets a response or any of its fields;
- names an unknown response, or names one and sets fields of its own;
- sets a status outside `400` to `599`, or a media type without a body or a body without a media type.

The controller logs `Using the rules file … with … rules, SHA-256 …` at start, and records the file's SHA-256 hash in the timeline when it differs from the last one there.

## Built-in rules

The proxy holds its built-in rules, for every supported Keycloak version, and tries them after the operator's rules, in their order.
They are in the format of the [rules file](#the-rules-file), in [builtin-rules.yaml](../switchyard-proxy/src/main/resources/builtin-rules.yaml), which the release ZIP holds as `builtin-rules.yaml` for reference; the proxy does not read that copy.
Two fields appear only in the built-in rules: `code`, `STRUCTURAL_FREEZE` or `UMA_FREEZE`, and `errorStyle: oauth`, which answers `{"error":"temporarily_unavailable","error_description":"…"}` instead of `{"errorMessage":"…"}`.

One exception is not in the file: a `PATCH` of `/realms/{realm}/scim/v2/Groups/{id}` that changes only the group's `members` is open, and the proxy reads up to 1 MiB of its body to tell, so a larger, compressed or unreadable body stays frozen.
Every other write under `/admin/` or `/realms/{realm}/` that no rule matches is unknown, such as the writes to the endpoints of an extension; its key is its method and its path up to the provider's segment, such as `POST /admin/realms/{realm}/my-extension/…`.

## The status JSON

`GET /q/switchyard/status` answers with these fields; the healthy value is the one to expect during an upgrade when nothing needs your attention.

| Field | Meaning | Healthy |
|---|---|---|
| `schemaVersion` | The version of this JSON, `2` since the counts moved to `controller.proxies[].counters` (`writes.refused` and `writes.since` are gone, and `targets.<cluster>.held`, `holdTimeouts` and `holdOverflows` are `null` while no proxy has reported); it rises only when a field is removed or changes meaning, not when a field or a code is added. | The one your script expects. |
| `proxyVersion` | The proxy's version. | The release you installed. |
| `mode` | The current mode. | The mode you requested. |
| `route` | The route of replication that the operator chose, `proxy` or `direct`; the nodes use it while Switchyard records. | `proxy` unless you chose `direct` with `POST /q/switchyard/route`. |
| `cloneReady` | Whether the database of the serving cluster is marked ready to clone for the current recording epoch; absent while Switchyard does not record. | `true` before you clone. |
| `cloneReadiness` | What the readiness to clone waits for: `phase` (`WAITING_FOR_MEMBERS`, `WAITING_FOR_NO_VIEW_INTERVAL`, `WAITING_FOR_DATABASE`, `MARKING`, `READY` or `REFUSED`), `confirmed` and `known`, the nodes that confirmed the epoch out of those known, `reasons`, `fallback` (whether the nodes report no view, so a refresh interval is waited for instead), `verified`, `databaseWaitedMillis` and `oldestTransactionMillis`, the age of the oldest transaction that holds it; absent while Switchyard does not record. | `phase` `READY`. |
| `capture` | The desired capture state; absent until it is set or adopted from the clusters. | `RECORDING` during an upgrade, `SLEEPING` between upgrades. |
| `captureSince` | When the capture state last changed, as a UTC time; absent until the capture state is known. Read it with `capture` as "recording since" or "sleeping since". | Matches the start of your upgrade, or of the sleep after it. |
| `advice` | The next steps for the current state, see [Advice](#advice). | The steps you expect next. |
| `nextSwitch` | The next switch you could request: `from`, the cluster that serves users, `to`, the other one, and `kind`, `ROLLBACK` when `to` served users when Switchyard last woke and a switch has completed since, otherwise `CUTOVER`; while a switch drains, the switch in progress. `readiness` is `READY` when nothing known holds it, `CATCHING_UP` when only an outbox above `switchyard.drain.max-backlog` or a spilled queue holds it, `BLOCKED` when something needs you, `UNKNOWN` when a cluster's outbox counts are missing, or `IN_PROGRESS` while a switch drains. `blockedBy` lists the codes of the advice's switch step, see [Advice](#advice). The request still checks everything again when you send it. | `READY` before you switch or roll back. |
| `advice[].code` | The [advice code](#advice) of the step. | A step of your upgrade. |
| `advice[].cluster` | The cluster the step concerns; `null` when it concerns none. | The cluster you expect. |
| `advice[].command` | The command to copy, with the variables `SWITCHYARD_SECRET` and `MANAGEMENT_URL`; `null` when the step has none. | A command for the step. |
| `advice[].blockedBy` | What blocks the step, each as `code` and `cluster`; empty when nothing does. | Empty for the step you do next. |
| `advice[].blockedBy[].code` | The state or refusal code of the blocker. | None for the step you do next. |
| `advice[].blockedBy[].cluster` | The cluster the blocker concerns; `null` when it concerns none. | None for the step you do next. |
| `advice[].notBefore` | The UTC time before which the step is not safe; `null` when there is none. | `null`, or past. |
| `cutover` | The switch in progress: `from`, `to`, `step` (`DRAIN` or `CLOSING`), `deadline` (the end of the drain as a UTC time), `millisLeft` (absent once the drain ended), `requestsInFlight` (to the cluster the switch leaves), `pendingBatches` (queued for the target), `codes` and, in the closing step, `closingCheck`: the cluster the switch leaves as `source`, what the check waits for as `waiting` (`REQUESTS`, `CHECKING`, `BLOCKED`, `INCOMPLETE`, `UNAVAILABLE`, `EPOCH` or `NEGATIVE_PENDING`), the outbox entry for `BLOCKED` as `blocker` and the next action as `next`; absent unless the mode is a draining mode. | Absent, or a drain that ends soon. |
| `forcedCutover` | The latest cutover that `"force": true` requested: `at` (UTC time), `by`, `to`, `pendingBatches` (queued for the target then), `pending`, the changes of those batches per `source`, `realm` and recording `epoch`, with the IDs of their `users`, `sessions` and outbox `entries`, up to 1,000 entries, and `omittedEntries`, the count of the rest, and `outbox`, per cluster the outbox entries the controller had not accepted, up to 1,000 as `blockers` with the count of the rest as `omitted` (`-1` when the entry did not read them all), see [Force a cutover](operations.md#force-a-cutover). Absent until a forced cutover, and after a restart or a cutover that is not forced; the proxy logs the same IDs. Only here and in the log, never on the status page. | Absent. |
| `controller` | The controller's view of its proxies, absent until a proxy registered or a recording start, a return from a drain or a freeze release is pending: `desiredVersion`, `freeze` (`NOT_FROZEN`; `FREEZING` while an active proxy has not reported that it applied the freeze, also after it joined or the controller restarted; or `FROZEN`), `rulesHash`, `pendingCapture` (`target`, `version`, `requestedAt`, `by` and `waitingFor`), `returnBarrier` (`version`, `at`, `by` and `waitingFor`, the proxies that have not applied the return), `releasePending` (the proxies that have not applied the release of the freeze), `disconnected` (the proxies without contact), `warnings`, `desiredAgeMillis` (how long ago the controller's status first saw `desiredVersion`; a proxy behind a version younger than two seconds is still applying it) and `proxies`. Each proxy has `instanceId`, `incarnationId`, `registrationCounter`, `state` (`ACTIVE`, `CLOSED` or `FENCED`), `connection` (`CONNECTED` or `LOST_CONTACT`, for an active proxy), `appliedVersion` and `applied`, what the proxy itself reported for that version (`mode`, `frozen`, and the `rulesHash` and `rules` it applies, absent without custom rules; `rules` is also absent while the controller has only the hash), both absent until the proxy reported since the controller started, and `delays`, naming what it holds back: `CAPTURE_FREEZE`, `CLOSING`, `RETURN`, `FREEZE_RELEASE` or `RULES` (its applied rules differ from the rules in force). A proxy that lost contact may still serve: only its reported graceful departure or a reported fence takes it out of the barriers. | Every proxy `CONNECTED`, without `delays` and `warnings`. |
| `timeline.entries` | The latest 100 changes of mode and capture state, of the rules file and of the controller's starts and stops, oldest first. Each has `at` (UTC time), `kind` (`MODE`, `CAPTURE`, `DEADLINE`, `CLOSING`, `REFUSED`, `CLEARED`, `RULES`, `START` or `STOP`), `from` and `to` (the mode or capture state; absent for `CLEARED`; for `DEADLINE` and `CLOSING`, `to` is the draining mode, a `REFUSED` entry records a cutover that the entry step refused with `from` the mode that stays, `to` the requested mode and `pendingBatches`, the batches queued for the new cluster that it counted, and a `DEADLINE` entry has `deadline`, the new end of the drain) and `by` (the address of the caller, or `adoption` for a capture state the controller took from the clusters at start). A `MODE` or `DEADLINE` entry of a request with `"force": true` has `forcedPending`, the batches pending toward the target at that moment. A `MODE` entry has `counters`: `pending`, `delivered`, `failed` and `rejected` of each cluster at the switch, and, when it leaves a draining mode, `drainMillis`, the duration of the drain in milliseconds. A `RULES` entry records that the SHA-256 hash of the operator's rules file differs from the last one in the timeline, at the controller's start or after a reload, and has `rulesHash` and `by`, the address of the caller or `start`; a `CAPTURE` entry to `RECORDING` has `rulesHash` too, so the timeline shows which rules applied during an upgrade. A `START` and a `STOP` entry record the controller's start and graceful stop, only while Switchyard records or a drain is open: `START` has `version`, `rulesHash` (absent without a rules file) and `lastStopGraceful`, which is `false` when the controller before it did not stop gracefully, whose queued batches the clusters send again from their outboxes, and `STOP` has `counters` of each cluster's queue. The controller keeps it in its state file across restarts, sleeps and wakes. | The changes you made. |
| `timeline.dropped` | How many older entries the proxy dropped since the timeline was last cleared. | `0`. |
| `controller.proxies[].counters` | What each proxy last reported in its periodic poll to the controller; the proxy has no status endpoint. `availability` is `CURRENT` for a connected proxy, `STALE` for one that lost contact, closed or was fenced (with `ageMillis` and `sampledAt` of its last report), and `UNAVAILABLE` before its first report, with no counts. It holds `targets.<cluster>.held`, `holdTimeouts` and `holdOverflows`, `refused` per [code](#refusals) counted since Switchyard last woke and `refusedSince` (the proxy's wake, so refusals of proxies are never summed), and `unknown` as `writes.unknown` describes. A restarted proxy shows `UNAVAILABLE` until it reports. | `UNAVAILABLE` only before the first report. |
| `sampling` | How many proxies are `current`, `stale` and `unavailable`. | `unavailable` `0` once the proxies reported. |
| `writes.unknown` | The writes that no rule matched, per key, the sum over the proxies that reported (stale ones included) of their counts since each proxy started; absent while no proxy has reported and not emptied by a wake or a reload: the method and the path up to the provider segment, such as `POST /admin/realms/{realm}/my-extension/…`, with the realm as `{realm}`. Each proxy counts at most 1,000 keys; the writes of further keys are counted under `other`. | `{}`. |
| `writes.rules` | The operator's rules file in use: `path`, `sha256`, `loadedAt` (UTC time of the start or of the last valid [reload](#endpoints-of-the-proxy)) and `rules`, each with `name`, `methods`, `pattern`, `category` (`FROZEN` or `OPEN`) and, when the rule sets any, `response` with its `status`, `message`, `mediaType` and `body`. Absent when `switchyard.rules-file` is not set. | Absent. |
| `targets.<cluster>.keycloakVersion` | The Keycloak version the cluster last reported; `null` until it answers. | The version you run on it. |
| `targets.<cluster>.switchyardVersion` | The version of the extension the cluster last reported; `null` until it answers. | The same as `proxyVersion`. |
| `targets.<cluster>.verdict` | The verdict of the cluster, the same as on the status page: `OK`, `ATTENTION` or `PROBLEM`. | `OK`. |
| `targets.<cluster>.codes` | The [state codes](#states) behind the verdict; empty when it is `OK`. | Empty. |
| `targets.<cluster>.ready` | Whether the cluster answers on its capture endpoint. | `true` for every running cluster. |
| `targets.<cluster>.pending` | Batches queued for the cluster. | `0`, or falling; it grows while the cluster is not ready. |
| `targets.<cluster>.inFlight` | Batches being delivered now. | Low, at most `switchyard.delivery.concurrency`. |
| `targets.<cluster>.oldestPendingSeqId` | The `seqId` of the oldest pending batch; `null` when there is none. | `null`, or moving on. |
| `targets.<cluster>.oldestPendingAcceptedAt` | When the proxy accepted the oldest pending or in-flight batch, as a timestamp; `null` when there is none. | `null`, or recent. |
| `targets.<cluster>.delivered` | Batches the cluster applied since the proxy started. | Growing with the traffic. |
| `targets.<cluster>.failed` | Batches the cluster rejected as not applicable, batches the controller gave up after the maximum retry time, and batches it could not write to its spill, since the controller started. | Any value is history; the dead letters in the source's outbox are what needs action. |
| `targets.<cluster>.admission` | `ACCEPTING` while the cluster's queue accepts batches, `REFUSING` while it refuses them for lack of room, until its bytes fall below three quarters of its limit. | `ACCEPTING`. |
| `targets.<cluster>.refusingSince` | When the current refusal began, as a timestamp; absent while the queue accepts batches. | Absent. |
| `targets.<cluster>.lastRefusal` | When the queue last refused a batch for lack of room, as a timestamp; absent when it has not since the controller started or the last purge. | Absent, or old. |
| `targets.<cluster>.rates` | The rates over the interval of the trend of the source that sends to the cluster, at least a minute and four of its refresh intervals, from samples that the controller takes every second: `state` (`KNOWN`, or `UNKNOWN` before two samples, and after a purge or a start), `acceptedPerSecond` (batches the queue accepted), `deliveredPerSecond` (batches the cluster applied) and `intervalMillis`, that interval. | `KNOWN`, with the delivered rate at least the accepted one while the queue shrinks. |
| `targets.<cluster>.rejected` | Batches the controller refused because the cluster's queue was full. | `0`; the outboxes of the clusters that sent them keep them and send them again. |
| `targets.<cluster>.lastError` | The last delivery error, such as `HTTP 503` or a connection error; `null` when there is none. | `null`, or an old error while everything else is healthy. |
| `targets.<cluster>.held` | Requests [the hold](operations.md#the-hold) delayed. | Any value while draining. |
| `targets.<cluster>.holdTimeouts` | Held requests forwarded after the hold timeout, summed over the proxies that reported; `null` while none has. | `0`, or rare. |
| `targets.<cluster>.holdOverflows` | Requests forwarded without a hold because `switchyard.hold.max-requests` was reached. | `0`. |
| `targets.<cluster>.spill.enabled` | Whether the spill is on, as `switchyard.queue.spill-directory` is set; with the spill off, the status page says so instead of showing the spill's counts, which stay `0`. | `false` by default, `true` with a spill directory. |
| `targets.<cluster>.spill.spilling` | Whether the queue toward the cluster spills to disk now. | `false`, or `true` while the cluster is away. |
| `targets.<cluster>.spill.spilledBatches` | Batches in the spill, which `pending` counts. | `0`, or falling once the cluster returns. |
| `targets.<cluster>.spill.spilledBytes` | The JSON size of the batches in the spill. | `0`, or falling. |
| `targets.<cluster>.spill.diskBytes` | The bytes that the target's spill segments take on disk, which are larger than the JSON size by the encryption's overhead. | `0`, or falling. |
| `targets.<cluster>.spill.memoryBytes` | The JSON size of the batches in memory, against `switchyard.queue.memory-size`. | Below the memory size. |
| `targets.<cluster>.spill.fault` | Present when a record of the cluster's spill could not be read: `cause`, `since` and `unreadBatches`, the batches in the spill then. The controller delivers nothing to the cluster until it restarts; neither a purge nor a sleep clears the fault. | Absent; otherwise see [An unreadable spill](operations.md#an-unreadable-spill). |
| `targets.<cluster>.capture.reachable` | Whether the last read of the cluster's capture endpoint succeeded. | `true` for every running cluster. |
| `targets.<cluster>.capture.state` | The capture state the cluster reports, only while it answers. | The desired `capture`. |
| `targets.<cluster>.capture.stored` | Whether the cluster records after a stored capture state; `false` while it sleeps. | `true` once you wake Switchyard. |
| `targets.<cluster>.capture.ageMillis` | How long ago the cluster's capture state was set to `RECORDING`; none while it sleeps. | Larger than `refreshIntervalMillis` before you clone or switch. |
| `targets.<cluster>.capture.outbox` | The counts of the cluster's outbox, which the cluster counts in its database whenever the proxy reads its capture report: `pending` (entries to send), `deadLetters` (entries that failed for good), `oldestAgeMillis` (the age of the oldest pending entry by the proxy's clock; absent without one), `maxBacklog` (the value of `switchyard.drain.max-backlog`, above which `pending` and `deadLetters` together refuse a switch, see [`BACKLOG_TOO_LARGE`](#refusals)) and `capped` (`true` when the cluster stopped counting one entry above `maxBacklog`, so the counts are lower bounds and the status page shows them as "at least"; absent otherwise), and what the cluster holds so that its changes do not cross the other cluster's: `parkedGroups` (groups of entries the other cluster refused, waiting for its change), `oldestParkedAgeMillis` (the time since the oldest of them was refused; absent without one), `receipts` (the other cluster's applied changes it has not released yet) and `listedAttempts` (the other cluster's sends it refuses until released), counted up to the same limit and included in `capped`. The preflight check counts exactly, see `BACKLOG_TOO_LARGE` in [Preflight checks](#preflight-checks). Absent until the proxy has read a report; while the cluster does not answer, the last reported counts, see `outboxState`. A cutover starts once the controller has accepted each entry, whether or not the counts are `0`, see [`OUTBOX_NOT_ACCEPTED`](#refusals). | `deadLetters` is `0` before you switch. |
| `targets.<cluster>.capture.progress` | Whether the cluster's outstanding work towards the other cluster shrinks, by the changes that its nodes recorded and saw confirmed over the same recent interval, up to a minute: `trend` (`SHRINKING`, `STEADY` when both rates differ by no more than 5%, `GROWING` or `UNKNOWN`), `committedPerSecond` and `confirmedPerSecond` (summed over the nodes; each change counts once, not retries, dead letters or entries an administrator removed), `intervalMillis` (the length of the interval), `noConfirmations` (`true` when the outbox has pending entries and the other cluster confirmed none during the interval; absent otherwise) and `unknown` (why the trend is `UNKNOWN`: `NO_REPORTS`, `SILENT_NODES`, `MISSING_NODES`, `UNSUPPORTED_NODES`, `RESTARTED` for a restart, another recording epoch or a count that went back, `GAP` for a missed report, `FEW_SAMPLES` for fewer than two refresh intervals of reports). The rates and the interval are absent while the trend is `UNKNOWN`. The trend never allows or refuses a switch. | `SHRINKING` or `STEADY` while an outbox catches up. |
| `targets.<cluster>.capture.outboxState` | What the proxy knows of the cluster's outbox: `REPORTED` (`outbox` has current counts, an empty outbox shows `0`), `STALE` (the cluster does not answer, and `outbox` shows the last counts it reported, which may have changed since), `UNAVAILABLE` (no counts yet, so neither empty nor not empty). | `REPORTED`. |
| `targets.<cluster>.capture.refreshIntervalMillis` | How often each node of the cluster reads the capture state again. | The extension's `capture-refresh-interval`. |
| `targets.<cluster>.nodes` | The latest report of each node of the cluster since the proxy started; each node reports at its start, after each change of its capture state and of its cache cluster, and every capture refresh interval. | One entry per node you run. |
| `targets.<cluster>.nodes[].name` | The node's name in its cache cluster. | The names of your nodes. |
| `targets.<cluster>.nodes[].captureState` | The capture state the node acts on. | The desired `capture`. |
| `targets.<cluster>.nodes[].route` | The route the node sends captured changes by. | The chosen `route`; a node that has not read the latest record yet, or sleeps, shows `proxy`. |
| `targets.<cluster>.nodes[].peerConfigured` | Whether the node has a peer URL, independently of its reachability. | `true` for every node before you choose `direct`. |
| `targets.<cluster>.nodes[].peerReachable` | Whether the node reached the other cluster's capture endpoint at its last check; absent until it checked. | `true` for every node before you choose `direct`. |
| `targets.<cluster>.nodes[].cacheCluster` | The name of the node's cache cluster; `null` without one, such as with `--cache=local`. | The same for every node of the cluster. |
| `targets.<cluster>.nodes[].view` | The node's view of its cache cluster: `id` and the `members` by name; without a cache cluster, only the node itself. | The same `members` for every node, listing all of them. |
| `targets.<cluster>.nodes[].sharedDatabase` | Each cache cluster whose nodes announce themselves in the cluster's database within the last minute, as `name` and `members`; Keycloak before 26.7 records no time for these entries, so the node lists only its own cache cluster. | One cache cluster with all your nodes. |
| `targets.<cluster>.nodes[].receivedAt` | When the proxy received the node's latest report. | Within the last refresh interval. |
| `targets.<cluster>.nodes[].silent` | Whether the node has not reported for two capture refresh intervals. | `false`; a node's accepted departure removes its report. Without a departure, the proxy forgets it with the next report of a node of its cluster, once no reporting node of its cache cluster lists it, or once the database no longer lists its cache cluster. |
| `targets.<cluster>.cacheClusters` | One entry per cache cluster of the cluster, or per node without one: `name` (`null` without a cache cluster), `members` and `recording` (how many of the members of the reported views report `RECORDING`), `split`, `reporting`, `views`, `notReporting` and `otherState`. | `recording` equals `members`, `split` is `false` and `reporting` is `true`. |
| `targets.<cluster>.cacheClusters[].split` | Whether the reporting nodes of the cache cluster report different views, so it has not merged. | `false`. |
| `targets.<cluster>.cacheClusters[].reporting` | `false` while no node of the cache cluster has reported lately, or none has reported although the database lists the cache cluster. | `true`. |
| `targets.<cluster>.cacheClusters[].views` | Each view that nodes report, as `id`, `members` and `reportedBy`, all by node name. | One view. |
| `targets.<cluster>.cacheClusters[].notReporting` | The members that have not reported or have stopped reporting, by node name. | Empty. |
| `targets.<cluster>.cacheClusters[].otherState` | The members that report another capture state than `RECORDING`, by node name. | Empty while Switchyard records. |
| `preflight` | The result of the last [preflight check](#preflight-checks): `at` and `checks`, each as in the answer of `POST /q/switchyard/preflight`; absent until a check has run. | No check with `status` `ERROR`. |

A script matches the codes and the schema version, not the free text of a reason.

## Codes

Every code is stable: it is never renamed or reused, and a release may add codes.
The [refusal codes](#refusals) are in the table of the refusals.
A unit test checks that this page and the proxy name the same codes, in the first column of the tables of this section and of the refusals.

### States

The status JSON lists these codes per cluster in `codes`, except `DRAINING`, `CLOSING`, `REQUESTS_IN_FLIGHT` and `OUTBOX_UNSETTLED`, which `cutover.codes` lists; the verdict is the worst level among them.

| Code | Meaning | Level |
|---|---|---|
| `VERSION_MISMATCH` | The cluster's extension and the proxy come from different Switchyard releases; `switchyardVersion` and `proxyVersion` name both. | `PROBLEM` |
| `NOT_READY` | The cluster does not answer on its capture endpoint while Switchyard needs it: it serves, a switch is draining, or Switchyard records. | `PROBLEM` |
| `DRAINING` | The switch to the other cluster drains; the cluster serves the logins that began on it until the drain ends. | `ATTENTION` |
| `CLOSING` | The drain ended and the switch waits to finish; see `cutover.codes` for what it waits for. | `ATTENTION` |
| `REQUESTS_IN_FLIGHT` | Requests to the cluster the switch leaves have not finished; the switch waits for them. | `ATTENTION` |
| `OUTBOX_UNSETTLED` | The closing step waits until the controller's queue has accepted each change that the cluster the switch leaves recorded until its requests ended; `cutover.closingCheck` names what it waits for and what to do. Neither `force` nor the drain's deadline ends this wait; returning to the mode you came from does. | `ATTENTION` |
| `CAPTURE_DIFFERS` | The cluster reports another capture state than the desired one, for example because a node has not read the new state yet. | `ATTENTION` |
| `NODES_DIFFER` | A node of the cluster does not report the desired capture state, or has not reported; `cacheClusters` names the nodes. Shown only once a node of the cluster has reported. | `ATTENTION` |
| `SPLIT_VIEW` | The nodes of a cache cluster of the cluster report different views; `cacheClusters` lists the nodes of each view. Different views of different cache clusters are expected. | `ATTENTION` |
| `PENDING_BATCHES` | Batches are queued for the cluster. | `ATTENTION` |
| `QUEUE_FULL` | The cluster's queue refuses batches for lack of room, until its bytes fall below three quarters of its limit; the outboxes keep the changes, and a switch is refused, see [Refusals](#refusals). Shown also while the cluster is not ready. | `ATTENTION` |
| `CLONE_NOT_READY` | Switchyard records, but the database of the cluster that serves is not yet marked ready to clone, as some of its nodes have not confirmed the recording epoch or transactions from before the wake are open; `cloneReadiness` says what it waits for. Shown while the other cluster is not ready. | `ATTENTION` |
| `OUTBOX_PENDING` | The cluster's outbox has pending entries that stall while the other cluster is ready: the oldest is older than the observation interval of `capture.progress`, the longer of one minute and four refresh intervals, or that interval saw no confirmation; `capture.outbox` has the count and the reason names which. Pending entries that do not stall are normal and raise no code. It refuses no switch by itself; see `BACKLOG_TOO_LARGE` and `OUTBOX_NOT_ACCEPTED`. The proxy evaluates it only from counts that the cluster reported on its last refresh. | `ATTENTION` |
| `OUTBOX_DEAD_LETTERS` | The cluster's outbox has dead letters, entries that failed for good; requeue or remove them, see [Dead letters](operations.md#dead-letters). The proxy evaluates it from the last counts the cluster reported, also while the cluster does not answer or does not need Switchyard, and `capture.outboxState` tells whether they are current. | `PROBLEM` |
| `BACKLOG_TOO_LARGE` | The cluster's outbox holds more outstanding entries, pending and dead letters together, than `switchyard.drain.max-backlog`, so a switch is refused, see [Refusals](#refusals); `capture.outbox` has the counts and `maxBacklog` the limit. Evaluated like `OUTBOX_PENDING`. | `PROBLEM` |
| `STANDBY_NOT_ELIGIBLE` | The cluster records the recording epoch, but was cloned before Switchyard marked the database of the cluster that serves ready to clone, so the controller delivers no changes to it and refuses a switch, see [Refusals](#refusals); rebuild it from a new clone. | `PROBLEM` |

### Preflight checks

The [preflight check](operations.md#the-preflight-check) lists one entry per check; a check that finds nothing is one `OK` entry without a cluster, and a check that finds something is one entry per finding with the cluster, a `detail` that names what it found, and the next step.
Only `VERSION_MISMATCH`, `CLOCK_DIFFERS`, `SESSIONS_IN_BATCHES` and `NODE_NOT_RECORDING` are `ERROR` and refuse a wake or a cutover; every other finding is `WARN` and blocks nothing, except `OUTBOX`, which only informs.
The status page's overview summarizes the last preflight check with its original check time, not as a current observation.
Its diagnostics view shows the code, the cluster and the next step, not the detail; for `WORKFLOW_ACROSS_SWITCH` it shows per cluster the number of workflows and of realms, and no names.

| Code | Meaning | Level |
|---|---|---|
| `VERSION_MISMATCH` | A node's extension, or the cluster's answers, come from another Switchyard release than the proxy; refuses a wake and a cutover. | `ERROR` |
| `NODE_NOT_RECORDING` | While Switchyard records, a member of a reported view does not report `RECORDING`, or has not reported; the cutover refuses it, see [Refusals](#refusals). | `ERROR` |
| `CLUSTER_NOT_READY` | A cluster does not answer on its capture endpoint, so the proxy could read no facts from it. | `WARN` |
| `KEY_ID_DIFFERS` | The nodes report different IDs of the encryption key, so one cluster could not decrypt what the other sends. | `WARN` |
| `CLUSTERS_SHARE_MEMBER` | `BLUE` and `GREEN` list the same node name in a reported view, so they may share a cache cluster; the cache cluster's name is not compared. | `WARN` |
| `CLOCK_DIFFERS` | The latest accepted report of a node that proves its clock more than 2 seconds ahead of or behind the controller's refuses a wake and a cutover; a slow report or answer proves no difference. A fresh report that proves none clears the finding on the next check. On the direct route, the preflight reports the difference between live nodes that their reports prove, with status `OK` when it is within half the smallest reported `direct-apply-window`, and refuses when it exceeds that limit or when a live node does not report that window. | `OK`, `ERROR` |
| `SESSIONS_IN_BATCHES` | A node of Keycloak 26.6 writes user sessions in batches (`--spi-user-sessions--infinispan--use-batches`), apart from the change they belong to, so Switchyard would lose or echo session changes; refuses a wake and a cutover. | `ERROR` |
| `UNTESTED_VERSION` | A cluster runs a Keycloak minor release that no Switchyard test covers; a patch release of a tested minor passes. The tested minors are those of `.github/supported-versions.json` at the release. | `WARN` |
| `DISPATCH_TIMEOUT_TOO_SHORT` | A node's dispatch timeout does not exceed the proxy's forward timeout, so the extension could give up on a batch that the proxy still forwards. | `WARN` |
| `UNKNOWN_WRITES` | The proxy counted writes that no rule matches since it started; the `detail` names their keys and counts, and Switchyard refuses them while it records. | `WARN` |
| `PROXY_COUNTS_INCOMPLETE` | An active proxy has not reported its counts since it registered or lost contact, so the `UNKNOWN_WRITES` keys may lack its writes; the `detail` names the proxy and the age of its last counts. A closed or fenced proxy does not warn. | `WARN` |
| `CUSTOM_ENDPOINT` | A node runs a realm or admin realm resource provider that Keycloak does not ship and no rule of the rules file names as its provider segment; the `detail` names its path, and Switchyard refuses its writes while it records. | `WARN` |
| `SSF_POLL_STREAM` | A realm has an SSF stream that delivers by poll, so the security event tokens pending on the cluster that a switch drains from never reach the receiver; the `detail` names the realm and the receiver's client. | `WARN` |
| `CUSTOM_PROVIDER` | A node runs a provider of another vendor for an SPI that Switchyard wraps, which may write without Switchyard seeing it. | `WARN` |
| `WRAPPER_BYPASSED` | An option makes Keycloak use another provider than Switchyard's wrapper, so Switchyard does not see the writes. | `WARN` |
| `SESSIONS_IN_MEMORY` | A node keeps online user sessions only in memory, as the feature `persistent-user-sessions` is disabled, so they do not replicate and their users sign in again after a switch; a node that does not report the feature raises nothing. | `WARN` |
| `DATABASE_NOT_TESTED` | A cluster's database is not PostgreSQL, the only database that Switchyard's tests use. | `WARN` |
| `USER_MANAGED_ACCESS` | A realm has user-managed access on, whose permissions, shared resources and policies Switchyard does not capture yet. | `WARN` |
| `WORKFLOW_ACROSS_SWITCH` | A realm has a workflow with a delayed step, a schedule or scheduled steps, which can run on both clusters or lapse across the switch; the `detail` names the realm, the workflow and why. | `WARN` |
| `PREFLIGHT_UNREADABLE` | The proxy could not read the preflight facts of a ready cluster, for example because the extension answers with another secret or an older release. | `WARN` |
| `BACKLOG_TOO_LARGE` | A cluster's outbox holds more outstanding entries, pending and dead letters together, than `switchyard.drain.max-backlog`, so a switch away from it is refused; the `detail` names the exact counts, which the status shows only up to the limit. | `WARN` |
| `SPILL_SPACE_LOW` | The free space of the spill directory plus its spill files is below `switchyard.queue.max-size`, or the controller cannot read it, so a full disk could fail writes of the spill before the queue reaches its limit; the check names no cluster. | `WARN` |
| `OUTBOX` | Informational, level `OK`: one entry per cluster whose Keycloak version is known, with a `detail` that names the cluster's Keycloak version and says that a change a node has not yet sent waits in the extension's outbox; the status page does not show it. | `OK` |

### Advice

The status JSON lists these codes in `advice`, in the order of the steps, each with the `cluster` it concerns, the `command` to copy, the `blockedBy` entries, each a `code` (a [state code](#states) or a [refusal code](#refusals)) with the `cluster` it concerns and `notBefore`, a UTC time.
A step with an empty `blockedBy` and no `notBefore` in the future can be done now.
The status page prioritizes the next step and blockers in its overview and keeps all steps and commands in diagnostics; the commands use the variables `SWITCHYARD_SECRET` and `MANAGEMENT_URL` of the [operations guide](operations.md).

| Code | Meaning | Command |
|---|---|---|
| `RESYNC` | Batches for the cluster were rejected; read the log, fix the cause and requeue the outbox entries it names. | The status request. |
| `WAKE` | Wake Switchyard before an upgrade; blocked by `CAPTURE_CHANGE_WHILE_DRAINING` while a switch drains. | Set the capture state to `RECORDING`. |
| `PURGE_QUEUE` | The other cluster is not ready and batches are queued for it: if it will not return, purge its queue. | Purge the queue of that cluster. |
| `REMOVE_PROXY` | Removing the proxy is safe once Keycloak's login timeout, a realm setting that is 30 minutes by default, has passed since Switchyard went to sleep (`notBefore`); blocked by `PENDING_BATCHES` while batches are queued, which the controller discards after the sleep once their delivery ends. | None. |
| `CLONE_DATABASE` | Clone the database of the serving cluster (`cluster`) and start the other cluster on it, once all its nodes record, or without reported views, once one capture refresh interval has passed since the wake (`notBefore`); blocked by `CLUSTER_NOT_RECORDING` while that cluster does not record, `NODE_NOT_RECORDING` while a member of a reported view does not record or has not reported, `SPLIT_VIEW` while its cache cluster is split, and `CLONE_NOT_READY` until Switchyard marked the database ready to clone. | None, it happens outside the proxy. |
| `SWITCH` | Switch the traffic to the other cluster (`cluster`); `blockedBy` has the refusals the cutover request would get now, `SPLIT_VIEW` while a cache cluster of either cluster is split, and `OUTBOX_DEAD_LETTERS` while a cluster's outbox has dead letters, which hold the switch's entry step. | Request the mode of `cluster`. |
| `SLEEP` | A switch completed since the wake: when you no longer need the rollback, put Switchyard to sleep. | Set the capture state to `SLEEPING`. |
| `FINISH_SWITCH` | While the switch drains: end the drain now, when the logins started on the other cluster have finished, by requesting the mode of `cluster` with `"drain": "0s"`; `blockedBy` has the refusals of that request. Once the drain ended, there is no command: the proxy switches by itself, and `blockedBy` has `REQUESTS_IN_FLIGHT` for the cluster the switch leaves, `PENDING_BATCHES` for the target and `OUTBOX_UNSETTLED` for the cluster the switch leaves while the controller has not accepted its changes. | Request the mode of `cluster` with `drain=0s`. |
| `RETURN` | While draining: return to the cluster the switch left (`cluster`); `blockedBy` has the refusals of that request. | Request the mode of `cluster`. |
| `CANCEL_WAKE` | A recording start waits for the known proxies to apply the freeze; set the capture state to `SLEEPING` to cancel it. | Set the capture state to `SLEEPING`. |
| `CHECK_PROXY` | A known proxy lost contact and holds something back; it may still serve, so check it and fence it outside Switchyard before you report it as gone. | None. |

## Metrics

The tables list each metric by the name of its `# TYPE` line in the Prometheus text format; a histogram or summary adds the series `_bucket` (histograms only), `_sum` and `_count` to that name, and a timer or summary also adds a gauge with the suffix `_max`, which the tables leave out.
Every metric of Switchyard is registered when the extension or the proxy starts, so a series with fixed tag values exists before the first event; only the counters named by a rule or a key appear with their first write.
No tag holds an ID, a request path or a secret.
The [operations guide](operations.md) says how to turn the metrics on and how to use them.
An end-to-end test checks that this page, a scrape of each component, the example dashboard and the example alert rules use the same names and types.

### The extension

Keycloak serves the extension's metrics on its management port, `:9000/metrics`, when it starts with `--metrics-enabled=true`; without it the extension counts nothing.
Each node counts for itself, so sum over the nodes of a cluster, except the gauges with the tag `scope` `cluster`, which every node reads from the same database table.

| Metric | Type | Unit | Tags | Meaning |
|---|---|---|---|---|
| `switchyard_build_info` | gauge | | `version` | Always `1`; `version` is the version of the extension. |
| `switchyard_capture_items_total` | counter | items | `type`, `state` | Items this node sends while `state` is `RECORDING`, or would send while it is `SLEEPING`, by the wire type of the item, such as `USER_UPSERT` or `SESSION_SYNC`. The count while asleep sizes the queue before Switchyard records. |
| `switchyard_capture_batch_bytes` | summary | bytes | | The JSON size of each batch this node sends to the controller, which is what the controller counts against its queue limit. |
| `switchyard_capture_send_seconds` | histogram | seconds | | The time of each captured batch's send on either route, whatever its outcome; the buckets are 25, 50, 100, 200, 300 and 1000 ms. |
| `switchyard_capture_send_failures_total` | counter | sends | `outcome` | Captured batches whose send on either route did not succeed: `timeout`, `failed` (another error, also an answer that does not come from Switchyard or names no known code) or `rejected` (the destination refused the batch with a known code). |
| `switchyard_guard_lock_wait_seconds` | summary | seconds | | The wait for the race guard's lock, until taken or given up. |
| `switchyard_apply_batches_total` | counter | batches | `outcome` | Batches the proxy delivered to this node: `applied` or `rejected`. |
| `switchyard_apply_missing_references_total` | counter | batches | `kind` | Batches of the other cluster that this node refused with `missing_reference`, by the `kind` of the missing object: `user`, `realm_role`, `client`, `client_role`, `group`, `organization`, `organization_group`, `client_scope`, `identity_provider` or `user_federation_provider`. |
| `switchyard_apply_skipped_events_total` | counter | events | `kind` | Stored events of a type this Keycloak does not know, which the apply skipped, by `kind` `user` or `admin`. |
| `switchyard_outbox_missing_reference_retries_total` | counter | retries | `kind` | Retries of a dispatch group of this node that the other cluster refused with `missing_reference`, by the `kind` of the missing object, as for `switchyard_apply_missing_references_total`; the group is retried until the object exists there or `outbox-max-retry-time` ends. |
| `switchyard_outbox_entries` | gauge | entries | `status`, `scope` | The entries of the cluster's outbox, by `status` `pending` or `dead_letter`, as the node read them at most ten seconds ago, counted up to one more than `switchyard.drain.max-backlog`; `scope` is `cluster`, as every node reads the same table, so take one node's value or the maximum, not the sum. |
| `switchyard_outbox_oldest_age_seconds` | gauge | seconds | `scope` | The age of the oldest entry of the cluster's outbox, pending or dead letter, `0` without one; `scope` as above. |
| `switchyard_outbox_oldest_pending_age_seconds` | gauge | seconds | `scope` | The age of the oldest pending entry of the cluster's outbox, `0` without one and before the first count; `scope` as above. |
| `switchyard_outbox_written_total` | counter | entries | | Entries this node wrote to the outbox. |
| `switchyard_outbox_confirmed_total` | counter | entries | | Entries of this node that the other cluster confirmed as applied, on either route; a queue's acceptance does not count. |
| `switchyard_outbox_dead_lettered_total` | counter | entries | | Entries this node made dead letters. |
| `switchyard_outbox_removed_total` | counter | entries | | Entries an administrator removed through this node. |
| `switchyard_parked_groups` | gauge | groups | `scope` | The cluster's groups of entries that the other cluster refused with `CROSSING_CHANGE`, parked until the other cluster's change arrives, counted as `switchyard_outbox_entries`; `scope` as above. |
| `switchyard_receipts` | gauge | receipts | `scope` | The receipts of the other cluster's changes that the cluster applied and the other cluster has not released yet, counted as `switchyard_outbox_entries`; `scope` as above. |
| `switchyard_listed_attempts` | gauge | attempts | `scope` | The other cluster's sends that a confirmation of the cluster listed, which the cluster refuses until the other cluster releases them, counted as `switchyard_outbox_entries`; `scope` as above. |
| `switchyard_crossing_refused_total` | counter | batches | `reason`, `type` | Batches of the other cluster that this node refused with `CROSSING_CHANGE`, once for each `reason` (`end`, `serving` or `listed`) and wire `type` of the refused items. A `serving` refusal points to a workflow or a client that calls the cluster that is not served. |
| `switchyard_settled_total` | counter | entries | `cause` | Entries of this cluster that a later change settled before the other cluster applied them, by `cause`: `apply`, a change of the other cluster that this node applied, or `local`, a later change on this node. |
| `switchyard_released_total` | counter | entries | | Entries of this cluster that the other cluster confirmed and whose release, sent by this node, the other cluster acknowledged, so that it deleted their receipts. |

Keycloak's own metrics, such as `http_server_requests_seconds` with `--http-metrics-histograms-enabled=true`, and the JVM's, are not Switchyard's and not listed here.

### The proxy

The controller and each public proxy serve their own metrics on their management port, `:9000/q/metrics`, to anyone who reaches it.
Queue, delivery and cluster metrics come from the controller; hold and write metrics come from each public proxy.
The `target` tag is `BLUE` or `GREEN`, the cluster that a queue or a delivery is for; the `cluster` tag is the cluster itself.

| Metric | Type | Unit | Tags | Meaning |
|---|---|---|---|---|
| `switchyard_build_info` | gauge | | `version` | Always `1`; `version` is the version of the proxy. |
| `switchyard_controller_proxies_disconnected` | gauge | proxies | | Known proxies that have lost contact with the controller. |
| `switchyard_proxy_applied_mode` | gauge | | `state` | `1` for the public proxy's applied mode, `0` for each other mode. |
| `switchyard_proxy_applied_frozen` | gauge | | | `1` while the public proxy applies the write freeze, `0` otherwise. |
| `switchyard_proxy_applied_version` | gauge | | | The version of the controller state that the public proxy last applied, or `0` before it applies one. |
| `switchyard_proxy_controller_connected` | gauge | | | `1` when the public proxy's latest controller poll succeeded, `0` otherwise. |
| `switchyard_proxy_isolated` | gauge | | | `1` when an established public proxy has lost contact with the controller, `0` otherwise. |
| `switchyard_mode` | gauge | | `state` | `1` for the controller's current mode, `0` for each other mode. |
| `switchyard_capture_desired` | gauge | | `state` | `1` for the capture state the controller wants, `RECORDING` or `SLEEPING`; both are `0` while it is unknown. |
| `switchyard_cluster_ready` | gauge | | `cluster`, `state` | `1` for the readiness of the cluster, `ready` or `not_ready`, and `0` for the other. |
| `switchyard_cluster_capture` | gauge | | `cluster`, `state` | `1` for the capture state the cluster reports, `RECORDING`, `SLEEPING` or `UNKNOWN` while it is unreachable, and `0` for the others. |
| `switchyard_queue_batches` | gauge | batches | `target` | The batches in the target's queue, waiting or in delivery. |
| `switchyard_queue_bytes` | gauge | bytes | `target` | The bytes the queue takes, as it counts them against its limit: the JSON size of the batches in memory and the bytes of the spill files. |
| `switchyard_queue_oldest_age_seconds` | gauge | seconds | `target` | The age of the oldest queued batch, `0` when the queue is empty. |
| `switchyard_queue_limit_bytes` | gauge | bytes | `target` | The queue's limit in force, from `switchyard.queue.max-size`. |
| `switchyard_queue_accepting` | gauge | | `target` | `1` while the queue accepts batches, `0` while it refuses them for lack of room, until its bytes fall below three quarters of its limit, or because the spill's writer is behind. |
| `switchyard_queue_received_total` | counter | batches | `target`, `outcome` | Batches the queue received: `accepted`, or `rejected` because it was full. |
| `switchyard_queue_memory_bytes` | gauge | bytes | `target` | The JSON size of the batches in the target's memory, which counts against `switchyard.queue.memory-size`. |
| `switchyard_queue_memory_limit_bytes` | gauge | bytes | `target` | The limit of the memory, `switchyard.queue.memory-size`. |
| `switchyard_spill_disk_bytes` | gauge | bytes | `target` | The bytes the target's spill segments take on disk. |
| `switchyard_spill_unread_bytes` | gauge | bytes | `target` | The bytes in the target's spill that the controller has not yet read back. |
| `switchyard_spill_write_seconds` | summary | seconds | `target` | The time each write of a batch to the target's spill took, as a count, a sum and a maximum, without buckets. |
| `switchyard_spill_fault` | gauge | | `target` | `1` while a record of the target's spill could not be read, which stops the delivery to the target until the controller restarts, else `0`. |
| `switchyard_delivery_attempts_total` | counter | attempts | `target`, `outcome` | Delivery attempts: `delivered`, `retried` or `failed`; a batch given up counts as `failed`. |
| `switchyard_delivery_slot_seconds_total` | counter | seconds | `target` | The seconds that delivery slots were in use, summed over all slots. |
| `switchyard_delivery_concurrency` | gauge | slots | `target` | The configured number of concurrent deliveries, `switchyard.delivery.concurrency`. |
| `switchyard_replication_lag_seconds` | histogram | seconds | `target`, `draining` | The time from accepting a batch that found no batch waiting to its apply at the target, with `draining` `true` while a switch drains; the buckets are 25, 50, 100, 200, 500 and 1000 ms. |
| `switchyard_hold_requests_total` | counter | requests | `target`, `outcome` | Requests held for a batch to apply: `released` when it applied, `timeout` when the hold ended first. |
| `switchyard_writes_refused_total` | counter | writes | `rule` | Writes refused while Switchyard records, by the name of the rule that refused them, or by the key of an unknown write; the series appears with the first refusal. |
| `switchyard_writes_unknown_total` | counter | writes | `key` | Unknown writes forwarded while Switchyard sleeps, by key; the series appears with the first such write. |

The `key` of an unknown write is its method and its path up to the segment of the provider, with the realm's name replaced by `{realm}`, such as `PUT /admin/realms/{realm}/my-extension/…`, as the status JSON's `writes.unknown` names it; at most 1,000 keys are counted, the writes of further keys under `other`.
The proxy also serves the JVM and system metrics of Quarkus, such as `process_uptime_seconds`, and none of the HTTP server, HTTP client or Vert.x metrics.

## Log messages

`INFO` records lifecycle transitions and important context.
`WARN` records a handled problem or advisory risk; `ERROR` means an administrator must investigate or act, and its line names the recovery action.
Routine requests, polls and successful per-batch sends stay at `DEBUG`.
Preflight finding statuses are separate from these log levels and retain the meanings in [Preflight checks](#preflight-checks).
The tables include both action messages and confirmation messages.
The [operations guide](operations.md) explains the cases in more depth.

### The extension

| Message | Action |
|---|---|
| `Starting Switchyard extension … on …`, `Stopping Switchyard extension … on …` or `Sent the node report …` with `departing=true` | None; at `INFO`, the extension's lifecycle or its confirmed node departure. |
| `The controller does not answer the extension on …; …` or `Cluster … does not answer the extension on …; …` | At `WARN`, connectivity checks or node reports will retry; check the destination if the outage persists, and follow any `ERROR` lines; the outbox keeps the changes meanwhile. |
| `The controller answers the extension on … again` or `Cluster … answers the extension on …` | None; at `INFO`, the destination is reachable. |
| `Switchyard is not configured, so it captures nothing and rejects every apply request. …` | Set the option that the message names, see [Options of the extension](#options-of-the-extension), and restart the node. |
| `Keycloak uses the … provider '…' instead of 'switchyard', so Switchyard does not see its writes; …` | Remove the `--spi-…--provider` option that selects another provider for this SPI. |
| `No … provider to wrap` | Keycloak has no provider for this SPI to wrap; check that the node starts with a supported Keycloak version. |
| `The user provider method … is in none of Switchyard's lists, …` or `The federated storage method … is in none of Switchyard's lists, …` | This Keycloak version has a method that Switchyard does not know; check that the version is supported, and report it. |
| `The dispatch group … is a dead letter: …`, `The dispatch groups … are dead letters: …` or `The dispatch groups … are dead letters after … of failures: …` | Fix the cause the reason names, then requeue the entries, or remove them, see [Dead letters](operations.md#dead-letters). |
| `The direct delivery's scan failed; …`, `Cannot read the due groups: …`, `The attempt for group … failed: …` or `The live dispatch of group … failed, …` | At `WARN` or `ERROR`, check the database of the cluster; the entries stay in the outbox, and a later scan sends them. |
| `Cannot read the outbox counts for the capture report: …` | Check the database of the cluster; until the count succeeds, the capture report answers `503` and the proxy takes the cluster as not ready. |
| `Cannot isolate the outbox entries of the other cluster: …` or `Cannot remove the work of ended Switchyard cycles, a later pass retries: …` | Check the database of the cluster; the next node that starts, or a later pass, tries again. |
| `Switchyard turned … outbox entries of the other cluster, which this database inherited, into receipts` | None; at `INFO`, a node on a cloned database marks the copied entries as applied. |
| `An administrator requeued … outbox entries of realm …` or `An administrator removed … outbox entries of realm …` | None; at `INFO`, this records the administrator's action. |
| `Rejected batch … from … for realm … at item …: …` | The batch does not apply on this cluster; fix the cause, usually a structural change that broke the freeze or another encryption key, and requeue the dead letters in the source's outbox. |
| `Could not record a user write`, `Could not record a write to federated storage`, `Could not record a single-use record`, `Could not capture the stored event …` | The change was not captured; resync the user, or ignore a lost single-use record, which is short-lived. |
| `Cannot read the Switchyard state, the node stays …: …` | Check the database of the cluster; the node keeps its previous state until it can read the state again. |
| `User … has verifiable credentials on the source's Keycloak …, which this Keycloak version does not store` | None; the user's verifiable credentials return after the next switch to a version that stores them. |
| `Skipped the stored … event … of the unknown type … from Keycloak …` | None; this Keycloak version does not know the event type. |
| `A request to the … endpoint from "…" failed authentication: …; further failures from this address are not logged for a minute` | Give the caller the same shared secret as this node; if the address is not your proxy, find out who calls. |
| `Switchyard cannot reach the verifiable credentials of this Keycloak version, …` | Check that the Keycloak version is supported. |
| `Switchyard ignores the unknown option …; did you mean …?` | Fix the option's name to the one the message suggests, or remove it. |
| `The option … was removed and Switchyard ignores it; …` | Replace the option as the message says. |

### The proxy

| Message | Action |
|---|---|
| `Starting in the … role …`, `Shutting down the … role …` or `Completed the graceful shutdown of the … role …` | None; at `INFO`, the role's version and identity, with the departure wait budget when a public proxy shuts down. |
| `Registered proxy … with the controller as registration counter …`, `Opened polling session …` or `Applied the first configuration of the controller …` | None; at `INFO`, the proxy's registration and initial configuration. |
| `Proxy … registered: incarnation …, registration counter …` or `Proxy … departed: incarnation …, registration counter … closed with counter …` | None; at `INFO`, the controller recorded a membership transition. |
| `The proxy cannot complete its call to the controller: …` | At `WARN`, the call will retry; an established proxy keeps its applied configuration, while a new proxy remains unready until it applies one. Check the controller and network if the outage persists. |
| `Regained contact with the controller for proxy …` | None; at `INFO`, the proxy reconnected and applied the controller's current state. |
| `The controller permanently refused proxy …` | At `ERROR`, the incarnation stops polling; an established proxy keeps serving its last applied configuration, while a proxy without configuration stays unready. Restart with a new incarnation to restore updates or let it join; if it should stay gone, verify that the instance cannot serve before reporting it as fenced. |
| `The proxy refuses version … of the desired state and keeps its installed rules, as the rules it received are invalid …` | At `ERROR`, correct and reload the controller's rules file; its log contains the validation error. |
| `Preflight check: … errors, … warnings …` | At `ERROR`, resolve the blocking findings before waking or switching; at `WARN`, review the advisory findings; at `INFO`, the check found neither. |
| `The controller recorded the departure` | None; at `INFO`, the controller confirmed this proxy's graceful departure. |
| `The controller did not confirm the departure …; verify this proxy is stopped, then report it as fenced if it remains active` | At `ERROR`, departure was not confirmed within the shutdown wait or failed; verify that this proxy cannot serve or resume serving, then report it as fenced if its membership remains active, see [A proxy that lost contact](operations.md#a-proxy-that-lost-contact). |
| `Cluster … rejected batch … (seqId …): …; the source's outbox keeps its entries as dead letters (…)` | Fix the cause the reason names, and [requeue](operations.md#failed-dispatches-and-resync) the entries the line names in the outbox of the cluster that sent the batch. |
| `Gave up delivering batch … (seqId …) to cluster …: …` | The cluster stayed unreachable or failing for the maximum retry time; fix it. The source cluster keeps the batch's changes as a dead letter in its outbox; [requeue](#endpoints-of-the-extension) them once the cluster takes changes again. |
| `Delivery to cluster … failed with … (seqId …), retrying in … ms` | Check that the cluster is up and reachable; the proxy retries, and logs this at most once per cluster, status and minute. |
| `The queue for … is full (switchyard.queue.max-size), and the controller refuses batches; …` at `INFO`, once when a period of refusals starts, and `The queue for … accepts batches again; it refused … batches over … seconds` once the queue has accepted them for a minute without a refusal; `memory-size` for a queue that cannot spill | Make the cluster ready, or [purge](operations.md#purge-the-queue-of-a-cluster-that-will-not-return) the queue of a cluster that will not return; the sources' outboxes keep the rejected batches and send them again. |
| `The spill's disk for … is behind: too many batches wait for its writer, and the controller refuses batches; …` at `INFO`, as above | Check the disk of the spill directory and the room for the cache in the controller's memory limit, see [Memory and disk](operations.md#the-controllers-queue); the sources' outboxes keep the rejected batches and send them again. |
| `Gave up spilling batch … (seqId …) for cluster …: the write to the spill failed: …; the source's outbox sends its entries again (…)` | Free space on the spill directory's disk, or fix the cause; the outbox of the cluster that sent the batch sends it again. |
| `The spill of cluster … cannot be read (…); delivery to … stops with … unread batches until the controller restarts. …` | See [An unreadable spill](operations.md#an-unreadable-spill): correct the cause, such as the spill directory's disk, then restart the controller; the clusters send the unread batches again. |
| `Deleted … spill files of a previous run from …; …` | None: the controller deletes them at each start, and the clusters send their changes again. |
| `The spill directory … has … bytes of free space, below switchyard.queue.max-size of … bytes; …` | Give the spill directory a larger volume, see [Memory and disk](operations.md#the-controllers-queue). |
| `The proxy cannot use the spill directory …: …; the proxy refuses to start, …` | Give the controller a directory it can write, or set `switchyard.queue.spill-directory` to an empty value to turn the spill off. |
| `The controller shuts down while the clusters record; …` | Start the controller again soon; the clusters keep their changes in their outboxes meanwhile. |
| `The state file … says that a cluster records; this is expected only after a restart of the single controller, …` | None after a restart of the controller; otherwise check that no other controller runs on the same clusters. |
| `The nodes of cluster … report the capture state …, but the state file of the controller says …; …` | Check that no other controller runs on the same clusters; the controller pushes its own state. |
| `Cutover by … refused: … -> …: …; the previous mode stays`, `Capture change by … refused: … -> …: …; the previous state stays` or `Timeline clearing by … refused: …; the timeline stays` | Make the state directory writable and request the change again. |
| `Cutover by … refused: …`, `Capture change by … refused: …`, `Route change by … refused: …` or `Purge by … refused: …` | Do what the reason names, and request the change again. |
| `Batch from … refused: the extension of … runs Switchyard "…", the proxy …` | Run the same Switchyard release on every node as in the proxy, and the cluster's outbox sends the batch again; the proxy logs this at most once per cluster and minute. |
| `Refused a write with … by the rule "…": … refused since the last line, reference …, caller={"azp":…,"sid":…,"verified":false}` | None for a refused edit that you expect; the proxy logs it at `INFO` at most once per rule and minute, with the [reference](#refused-writes) that the caller sees, and the `caller` is the unverified `azp` and `sid` of the request's bearer token, omitted when there is none. |
| `Refused an unknown write "…": … refused since the last line, reference …, caller={…}` | Add an open or frozen rule for the endpoint to the rules file; the proxy logs it at most once per key and minute. |
| `Refused … "…", reference …, caller={…}` | None; at `DEBUG`, one line per refused write with its method and path, to find the request that a caller quotes a reference for. |
| `Forwarded an unknown write "…" while Switchyard sleeps: … since the last line, caller={…}; add a rule for it to the rules file before waking Switchyard` | Add an open or frozen rule for the endpoint; the proxy logs it at most once per key and minute, and only when the cluster did not answer `404` or `405`. |
| `The proxy counts unknown writes of at most 1000 keys; the writes of further keys are counted under "other"` | Add rules for the unknown writes that the proxy warned about, and restart the proxy to count them anew. |
| `Rules file … reloaded by …, SHA-256 …: added [...], removed [...], changed [...]` | None; this records the rules, by name, that your reload added, removed and changed. |
| `Rules reload by … refused: …; the previous rules stay` or `Rules reload by … refused: switchyard.rules-file is not set` | Fix the rules file the reason names, or set the option, and reload again. |
| `Management request from … failed authentication` | Give the caller the proxy's shared secret; if you do not know the address, find out who calls. The proxy logs this at most once per address and minute. |
| `Cannot write the adopted capture state …, the proxy retries: …` | Make the state directory writable. |
| `Cannot record the delivery result of seqId …` | Report it; the controller delivers the batch again. |
| `Forced cutover by … to … with … pending batches; …`, followed by `Forced cutover by … to … did not wait for changes of cluster …, realm …, epoch …: users […], sessions […], outbox entries […]` | Once delivered, check the users and sessions the lines name on the new cluster and correct them there, see [Force a cutover](operations.md#force-a-cutover). |
| `Cutover by …: … -> …` (a request that starts a switch adds `, the drain ends at …`), `Capture change by …: … -> …`, `Route change by …: … -> …`, `Timeline cleared by …: … entries, … dropped` or `Purge by …: target …, … batches dropped, seqId range …` | None; this records a change you requested and the address that asked for it. |
| `Discarded what cluster … waited for of recording epoch …, which ended: … batches, seqId … to …; …`, or `Discarded … batches for cluster … of a recording epoch that ended, seqId … to …; …` for a batch that was in delivery when the epoch ended | None; at `INFO`, the sleep or a new epoch ended the epoch of these batches, whose sources cleared them, so you need no purge. |
| `The nodes switch to the direct route: …`, `The nodes send directly`, `The nodes switch to the proxy route: …` or `The nodes send through the proxy` | None; at `INFO`, the steps of a switch between the routes, which deliver each batch before the proxy answers until the nodes report the new route. |
| `The proxy refuses to start with unknown options: …` | Fix each option to the name the message suggests, or replace a removed option as the message says, and start the proxy again. |
| An `ERROR` at startup about the state file | Make the state directory writable, or repair or remove an unreadable state file, and start the controller again. |
