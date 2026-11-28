# 025 Proxy packages by capability: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the restructurings in the one package first, then the move, then the check, the docs and the closing review (`D-297`).
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
No task changes a test's assertions; a test that fails after a task shows a change of behaviour, which is a stop with a report.
The tasks run one after another, as each changes most of the proxy's files; T-274 … T-276 may go to a Sonnet sub-agent, and T-277 runs in the main loop, as its commit must hold only the move.

## Handover

The tasks are approved.
T-274 is done: `ProxyCounters` and `CaptureRounds` stand between the capabilities and the root package, and the four records are top-level; `StatusCode`'s Javadoc links `Advice` and `Preflight` by their full names, so the move needs no import from `common` into the root package.
T-275 is done: `StateReadiness`, `RoutingReadiness` and `CaptureReadiness` replace `ProxyReadiness`, and `/q/health/ready` lists them beside SmallRye's own shutdown check.
T-276 is done: `jdeps` on the compiled classes finds no reference that the planned imports forbid; three Javadoc links that would have needed one became `{@code}` or a full name, which the task commits beside its handover.
T-277 is done: the move is one commit of 101 renames, and its message lists the members made `public` for tests alone; besides package lines, imports and modifiers, only `WriteGateTest`'s log category string follows `WriteGate`.
The new order of the test classes showed that `StatusTest` left its stopped stub ready for the next test class; a commit before the move waits in its `@AfterAll` until the proxy sees `BLUE` not ready, without changing an assertion.
T-278 is done: `ArchitectureTest` holds the six rules, and the code map has the section on the proxy's packages that their messages name; temporary classes made each rule fail once, with the importing and the imported class in its message.
T-279 is done: the operations guide and the reference name the new log categories, the release notes' Upgrading section has its line, and the code homes of the capability files, `configuration.md` included, name their packages; the accepted specs keep the names of their time.
T-280 is done: `R-DEV-23` … `R-DEV-30` and their decisions `D-291` … `D-297` are folded into the developer guide's capability file, under the requirements they shaped, so the decision log needs no row; the roadmap lists the feature as done, and the testing page says where the proxy's tests sit and why a test that starts a ready fake cluster waits in its `@AfterAll`.
After T-280, the maintainer asked for one metrics class per package instead of `ProxyCounters`; the spec, the plan and `D-293` are revised, and T-281 and T-282 implement and review it.
The maintainer approved the revision.
T-281 is done: five metrics classes, one per package, register their meters, `ProxyMetrics` keeps the build info, and `ProxyCounters` is gone; the check of the rendered names moved to `QueueMetricsTest`, as the plan now says; the full verify took 6:06 with 584 proxy tests.
T-282 is done: the code map lists each metrics class in its package and names `CaptureRounds` as the example of an interface in `common`, the verification table of `observability.md` names each meter class's test, and `R-DEV-23` and `D-293` in the developer guide follow the revision; no living document names `ProxyCounters`, and the release notes need no line, as the metric names do not change.
After T-282, the maintainer asked that `CaptureMonitor` tell the state store when the first round of capture reports is done and that the freeze own its readiness check; the spec, the plan, `D-294` and `D-295` are revised, and T-283 and T-284 implement and review it.
With it, the maintainer agreed to one layered rule in `ArchitectureTest`; the plan and `D-292` say so, and T-285 builds it before T-284.
The maintainer approved the second revision.
T-283 is done: `CaptureMonitor` tells the state store once every cluster has reported, the store keeps the flag in memory only, `WriteGate` decides from one snapshot of the state, and `FreezeReadiness` in `freeze` replaces `CaptureReadiness`; `/q/health/ready` lists "write freeze decided", and the full verify took 6:06 with 585 proxy tests.
T-285 is done: one `layeredArchitecture()` rule with `ensureAllClassesAreContainedInArchitecture()` replaces the rules of the packages, the imports and the cycles; temporary classes showed it failing once for an import into the root package, from `common`, against the order and for a class outside the packages, each message naming both classes and the code map; the full verify took 6:15 with 581 proxy tests.
After T-285, the maintainer asked to shorten the tests' runtime within this feature: the merge of the test profiles, the end-to-end case of another release moved to the proxy's and the extension's tests, and the slow case of `SpillTest`; the spec gains `R-TST-18` … `R-TST-20`, the plan its section on the test runtime with `D-298` … `D-300`, and T-286 … T-288 implement it before T-284.
Before the revision, `4c3c039` turned off OpenTelemetry's metric export in `HoldTest.Profile`, which took 5 seconds off the stop of its application (quarkusio/quarkus#56352).
The maintainer approved the third revision.
T-286 is done: three merges, 16 profiles instead of 19, the proxy's 581 tests in 1:15 instead of 1:26 for the module; `PreflightTest`'s `reset()` waits until a readiness poll has read the stubs' version, through the injected `ClusterVersions` as its other waits use beans, since after `ManagementLogTest` the version that test left raced the first request; `MarkerTest.Own` stays, as no management endpoint resets the desired capture state to unknown.
T-287 is done: `NodeReporterTest` and `SwitchyardTest` failed once each against a temporary version 0.0.1, then passed; the extension has 105 tests, and the end-to-end suite 114 in 3:56 instead of 4:30, `PreflightIT` in 3.4 s instead of 24.7 s.
T-288 is done: the case takes 0.25 s instead of about 6.6 s, its assertions unchanged.
One full verify covered T-286 … T-288: green in 5:25.
T-284 is done: the code map describes the layered rule and the state store as the place for a fact that two packages read, the code homes of the freeze, the ingestion and the state name `FreezeReadiness`, the developer guide carries `D-292` and `D-294` as built, and the testing guide and `sandbox-and-tests.md` carry `R-TST-18` … `R-TST-20` with `D-298` … `D-300`; the release notes need no line, as the changes are to the code's structure and the tests; the full verify took 5:25 against the 6:15 of T-285.
The maintainer accepted the feature.
Next: none.
Open questions: none.

## Tasks

- [x] **T-274 The interfaces and the moved records, in the one package.**
  `ProxyCounters` with the eight counting methods, implemented by `ProxyMetrics` and injected by `WriteGate`, `RequestHold`, `Deliverer` and `Ingestion` (`D-293`); `CaptureRounds` with `firstRoundDone()`, implemented by `CaptureMonitor` and injected by `WriteGate`; the top-level records `ObservedCapture`, `Blocker`, `Cutover` and `ForcedCutover` instead of `CaptureMonitor.Observed`, `Advice.Blocker`, `StatusResponse.Cutover` and `StatusResponse.ForcedCutover` (`D-294`).
  Done when: no capability class of the plan's table refers to `ProxyMetrics` or to a nested type of `Advice`, `StatusResponse` or `CaptureMonitor` other than its own, `StatusTest` passes unchanged, and the full verify is green.

- [x] **T-275 The readiness split.**
  `StateReadiness`, `RoutingReadiness` and `CaptureReadiness` as three `@Readiness` beans with the plan's names instead of `ProxyReadiness`, `CaptureReadiness` with its `TODO` (`D-295`); the docs and the capability files that name `ProxyReadiness`.
  Done when: `LifecycleTest`, `CaptureAdoptionTest` and `ReadinessTest` pass unchanged, `/q/health/ready` lists the three checks, and the full verify is green.

- [x] **T-276 The import check of the planned packages, before the move.**
  A throwaway script under `dev/.generated/` that maps each main class to its package of the plan's table and reports each reference that the plan's allowed imports forbid, including references through fully qualified names and within one file.
  Prerequisites: T-274, T-275.
  Done when: the script reports no forbidden reference, or the task stops with the remaining ones; nothing is committed but the tasks' handover.

- [x] **T-277 The move.**
  `git mv` of each main and test class to its package of the plan's tables, the package lines, the imports, and the visibility the compiler asks for, as the plan's section on the move says; nothing else (`D-296`, `D-297`, `R-DEV-23`, `R-DEV-27`, `R-DEV-28`, `R-DEV-30`).
  Prerequisites: T-276.
  Done when: `git show --stat -M` lists each moved file as a rename, the commit changes no line but package lines, imports and modifiers, its message lists each member that became `public` for a test alone, the proxy's test count is unchanged, and the full verify is green.

- [x] **T-278 `ArchitectureTest`.**
  ArchUnit 1.5.1 in the root POM's properties and the proxy's test scope (`D-291`); `ArchitectureTest` with the plan's six rules and messages that name the code map's section (`R-DEV-24`, `R-DEV-25`, `R-DEV-27`, `D-292`); the code map's section on the proxy's packages, with the table, the allowed imports and the rule to ask before working around a refused import (`R-DEV-26`, `R-DEV-29`).
  Prerequisites: T-277.
  Done when: each rule is shown failing once on a temporary edit, reported with its message and then reverted, and the full verify is green.

- [x] **T-279 The docs of the new packages.**
  The log categories in the operations guide and the reference, the release notes' Upgrading line (`R-DEV-30`); the code homes of the capability files; the citations of moved or renamed classes in the specs and the code comments, from a search for each class name of the plan's table.
  Prerequisites: T-277.
  Done when: no living document names a proxy class by its old category or a removed type, and `dev/ci.sh docs lint` passes.

- [x] **T-280 Closing review.**
  `R-DEV-23` … `R-DEV-30` and their decisions folded into `developer-guide.md` and `decisions.md`; the review of the living documents against the feature's commits, including `AGENTS.md`, `CONTRIBUTING.md` and the developer guide.
  Prerequisites: T-274 … T-279.
  Done when: `dev/ci.sh docs lint` passes, and the spec, plan and tasks are accepted with all tasks done.

- [x] **T-281 The metrics per package.**
  `StateMetrics`, `IngestionMetrics`, `QueueMetrics`, `RoutingMetrics` and `FreezeMetrics` with the meters of the plan's table, each with the names, tags, units, descriptions and buckets of today's meter; `ProxyMetrics` keeps the build info; `Ingestion`, `Deliverer`, `RequestHold` and `WriteGate` inject their package's class, and `ProxyCounters` is gone (`D-293`).
  `ProxyMetricsTest` splits into `StateMetricsTest`, `IngestionMetricsTest` and `QueueMetricsTest` as the plan's tests say, without a change of an assertion; `ProxyMetricsTest` keeps the build info, and the check of the rendered names, which covers the queue's meters, moves to `QueueMetricsTest`.
  Prerequisites: T-280.
  Done when: no main class refers to `ProxyCounters`, `ArchitectureTest` passes unchanged, `ManagementMetricsTest` passes unchanged, the proxy's test count is the 584 of T-278, and the full verify is green.

- [x] **T-282 Closing review of the revision.**
  The code map's table and its example of an interface in `common`; the verification table of `observability.md`; `R-DEV-23` and `D-293` as folded into `developer-guide.md`; a search for `ProxyCounters` and `ProxyMetrics` in the living documents.
  Prerequisites: T-281.
  Done when: no living document names `ProxyCounters`, `dev/ci.sh docs lint` passes, and the spec, plan and tasks are done and awaiting acceptance.

- [x] **T-283 The first round of capture reports in the state.**
  `State.captureRoundDone`, never written to the state file, with `captureDecided()`, and `StateStore.captureRoundDone()` in `FileStateStore` and `InMemoryStateStore`; `CaptureMonitor` calling it on a worker thread once the round and its adoption are done; `WriteGate` deciding from one snapshot of the state; `FreezeReadiness` named "write freeze decided" instead of `CaptureReadiness`; `CaptureRounds` gone (`D-294`, `D-295`).
  `FileStateStoreTest` gains the test of the plan's tests.
  Prerequisites: T-282.
  Done when: no class refers to `CaptureRounds` or `CaptureReadiness`, `CaptureAdoptionTest`, `LifecycleTest` and `ArchitectureTest` pass unchanged, `/q/health/ready` lists "write freeze decided", the proxy's test count is 585, and the full verify is green.

- [x] **T-285 The layered rule.**
  `ArchitectureTest` with one `layeredArchitecture()` rule instead of the rules of the packages, the imports and the cycles, as the plan's tests say; the rule of the tests' packages unchanged (`D-292`).
  Prerequisites: T-283.
  Done when: the layered rule is shown failing once on a temporary edit for each kind of import it refuses, an import into the root package, an import from `common`, an import against the order and a class outside the packages, each reported with its message and then reverted, the proxy's test count is 581, and the full verify is green.

- [x] **T-286 The shared test profiles.**
  The three merges of the plan's table, with the ports aligned and the resets that the plan allows; `MarkerTest.Own` checked against the management endpoints (`R-TST-18`, `D-298`).
  May go to a Sonnet sub-agent.
  Prerequisites: T-285.
  Done when: the proxy has 16 test profiles, or the task reports each merge it dropped and why, no assertion changed, the proxy's test count is 581, the runtime of the proxy's tests is reported before and after, and the full verify is green.

- [x] **T-287 The version of another release below the end-to-end tests.**
  The two extension tests of the plan's table, the system property in the extension's surefire configuration, and a package-private static method in `NodeReporter` only if the facts cannot be built without Keycloak; `PreflightIT`'s case and the environment's methods that only it uses removed; `PreflightIT`'s Javadoc and the verification rows of `R-STA-10` and `R-PRE-1` … `R-PRE-4` (`R-TST-19`, `D-299`).
  Prerequisites: T-285.
  Done when: each new test is shown failing once against a temporary edit of the version, reported and then reverted, the extension has 105 tests and the end-to-end suite 114, their runtime is reported before and after, and the full verify is green.

- [x] **T-288 The failed writes of `SpillTest` through the write hook.**
  `theBatchesWhoseWriteFailedAreKeptInTheBoundedListOfFailedBatches` with small batches and a failing `channelWrite`, its assertions unchanged (`R-TST-20`, `D-300`).
  Prerequisites: T-285.
  Done when: the case takes less than a second, `SpillTest` passes, and the full verify is green.

- [x] **T-284 Closing review of the second and third revisions.**
  The documents of the plan's documentation for the first round in the state, and the code map's and the developer guide's descriptions of `ArchitectureTest`'s rules; a search for `CaptureRounds`, `CaptureReadiness` and "first capture reports in" in the living documents.
  For the test runtime: the testing guide, `R-TST-18` … `R-TST-20` and `D-298` … `D-300` folded into `sandbox-and-tests.md`, and the full verify's runtime against the 6:15 of T-285.
  Prerequisites: T-283, T-285, T-286, T-287, T-288.
  Done when: no living document names `CaptureRounds` or `CaptureReadiness`, `dev/ci.sh docs lint` passes, and the spec, plan and tasks are done and awaiting acceptance.
