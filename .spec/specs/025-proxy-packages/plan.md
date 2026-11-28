# 025 Proxy packages by capability: technical plan

Status: draft, revised after T-285; awaiting review.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-291` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

After T-280, the maintainer asked for one metrics class per package instead of `ProxyCounters` (user input); the spec's ideas for the plan and `R-DEV-23` say so, and `D-293` changes with them.
The ID stays, as neither the decision nor the feature was accepted or pushed.

After T-282, the maintainer asked that `CaptureMonitor` tell the state store when the first round of capture reports is done, and that the freeze, which is the only reason to wait for it, own the readiness check (user input); the spec's ideas for the plan say so, `D-294` and `D-295` change with them under their IDs, and the check's `TODO` is dropped.
With it, the maintainer agreed to express the allowed imports as one layered rule of ArchUnit instead of four rules and a cycle check (user input); `D-292` says so.

After T-285, the maintainer asked to shorten the tests' runtime within this feature (user input): the spec gains `R-TST-18` … `R-TST-20` in its scope, and this plan the section on the test runtime with `D-298` … `D-300`.

## Versions

- ArchUnit `com.tngtech.archunit:archunit` 1.5.1, the latest release, in the test scope of `switchyard-proxy`, with its version as the property `archunit.version` in the root POM (`D-291`).
  It ships in nothing, so the distribution's notices and SBOMs do not change.

## switchyard-proxy

### Packages

The packages below `org.keycloak.switchyard.proxy`, with the imports allowed between the capability packages (`D-292`):

| Package | Classes | May import |
|---|---|---|
| `common` | `KeycloakPath`, `Mode`, `StatusCode`, `QueuedBatch`, `ClusterVersions`, `CacheClusterSummary`, `Sequencer`, `ReadinessMonitor`, `HttpClients`, `SwitchyardConfig`, `UnknownOptions`, `RateLimitedLog`, `BearerAuth`, `BearerCaller`, `Tracing`, and the new `ObservedCapture` and `Blocker` | no package of the proxy |
| `state` | `StateStore`, `FileStateStore`, `InMemoryStateStore`, `Timeline`, and the new `StateReadiness` and `StateMetrics` | `common` |
| `queue` | `SwitchyardEventStore`, `InMemoryEventStore`, `Deliverer`, `DeliveryWorker`, `FailedBatch`, `SegmentFiles`, `SpillCipher`, `SpillDirectory`, `SpillPayload`, `SpillCorruptException`, `ShutdownReport`, `TargetStats`, `ParkedKeyResync`, and the new `QueueMetrics` | `common`, `state` |
| `freeze` | `WriteGate`, `WriteRules`, `ScimMembersPatch`, `WriteStats`, `OperatorRules`, and the new `FreezeMetrics` and `FreezeReadiness` | `common`, `state` |
| `routing` | `PublicRoutes`, `Routing`, `Markers`, `ForwardedParser`, `TrustedProxies`, `ExtensionPaths`, `RequestHold`, `CutoverCheck`, `CutoverRun`, and the new `Cutover`, `ForcedCutover`, `RoutingReadiness` and `RoutingMetrics` | `common`, `state`, `queue`, `freeze` |
| `ingestion` | `Ingestion`, `InMemorySequencer`, `CaptureMonitor`, `NodeReports`, and the new `IngestionMetrics` | `common`, `state`, `queue`, `freeze`, `routing` |
| the root package | `ManagementRoutes`, `Preflight`, `StatusResponse`, `Advice`, `StateBeans`, `LifecycleRecorder`, `ProxyMetrics` | every package |

`ProxyReadiness` is gone; its three parts are `StateReadiness`, `RoutingReadiness` and `FreezeReadiness`.

### Restructurings

Each keeps the behaviour, and each is made in the one package before the move (`D-297`):

- `ProxyCounters`, an interface of the eight methods that the capabilities call on `ProxyMetrics`: `received`, `receivedParked`, `attempt`, `replicated`, `held`, `writeRefused`, `writeUnknown` and `slotUsed`; `ProxyMetrics` implements it, and `WriteGate`, `RequestHold`, `Deliverer` and `Ingestion` inject the interface; T-274 built it, and T-281 replaces it with the metrics per package below (`D-293`).
- `CaptureRounds`, an interface with `firstRoundDone()`; `CaptureMonitor` implements it, and `WriteGate` injects the interface; T-274 built it, and T-283 replaces it with the first round in the state below (`D-294`).
- The nested records move out and become top-level, with the same components, so the status JSON does not change (`D-294`):
  - `CaptureMonitor.Observed` becomes `ObservedCapture` in `common`;
  - `Advice.Blocker` becomes `Blocker` in `common`;
  - `StatusResponse.Cutover` and `StatusResponse.ForcedCutover` become `Cutover` and `ForcedCutover` in `routing`.
- `ProxyReadiness` splits into three `@Readiness` beans (`D-295`):
  - `StateReadiness`, named "state read": the state file is read;
  - `RoutingReadiness`, named "public routes serving": the public routes serve;
  - `CaptureReadiness`, named "first capture reports in": the capture state is in the state file, or each cluster has answered or failed its first capture report; T-275 built it with a `TODO` to require the first round also with a state file, and T-283 replaces it with `FreezeReadiness` below and drops the `TODO`.

### The first round of capture reports in the state

`CaptureMonitor` tells the state store when every cluster has answered or failed its first capture report and the adoption that followed has run, and the freeze and its readiness read it from the state (`D-294`, `D-295`):

- `StateStore.State` gains the component `captureRoundDone`, which is `false` at each start and is never written to the state file, so a restart waits for a new round, as today; a constructor without it keeps the callers that build a `State` unchanged, and each `with…` method carries it over.
- `State.captureDecided()` is `capture != null || captureRoundDone`: the proxy knows whether to freeze, either from the state file or from the round; after a round that adopted nothing, such as a sleeping `BLUE` before `GREEN` exists, `capture` stays `null` and the freeze does not hold (`R-PRX-100`).
- `StateStore.captureRoundDone()` sets it in memory, without a write to the file, and only once; `FileStateStore` and `InMemoryStateStore` implement it under their lock.
- `CaptureMonitor` keeps its flag per cluster and calls `captureRoundDone()` on the store when the last cluster's first report and its adoption have completed, on a worker thread like the adoption, as the store's lock may wait for a write of the file; `firstRoundDone()` becomes private.
- `WriteGate` reads one snapshot, `State state = modes.current()`, and decides `recording = state.capture() == RECORDING || !state.captureDecided()`; reading the capture state and the round from one snapshot also ends a narrow window of today's two reads, in which an adoption of `RECORDING` between them let a write through as if no cluster recorded.
- `FreezeReadiness` in `freeze`, named "write freeze decided", is ready when the state is read and `captureDecided()`; it replaces `CaptureReadiness`, and the status of `/q/health/ready` stays the same.
- `CaptureRounds` is gone, so `common` holds no interface that stands for another package.

### Metrics per package

`ProxyMetrics` splits into one `@Startup` `@ApplicationScoped` class per package that registers the package's meters at start; the classes that count inject their own package's class, and `ProxyCounters` is gone (`D-293`):

| Class | Meters | Counted by |
|---|---|---|
| `state.StateMetrics` | `switchyard.mode`, `switchyard.capture.desired` | none, gauges only |
| `ingestion.IngestionMetrics` | `switchyard.cluster.ready`, `switchyard.cluster.capture` | none, gauges only |
| `queue.QueueMetrics` | `switchyard.queue.*`, `switchyard.delivery.*`, `switchyard.replication.lag`, `switchyard.spill.*`, `switchyard.parked.*`, `switchyard.behind.spill.items` | `Ingestion` (`received`, `receivedParked`), `Deliverer` (`attempt`, `replicated`, `slotUsed`) |
| `routing.RoutingMetrics` | `switchyard.hold.requests` | `RequestHold` (`held`) |
| `freeze.FreezeMetrics` | `switchyard.writes.refused`, `switchyard.writes.unknown` | `WriteGate` (`writeRefused`, `writeUnknown`) |
| `ProxyMetrics`, in the root package | `switchyard.build.info` | none |

- Each class keeps the names, tags, units, descriptions and buckets of today's meter, and the package-private constructors that the tests use to pass a registry and fakes.
- The meter names stay constants of their class; the check of the rendered names, which covers the queue's meters, moves to `QueueMetricsTest`, as building `IngestionMetrics` from the root package would need a public constructor only for tests.
- There is no common base class and no shared helper: what the classes share is the registry and the tag `target.name()`, which a base class would not shorten.
- `cluster.ready` goes with `cluster.capture` to `ingestion`, as `CaptureMonitor` decides both and `ReadinessMonitor` in `common` only holds the flag.
- `queue.received` stays with the queue's meters, as its name and its outcomes (`accepted`, `rejected`, `parked`) are the queue's; `Ingestion` may import `queue`.

### The move

- One commit moves the classes with `git mv`, changes their package lines and adds their imports, and changes nothing else but the visibility the compiler asks for, so git follows each file's history (`D-297`).
- A type that another package uses becomes `public`, and so do the members that another package's main code uses.
  A member that only a test of another package reads stays package-private, and the test moves to that member's package when its subject allows; otherwise the member becomes `public` and the task's report lists it.
- The loggers keep `Logger.getLogger(<class>.class)`, so each category follows its class (`R-DEV-30`).
- Nothing else changes with the package: the tracer's scope is the string `org.keycloak.switchyard.proxy`, the metrics' names are strings, the resources name no class, and Quarkus discovers the beans from the module's index.

## Tests

- Each test class moves to the package of the capability whose class or requirement it verifies, `@QuarkusTest` classes included (`D-296`):

| Package | Test classes |
|---|---|
| `common` | `BearerCallerTest`, `ConfigTest`, `ConnectionLifetimeTest`, `KeycloakPathTest`, `RateLimitedLogTest`, `ReadinessTest`, `TracingTest` |
| `state` | `FileStateStoreTest`, `StateFileTest` |
| `queue` | `BehindSpillTest`, `DeliveryTest`, `EventStoreEquivalenceTest`, `EventStoreScalingTest`, `FailedClearTest`, `InMemoryEventStoreReference`, `InMemoryEventStoreTest`, `ParkedKeyResyncTest`, `PurgeTest`, `SegmentFilesTest`, `ShutdownReportTest`, `SpillStartTest`, `SpillTest` |
| `freeze` | `BuiltInRulesTest`, `RulesReloadNotSetTest`, `RulesReloadTest`, `ScimMembersPatchTest`, `StatusWritesTest`, `WriteGateTest`, `WriteRulesTest` |
| `routing` | `CutoverTest`, `ForwardedHeadersTest`, `ForwardedParserTest`, `HoldTest`, `MarkerTest`, `RequestHoldTest`, `RoutingTest`, `TrustedProxiesTest`, `XForwardedRoutingTest` |
| `ingestion` | `CaptureAdoptionTest`, `CaptureMonitorTest`, `IngestionTest`, `NodeReportsTest` |
| the root package | `AdviceTest`, `LifecycleTest`, `ManagementLogTest`, `ManagementMetricsTest`, `PreflightTest`, `ProxyMetricsTest`, `ReferencePageTest`, `SecretTest`, `StatusPageSecretTest`, `StatusPageTest`, `StatusTest`, and the support `FakeCluster`, `Refusals`, `SpanExporterProducer` and `TestBodies` |

- The test support in the root package becomes `public` where a test of another package uses it.
- With the metrics per package, `ProxyMetricsTest` splits by class: `StateMetricsTest`, `IngestionMetricsTest`, and `QueueMetricsTest`, while `RequestHoldTest` and `WriteGateTest` keep testing the hold's and the freeze's counters; `ProxyMetricsTest` keeps the build info, and `QueueMetricsTest` takes the check of the rendered names.
  Each test keeps its assertions; only the class it constructs and the setup that passes the class's own fakes change.
  `ProxyMetricsTest.create(...)`, which `IngestionTest`, `DeliveryTest` and `RequestHoldTest` use, becomes `QueueMetricsTest.create(...)` and a `RoutingMetrics` built in `RequestHoldTest`.
- `ArchitectureTest`, new in the root test package, imports the main classes with ArchUnit and holds these rules, each with a message that points to the code map's section on the proxy's packages (`R-DEV-25`):
  - every class sits in one of the packages of the table;
  - `common` imports no other package of the proxy;
  - no capability package imports the root package;
  - each capability package imports only the capability packages of the table;
  - the capability packages are free of cycles;
  - a test class named after a main class, such as `WriteGateTest`, sits in that class's package (`R-DEV-27`).
- After T-282, T-285 replaces the first five of these rules with one `layeredArchitecture()` rule (`D-292`):
  - the layers `Common`, `State`, `Queue`, `Freeze`, `Routing`, `Ingestion` and `Root`, each a package of the table;
  - each layer may only be accessed by the layers that the table allows to import it, and `Root` by no layer;
  - `ensureAllClassesAreContainedInArchitecture()` for the rule that every class sits in one of the packages;
  - the order of the layers rules out a cycle, so the separate cycle check goes;
  - the message names the importing and the imported class, and its `because` points to the code map, as before;
  - the rule of the tests' packages stays as it is.
- No test changes its assertions; the `@QuarkusTest` classes in the subpackages start the same application.
- With the first round in the state: `CaptureAdoptionTest` keeps verifying the freeze and the readiness before and after the round (`R-PRX-100`); `FileStateStoreTest` gains one test that the round is kept across the store's changes, such as a change of mode, and is `false` again after the file is read anew.
  The window of the two reads is not reproducible in a test; one snapshot ends it by construction, and the review of `WriteGate` checks that it reads the state once.
- Expected test count: the 578 of the proxy module plus the rules of `ArchitectureTest`; after the metrics split 584, after the first round in the state 585, and after the layered rule 581, which the test runtime keeps.

## The test runtime

After T-285, the tests' runtime is shortened in three steps, each without a change of an assertion (`R-TST-18` … `R-TST-20`).
Each step reports the runtime of the proxy's tests, or of the end-to-end tests, before and after.

### Shared test profiles

These profiles have the same overrides but the ports of their fake clusters, and merge into one profile each (`R-TST-18`, `D-298`):

| Profile kept | Merged into it | What aligns |
|---|---|---|
| `ManagementLogTest.Profile` | `PreflightTest.Profile` | `PreflightTest`'s fake clusters move from ports 19111/19112 to 19097/19098 |
| `PurgeTest.Profile` | `FailedClearTest.Profile` | `FailedClearTest`'s fake cluster moves from port 19121 to 19093 |
| `XForwardedRoutingTest.Profile` | `ForwardedHeadersTest.Xforwarded` | nothing; the two set only `switchyard.proxy-headers=xforwarded` |

- The kept profile stays in its class, and the other class names it in `@TestProfile`; a profile used by classes of two packages, like `HoldTest.Profile` today, is `public`.
- Quarkus starts one application for the classes of a profile and keeps it across them, so the second class starts in the state that the first left: the queue, the mode, the capture state and the node reports.
  A class that needs a clean state already resets it in its `@BeforeEach` or `@AfterAll`; where it does not, the merge adds the reset that the class's tests assume, through the same management endpoints the tests call, or the merge is dropped and the step reports why.
- `MarkerTest.Own` is empty, as its test sets the desired capture state that others expect to be unknown; it stays, unless a management endpoint resets that state to unknown, which T-286 checks.
- The profiles that differ in a setting stay apart: `LifecycleTest`, `StateFileTest`, `CaptureAdoptionTest`, `CaptureMonitorTest` and its backoff, `CutoverTest` with `GREEN`, `HoldTest` with the hold and OpenTelemetry, `StatusPageTest`, `StatusPageSecretTest`, `ConnectionLifetimeTest`, and `RulesReloadTest`, `StatusWritesTest` and `WriteGateTest`, which each write a rules file of their own.
- Expected: 16 profiles instead of 19, about 4 seconds less for the proxy's tests; the proxy's test count stays 581.

### The version of another release

`PreflightIT.anExtensionOfAnotherReleaseRefusesAWakeAndShowsAsAnErrorInThePreflight` goes, and each part of what it checked has a test in its module (`R-TST-19`, `D-299`):

| Part of the chain | Test |
|---|---|
| The extension's build writes its version into `switchyard.properties`, and `Switchyard.VERSION` reads it (`R-STA-9`) | new: an extension test that `Switchyard.VERSION` equals the Maven project's version, which surefire passes as a system property |
| The node report carries that version in its facts | new: an extension test of the facts that `NodeReporter` builds; if building them needs a `KeycloakSessionFactory`, the versions part becomes a package-private static method that the test calls, without a change of behaviour |
| A node report of another version refuses a wake and a cutover with `409`, naming both versions (`R-STA-10`) | `PreflightTest.aVersionMismatchRefusesAWakeAndACutoverNamingBothVersions`, unchanged |
| A stopped node's report goes, and the wake passes again | `NodeReportsTest.nodeIsSilentAfterTwoRefreshIntervals` and `PreflightTest`'s case of a stopped node, unchanged |

- `SwitchyardEnvironment.startBlueNodeWithExtensionVersion`, `stopNode` and `spiJarWithVersion` go with it, as no other test uses them.
- The class Javadoc of `PreflightIT` and the verification tables of `state-and-status.md` and `preflight-and-hardening.md` no longer name the case.
- Expected: the end-to-end tests 115 → 114 and about 20 seconds shorter; the extension's tests 103 → 105.

### Two slow cases

- `SpillTest.theBatchesWhoseWriteFailedAreKeptInTheBoundedListOfFailedBatches` fails the writes of small batches through the store's `channelWrite` hook, as `aFailedWriteIsCountedAsFailedFreesItsAccountingAndReportsTheResyncBody` does, instead of storing 105 batches larger than the room of a write; its assertions stay; a trial took it from about 6.6 to 0.26 seconds (`R-TST-20`, `D-300`).
  `SpillTest`'s case before it keeps the batch too large to write.
- `HoldTest.Profile` turns off OpenTelemetry's metric export, done in `4c3c039` before this revision, with a comment to remove it with Quarkus 3.40.2 (`R-TST-20`).

## Documentation

- `docs/development/code-map.md`: the proxy's row becomes one row per package with its classes, the table of allowed imports and the rule of `R-DEV-26` in a section that the test's messages name (`R-DEV-29`); the walk-through's step 4 names `….proxy.ingestion` and `….proxy.queue`.
- The capability files' code homes (`routing-and-cutover.md`, `write-freeze.md`, `queue-and-delivery.md`, `state-and-status.md`, `ingestion-and-nodes.md`) name their packages, and `state-and-status.md` the three readiness checks instead of `ProxyReadiness`.
- `docs/operations.md`: the sample log lines of `WriteGate`, `ShutdownReport` and `Deliverer` and the advice to raise `WriteGate`'s category; `docs/reference.md`: the same advice (`R-DEV-30`).
- `docs/release-notes/0.3.0.md`: one line under Upgrading that the proxy's log categories now include the capability's package, such as `org.keycloak.switchyard.proxy.freeze.WriteGate`.
- The other citations of moved or renamed types in the specs and the code comments, found by a search for each class name of the table.
- With the metrics per package: the code map's table and its example of an interface in `common`, which names `CaptureRounds` instead of `ProxyCounters`; the verification table of `observability.md`, which names the test of each meter's class; `R-DEV-23` and `D-293` as folded into `developer-guide.md`.
- With the test runtime: the testing guide's section on the proxy's tests says that `@QuarkusTest` classes with the same overrides share a profile, and that a check of one module is tested in that module (`R-TST-18`, `R-TST-19`); `R-TST-18` … `R-TST-20` and `D-298` … `D-300` folded into `sandbox-and-tests.md`; the verification rows of `R-STA-10` in `state-and-status.md` and of `R-PRE-1` … `R-PRE-4` in `preflight-and-hardening.md`.
- With the first round in the state: the code map's table, without `CaptureRounds` and `CaptureReadiness` and with `FreezeReadiness`, and its sentence on an interface in `common`, which then names the state store as the place for a fact that two packages read; the code homes of `write-freeze.md`, `ingestion-and-nodes.md` and `state-and-status.md`; `D-294` and `D-295` as folded into `developer-guide.md`.

## Decisions

- `D-291` ArchUnit's core library with ordinary JUnit tests, not its JUnit engine.
  Why: one test-scoped dependency, and the rules run in surefire like every other test, without depending on the engine's support of JUnit 6.
  Rejected: a rule in `CheckIds.java` over the import lines, which misses references within one package's file to another through fully qualified names and has no cycle check; `archunit-junit5`, for its engine.
  Revisit: if the rules grow beyond one class.
- `D-292` The capability packages import each other in one direction: `state`, then `queue` and `freeze`, then `routing`, then `ingestion`.
  Why: it is the order the code already has once the restructurings remove the imports into the root package and the two cycles through `CaptureMonitor`; a fixed order gives a cycle check that holds.
  `ArchitectureTest` checks the order as one layered rule of ArchUnit, whose order rules out a cycle (user input, after T-282).
  Rejected: allowing each import that exists today, which keeps cycles; one package for `state` and `ingestion`, which the order makes unnecessary; one rule per kind of import and a separate cycle check, which T-278 built and which the layered rule says in one.
  Revisit: when a change needs an import against the order (`R-DEV-26`).
- `D-293` Each package registers its meters in a metrics class of its own, and its classes count through it; the root package keeps only the build info.
  Why: a contributor finds a capability's meters beside its code, a capability counts without an interface standing for the root package, and the gauges read only their own package (user input, after T-280).
  Rejected: the interface `ProxyCounters` in `common` that `ProxyMetrics` implemented, which T-274 built and which kept every meter in the root package; `ProxyMetrics` in `common`, which would import every capability for its gauges; a common abstract base class, whose shared part is the registry and one tag.
  Revisit: if a meter's name or tags need to be checked across packages beyond the rendered names of `QueueMetricsTest`.
- `D-294` The two cycles through `CaptureMonitor` and the imports of nested records of the root package end by moving the records to the package that builds them or to `common`, and by `CaptureMonitor` telling the state store when the first round of capture reports is done.
  Why: each import hangs on one record or one method; the round is a fact about the proxy's state, which the freeze reads with the capture state in one snapshot, so no interface stands for `ingestion` and the freeze cannot see a round without the adoption that ended it (user input, after T-282).
  Rejected: the interface `CaptureRounds` in `common` that `CaptureMonitor` implemented, which T-274 built and which read the round apart from the capture state; an interface for `CutoverRun.entering()`, which the record's move makes unnecessary; writing the round to the state file, which a restart must not trust.
- `D-295` The readiness splits into one check per capability, with the names of the parts of today's one name; the check of the first round of capture reports belongs to the freeze, named "write freeze decided".
  Why: SmallRye Health is ready only when every check is, so the status of `/q/health/ready` does not change, and no class of the root package needs to read three capabilities for it (user input); the freeze is the only reason the proxy waits for the round (`R-PRX-100`), so its check says why the proxy is not ready (user input, after T-282).
  Rejected: `CaptureReadiness` in `ingestion`, which T-275 built; requiring the round also with a state file, which the check's `TODO` proposed and which the freeze does not need.
  Revisit: if something other than the freeze needs the round.
- `D-296` A test class goes to the package of the capability it verifies, `@QuarkusTest` classes included; the root test package keeps the tests of the root package's classes and the support that several packages use.
  Why: a contributor finds a capability's tests beside its code, and most tests reach package-private members of their capability.
  Rejected: keeping every `@QuarkusTest` in the root package, which leaves most tests away from their code.
- `D-297` The restructurings come first, in the one package; the move follows in a commit of its own that changes only packages, imports and visibility.
  Why: each step is green on its own, and git's rename detection follows each file's history through the move.

- `D-298` Only profiles whose overrides are the same merge; the ports of their fake clusters align, and a class gains at most a reset through the management endpoints.
  Why: each profile costs a restart of Quarkus, and profiles with the same settings start the same application; a merge that needs more than ports and a reset changes what a test sets up, which risks its assertions.
  Rejected: one profile with the union of the settings, which changes the application that each test runs against; turning profiles into `@QuarkusTestResource`s, which restart Quarkus as well.
  Revisit: when a class's setting becomes the default, or when a merge would need a new reset endpoint.
- `D-299` The refusal of another release is verified by the proxy's and the extension's tests, not end to end.
  Why: the end-to-end case started a node and waited for its report to go, about 21 seconds, to check a chain whose links each module verifies faster; `OperatingIT` still checks that real nodes report the proxy's version (user input, after T-285).
  Rejected: keeping the case in the extended profile, which leaves the check out of the regular build; keeping it with a shorter refresh interval, which still starts a node.
- `D-300` A test makes a spill write fail through the store's write hook, unless the size of the batch is what it verifies.
  Why: the hook fails a write without building a batch of 16 MB, and the test of a batch too large to write keeps the size.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-DEV-23` | `ArchitectureTest`: every class in one of the packages; the review of the table |
| `R-DEV-24`, `R-DEV-25` | `ArchitectureTest`, each rule, and after T-285 the layered rule for each kind of import it refuses, shown to fail once on a temporary edit, such as an import of `ManagementRoutes` from `state`, with its message naming both classes and the code map |
| `R-DEV-26`, `R-DEV-29` | The review of `docs/development/code-map.md` |
| `R-DEV-27` | `ArchitectureTest`: a test named after a main class sits in its package; the review of the support classes |
| `R-DEV-28` | The full verify with the same tests and assertions as before the move, and the proxy's test count; `LifecycleTest` and `CaptureAdoptionTest` for the status of `/q/health/ready`; `ManagementMetricsTest` and `ProxyMetricsTest` for the metric names, also after the metrics split; `StatusTest` for the status JSON; `CaptureAdoptionTest` and `FileStateStoreTest` for the first round in the state |
| `R-DEV-30` | The review of the operations guide, the reference and the release notes; the docs job |
| `R-TST-18` | The review of the profiles; the proxy's test count unchanged; the runtime before and after |
| `R-TST-19` | The extension's new tests, each shown failing once against a temporary edit of the version; `PreflightTest` and `NodeReportsTest` unchanged |
| `R-TST-20` | `SpillTest` with its assertions unchanged; the runtime before and after |

## Risks

- The move touches every file of the proxy, so a branch that changes the proxy in parallel conflicts; no open feature does, and 017 starts after this one.
- Visibility: making members `public` widens the API inside the module only, as nothing outside the proxy depends on its classes; the review of the move's commit checks that no member became `public` for a test alone without a note.
- Quarkus injects package-private fields of a bean from generated code in the bean's package; the move keeps each injected field with its bean, so ArC needs no change, and the full verify shows it.
- Operators who raised the category of one proxy class have to rename it; the release notes say so, and no deployment of the repository sets one.
