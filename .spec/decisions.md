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
| `D-11` | Tests shift the Keycloak clock with the test framework's time offset provider instead of waiting; the rest of the framework is not used. | [001 plan](specs/001-walking-skeleton/plan.md#switchyard-e2e) |

## Deviations

| ID | Deviation | Source |
|---|---|---|
| `DV-1` | The client session timestamp is not replicated: `AuthenticatedClientSessionModel.getTimestamp`/`setTimestamp` are deprecated for removal without replacement, and the target's own timestamp is not older than the source's, so idle expiry is not shortened. `R-SPI-7` and `R-APL-5` were adjusted. | [001 plan](specs/001-walking-skeleton/plan.md#apply) |

## Constitution amendments

None.
