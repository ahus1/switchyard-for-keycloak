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
After resetting a test node's clock or unpausing the controller, use `ControllerNode.awaitClockAgreement()` before continuing: it waits for fresh node reports and a preflight without `CLOCK_DIFFERS`, rather than sleeping or restarting a node.
So each test:

- creates its own users and sessions, and does not rely on what another test created;
- leaves the proxy in mode `BLUE`, with both clusters running and Switchyard recording;
- waits for observable conditions, such as delivery or readiness, with bounded timeouts, never with fixed sleeps;
- releases what it holds, such as a database lock, in a `finally` block, so a failure does not slow the tests after it.

A sleep ends the recording epoch, so the next test that records calls `SwitchyardEnvironment.recordAgain()`, which stops `GREEN`, clones `BLUE`'s database again and starts `GREEN`, about 30 seconds.
Show what holds while Switchyard sleeps in the proxy's or the extension's tests, as `WriteGateTest` and `CycleStoreTest` do, and put an end-to-end test to sleep only when the sleep itself is the point, as in `OperatingIT`.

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
`NodeReporterTest` opts in: each test invocation owns its HTTP servers on ephemeral ports, state, clocks and workers.
Its real HTTP and shutdown waits can overlap without shortening the deadlines they verify.
`DispatcherTest` stays isolated from all other tests because it captures a process-wide logger; the database tests keep their methods sequential because they share a database.
Audit every mutable fixture, port, clock, logger and global setting before opting another class into concurrency.

## The Keycloak nightly

The profile `keycloak-nightly` upgrades from the latest supported version to Keycloak's nightly build: the image `quay.io/keycloak/keycloak:nightly` and the snapshots `999.0.0-SNAPSHOT` from the Maven Central snapshot repository, which it alone adds to the build (`R-CI-11`, `D-385`).
The snapshots are the test framework's remote providers and the private API and services artifacts that compile the nightly-only custom event provider.
Nothing pins them: quay.io keeps a nightly image only until the next one replaces it, so a pin would stop resolving within a day.

```bash
./mvnw -B -U verify -pl switchyard-e2e -am -Pkeycloak-nightly -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false
```

`-U` takes the latest snapshots, and `docker pull quay.io/keycloak/keycloak:nightly` the latest image; without them, a run tests what your machine has from an earlier day.

The workflow Keycloak nightly runs the default and the extended suites every day and when you start it, on the latest commit of the branch.
It has read access only; on a scheduled failure its report job opens an issue per failed job, or comments on the open one (`R-CI-12`).
After each suite, also a failed one, it writes the digest of the image it tested to the run summary, as the tag moves on the next day (`R-TST-25`).
The two suites of a run may see different builds when Keycloak publishes one between them; the two digests in the summary show it.
A failure there does not block a snapshot or a release (`R-CI-13`).
`.github/scripts/test-keycloak-nightly.sh` checks the workflow and the digest step without GitHub.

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
They run where a feature's plan says, at the end of each feature's implementation, weekly and nightly in CI, and in the CI of a pull request that changes `switchyard-e2e/` or `switchyard-e2e-providers/` or has the label `full-ci` (`R-CI-53`).
A change to the extension or the controller alone does not run them in a pull request: run them on your machine before you merge it.

## Dashboard queries and alert rules

`dev/promtool.sh` runs `promtool` from the Prometheus image of the end-to-end environment on `dev/promtool/*.test.yaml`: it checks the example rules file and the expressions of the dashboard's outbox and role panels against series of two nodes that differ, two proxies with one isolated, absent data, counter rates and the timing of the outbox, role and rejected-batch alerts.
`MetricsIT` checks that the names and label values these queries use appear in a real scrape; the fixtures check what the expressions compute.
Add a fixture there when a dashboard panel or an alert rule aggregates, and mirror the expression it uses.

## Kubernetes rollout diagnostics

The Kubernetes CI script builds tracing into its Keycloak images and uses `examples/kubernetes-ci/` to enable tracing without a collector and narrowly scoped access logs on the proxy and Keycloak.
The administrator example remains unchanged; do not enable the CI diagnostics in production, as debug and access logs can contain sensitive operational data.
Each rollout request has its own `traceparent` and records curl's connection timings and addresses.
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
`EventStoreEquivalenceTest` runs the same seeded random sequence of ingests, claims, completions, sign-outs and expiries on it and on the real store with a fake clock, and compares each answer and the state; the one difference it accepts is named in its comments.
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
