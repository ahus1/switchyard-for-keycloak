# 018 Queue spill: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the investigations first, since their results shape the option that turns the spill off and the alert's threshold, then the common types and the extension, the proxy, the dashboards and the sandbox, the end-to-end test and the documentation.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
A change that operators notice adds its line to the release notes of 0.3.0 in the same commit.
The investigations, the extension's task and the end-to-end test run in the main loop; the proxy's tasks go to Sonnet sub-agents, T-220 and T-222 in parallel, and the coordinator reviews and commits each, with a review by the rubber-duck agent for T-221 and T-223, whose locking and ordering are the riskiest of the feature.

## Handover

All tasks are done, and the feature is accepted.
Open: T-216's run on a CI runner, at the next push that the maintainer agrees to.

## Phase A: investigations

- [x] **T-215 An empty option value.**
  Whether SmallRye Config in Quarkus 3.40 tells `switchyard.queue.spill-directory` set to an empty value, in `application.properties`, a system property and the environment, from one that is not set, with `@WithDefault("spill")` (investigation 1).
  Done when: the plan's investigation notes give the result per source; if an empty value cannot turn the spill off, a proposed spec change for `R-PRX-75` and `R-CFG-16` is approved.

- [x] **T-216 The write time of a record.**
  A single-file program in `dev/` that appends 30,000 encrypted records of 2 KB, 4 KB and 16 KB with one `FileChannel.write` each, with and without a concurrent reader, on the developer's machine and a CI runner (investigation 2, `A-77`).
  Done when: the plan's investigation notes give the mean, the 99th percentile and the maximum per size, and the threshold of the write-time alert.

## Phase B: common and extension

- [x] **T-217 Kinds of items and parked keys.**
  `ItemKind` with `of(String type)`, an unknown type a state snapshot, and `ParkedKey` with its JSON form, in `switchyard-common` (`D-221`, `D-229`).
  Done when: `ItemKindTest` maps every item type as the architecture guide's table does, and an unknown type to `STATE_SNAPSHOT`.

- [x] **T-218 The extension's endpoint for the proxy's resync.**
  `POST /realms/{realm}/switchyard/resync` on `ApplyResource`, authorized with the shared secret, sharing the administrator's handling, and `400` `too_many` with the maximum (`R-RSY-8`, `D-228`).
  Done when: `ResyncIT` covers a resync through the new endpoint, a wrong secret, and a request over the maximum; `PublicBlockIT` shows the path refused on the public port.

## Phase C: proxy

- [x] **T-219 Options, image and start.**
  `switchyard.queue.memory-size`, `switchyard.queue.spill-directory`, the new default of `switchyard.queue.max-size`, the start line of the limits in force, the image's directory, the refusal to start on a directory that cannot be used, the deletion of leftover files with the count of parked keys, and the free-space warning (`R-CFG-16`, `R-PRX-72` … `R-PRX-75`, `R-PRX-81`).
  Prerequisites: T-215.
  Done when: `ConfigTest` and `SpillStartTest` cover each option's default and bound, the spill off, an unwritable directory, leftover files with their line, and the warning; the image builds with the directory owned by its user.

- [x] **T-220 Segment files and records.**
  `SegmentFiles` with the record layout, AES-GCM with the nonce of `D-225`, the published end, the next segment opened ahead, the deletion of read segments, the truncation after a failed write, and owner-only modes (`R-PRX-68`, `R-PRX-71`, `R-PRX-76`, `R-PRX-77`, `R-PRX-79`).
  Done when: `SegmentFilesTest` covers the layout, a read stopping at the published end, segments of a small test size, a tampered and a swapped record refused, the truncation, and the file modes.

- [x] **T-221 The spill in the store.**
  `Limits` and `Stored` in `store`, `memoryBytes` and `spilledBytes`, the writer and reader threads per target, the bound of 10,000 hand-offs, the refill below half, the switch back under the lock, the read-back batch as a regular entry, a failed write counted as failed with its resync body, and `Ingestion` answering at the hand-off (`R-PRX-69`, `R-PRX-70`, `R-PRX-78`, `R-PRX-79`, `R-PRX-86`, `R-DLV-10`, `R-DLV-17`, `D-222` … `D-224`).
  Prerequisites: T-219, T-220.
  Done when: `SpillTest` covers the order across memory, spill and back, the claims across them, the limits in force per target and mode, the answer at the hand-off, a failed write, the bound with a blocked writer, and the refill; `IngestionTest` and `DeliveryTest` cover the answer and the retry time of a read-back batch.

- [x] **T-222 A user's deletion supersedes its snapshots.**
  `USER_DELETE` in `supersede` and `dropSuperseded`, removing the user's `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `USER_SESSIONS` and `SESSION_SYNC` (`R-PRX-24`, `R-PRX-25`).
  Done when: `InMemoryEventStoreTest` covers both directions, and a claimed batch untouched.

- [x] **T-223 A cluster behind its spill.**
  The state of behind its spill, the split of its batches by kind, the parked keys in the key file through the writer, the dropped `SINGLE_USE_PUT`s, the echo of terminal items into its spill, the empty batch answered without a `seqId`, the lost keys, and the log lines (`R-PRX-82` … `R-PRX-85`, `R-LOG-9`, `R-MET-10`, `D-226`).
  Prerequisites: T-217, T-221, T-222.
  Done when: `BehindSpillTest` covers each item type's handling, the echo behind spilled batches, a batch with only snapshots answered `204` and counted `parked`, the key file read back in order, a lost key, the end of behind its spill, and the rate limit of the lines.

- [x] **T-224 The resync of parked keys.**
  `ParkedKeyResync`: per realm, in order, de-duplicated, one request at a time, adapting to `too_many`, retried while the cluster is ready, given up with its body logged, paused by a new spill, and the ingest's acceptance of its resync batches (`R-RSY-7`, `R-RSY-9`, `R-RSY-3`, `D-227`).
  Prerequisites: T-218, T-223.
  Done when: `ParkedKeyResyncTest` covers each case against `FakeCluster`, and a resync batch accepted only while its run lasts.

- [x] **T-225 Cutover, status, purge, shutdown and a lost spill.**
  `BACKLOG_SPILLED`, the status JSON and page, the purge of the spill and the keys, the shutdown line per target, and the handling of a record that cannot be read (`R-PRX-12`, `R-STA-23`, `R-PRX-37`, `R-DLV-9`, `R-PRX-80`).
  Prerequisites: T-224.
  Done when: `CutoverTest`, `StatusTest`, `StatusPageTest`, `PurgeTest`, `ShutdownReportTest` and `SpillTest` cover each, and the reference page test lists the new code.

- [x] **T-226 Spill metrics.**
  The gauges, the write timer, and the counters of lost batches, items of a cluster behind its spill, resyncs and lost keys (`R-MET-23`, `R-MET-24`).
  Prerequisites: T-225.
  Done when: `ProxyMetricsTest` covers each meter's values and tags.

## Phase D: dashboards and sandbox

- [x] **T-227 Dashboard and alerts.**
  The row "Spill" with the catch-up estimate, the top row's stat, and the alerts with the threshold of T-216 (`R-MET-25`, `R-MET-26`).
  Prerequisites: T-216, T-226.
  Done when: `promtool check rules` passes, the dashboard loads in Grafana, and `MetricsIT` finds a series for each new query.

- [x] **T-228 Sandbox and examples.**
  The sandbox's memory size of `256K`, printed with the settings, its guide's steps to see a spill, and the Kubernetes example's `emptyDir` for the spill (`R-SBX-26`).
  Prerequisites: T-227.
  Done when: `SandboxIT` passes, the dashboard shows a spill and its catch-up in the sandbox with `GREEN` stopped, and the Kubernetes job of `dev/ci.sh kubernetes` passes.

## Phase E: end to end

- [x] **T-229 A spill end to end.**
  `SpillIT` in the extended profile, as the plan's steps describe (`R-TST-8`, `A-76`).
  Prerequisites: T-225, T-228.
  Done when: `SpillIT` passes in the extended profile, and the full verify stays within the runtime budget.

## Phase F: documentation and closing

- [x] **T-231 The bound of the spill files and their trace context.**
  `switchyard.queue.max-size` bounds what the queue takes in memory and on disk, with the writer's refusal of a record that would pass it and the free-space check against the option alone (`R-DLV-10`, `R-PRX-74`, `D-233`); the record keeps the batch's trace context (`R-TRC-7`, `D-232`).
  Prerequisites: T-229.
  Done when: the plan's tests for these requirements pass, the guides size the volume from `switchyard.queue.max-size` alone, and the full verify is green.

- [x] **T-232 The preflight check of the spill's free space.**
  The check `SPILL_SPACE_LOW` warns when the spill directory's free space plus its spill files is below `switchyard.queue.max-size` (`R-PRE-16`, `D-234`), with its row in the reference and its mention in the operations guide.
  Prerequisites: T-231.
  Done when: the plan's tests for `R-PRE-16` pass, the reference lists the check, and the full verify is green.

- [x] **T-230 Guides and closing.**
  The operations and architecture guides, the reference, the threat model, the release notes, the README's `L-4`, the PRFAQ, the feedback page, `L-40` and `L-41` in the known limitations, the decisions in the log, the roadmap's 2i, the code map, and the review of the living documents against the feature's commits (`R-DOC-51` … `R-DOC-57`).
  Prerequisites: T-229, T-231, T-232.
  Done when: markdownlint, lychee and `CheckIds.java` pass, the extended tests are green, and the spec, plan and tasks are accepted with all tasks done.
