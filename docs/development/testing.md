# Testing

Read this page before you add, change or remove a test.
[CONTRIBUTING.md](../../CONTRIBUTING.md#tests) has the commands, and the constitution's testing rules apply to every test.

## Kinds of tests

- Unit tests sit next to the code in each module, and cover logic that needs no Keycloak, such as the proxy's routing, queue and cutover against fake clusters, and the extension's capture context and proxies.
- The extension's behaviour is verified against real Keycloak containers, not against mocks of Keycloak's internals.
- The end-to-end tests in `switchyard-e2e` run `BLUE`, `GREEN`, their databases and the proxy in containers, one test class per area.

## The shared environment

Most end-to-end test classes share one container environment, which starts once per run and takes most of the runtime, about 40 seconds.
The standalone `SandboxIT` owns a separate environment and starts first, concurrently with the shared-environment tests, in a pool of two threads.
Every locally built image gets a unique tag per build through `SwitchyardEnvironment.imageBuild`, including a rebuild in the same environment.
Containers in one environment reuse their image-build future; independent builds share Docker's layer cache, never a mutable image tag.
Every other class and its methods stay sequential; do not opt a shared-environment test into concurrency, because its mode, clocks and containers are shared.
The test nodes refresh their capture reports every second; the developer sandbox retains its 10-second interval.
After resetting a test node's clock or unpausing the controller, use `ProxyNode.awaitClockAgreement()` before continuing: it waits for fresh node reports and a preflight without `CLOCK_DIFFERS`, rather than sleeping or restarting a node.
So each test:

- creates its own users and sessions, and does not rely on what another test created;
- leaves the proxy in mode `BLUE`, with both clusters running and Switchyard recording;
- waits for observable conditions, such as delivery or readiness, with bounded timeouts, never with fixed sleeps;
- releases what it holds, such as a database lock, in a `finally` block, so a failure does not slow the tests after it.

## Helpers

The test package of `switchyard-e2e` has helpers for what most tests need: the shared environment and its diagnostics, creating a user with credentials, a browser that logs in through the proxy, waiting until the proxy delivered every batch, reading a user's sessions on a cluster, posting a batch to an apply endpoint, and holding a row lock in the database to provoke a race.
Use them before writing your own, and add a helper there when two tests need the same steps.
The proxy's tests wait for a condition with Awaitility, `await("what").until(...)` with its default timeout of 10 seconds, and `await("what").during(...).until(...)` to show that something does not happen, not with loops or sleeps of their own, so a timeout names what it waited for; the end-to-end tests wait with their `Await` helper, which the environment's code shares.
Each of the proxy's tests sits in the package of the class it tests, and the fake cluster and the helpers for refusals sit in the root test package, which the tests of every package share.
The proxy's `@QuarkusTest` classes share one application, so a test that starts a fake cluster as ready waits in its `@AfterAll` until the proxy no longer counts that cluster ready; otherwise the next test class delivers to it.
Quarkus starts one application per test profile, so `@QuarkusTest` classes with the same configuration overrides share one profile, with the ports of their fake clusters aligned.
When a test waits for counters from a public proxy in a stable mode, `StubController.nudge()` ends its pending long poll by publishing a new version with unchanged state, rather than waiting 10 seconds for the report.
A class that shares a profile starts in the state that the class before it left, such as the mode, the queue or the versions the readiness poll read; it resets what its tests assume, or waits for the poll, and keeps a profile of its own only for a setting that no other class shares or a state it cannot reset.
A check that the proxy or the extension can verify on its own is tested in that module and not end to end, as an end-to-end case that starts a node costs tens of seconds.

## Unit-test concurrency

The extension's unit tests use a fixed JUnit pool of at most two threads, with classes and methods sequential unless they opt in with `@Execution(CONCURRENT)`.
`CaptureContextTest`, `NodeReporterTest` and `OutboxRelayTest` opt in: each test invocation owns its HTTP servers on ephemeral ports, state, clocks and workers.
Their real HTTP and shutdown waits can overlap without shortening the deadlines they verify.
`DispatcherTest` and `OutboxTimingTest` stay isolated from all other tests because they capture process-wide loggers; the database tests keep their methods sequential because they share a database.
Audit every mutable fixture, port, clock, logger and global setting before opting another class into concurrency.

## The Keycloak nightly

The end-to-end tests run against a pinned Keycloak nightly, never the moving tag (`D-335`).
`pom.xml` holds the pin in the `keycloak.nightly.*` properties: the image index digest, the digests of its `amd64` and `arm64` platform images, and the version and SHA-256 of the published test providers (`999.0.0-<timestamp>-<build>`), which only the tests use.
It also pins the matching nightly private API and services artifacts, which compile the nightly-only custom event provider; their snapshot build numbers can differ from the remote providers'.
`E2eSettings.keycloakImage` returns `quay.io/keycloak/keycloak@<index digest>` for the snapshot version, so shared, rebuilt and independent environments, such as the X-Forwarded one, build from the same image; releases keep their tag.
The profile `keycloak-nightly` copies the pinned provider snapshot, and the tests fail before a container starts when the pin is malformed, the providers resolve to another version, or their JAR's SHA-256 differs, for example a stale local `999.0.0-SNAPSHOT` build in `switchyard-e2e/target/test-providers`.
Delete that file to fetch the pinned one.

Each nightly run writes its inputs to `switchyard-e2e/target/nightly-evidence.properties`: the index digest, the platform digest for the host's architecture, and the providers' version and actual SHA-256.
The platform digest comes from the pin, because Docker resolves the index itself and the tests do not read the platform image back; the evidence file says so.
To show that two runs, such as the default and the extended one, tested the same inputs, pass the first run's file to the second with `-Dswitchyard.nightly.evidence.previous=<file>`; a difference fails the run and names the changed inputs.
For acceptance, keep the first file outside `target`, pass it to the second run, and verify the platform digest against the pinned index rather than treating the declared value as a Docker observation.
The workflow Keycloak nightly runs the default and the extended end-to-end tests read-only, on a branch you dispatch it on and, through CI, on every pull request that changes a `keycloak.nightly.*` property.
Every job uses the commit of the dispatch or the triggering pull request head, even if the branch advances.
The optional `-f head=<full SHA>` and `-f digest=<index digest>` require that commit and its pinned digest; a mismatch or a provider JAR that differs from the pin fails the run.
One job downloads the pinned provider JAR and uploads it; both suites take that copy and check its SHA-256 before and after the tests, and the final job compares the two suites' evidence with the pin and with each other.
It uploads each suite's file as `keycloak-nightly-default-inputs` and `keycloak-nightly-extended-inputs`, and lists the run, head, image, provider and results in the run summary.
For a pin change, CI's `summary` fails unless this check succeeded; a failed, skipped, cancelled or missing check is not green.
`.github/scripts/test-keycloak-nightly.sh` tests the pin helper, the workflows and the summary without GitHub.
Change the pin only together with the evidence of a new, matched index and provider, and rerun the tests.

The workflow Keycloak nightly update proposes the pin daily and on request; it never merges (`D-336`).
It reads `quay.io/keycloak/keycloak:nightly` and, when its index digest differs from the pin, finds the one successful `Release Nightly` run of `keycloak-rel/keycloak-rel` that pushed that index.
The run's commit must be the `org.opencontainers.image.revision` of both platform images, and the run's Maven job must log the three artifact versions with one timestamp inside the run's time window; the snapshot build numbers are numbered independently, so the script never takes the latest artifact.
Any missing, ambiguous or mismatching evidence fails the run and changes nothing.
Only on the default branch, one job with `contents`, `pull-requests` and `actions: write` pushes the branch `automation/keycloak-nightly-pin` without force, opens or updates its pull request, and dispatches the read-only verification for the pushed head and digest; it runs no code from the pull request.
It continues only a branch and a pull request that it owns, and fails instead of overwriting a commit of a person, another pull request or a moved head.
Its commits are signed off by `github-actions[bot]`, as the DCO check requires.
Before each change of the pull request, and before and after the dispatch, it reads the pull request again and fails when its repository, branch, author, head or body differ from what it saw; it reuses a verification run only when that run's repository, branch, head, workflow and event match.
The workflow opens the pull request as a draft, so mark it ready for review before you merge it.
A seal line below the marker holds a hash of the title and the rest of the body; the workflow refuses to touch a pull request whose title or body a person edited before the run, and it does not overwrite it.
The seal and the rereads before each step narrow the window for a later edit, but GitHub's update is not atomic, so an edit in the instant between the last read and the write can still be lost.
The body of the pull request follows `.github/pull_request_template.md` with all its comments, the automation marker below its first line, the spec of feature 030, a statement that no issue is linked, the release-notes box unchecked (a pin needs no note) and the sign-off box checked after the workflow has checked its commits, followed by the old and new pin.
The update run reports in its summary a failure, a block by a missing permission or setting (the repository must allow Actions to create pull requests), a verification that waits for approval, and an unchanged pin; it has no other write job, and a failed scheduled run is visible in the run list.
The update run only dispatches the verification and does not wait for it: the verification's result is in its own run and in the pull request's checks, and the update run never counts a dispatched verification as passed.
Merge the pull request only after the verification of its head and the required checks pass.
The script reads the job log of the foreign repository with the workflow's token; if GitHub refuses it, the run fails closed.
`.github/scripts/test-nightly-update.sh` tests the mapping, the branch rules, the dispatch and the failures with fakes for `skopeo`, `curl` and `gh` and a local Git remote.

## Fake time

Give each test fixture its own clock and scheduler where the logic depends on expiry or retry deadlines.
Keep wall time, used for timestamps on the wire, separate from monotonic time, used for elapsed-time budgets.
The extension's guard and outbox relay take `RetryTime` for their monotonic deadlines, pauses and jitter; `FakeRetryTime` advances those pauses without sleeping, while production keeps `System.nanoTime()`, `Thread.sleep()` and full jitter.
A test that consumes its send budget while reading advances fake time during the transaction, rather than relying on a very small real timeout.
Do not change Keycloak's global time offset to accelerate a unit test: it would affect other tests in the JVM.
Fake node reports use `ReportClock` to keep timestamps current and increasing: a counter initialized when a test class loads falls behind while other tests or Quarkus profiles run.
Keep real HTTP timeout, worker shutdown and file-operation checks where those mechanisms themselves are what the test verifies; changing a clock alone neither completes an HTTP exchange nor wakes a blocked thread.

## Extended profile

Tests that need an environment of their own or many repeated runs, such as several nodes per cluster or the `stateless` feature, run only with `./mvnw -B verify -Pextended`.
A new one goes into the profile's includes and the default build's excludes in `switchyard-e2e/pom.xml`.
They run where a feature's plan says, at the end of each feature's implementation, and weekly in CI.

## Dashboard queries and alert rules

`dev/promtool.sh` runs `promtool` from the Prometheus image of the end-to-end environment on `dev/promtool/*.test.yaml`: it checks the example rules file and the expressions of the dashboard's outbox, direct-send and role panels against series of two nodes that differ, two proxies with one isolated, absent data, counter rates and the timing of the outbox and role alerts.
`MetricsIT` checks that the names and label values these queries use appear in a real scrape; the fixtures check what the expressions compute.
Add a fixture there when a dashboard panel or an alert rule aggregates, and mirror the expression it uses.

## Kubernetes rollout diagnostics

The Kubernetes CI script builds tracing into its Keycloak images and uses `examples/kubernetes-ci/` to enable tracing without a collector and narrowly scoped access logs on the proxy and Keycloak.
The administrator example remains unchanged; do not enable the CI diagnostics in production, as debug and access logs can contain sensitive operational data.
Each rollout request has its own `traceparent` and records curl's connection timings and addresses; the request pod samples pending TCP connections to port 8443.
The job checks a successful trace ID as a single `traceparent` in both access logs, and the failure diagnostics preserve the rollout evidence, EndpointSlices, DNS lookup and bounded direct Pod probes.
An absent access log does not prove which network hop failed, and a connection that never reaches the proxy cannot carry a trace ID to it.
`.github/scripts/test-kubernetes-diagnostics.sh` tests the probe and diagnostics without a cluster.

## Screenshots and the recording

The slides job runs `docs/slides/tests/lightbox.mjs` with the installed Playwright Chromium against the built conference deck.
It checks lightbox interaction and relative-base, absolute-base and explicit router-mode builds without starting the sandbox.
The same job builds every deck and exports its PDF in light and dark modes.

`dev/ci.sh slides-media` starts the sandbox, runs the demo's cycle with a steady load, and keeps the screenshots of the demo's steps and of the chosen Grafana panels, in both modes, and the demo's video in `dev/.generated/slides-media/`; it runs only on request, as it takes about 15 minutes and the sandbox's ports.
For a trial run, `PHASE_SECONDS=5 DRAIN_SECONDS=5 LOAD_WORKERS=0 dev/ci.sh slides-media` shortens each phase and each switch's drain, and runs without the steady load, at the cost of panels that show no plateaus; it takes about 3 minutes.
`PANELS=` skips the Grafana panels, and `PANELS=replication-lag` takes only that one.
The `slides-media` workflow runs the same script on demand and keeps its output as an artifact for 7 days.
The decks use the screenshots as described in the [slides' README](../../docs/slides/README.md).

## The queue's reference store and scaling test

`InMemoryEventStoreReference` in the proxy's tests is the queue as it was before its indexes: a plain list that each operation scans.
`EventStoreEquivalenceTest` runs the same seeded random sequence of ingests, claims, completions, sign-outs and expiries on it and on the real store with a fake clock, and compares each answer and the state; the three differences it accepts are named in its comments.
`-Dswitchyard.equivalence.sequences=N` runs more sequences, such as 3,000 for a long run.
`EventStoreScalingTest` runs a fixed number of calls on a queue of 3,000 and on one of 30,000 batches, and fails when a call costs more than 5 times as much on the larger one; `-Dswitchyard.scaling.store=reference` runs it on the reference store, where it fails.

## The packaged proxy's shutdown

`java dev/ShutdownDefaultsCheck.java switchyard-proxy/target/switchyard-proxy-<version>-runner.jar` starts the packaged JAR as separate processes and stops each with `SIGTERM`; it needs `./mvnw package` first and is not part of CI.
It runs at most four scenarios at once, takes about 30 seconds, and uses a working directory of its own under `dev/.generated/shutdown-check` that stays only after a failure; it ends every process and server it started, also on a failure or a timeout.
Without a request in flight, the time between Quarkus's debug line and the role's stop line is the delay.
With a request in flight, the time to the exit is the delay plus the timeout.
For the proxy that request is a public request with its own path that a backend never answers, and the check waits until the backend has seen that path.
For the controller it is a request whose body the client has not finished sending; the check waits for the controller to accept its headers before it signals the stop.
It checks both roles' defaults, an override of either value on its own, the `dev` and `test` profiles' delay, and that a missing or invalid role refuses the start.
It does not check the timeout in the `dev` and `test` profiles.
Four more scenarios check the proxy's departure: one that the controller records it after the delay, one that it is retried while the controller refuses, one that a request in flight leaves little or no time, and one that a long timeout still ends the departure after 20 seconds and logs it as unconfirmed.
Each also checks that the logged departure time is the smaller of 20 seconds and the timeout, which shows that the delay comes from Quarkus's configuration.
A separate scenario checks that a stopping controller wakes a held poll and that the proxy polls again after the jittered delay.

## Runtime budget

Before committing a task, also compile the whole build with `./mvnw -B -o test-compile -DskipTests`, about 20 seconds.
A verify of the modules a task changed builds neither `switchyard-e2e` nor `switchyard-e2e-providers`, so a changed signature can break them unnoticed until the sandbox or the end-to-end tests run.

Report the runtime after each full verify.
Raise it with the maintainer when the full verify exceeds 7:30 minutes, or when one test class runs longer than a minute beyond the environment's start.
A timeout that a test waits out on purpose, such as a drain or a lock, gets the shortest value that still shows the behaviour.
A test causes the condition it verifies without work that its assertions do not need: `SpillTest` fails a write through the store's `channelWrite` hook instead of storing a batch too large to write, unless the size is what it verifies.

## Removing a test

A test either verifies behaviour or explores, such as a spike or a first proof of an environment.
Remove a test, or fold it into another, when it no longer serves a purpose, for example when a later test covers the same behaviour, so the runs stay fast.
Keep the feature plan's mapping from requirement to test correct when you do.
