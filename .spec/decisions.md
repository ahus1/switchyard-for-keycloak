# Decision log

Cross-feature decisions (`D-*`), deviations (`DV-*`) and constitution amendments.
Each entry names its source; details stay in the source document.

## Decisions

| ID | Decision | Source |
|---|---|---|
| `D-1` | Milestone 1 supports Keycloak 26.6.x to 26.8.x, tested as 26.6.4 ↔ 26.8.2; the SPI compiles against 26.6.4. | [001 plan](specs/001-walking-skeleton/plan.md#versions) |
| `D-2` | Group ID and base package `org.keycloak.switchyard`; Apache-2.0 with SPDX headers. | [001 plan](specs/001-walking-skeleton/plan.md#coordinates-and-layout) |
| `D-3` | A non-production module `switchyard-e2e` holds the shared test environment, container tests and the sandbox launcher. | [001 plan](specs/001-walking-skeleton/plan.md#coordinates-and-layout) |
| `D-4` | The Maven Enforcer guards the dependency boundary of `switchyard-common`. | [001 plan](specs/001-walking-skeleton/plan.md#switchyard-common) |
| `D-5` | Keycloak commits before it writes the response (verified in `CloseSessionFilter`). | [001 plan](specs/001-walking-skeleton/plan.md#capture) |
| `D-6` | User locks are 1024 single-permit semaphores, acquired in index order. | [001 plan](specs/001-walking-skeleton/plan.md#user-locks) |
| `D-7` | Verified: replicated user sessions are written through `UserSessionPersisterProvider` to keep their start time. | [001 plan](specs/001-walking-skeleton/plan.md#apply) |
| `D-8` | The in-memory store schedules per user by blocking the users of in-flight and skipped entries. | [001 plan](specs/001-walking-skeleton/plan.md#state-seams-c-12-r-cfg-5) |
| `D-9` | Markers: cookie suffix `~sy-old`/`~sy-new`, code prefix `sy-old~`/`sy-new~`. | [001 plan](specs/001-walking-skeleton/plan.md#routing) |
| `D-10` | Tests and sandbox run the proxy as a container on the private network. | [001 plan](specs/001-walking-skeleton/plan.md#switchyard-e2e) |
| `D-11` | Tests shift the Keycloak clock with the test framework's time offset provider instead of waiting, which keeps runs fast and makes time gaps explicit; the rest of the framework is not used, because it runs one server or one cluster on one database per test. | [001 plan](specs/001-walking-skeleton/plan.md#switchyard-e2e) |
| `D-12` | Container tests share one environment per test JVM with one realm and per-test users; only the end-to-end scenario gets a fresh `NEW`; Keycloak runs from prebuilt images. | [001 plan](specs/001-walking-skeleton/plan.md#switchyard-e2e) |
| `D-13` | Milestone 2 handles a batch that Keycloak could not send to the proxy with a manual resync per user or session, triggered by an admin from the SPI's error log on the cluster that logged it, and accepted by the proxy only while that cluster is active in a steady mode. Why: dispatch fails open, so this loss is expected; items are snapshots, so sending the current state is idempotent and replays nothing stale; healing only works in the original direction, because after a switch the other cluster may have newer writes. Other losses are covered elsewhere: delivery from the proxy to a cluster is retried from the proxy's queue, and a proxy restart is covered by the JDBC event store (`CA-1`). Alternatives: a full reset by re-cloning the standby (already possible, but expensive, and impossible towards `OLD` after `NEW` has migrated the schema); replaying the original batch from a transactional outbox in Keycloak's database (an extra write per login, and a late replay can overwrite newer state); automatic reconciliation by comparing the clusters (expensive, and the schemas differ across versions). Revisit if losses become frequent enough that scraping logs is impractical, or if the resync needs to run in a draining mode. | [001 spec](specs/001-walking-skeleton/spec.md#scope), user decision during T-18 |

## Deviations

| ID | Deviation | Source |
|---|---|---|
| `DV-1` | Approved exception to "no deprecated APIs": the SPI reads and writes the client session timestamp with `AuthenticatedClientSessionModel.getTimestamp`/`setTimestamp`, which are deprecated for removal without replacement. Why: the target keeps the same client session state as the source. Revisit when Keycloak removes them; until then the timestamp is replicated. | [001 plan](specs/001-walking-skeleton/plan.md#apply) |

## Constitution amendments

| ID | Amendment | Source |
|---|---|---|
| `CA-1` | The JDBC event store (`C-12`) moves from Milestone 2 to Milestone 3. Why: only a proxy restart loses the in-memory queue, which matters with the rolling updates of Milestone 3, and users can try the concepts without it. Revisit if Milestone 2 starts to depend on the proxy's `seqId` surviving a restart. Affects `C-12`, the 001 spec (out of scope lists, `L-4`) and plan (`D-8`), and the PRFAQ. | User decision during T-12 |
