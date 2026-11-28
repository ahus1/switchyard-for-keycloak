# 025 Proxy packages by capability

Status: draft, revised after T-285; awaiting review.

## Goal

A contributor finds the code of a proxy capability in one package, named like its capability file, and sees from the imports which capabilities depend on which.
Today the proxy's 58 main classes and 57 test classes sit in one package, `org.keycloak.switchyard.proxy`, so the boundaries that `.spec/capabilities/` draws (`D-278`) are visible in the specs but not in the code.
A test fails when a change adds an import that the boundaries do not allow, so the split does not erode, and the contributor then asks the maintainer whether the code or the rule changes (user input).

Personas: the contributor, who reads one capability's file and wants its code, and the maintainer, who reviews a change against that capability.

## Scope

In scope:

- Moving the proxy's main and test classes into a package per capability, a package below them for what every capability uses, and the root package above them for what composes them.
- The small restructurings that the boundaries need, without a change of behaviour.
- An architecture test with ArchUnit that enforces the boundaries.
- The citations of class names and of the package in the specs, the docs and the code comments, and the log categories that change with the packages.
- The runtime of the tests, after T-285 (user input): the proxy's `@QuarkusTest` classes share the test profiles whose settings agree, a check that the proxy and the extension can each verify on their own moves out of the end-to-end tests, and two slow cases cause their condition more cheaply.

Out of scope:

- A change of behaviour, of an option, of an endpoint, of a metric or of a span; the log categories are the one change operators see.
- Splitting `switchyard-proxy` into Maven modules.
- Packages for the extension (`switchyard-spi`), which has its own capability files.
- Moving `SandboxIT` to the extended profile, and shortening the waits that tests sit out on purpose, such as `DrainingIT`'s observation window and the locks of `GuardIT` and `ResyncIT` (user input, after T-285).

## Requirements

The requirements belong to the [developer guide](../../capabilities/developer-guide.md) capability, where the feature's last task folds them in.

- **R-DEV-23** THE proxy's main classes SHALL sit in these packages below `org.keycloak.switchyard.proxy`:
  - `common`, for the classes that several capabilities use and that import no other package of the proxy;
  - one package per capability file: `routing` (routing and cutover), `freeze` (write freeze), `queue` (queue and delivery), `state` (state and status) and `ingestion` (ingestion and nodes);
  - the root package `org.keycloak.switchyard.proxy` itself, for the classes that read or wire every capability, such as the management routes, the preflight check, the status response, the advice, the bean producers and the build info meter; a readiness check of one capability sits in that capability's package.
- **R-DEV-24** THE imports between the proxy's packages SHALL follow these rules:
  - `common` imports no other package of the proxy;
  - a capability package imports `common` and the capability packages that the code map lists for it, and never the root package;
  - the root package imports any package.
- **R-DEV-25** WHEN the proxy's tests run, an ArchUnit test SHALL fail on an import that `R-DEV-24` does not allow and on a cycle between the capability packages, naming the importing and the imported class and pointing to the code map's rules for the proxy's packages.
- **R-DEV-26** WHEN a change needs an import that `R-DEV-24` does not allow, THE contributor SHALL ask the maintainer, with the classes and the reason, whether the code moves or the rule changes, and SHALL neither weaken the test nor move the code to pass it without that answer (user input).
- **R-DEV-27** Each test class of the proxy SHALL sit in the package of the class it tests; the test support that tests of several packages use SHALL sit in the root test package.
- **R-DEV-28** THE move SHALL keep the proxy's behaviour, options, endpoints, metric names and span names, and the status of each health endpoint; the unit and integration tests SHALL pass with no change but their packages, their imports and the moved types they name.
- **R-DEV-29** `docs/development/code-map.md` SHALL show the proxy's packages, the classes of each, the imports allowed between the capability packages, and the rule of `R-DEV-26`; the rule goes there and not into `AGENTS.md`, as the failing test of `R-DEV-25` leads an agent to it when it needs it (user input).
- **R-DEV-30** WHEN the move renames a log category, THE operations guide and the reference SHALL name the new category, and the release notes SHALL say in one line under Upgrading that the proxy's log categories now include the capability's package (user input: Switchyard is in Milestone 2 and not yet used in production).

The requirements of the test runtime belong to the [sandbox and tests](../../capabilities/sandbox-and-tests.md) capability (user input, after T-285):

- **R-TST-18** The proxy's `@QuarkusTest` classes whose configuration overrides are the same SHALL share one test profile, so Quarkus starts one application for them; a class keeps a profile of its own only for a setting that no other class shares, or for a state of the application that it cannot reset after its tests.
- **R-TST-19** A check that the proxy or the extension can verify on its own SHALL be tested in that module and not end to end: the refusal of a node of another Switchyard release (`R-STA-10`) is verified by the proxy's `PreflightTest` and by an extension test that the node report carries the version of the extension's build (`R-STA-9`), and `PreflightIT` no longer starts a node with another version.
- **R-TST-20** A test SHALL cause the condition it verifies without work that the assertions do not need: the bounded list of failed spill writes (`R-STA-25`) is filled by small batches whose writes fail, and not by batches larger than the room of a write; a test profile that turns on OpenTelemetry turns off its metric export, which the tests do not read, while Quarkus waits 5 seconds for it on each stop (quarkusio/quarkus#56352).

## Ideas for the plan

These come from a count of the imports between the classes as they are today; the plan decides each.

- The class assignment, starting from the capability files' code homes:
  - `routing`: `PublicRoutes`, `Routing`, `Markers`, `ForwardedParser`, `TrustedProxies`, `ExtensionPaths`, `RequestHold`, `CutoverCheck`, `CutoverRun`;
  - `freeze`: `WriteGate`, `WriteRules`, `ScimMembersPatch`, `WriteStats`, `OperatorRules`;
  - `queue`: `SwitchyardEventStore`, `InMemoryEventStore`, `Deliverer`, `DeliveryWorker`, `FailedBatch`, `SegmentFiles`, `SpillCipher`, `SpillDirectory`, `SpillPayload`, `SpillCorruptException`, `ShutdownReport`, `TargetStats`, `ParkedKeyResync`;
  - `state`: `StateStore`, `FileStateStore`, `InMemoryStateStore`, `Timeline`;
  - `ingestion`: `Ingestion`, `InMemorySequencer`, `CaptureMonitor`, `NodeReports`;
  - `common`: `KeycloakPath`, `Mode`, `StatusCode`, `QueuedBatch`, `ClusterVersions`, `CacheClusterSummary`, `Sequencer`, `ReadinessMonitor`, `HttpClients`, `SwitchyardConfig`, `UnknownOptions`, `RateLimitedLog`, `BearerAuth`, `BearerCaller`, `Tracing`;
  - the root package: `ManagementRoutes`, `Preflight`, `StatusResponse`, `Advice`, `StateBeans`, `LifecycleRecorder`, and `ProxyMetrics` with the build info meter.
- A shared class goes to `common` when it imports no capability; `OperatorRules` imports `WriteRules` and `ParkedKeyResync` imports the queue, so they go to the capability that owns their rule instead.
- `ProxyReadiness` splits into three readiness checks, one per capability, as SmallRye Health is ready only when every check is (user input):
  - `state`: the state file is read;
  - `routing`: the public routes serve;
  - `freeze`: the freeze knows whether to refuse writes, as the capture state is known from the state file, or each cluster has answered or failed its first capture report (`R-PRX-100`); the freeze is the only reason the proxy waits for that round, so it owns the check, which reads only `state` (user input, after T-282);
  - the status of `/q/health/ready` stays the same; its JSON lists three named checks instead of one, which no test, doc or deployment reads;
  - with a state file, the check needs no round of reports, as today; the `TODO` to require the round also then is dropped (user input, after T-282).
- `state` and `ingestion` stay apart: their only import back from `state` comes from `ProxyReadiness`, which splits, and `LifecycleRecorder`, which composes and goes to the root package; after that `ingestion` imports `state` and not the reverse.
- The restructurings that the rules need, each a move without a change of behaviour:
  - `ProxyMetrics` is called by the capabilities and reads every capability for its gauges; it splits into one metrics class per package, which registers the meters of that package and which the package's classes call, so no capability counts through the root package (user input, after T-280, replacing an interface in `common` that `ProxyMetrics` implemented);
  - the records `StatusResponse.Cutover` and `StatusResponse.ForcedCutover`, which `CutoverRun` builds, move to `routing`, and `Advice.Blocker`, which `CutoverCheck` builds, moves to `common`;
  - `CutoverCheck`'s and `CutoverRun`'s other uses of the status and the advice follow from these.
- Two cycles between capabilities would remain after these moves, both through `CaptureMonitor`; each hangs on one member, so a record move and an interface break them:
  - `ingestion` and `routing`: `CutoverCheck` uses only the record `CaptureMonitor.Observed`, which moves to `common`; `Ingestion`'s call of `CutoverRun.entering()` then stays one-way;
  - `freeze` and `ingestion`: `WriteGate` calls only `CaptureMonitor.firstRoundDone()`; `CaptureMonitor` tells the state store instead when the first round is done, and the freeze reads it from the state, so `CaptureMonitor`'s read of `OperatorRules.hash()` stays one-way (user input, after T-282, replacing an interface `CaptureRounds` in `common` that `CaptureMonitor` implemented);
  - with these, the capability packages import each other without a cycle, and the ArchUnit test also checks that they stay free of cycles.
- `InMemoryEventStore` implements the ingestion rules (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-82` to `R-PRX-84`) inside the queue, so it stays in `queue`; whether the rules move out of it belongs to a separate decision.
- A type that crosses a package becomes `public`, and so do its members that the other package uses; a member that only a test reads stays package-private, with the test in the same package.
- The test support: `InMemoryEventStoreReference`, the oracle of the queue, moves to `queue`; `FakeCluster`, `Refusals`, `TestBodies` and `SpanExporterProducer` stay in the root test package and become `public` where a test of another package uses them.
- What does not depend on the package, as of this draft: the tracer's scope is the string `org.keycloak.switchyard.proxy` (`Tracing`), the metrics' names are strings, the resources hold no class names, and Quarkus discovers the beans from the module's index; the plan confirms each with a full verify.
- The loggers take their class as category, so `org.keycloak.switchyard.proxy.WriteGate` becomes `org.keycloak.switchyard.proxy.freeze.WriteGate`; the parent category `org.keycloak.switchyard`, which the operations guide names for `DEBUG` of the whole proxy, keeps working.
- [017](../017-in-flight-hold/spec.md), which changes `RequestHold` and the routing, comes after this feature and starts from the new packages (user input).
- The test runtime, from the timings of the full verify after T-285, which took 6:15, the end-to-end tests 4:30 and the proxy's tests 1:35 (user input, after T-285):
  - each test profile adds about 1.2 seconds to the first start of Quarkus and 0.4 seconds to each restart; several profiles have the same overrides, and differ only in the ports of their fake clusters;
  - `PreflightIT`'s case of another release takes about 21 seconds, of which most is a node's start and the expiry of its report after it stops; `PreflightTest` already covers the refusal and that a stopped node passes, and `NodeReportsTest` the expiry of a silent node's report; no extension test checks that the node report carries the build's version;
  - `SpillTest`'s case of the failed writes stores 105 batches of more than 16 MB each, about 6.6 seconds;
  - the 5.5 seconds before `RulesReloadTest` were `HoldTest`'s application stopping: its profile turns on OpenTelemetry, whose metric reader waits 5 seconds for Quarkus's shared executor, which ignores a shutdown; quarkusio/quarkus#56352 fixes it in 3.40.2, and `4c3c039` turned off the metric export in the profile until then (user input).

## Open questions

None.
