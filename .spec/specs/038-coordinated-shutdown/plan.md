# 038 Coordinated controller and proxy shutdown: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
The specification, plan and implementation are accepted.
Decisions spanning requirements remain in [decisions.md](../../decisions.md); the living requirements are in the capability files named by the [specification](spec.md).

## Spec changes

None.
The accepted specification records that Quarkus may handle a late request after a proxy reports departure and before its process stops.

## Versions and boundaries

No Java, Keycloak, Quarkus, Maven or dependency version changes.
The implementation uses Quarkus 3.40.2.1's shutdown lifecycle and the existing Vert.x HTTP client.
All production changes stay in `switchyard-proxy`; `switchyard-common` and `switchyard-spi` do not change (`C-1`).
The private controller-to-proxy response gains a field, not a replicated-data or SPI wire-contract change.
Assume all instances use the same Switchyard version; this feature does not require backward compatibility with older peers.

## Design

### Role-specific defaults and the shutdown clock

Replace the unconditional production defaults for `quarkus.shutdown.delay` and `quarkus.shutdown.timeout` in `switchyard-proxy/src/main/resources/application.properties` with role-specific fallback values.
A SmallRye `ConfigSourceFactory` in `proxy.common`, registered in `META-INF/services/io.smallrye.config.ConfigSourceFactory`, reads `switchyard.role` from its configuration context and supplies `1s` and `5s` for the controller and `5s` and `20s` for the public proxy.
Its fallback source has a lower ordinal than the standard MicroProfile and application configuration sources, environment variables and system properties, so an operator's explicit value from those sources wins independently for each property.
Keep the existing `dev` and `test` profile delay overrides, the required-role validation and `quarkus.shutdown.delay-enabled`; do not introduce a new operator setting.
Test the actual packaged runtime as well as config precedence, since a factory's bootstrap context and Quarkus's runtime configuration must both see the selected role.

Add a shutdown coordinator in the proxy's root package, initialized for the process role by `RoleStartup`.
Observe `ShutdownDelayInitiatedEvent`: the controller announces shutdown to its polls, while the proxy records a monotonic start and returns promptly.
Do not block that pre-shutdown callback on a network call or on the departure.
Read the effective Quarkus delay and timeout, including overrides and whether the delay and timeout are enabled.
For the proxy, calculate a conservative deadline from the pre-shutdown observation plus the effective delay and timeout, using saturating arithmetic and `System.nanoTime()`, not wall time.
Time spent in other pre-shutdown callbacks after the observation consumes that deadline rather than extending it.
If the callback is unavailable, the timeout is disabled or nonpositive, or the deadline has passed, do not add a departure wait; log an unconfirmed departure instead.

Quarkus calls its pre-shutdown listeners, waits the configured delay, waits for its graceful HTTP listener or timeout, and only then fires `ShutdownEvent` during application stop.
At the proxy's `RoleStartup` shutdown observer, compute the time remaining to the one deadline and use at most the lesser of that remainder and 20 seconds for departure.
If no time remains, stop without reporting a confirmed departure.
The bound includes poll cancellation, all departure attempts, their response timeouts and retry pauses; no additional wait follows it.
Quarkus may still handle requests until its listener closes, including after the controller records departure, as accepted in `R-PRX-125`.
Keep the controller's graceful-stop timeline and queue-loss report, and do not delay them for public-proxy departure.

### Wake the controller's polls

Add a controller-only, thread-safe shutdown signal and registry of pending polls, wired by `RoleStartup` and used by `ControllerProtocolRoutes`.
The pre-shutdown observer marks it stopping and wakes all registered polls without waiting for another request or the usual poll timer.
Make registering a poll and observing the shutdown flag race-safe: a poll that arrives across the transition is either registered and woken or answered immediately, never left waiting for the normal timeout.
Complete each response once on its Vert.x context, remove the registration and cancel its timer on completion, disconnect or failure; late wakeups do nothing.

Keep parsing, authentication, `ProxyMembership.report`, acknowledgements, counters and capture resumption on their existing paths before answering.
Read current desired state through `DesiredStates`, then add a boolean `controllerShuttingDown` to each normal poll response, true while stopping and false otherwise.
The flag is transient: it does not change the desired-state version, state file or other endpoints.
A state-read or persistence failure keeps the existing failure response rather than pretending the poll succeeded.
All other controller requests, including departures, continue through their regular handlers while Quarkus accepts them.

### Proxy polling and departure

In `state/ControllerClient`, apply and validate the desired-state snapshot before interpreting a shutdown-marked successful poll.
Schedule the next poll at five seconds with the existing jitter spread, approximately four to six seconds; acknowledge that state only in the next poll.
The applied snapshot continues serving, and a failed subsequent call uses the existing loss-of-contact, backoff and reconnect rules.
A false flag leaves the current polling behavior unchanged; reject a missing or non-boolean flag as a malformed response.
Do not put the shutdown flag in `ProxySnapshot` or persist it: it belongs to the response and one retry, not to desired state.

Change the existing departure state machine to take the remaining monotonic budget instead of the current fixed three attempts.
It cancels a scheduled poll retry immediately, cancels an outstanding operation and waits for its local transport result to settle before starting departure, retaining the existing one-unsettled-operation and incarnation protections.
The real `HttpControllerTransport` normally settles cancellation locally at once; a transport that does not settle can consume the budget.
Bound each connection and response timeout and each jittered retry pause by the time left, and stop scheduling or starting attempts at the deadline.
On confirmation or a permanent refusal, cancel the pending timer and end promptly; on timeout, cancellation failure or exhausted request-drain budget, close the client and log the existing actionable unconfirmed-departure message with the proxy identity.
Ignore late local results after the deadline and preserve the controller's existing idempotent departure and incarnation checks.
An already-sent departure can still reach the controller after the proxy loses its response; do not claim that a local timeout proves it was not recorded.

Keep the client and its transport alive until the departure attempt ends, and keep processing controller configuration during Quarkus's request wait.
Update `RoleStartup`, `ProxyRoleBeans`, `ControllerClient` and their focused tests; the three-second `ShutdownEvent` wait is removed rather than added to the new budget.

### Overlapping replacement

Extend `examples/kubernetes/ci.sh` and `rollout-diagnostics.sh` to capture the original proxy Pod names and UIDs before replacement and retain their logs and termination evidence while they are still available.
Start the controller replacement after observing an old proxy entering termination, before waiting for both Deployment rollouts, and assert from observed Pod state that the shutdowns actually overlapped.
Continue sending public requests, wait for the real old proxy to stop, and verify that the controller records its departure and the replacement proxies apply state.
Do not infer a stopped or departed Pod from `rollout status` alone, and do not fence or remove it to make the test pass.
Use bounded waits on observed state and preserve the existing failure diagnostics.
Also exercise the unavailable-then-reachable controller deterministically in the proxy's lifecycle and client tests, so an ordinary rollout that happens to deliver the departure before the controller becomes unavailable is not the only evidence for retries.

## Decisions

- **D-353** Use a shutdown flag on the existing desired-state response and wake pending polls at pre-shutdown.
  Why: every successful response still carries the configuration to apply, and a shutdown does not invent an acknowledgement or a persisted state version.
  Alternatives rejected: a new endpoint, a failure status, and waiting for normal poll expiry.
  Revisit if a future release needs a negotiated protocol.
- **D-354** Use role-specific low-priority Quarkus defaults and one conservative monotonic deadline for the public proxy's request wait and departure.
  Why: the same JAR has two roles, existing operator overrides must win, and a second 20-second wait could exceed Kubernetes' grace period.
  Alternatives rejected: a separate departure option, unconditional defaults for both roles, and a full departure wait after Quarkus's timeout.
  Revisit if an operator requests a separate bound or Quarkus offers a suitable shared-budget lifecycle API.
- **D-355** Keep Quarkus's request handling through shutdown and do not add a separate proxy admission guard.
  Why: the maintainer accepts the normally short, not strictly bounded window between confirmed departure and process exit.
  Alternatives rejected: closing the listener at the end of the delay and refusing requests after departure starts.
  Revisit if the stale-state window causes an operator problem.
- **D-356** Retry departure within the remaining deadline, independently of a shutdown-marked poll's five-second retry.
  Why: the controller can be replaced while a proxy leaves, but a delayed poll must not consume the entire chance to report departure.
  Alternatives rejected: three fixed attempts, delaying departure behind the poll retry, and treating an unavailable controller as proof of departure.
  Revisit if operators report that the fixed 20-second maximum is inadequate.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-PRX-145`, `R-PRX-151` | `ControllerPollBoundTest` and a dedicated controller lifecycle test: outstanding and racing polls wake at pre-shutdown, new polls return immediately with the full state and signal, reports are recorded, and other requests and departures remain normal while accepted; exercise HTTP/1.1 and HTTP/2. |
| `R-PRX-146`, `R-PRX-131` | `ControllerClientTest`: apply before the jittered five-second poll, acknowledge only on the next poll, retain state during controller loss, resume existing reconnect rules, and validate both values and malformed flags. |
| `R-PRX-147`, `R-PRX-148`, `R-PRX-149`, `R-PRX-50`, `R-PRX-124` | `ControllerClientTest` and a proxy shutdown coordinator test with fake monotonic time: shared deadline, short and long drains, a zero budget, a longer configured timeout capped at 20 seconds, retries and permanent refusals, cancellation that does not settle, a scheduled poll retry, and no new polls after departure starts. |
| `R-PRX-125`, `R-PRX-150` | `ProxyMembershipTest` and `ControllerClientTest`: unavailable controller and unconfirmed departure keep membership, a valid late departure follows the incarnation checks, and neither a signal nor lost contact proves departure. |
| `R-TST-28` | The focused lifecycle tests above plus an overlapping controller/proxy replacement with traffic and observable departure in the Kubernetes CI job; assert actual overlap and retain old Pod evidence. |
| `R-SBX-32` | `examples/kubernetes/ci.sh`: default Pod grace, observed old-Pod termination and confirmed departure, without extending the grace or using rollout completion as proof of exit. |
| `R-DOC-65` | Documentation review and `dev/ci.sh docs`: timing, defaults, overrides, late requests, outage limits and the unconfirmed-departure remedy. |

`RoleConfigTest` and a packaged-process lifecycle test additionally verify the two roles' defaults, independent overrides, `dev`/`test` profiles and the actual Quarkus shutdown phase ordering.
Run focused proxy tests first, then `dev/ci.sh verify docs lint` and `dev/ci.sh kubernetes` for the completed feature.
The Kubernetes job changes the dedicated example namespace and needs the environment described in `CONTRIBUTING.md`; do not run it against an unrelated cluster.
Report the full verify runtime against the budget in [Testing](../../../docs/development/testing.md#runtime-budget).

## Documents to update

- `docs/operations.md`: both roles' defaults, the shared proxy budget, the unconfirmed-departure remedy and the accepted late-request window, including how to avoid a switch or freeze change until the proxy stops.
- `docs/architecture.md`: lifecycle ordering, the signal, retry and deadline, including the distinction between local cancellation and the controller observing it.
- `docs/threat-model.md` (`TM-26`): the residual stale-state window after graceful departure and its mitigation.
- `.spec/known-limitations.md`: record the accepted late-request window as `L-52`, with its consequences and operational mitigation.
- `docs/release-notes/<next version>.md`, `docs/reference.md` and the Kubernetes example guidance: the changed shutdown behavior and the existing Quarkus settings.
- At feature closeout, fold the requirements, single-requirement decisions and verification into `.spec/capabilities/state-and-status.md`, `.spec/capabilities/sandbox-and-tests.md` and `.spec/capabilities/docs.md`; review the PRFAQ, roadmap, personas, feedback and slides as the documentation guide requires.

## Risks

- Quarkus provides no CDI event at the exact end of its graceful HTTP wait.
  The plan uses the existing `ShutdownEvent` after that wait and subtracts elapsed time from a conservative deadline; a packaged-process test must verify lifecycle ordering and that the client remains usable.
- The shutdown delay and remaining margin do not bound Kubernetes hooks, scheduling, process teardown or force deletion.
  Neither the five-second proxy margin nor a signalled shutdown guarantees a confirmed departure.
- A confirmed departure is not proof that the old proxy has exited.
  A late request may use stale routing or freeze rules; wait for the old process to stop before changing either when that exposure is unacceptable.
- A controller restart still loses its in-memory queue and spill, and the earlier Kubernetes request timeout remains unexplained.
