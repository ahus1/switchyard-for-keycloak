# 023 Findings of the code review

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [capture](../../capabilities/capture.md), [preflight and hardening](../../capabilities/preflight-and-hardening.md), [queue and delivery](../../capabilities/queue-and-delivery.md), [routing and cutover](../../capabilities/routing-and-cutover.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md) and [state and status](../../capabilities/state-and-status.md) capabilities; this spec is history, with the review's decisions.

## Goal

Five reviews of the code against the accepted specs, by area (extension, queue, traffic, tests and security), reported findings; the maintainer checked each against the code and the decision log before this spec (user input).
This feature fixes the confirmed findings where the code breaks an accepted requirement, and closes the test gaps that let them pass unnoticed.
The security review is deferred and is not part of this spec (user input).

Personas: the on-call SRE, who relies on a rollback that keeps every user's change, and the maintainer, who relies on the tests to catch a regression.

## Findings, ranked

| Rank | Finding | Severity | Breaks | Requirements |
|---|---|---|---|---|
| 1 | Clearing a user's email, first name, last name or federation link does not replicate: the apply skips the fields that are absent | High | `D-26` | `R-APL-30` |
| 2 | A removed note of a user session or a client session, and a cleared action, do not replicate: the apply only sets notes | Medium | `R-APL-5`, `R-SML-3` | `R-APL-31` |
| 3 | When the proxy starts without a state file, writes that the freeze refuses pass until the proxy adopts the clusters' capture state | Medium | `R-PRX-56`, `R-PRX-29` | `R-PRX-100` |
| 4 | A delivery that times out leaves its apply running on the target, which can commit after the next batch of the same user | Medium | `R-DLV-2` | `R-DLV-18` |
| 5 | A forced cutover can start while another request waits in its entry step; the waiting request then applies against the changed mode and can clear the force | Medium | `R-PRX-46`, `R-DLV-12` | `R-PRX-101` |
| 6 | The status page's advice copies every pending and in-flight `seqId`, spilled ones included, under the queue's locks | Medium | `R-PRX-92` | `R-PRX-102` |
| 7 | A form sent without `Content-Length`, as HTTP/2 allows, is not read: the hold and the cluster marker of a token request are skipped | Medium-low | `R-PRX-20` | `R-PRX-103` |
| 8 | A resync holds the guard's row locks while it waits up to 10 seconds for the proxy, so live writes of the same users wait as long | Medium-low | `R-SPI-28` | `R-RSY-10` |
| 9 | The entry step ends before the preflight of the switch runs, so a batch accepted meanwhile is answered before it is delivered | Low | `R-DLV-12` | `R-DLV-19` |
| 10 | Clearing the timeline during a forced drain drops the force | Low | `R-PRX-46`, `R-STA-17` | `R-STA-24` |
| 11 | A cutover checks the clusters' readiness before its preflight and not again after it | Low | `R-PRX-10` | `R-PRX-104` |
| 12 | Read-back from the spill counts the batch in memory before its segment leaves the disk, so the queue can overshoot its limit by about one segment; a segment whose delete fails leaves the disk count while it stays on disk | Low | `R-PRX-78` | `R-PRX-105` |
| 13 | A consent whose client ID equals the name of a realm's client scope is read as that scope | Low | `R-SPI-7` | `R-SPI-71` |
| 14 | A held request whose client disconnects keeps its hold and its slot among the 1,000 held requests until the hold times out; 019's plan left it unfixed | Low | `R-PRX-98` | `R-PRX-98` as it stands |
| 15 | Seven test gaps let a regression pass, listed under Tests | Medium | `R-TST-7` … `R-TST-9` | `R-TST-11` … `R-TST-17` |

Checked and not findings:

- Single-use writes of a batch that the target rejects still apply on the target: they apply at once on the source too, also on a rollback (`D-52`).
- The expiry of a failing batch counts the wait for readiness: both intervals are one second against a retry time of five minutes, and a send that races a cluster that is no longer ready fails and retries.
- A hold keeps the registrations of cancelled requests until the batch ends, at most the retry time, as `R-PRX-98` describes.

## Scope

In scope:

- The fixes of the findings ranked 1 to 14, and the tests of rank 15.
- The requirements that later decisions made stale, restated below.

Out of scope:

- The security review, which runs later and may add a spec of its own (user input).
- Behaviour that a limitation (`L-*`) accepts, such as the overwrites of `L-6`, `L-32` and `L-41`.

## Requirements

### Extension

- **R-APL-30** WHEN applying a `USER_UPSERT` or a `FEDERATED_USER_UPSERT`, THE SPI SHALL clear on the target each field of the user that the snapshot carries empty, such as the email, the first and last name and the federation link, so the target's user matches the snapshot (`D-26`).
  The plan lists every nullable field of the snapshot and checks each.
- **R-APL-31** WHEN applying a `SESSION_SYNC` for an existing session, THE SPI SHALL remove the notes of the user session and of its client sessions that the item does not carry, and clear a client session's action and redirect URI that the item carries empty, so the session's notes equal the snapshot's.
- **R-SPI-71** WHEN the SPI reads a user's consents, THE SPI SHALL tell a client from a client scope by the kind of the stored grant, not by its name, so a client whose ID equals a scope's name replicates as a client.
- **R-RSY-10** WHEN a resync sends its batch to the proxy, THE SPI SHALL not hold the guard's row locks for longer than a live dispatch does (`R-SPI-28`), so live writes of the same users wait no longer during a resync than they do otherwise.

### Queue and delivery

- **R-DLV-18** WHEN a delivery times out, THE system SHALL ensure that the timed-out apply does not commit on the target after a later batch of the same user, session or single-use key, so the batches of a key still apply in `seqId` order (`R-DLV-2`).
  The plan picks between a fence in the apply, such as rejecting a batch older than the last one applied for its keys, and bounding the apply's transaction below the delivery's timeout; if neither holds, it adds a limitation and its operator guidance instead.
- **R-PRX-102** THE proxy SHALL compute the status page's advice from the running counts of `R-PRX-92`, without copying the queue.
- **R-PRX-105** THE proxy SHALL keep a target's queue in memory and its spill files together within `switchyard.queue.max-size` also while it reads the spill back, and keep a segment's bytes in the count until its file is deleted, retrying a delete that failed.

### Traffic and cutover

- **R-PRX-100** WHEN the proxy starts without a state file, THE proxy SHALL refuse the writes that the freeze refuses, and report itself not ready, until each cluster has answered its first capture report or failed it, and then follow the capture state it adopted (`R-PRX-29`).
  Why not until the adoption: before `GREEN` exists, a sleeping `BLUE` is never adopted, as the adoption waits for every cluster's answer, and the proxy would never become ready (plan).
- **R-PRX-101** WHILE a cutover request waits in its entry step, THE proxy SHALL refuse every other cutover request, forced or not, with `ENTRY_STEP_RUNNING`; WHEN a request leaves its entry step and the mode changed meanwhile, THE proxy SHALL refuse it with `MODE_CHANGED_CONCURRENTLY`.
- **R-DLV-19** THE proxy SHALL keep delivering each new batch before it answers until the mode has changed to the draining mode, also while the switch's preflight runs after the entry step (`R-DLV-12`).
- **R-PRX-103** WHEN a token request, or while draining a revocation, introspection, logout or SAML request, has a form body without `Content-Length`, THE proxy SHALL read the form up to the size limit of the token body, as it does for a form with a length, and stream the body untouched only once the limit is passed.
- **R-PRX-104** WHEN a cutover's preflight has run, THE proxy SHALL check the clusters' readiness and capture states again before it changes the mode.
- **R-PRE-17** WHEN a node's report shows that its clock differs from the proxy's by more than 2 seconds, plus half the time the proxy took to receive the report, THE proxy SHALL refuse to wake capture and to start a cutover with `409` and the code `CLOCK_DIFFERS`, naming the nodes and their offsets, and the status and its advice SHALL show the nodes; the preflight check SHALL use the same tolerance (`R-PRE-3`).
  Why: the apply's deadline (`R-DLV-18`) needs the clocks to agree within its margin of 5 seconds; a gate at 2 seconds leaves room for drift between two reports (user input).
- **R-STA-24** WHEN an operator clears the timeline during a forced drain, THE proxy SHALL keep the drain forced, and the new timeline SHALL show it.

### Tests

- **R-TST-11** The closing step's end-to-end test SHALL hold the late batch's apply and show that the switch waits for it, not only that the session arrives afterwards.
- **R-TST-12** The multi-node race test SHALL fail when a write it races fails, and check that the racing writes set distinct values and the target ends with the value the source committed last.
- **R-TST-13** An end-to-end test SHALL switch and roll back with refresh token rotation on and no reuse, and check on each cluster that the latest token works and a used token is refused.
- **R-TST-14** The logout race test SHALL check that the competing refresh produced a batch, and accept only the expected refusal of the token.
- **R-TST-15** The spill test SHALL check that each batch applies once and in order per key through the read-back, not only that the clusters converge.
- **R-TST-16** The queue equivalence test SHALL compare holds and their release, with the keys as the proxy builds them, and the hold timeout test SHALL fail when a timed-out waiter is not cancelled.
- **R-TST-17** The stored-event apply test SHALL check the known event right after the mixed batch, before it applies the batch again, and check that the target captures nothing from the apply.

## Restated and withdrawn from earlier specs

- **R-SPI-8** (restated) THE SPI SHALL only record capture targets during the triggering transaction, and read the model data and serialize the batch after the commit, in the transaction of the race guard (`R-SPI-28`, `CA-8`); only the user ID of a session that an administrator removes is read before the commit, from the session's stored row (`R-SPI-21`, `D-21`).
  Why: the restatement in 009 left out the lookup of `D-21`, which the code and the architecture guide keep, as the row is gone after the commit.
- **R-PRX-26** (restated) WHEN the proxy drops all items of a queued batch, THE proxy SHALL end the batch at once without delivering it (`R-PRX-94`), and count the dropped items per target cluster in the status.
  Why: 019 ends an emptied batch instead of delivering it empty.
- **R-PRX-71** (restated) THE proxy SHALL write the spill as segment files of 64 MiB each, a constant and no option, and delete a segment once every record in it is read back, so delivered batches free the disk during a catch-up; a target's queue in memory and its spill files together stay within `switchyard.queue.max-size` (`D-233`).
  Why: `D-233` replaced the margin of two segments and 44 bytes per batch with a bound that the writer enforces.

Checked and not stale:

- `R-PRX-97` against `D-257`: the requirement does not name the context a future completes on, and the store completes the futures outside its lock, as both say.
- The architecture guide's rules: it already describes one built-in rule set for every supported version (`D-197`); its list per Keycloak version is the extension's list of the user provider's methods, another subject.
- The test names in the plans of 001, 011 and 019, such as `EndToEndIT` (now `OperatingIT`) and `UserLocksTest` (now `GuardIT`): an accepted plan records the tests of its time, so they stay.

## Assumptions

- **A-80** Browsers send `Content-Length` with a form, also over HTTP/2, so finding 7 affects scripted clients rather than users' browsers.

## Traceability

| Source | Requirements |
|---|---|
| Review of the extension | `R-APL-30`, `R-APL-31`, `R-SPI-71`, `R-RSY-10` |
| Review of the queue | `R-DLV-18`, `R-PRX-102`, `R-PRX-105`, `R-TST-16` |
| User input, from the review of the plan's fence | `R-PRE-17` |
| Review of the traffic | `R-PRX-100`, `R-PRX-101`, `R-DLV-19`, `R-PRX-103`, `R-PRX-104`, `R-STA-24`, `R-PRX-98` |
| The reviews' lists of possibly stale specs, checked by the maintainer | `R-SPI-8`, `R-PRX-26`, `R-PRX-71` restated |
| Review of the tests | `R-TST-11` … `R-TST-15`, `R-TST-17` |
