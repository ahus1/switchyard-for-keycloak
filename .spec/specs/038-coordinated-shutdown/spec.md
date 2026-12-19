# 038 Coordinated controller and proxy shutdown

Status: accepted; frozen.

The living requirements are in [State and status](../../capabilities/state-and-status.md), [Sandbox and tests](../../capabilities/sandbox-and-tests.md) and [User docs](../../capabilities/docs.md).

## Goal

A planned controller restart releases its proxies' long polls promptly, and a public proxy stopping at the same time has time to tell the replacement controller that it departed.
The controller still remembers an unconfirmed proxy, and an established proxy keeps serving its last configuration while the controller is unavailable.
This builds on the membership and shutdown rules of [027](../027-proxy-high-availability/spec.md).

Personas: the administrator needs an ordinary rolling replacement to finish without a stranded proxy registration; the on-call SRE needs an unconfirmed departure and its recovery to stay visible.

## Scope

In scope:

- The controller's normal processing of incoming requests while it accepts them during shutdown, without holding proxy polls open.
- The public proxy's retry after that signal and its bounded departure retry when it is shutting down.
- Compatibility with Kubernetes' default termination grace period and an automated test of overlapping proxy and controller replacement.
- Operator guidance for the wait, the grace period and an unconfirmed departure.

Out of scope:

- Automatically removing or fencing a proxy whose departure the controller did not confirm.
- Guaranteeing a departure after a crash, forced kill, a partition longer than the wait, or loss of the controller's state file.
- Replicating the controller's queue or running more than one controller, which remain later ideas on the [roadmap](../../roadmap.md#not-scheduled).
- Changing the forwarding, capture, freeze or cutover rules, or treating the earlier Kubernetes request timeout as explained by this failure.

## Terms

- **Shutdown signal**: an indication on a normal proxy poll response that the controller is stopping; the response still carries desired state.
- **Departure wait**: the remainder of the proxy's shutdown timeout after Quarkus has finished waiting for in-flight requests.

## Shutdown timing with the defaults

The public proxy has a five-second readiness delay followed by one 20-second budget shared by draining requests and notifying the controller.
Its departure wait has a fixed maximum of 20 seconds, but a long request can leave less or no time for departure.
The proxy's poll-retry delay runs independently and does not add to a stopping proxy's departure wait.

The controller will instead have a one-second delay and a five-second graceful-shutdown timeout by default; the latter is an upper bound, not an unconditional wait.
Finishing a proxy long poll early avoids holding that shutdown open for the poll's normal ten seconds.
Kubernetes' default 30-second Pod grace period also covers lifecycle hooks and process teardown, so the margins beyond these default periods are not guarantees.
When the controller Pod terminates, Kubernetes marks its Service endpoint unready asynchronously; connections through the Service and direct Pod access can still reach it while its listener remains open.
Quarkus can continue accepting and processing requests during its graceful wait, after the delay.
A public proxy may also receive a request after it reports departure but before its process stops, for example on an existing connection or before a load balancer observes unready.
The controller no longer waits for that proxy, so such a request may use stale routing or freeze rules; the window normally ends when the process stops, but its duration is not guaranteed.

## Requirements

### [State and status](../../capabilities/state-and-status.md)

- **R-PRX-145** WHILE the controller can accept incoming requests during shutdown, THE controller SHALL continue processing them normally, including proxy, extension and operator requests.
  WHEN shutdown starts, THE controller SHALL immediately wake outstanding proxy polls and answer them with the normal desired state and a shutdown signal, without waiting for their normal timeout, another poll or the end of the shutdown delay.
  WHEN a proxy poll arrives during shutdown while the controller can accept it, THE controller SHALL answer it promptly with the normal desired state and a shutdown signal, without holding the poll open.
  A poll's reported acknowledgement and counters SHALL be processed normally; the response itself SHALL NOT acknowledge a state that the proxy has not yet applied.
  After the shutdown delay, the controller SHALL follow Quarkus' graceful request handling within its shutdown timeout; the listener may still accept connections and requests during that wait.
  THE controller SHALL default its shutdown delay to one second and its shutdown timeout to five seconds, while preserving operator overrides of those settings.
  Why: a long poll held for its normal ten seconds can prolong a controller replacement.
- **R-PRX-146** WHEN an established proxy receives a shutdown signal with desired state, THE proxy SHALL apply that state, continue serving with its applied configuration, wait approximately five seconds with jitter before its next poll, and resume the existing retry and reconnect rules if the controller remains unavailable.
  THE proxy SHALL acknowledge the applied state only in a subsequent poll.
  Why: established proxies keep public traffic moving without a synchronized burst of reconnects.
- **R-PRX-147** WHEN a proxy is stopping and cannot confirm its departure because the controller is unavailable or restarting, THE proxy SHALL retry the authenticated departure for at most 20 seconds and no longer than the time remaining in its shutdown timeout after Quarkus' graceful request wait.
  The timeout is `quarkus.shutdown.timeout`, 20 seconds by default, shared by request draining and the departure wait rather than added to either.
  The departure wait's 20-second maximum is fixed and has no separate operator option; revisit it if an operator requests one in an RFE.
  The wait SHALL end promptly when the controller confirms the departure or permanently refuses the incarnation.
  Starting a departure SHALL NOT wait for a scheduled poll retry.
  Cancelling an outstanding poll and waiting for it to settle MAY consume the departure budget; IF it does not settle in time, THEN the departure remains unconfirmed.
  Why: a short controller replacement can otherwise leave a stopped proxy recorded as active.
- **R-PRX-148** WHILE a proxy waits to report its departure, THE proxy SHALL remain unready and SHALL NOT start a new controller long poll.
  It SHALL follow Quarkus' graceful HTTP handling without adding a separate public-request admission guard.
  A retry SHALL use the existing incarnation and ordering protections, and a late departure SHALL NOT close a replacement incarnation.
- **R-PRX-149** IF the departure wait ends without confirmation, THEN THE proxy SHALL stop and log that the departure was not confirmed, identify the proxy and state that an operator must verify it is stopped before reporting it as fenced.
  THE controller SHALL retain the proxy as a known member until a valid departure or verified external fencing.
- **R-PRX-150** WHEN a proxy or controller cannot receive or send a shutdown signal, THE proxy SHALL continue the existing loss-of-contact and retry behavior without treating silence or a failed call as a confirmed departure.
  Why: shutdown signals are best effort and Kubernetes can remove a terminating controller from its Service before a proxy reaches it.
- **R-PRX-151** WHEN a controller is shutting down, THE controller SHALL continue to handle a valid proxy departure while its regular listener can still accept it, rather than delaying that departure by the poll retry interval.
  Why: a retiring proxy needs to close its membership even while other proxies defer polling.

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

- **R-TST-28** WHEN a proxy and controller are replaced with overlapping graceful shutdowns and the controller becomes reachable in time for the proxy to confirm its departure within the shared shutdown timeout, THE automated tests SHALL verify that the old proxy's departure is recorded, the replacement proxy applies the controller's state, and public requests continue without a failed response.
  The tests SHALL also cover a controller that remains unavailable beyond the wait, a request drain that exhausts the shared timeout, and a poll cancellation that does not settle within the departure budget, without marking the unconfirmed proxy safely gone.
  They SHALL verify that the departure wait does not exceed 20 seconds even when the shutdown timeout is longer.
  They SHALL verify that the controller processes incoming requests normally while its listener accepts them during shutdown, including the contents of polls, wakes outstanding polls as shutdown starts without waiting for the delay or another poll, and answers new polls without the normal long wait.
  They SHALL verify that the proxy attempts departure after Quarkus' graceful request wait, without assuming that readiness or departure prevents a later request from reaching it.
  They SHALL cover controller requests over HTTP/1.1 and HTTP/2 during shutdown, the roles' distinct default shutdown timings and operator overrides.
- **R-SBX-32** THE Kubernetes example SHALL work with the default 30-second Pod termination grace period without extending it for proxy departures.
  With the proxy defaults, the five-second shutdown delay and shared 20-second shutdown timeout leave five seconds for process and orchestration overhead.
  The shutdown work this feature adds SHALL fit inside those existing periods rather than adding another wait after the timeout.
  The example SHALL NOT rely on a Deployment rollout's success alone as proof that an old Pod has terminated or reported its departure.

### [Docs](../../capabilities/docs.md)

- **R-DOC-65** THE operator guidance SHALL describe the shared shutdown timeout, including that in-flight requests consume time available for the departure wait, the need to size an orchestrator's termination grace period for the shutdown delay and timeout, and the recovery when a departure remains unconfirmed.
  It SHALL state that a shutdown signal or retry cannot guarantee a departure after a crash, forced kill or prolonged controller outage.
  It SHALL explain that a request can still reach a departed proxy before its process stops, what stale state can cause, and how an operator can avoid a switch or freeze change until the proxy has stopped.

## Restated and withdrawn from earlier specs

- **R-PRX-50** (restated) WHEN the proxy is asked to stop, THE proxy SHALL report not ready and keep serving for `quarkus.shutdown.delay`, five seconds by default, then follow Quarkus' graceful request handling for at most `quarkus.shutdown.timeout`, 20 seconds by default.
  Within the same timeout, it SHALL attempt its departure after Quarkus' graceful request wait, using any remaining time for retries.
  It SHALL continue receiving and applying controller configuration while waiting for in-flight requests.
  IF the timeout expires before the departure is confirmed, THEN it SHALL stop without claiming a confirmed departure.
- **R-PRX-124** (restated) WHEN a proxy shuts down gracefully, THE proxy SHALL become unready, keep serving through its shutdown delay and follow Quarkus' subsequent graceful request handling.
  It SHALL continue receiving and applying controller configuration while Quarkus waits for in-flight requests, then tell the controller it is leaving within the remaining shutdown timeout.
- **R-PRX-125** (restated) THE controller SHALL remember each known proxy across controller restarts and SHALL NOT exclude it from acknowledgements merely because it has not been heard from.
  A proxy counts as gone for the controller's barriers after a graceful departure or verified external fencing.
  A graceful departure does not guarantee that the process has stopped or cannot receive another request before it stops.
- **R-PRX-131** (restated) THE proxy SHALL keep at most one long poll in flight and retry a failed poll about every second during a drain or its closing step, and outside these steps back off to an interval of at most 10 seconds, except for the controller's planned-shutdown signal in `R-PRX-146`.
  Retries use jitter, and a short connection timeout prevents an unreachable controller from indefinitely delaying the next attempt.

## Assumptions

- **A-97** The orchestrator allows the configured grace period to elapse during an orderly shutdown.
  A force deletion, node loss or a shorter operator-configured grace period may still end the process before its departure is confirmed.
  Kubernetes also counts a `preStop` hook against the grace period, and a terminating Pod may stop receiving new Service connections before its process stops.
  The five-second margin is not a guarantee against delayed scheduling, a blocking hook or a stalled process.

## Ideas for the plan

- Include a distinguishable shutdown indication in the normal desired-state response before the listener stops; assume all instances run the same version.
- Wake outstanding polls as a group rather than waiting for each poll's normal timeout.
- Use one monotonic deadline for the request drain and departure wait, short per-attempt timeouts and retry backoff, and test the error paths with a fake clock.
- Quarkus 3.40.2.1 runs its shutdown-delay notification, the configured delay and the graceful-shutdown timeout before the `ShutdownEvent` observer in `RoleStartup`.
  The current three-second departure wait is therefore additional to those waits; simply increasing it to 20 seconds could consume up to 45 seconds before other shutdown work.
  Integrate the departure into the existing budget and keep shutdown-delay callbacks bounded; see Quarkus' [`ShutdownRecorder`](https://github.com/quarkusio/quarkus/blob/3.40.2.1/core/runtime/src/main/java/io/quarkus/runtime/shutdown/ShutdownRecorder.java), [`Application.stop`](https://github.com/quarkusio/quarkus/blob/3.40.2.1/core/runtime/src/main/java/io/quarkus/runtime/Application.java) and [graceful-shutdown guide](https://quarkus.io/guides/lifecycle#graceful-shutdown).
- Quarkus' graceful HTTP filter continues handling requests during the wait; it does not close the listener at the end of the delay.
  Do not assume that an unready Pod, a completed graceful wait or a confirmed departure prevents a new request before the process stops.
- Set role-specific defaults without overriding values set by an operator, and continue recording the graceful stop and any discarded controller queue.
- Quarkus 3.40.2.1 sends HTTP/2 `GOAWAY` for a supported client after a request handled during shutdown completes, not immediately to every existing connection; it waits for active requests, not idle connections.
  See its [`GracefulShutdownFilter`](https://github.com/quarkusio/quarkus/blob/3.40.2.1/extensions/vertx-http/runtime/src/main/java/io/quarkus/vertx/http/runtime/filters/GracefulShutdownFilter.java).
- Keep the departure call independent of the delayed poll retry, and ensure the shutdown signal does not prevent the controller from recording departures while it is still reachable.
- In the Kubernetes test, retain evidence of terminating proxy and controller Pods so a missed departure can be investigated after their Pods disappear.
