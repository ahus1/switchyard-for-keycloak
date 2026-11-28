# 025 Proxy packages by capability

Status: draft, a collection of ideas; not reviewed.

## Goal

A contributor finds the code of a proxy capability in one package, named like its capability file, and sees from the imports which capabilities depend on which.
Today the proxy's 58 classes sit in one package, `org.keycloak.switchyard.proxy`, so the boundaries that `.spec/capabilities/` draws (`D-278`) are visible in the specs but not in the code.

Personas: the contributor, who reads one capability's file and wants its code, and the maintainer, who reviews a change against that capability.

## Scope

In scope:

- Moving the proxy's main and test classes into one package per capability: routing-and-cutover, write-freeze, queue-and-delivery, state-and-status and ingestion-and-nodes, plus the classes shared by every capability.
- The visibility changes that the move forces, and the rules for a class that two capabilities share.
- The citations of class names in the specs, the docs and the code comments.

Out of scope:

- A change of behaviour, of an option, of an endpoint or of a metric.
- Splitting `switchyard-proxy` into Maven modules.
- Packages for the extension (`switchyard-spi`), which has its own capability files.

## Ideas

- One package per capability below `org.keycloak.switchyard.proxy`, with the class assignment of the capability split as the starting point:
  - `routing`: `PublicRoutes`, `Routing`, `Mode`, `Markers`, `ForwardedParser`, `TrustedProxies`, `ExtensionPaths`, `RequestHold`, `CutoverCheck`, `CutoverRun`, `HttpClients`;
  - `freeze`: `WriteGate`, `WriteRules`, `ScimMembersPatch`, `WriteStats`;
  - `queue`: `SwitchyardEventStore`, `InMemoryEventStore`, `QueuedBatch`, `Deliverer`, `DeliveryWorker`, `FailedBatch`, `SegmentFiles`, `SpillCipher`, `SpillDirectory`, `SpillPayload`, `SpillCorruptException`, `ShutdownReport`, `TargetStats`;
  - `state`: `StateStore`, `FileStateStore`, `InMemoryStateStore`, `StateBeans`, `Timeline`, `LifecycleRecorder`, `StatusResponse`, `StatusCode`, `Advice`, `ClusterVersions`, `ProxyReadiness`;
  - `ingestion`: `Ingestion`, `Sequencer`, `InMemorySequencer`, `ReadinessMonitor`, `CaptureMonitor`, `NodeReports`, `CacheClusterSummary`;
  - the rest stays where every capability reaches it: `Preflight`, `ProxyMetrics`, `Tracing`, `SwitchyardConfig`, `UnknownOptions`, `RateLimitedLog`, `BearerAuth`, `BearerCaller`, `ManagementRoutes`.
- A class that two capabilities share, such as `KeycloakPath`, `OperatorRules` and `ParkedKeyResync`, goes to the package of the capability that owns its rule; the other capability imports it, and the dependency is listed in the plan.
- `InMemoryEventStore` implements the ingestion rules (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-82` to `R-PRX-84`) inside the queue, so it stays in `queue`, and `ingestion` reaches it through `SwitchyardEventStore`; whether the rules move out of it belongs to a separate decision.
- A type that crosses a package becomes `public` and its members that the other package uses `public` or `protected`; the plan lists them, and a member that only a test reads stays package-private with the test in the same package.
- Each test class moves into the package of the class it tests, so package-private tests keep working; integration tests (`*IT`) and the shared test support stay where they are, unless a move is needed to see a type.
- A check, such as an ArchUnit test or a rule in `CheckIds`, fails when a package imports another in a way that the plan does not allow, so the split does not erode.
- The citations of class names in the capability files, the plans, the developer guide's code map and the docs move with the classes; `docs/development/code-map.md` shows the packages.
- The move is a refactoring only: the unit tests and the integration tests pass unchanged except for imports and package names, and the proxy's behaviour, options and metrics stay as they are.

## Open questions

- Is one package per capability the right grain, or do `state` and `ingestion` belong together, as they share `CaptureMonitor` and `NodeReports`?
- Do the shared classes (`KeycloakPath`, `OperatorRules`, `ParkedKeyResync`) get a package of their own, such as `common`, instead of an owner?
- Which of Quarkus' bean discovery, the reflection configuration and the metrics' names depend on the package of a class, and do they need a change?
- Is the architecture check worth its dependency, or does a rule in `CheckIds` serve as well?
- Does the move wait until the open specs that touch the proxy, such as [024](../024-security-review/spec.md), are done, so that they do not conflict?
