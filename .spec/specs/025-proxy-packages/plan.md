# 025 Proxy packages by capability: technical plan

Status: done, awaiting acceptance.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-291` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

After T-280, the maintainer asked for one metrics class per package instead of `ProxyCounters` (user input); the spec's ideas for the plan and `R-DEV-23` say so, and `D-293` changes with them.
The ID stays, as neither the decision nor the feature was accepted or pushed.

## Versions

- ArchUnit `com.tngtech.archunit:archunit` 1.5.1, the latest release, in the test scope of `switchyard-proxy`, with its version as the property `archunit.version` in the root POM (`D-291`).
  It ships in nothing, so the distribution's notices and SBOMs do not change.

## switchyard-proxy

### Packages

The packages below `org.keycloak.switchyard.proxy`, with the imports allowed between the capability packages (`D-292`):

| Package | Classes | May import |
|---|---|---|
| `common` | `KeycloakPath`, `Mode`, `StatusCode`, `QueuedBatch`, `ClusterVersions`, `CacheClusterSummary`, `Sequencer`, `ReadinessMonitor`, `HttpClients`, `SwitchyardConfig`, `UnknownOptions`, `RateLimitedLog`, `BearerAuth`, `BearerCaller`, `Tracing`, and the new `CaptureRounds`, `ObservedCapture` and `Blocker` | no package of the proxy |
| `state` | `StateStore`, `FileStateStore`, `InMemoryStateStore`, `Timeline`, and the new `StateReadiness` and `StateMetrics` | `common` |
| `queue` | `SwitchyardEventStore`, `InMemoryEventStore`, `Deliverer`, `DeliveryWorker`, `FailedBatch`, `SegmentFiles`, `SpillCipher`, `SpillDirectory`, `SpillPayload`, `SpillCorruptException`, `ShutdownReport`, `TargetStats`, `ParkedKeyResync`, and the new `QueueMetrics` | `common`, `state` |
| `freeze` | `WriteGate`, `WriteRules`, `ScimMembersPatch`, `WriteStats`, `OperatorRules`, and the new `FreezeMetrics` | `common`, `state` |
| `routing` | `PublicRoutes`, `Routing`, `Markers`, `ForwardedParser`, `TrustedProxies`, `ExtensionPaths`, `RequestHold`, `CutoverCheck`, `CutoverRun`, and the new `Cutover`, `ForcedCutover`, `RoutingReadiness` and `RoutingMetrics` | `common`, `state`, `queue`, `freeze` |
| `ingestion` | `Ingestion`, `InMemorySequencer`, `CaptureMonitor`, `NodeReports`, and the new `CaptureReadiness` and `IngestionMetrics` | `common`, `state`, `queue`, `freeze`, `routing` |
| the root package | `ManagementRoutes`, `Preflight`, `StatusResponse`, `Advice`, `StateBeans`, `LifecycleRecorder`, `ProxyMetrics` | every package |

`ProxyReadiness` is gone; its three parts are `StateReadiness`, `RoutingReadiness` and `CaptureReadiness`.

### Restructurings

Each keeps the behaviour, and each is made in the one package before the move (`D-297`):

- `ProxyCounters`, an interface of the eight methods that the capabilities call on `ProxyMetrics`: `received`, `receivedParked`, `attempt`, `replicated`, `held`, `writeRefused`, `writeUnknown` and `slotUsed`; `ProxyMetrics` implements it, and `WriteGate`, `RequestHold`, `Deliverer` and `Ingestion` inject the interface; T-274 built it, and T-281 replaces it with the metrics per package below (`D-293`).
- `CaptureRounds`, an interface with `firstRoundDone()`; `CaptureMonitor` implements it, and `WriteGate` injects the interface (`D-294`).
- The nested records move out and become top-level, with the same components, so the status JSON does not change (`D-294`):
  - `CaptureMonitor.Observed` becomes `ObservedCapture` in `common`;
  - `Advice.Blocker` becomes `Blocker` in `common`;
  - `StatusResponse.Cutover` and `StatusResponse.ForcedCutover` become `Cutover` and `ForcedCutover` in `routing`.
- `ProxyReadiness` splits into three `@Readiness` beans (`D-295`):
  - `StateReadiness`, named "state read": the state file is read;
  - `RoutingReadiness`, named "public routes serving": the public routes serve;
  - `CaptureReadiness`, named "first capture reports in": the capture state is in the state file, or each cluster has answered or failed its first capture report; it keeps the `TODO` to require the first round also with a state file.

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
- No test changes its assertions; the `@QuarkusTest` classes in the subpackages start the same application.
- Expected test count: the 578 of the proxy module plus the rules of `ArchitectureTest`.

## Documentation

- `docs/development/code-map.md`: the proxy's row becomes one row per package with its classes, the table of allowed imports and the rule of `R-DEV-26` in a section that the test's messages name (`R-DEV-29`); the walk-through's step 4 names `….proxy.ingestion` and `….proxy.queue`.
- The capability files' code homes (`routing-and-cutover.md`, `write-freeze.md`, `queue-and-delivery.md`, `state-and-status.md`, `ingestion-and-nodes.md`) name their packages, and `state-and-status.md` the three readiness checks instead of `ProxyReadiness`.
- `docs/operations.md`: the sample log lines of `WriteGate`, `ShutdownReport` and `Deliverer` and the advice to raise `WriteGate`'s category; `docs/reference.md`: the same advice (`R-DEV-30`).
- `docs/release-notes/0.3.0.md`: one line under Upgrading that the proxy's log categories now include the capability's package, such as `org.keycloak.switchyard.proxy.freeze.WriteGate`.
- The other citations of moved or renamed types in the specs and the code comments, found by a search for each class name of the table.
- With the metrics per package: the code map's table and its example of an interface in `common`, which names `CaptureRounds` instead of `ProxyCounters`; the verification table of `observability.md`, which names the test of each meter's class; `R-DEV-23` and `D-293` as folded into `developer-guide.md`.

## Decisions

- `D-291` ArchUnit's core library with ordinary JUnit tests, not its JUnit engine.
  Why: one test-scoped dependency, and the rules run in surefire like every other test, without depending on the engine's support of JUnit 6.
  Rejected: a rule in `CheckIds.java` over the import lines, which misses references within one package's file to another through fully qualified names and has no cycle check; `archunit-junit5`, for its engine.
  Revisit: if the rules grow beyond one class.
- `D-292` The capability packages import each other in one direction: `state`, then `queue` and `freeze`, then `routing`, then `ingestion`.
  Why: it is the order the code already has once the restructurings remove the imports into the root package and the two cycles through `CaptureMonitor`; a fixed order gives a cycle check that holds.
  Rejected: allowing each import that exists today, which keeps cycles; one package for `state` and `ingestion`, which the order makes unnecessary.
  Revisit: when a change needs an import against the order (`R-DEV-26`).
- `D-293` Each package registers its meters in a metrics class of its own, and its classes count through it; the root package keeps only the build info.
  Why: a contributor finds a capability's meters beside its code, a capability counts without an interface standing for the root package, and the gauges read only their own package (user input, after T-280).
  Rejected: the interface `ProxyCounters` in `common` that `ProxyMetrics` implemented, which T-274 built and which kept every meter in the root package; `ProxyMetrics` in `common`, which would import every capability for its gauges; a common abstract base class, whose shared part is the registry and one tag.
  Revisit: if a meter's name or tags need to be checked across packages beyond the rendered names of `QueueMetricsTest`.
- `D-294` The two cycles through `CaptureMonitor` and the imports of nested records of the root package end by moving the records to the package that builds them or to `common`, and by `CaptureRounds` in `common`.
  Why: each import hangs on one record or one method, so a move or an interface of one method ends it (user input).
  Rejected: an interface for `CutoverRun.entering()`, which the record's move makes unnecessary.
- `D-295` The readiness splits into one check per capability, with the names of the parts of today's one name.
  Why: SmallRye Health is ready only when every check is, so the status of `/q/health/ready` does not change, and no class of the root package needs to read three capabilities for it (user input).
- `D-296` A test class goes to the package of the capability it verifies, `@QuarkusTest` classes included; the root test package keeps the tests of the root package's classes and the support that several packages use.
  Why: a contributor finds a capability's tests beside its code, and most tests reach package-private members of their capability.
  Rejected: keeping every `@QuarkusTest` in the root package, which leaves most tests away from their code.
- `D-297` The restructurings come first, in the one package; the move follows in a commit of its own that changes only packages, imports and visibility.
  Why: each step is green on its own, and git's rename detection follows each file's history through the move.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-DEV-23` | `ArchitectureTest`: every class in one of the packages; the review of the table |
| `R-DEV-24`, `R-DEV-25` | `ArchitectureTest`, each rule shown to fail once on a temporary edit, such as an import of `ManagementRoutes` from `state`, with its message naming both classes and the code map |
| `R-DEV-26`, `R-DEV-29` | The review of `docs/development/code-map.md` |
| `R-DEV-27` | `ArchitectureTest`: a test named after a main class sits in its package; the review of the support classes |
| `R-DEV-28` | The full verify with the same tests and assertions as before the move, and the proxy's test count; `LifecycleTest` and `CaptureAdoptionTest` for the status of `/q/health/ready`; `ManagementMetricsTest` and `ProxyMetricsTest` for the metric names, also after the metrics split; `StatusTest` for the status JSON |
| `R-DEV-30` | The review of the operations guide, the reference and the release notes; the docs job |

## Risks

- The move touches every file of the proxy, so a branch that changes the proxy in parallel conflicts; no open feature does, and 017 starts after this one.
- Visibility: making members `public` widens the API inside the module only, as nothing outside the proxy depends on its classes; the review of the move's commit checks that no member became `public` for a test alone without a note.
- Quarkus injects package-private fields of a bean from generated code in the bean's package; the move keeps each injected field with its bean, so ArC needs no change, and the full verify shows it.
- Operators who raised the category of one proxy class have to rename it; the release notes say so, and no deployment of the repository sets one.
