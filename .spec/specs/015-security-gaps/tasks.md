# 015 Security gaps: tasks

Status: approved; in implementation.

## Handover

Next: T-188, Living documents and closing.
Open questions: none.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the investigations first, since their results shape the rules and the gate, then the escaping that the later log lines use, the rules, the gate, the preflight check, the end-to-end tests and the sandbox, and the documentation last.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead, and a task that changes a script also passes ShellCheck.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
The investigations, the extension's tasks and the end-to-end tests run in the main loop, since they depend on Keycloak's internals; the proxy's tasks with fast tests, T-175 … T-182 and T-184, go to Sonnet sub-agents, in parallel where they do not depend on each other, and the coordinator reviews and commits.

## Phase A: investigations

- [x] **T-170 Write endpoints per version.**
  `.github/scripts/ListWriteEndpoints.java` and its output for 26.6.4, 26.7.5 and 26.8.2 as test resources of the proxy, each line a method, a path template and the expected category, reviewed by hand; the exact open list of `R-PRX-54`, and the list of resource providers that Keycloak ships for `R-PRE-13` (investigation 1, `D-201`).
  Done when: the lists hold every write of the admin root, admin API v2, the realm root and each shipped resource provider, checked by hand against a sample of ten endpoints per version; the plan's investigation notes name the open list and any spec change it needs.

- [x] **T-171 Forms of a path.**
  `A-70` on each supported version, against a running Keycloak: case, method-override headers, a trailing slash, repeated slashes, matrix parameters and encoded slashes (investigation 2).
  Done when: the plan's investigation notes name the forms that Keycloak matches per version and the forms `KeycloakPath` yields.

- [x] **T-172 Refusal from the interceptor.**
  A spike in the proxy's tests: an interceptor of vertx-http-proxy answers without sending upstream while the client still sends a body, over HTTP/1.1 with keep-alive and over HTTP/2, and reads a bounded body and still forwards it (investigation 3).
  Done when: the plan's investigation notes record the behaviour, and a new decision records how `WriteGate` answers; the spike is removed or becomes a case of `WriteGateTest`.

- [x] **T-173 SSF and SCIM in the environment.**
  The client attributes of an SSF stream that delivers by poll in 26.7.5 and 26.8.2, and the feature flags that enable SCIM on 26.6 and 26.7 and SSF on 26.7 and 26.8 (investigation 4).
  Done when: the plan's investigation notes name the attributes and flags, and whether `PreflightIT` can enable SSF on `GREEN`.

## Phase B: escaping

- [x] **T-174 LogValues.**
  `LogValues.quote` in `switchyard-common`; the extension's line about a failed authentication names the endpoint and quotes the address; the proxy's line about a refused batch quotes the version header (`R-LOG-7`, `CA-24`, `D-203`).
  Done when: `LogValuesTest`, `ManagementLogTest` and `ApplyIT` cover the plan's cases, and a search of the log statements of both modules finds no other value a caller can influence.

## Phase C: rules

- [x] **T-175 KeycloakPath.**
  `ExtensionPaths` becomes `KeycloakPath` with the forms of T-171 (`R-PRX-58`).
  Done when: `KeycloakPathTest` holds the cases of `ExtensionPathsTest` and the new forms; `PublicBlockIT` stays green.

- [x] **T-176 Rules file.**
  `WriteRules` with the format, the validation, named responses and first-match segment matching; the option `switchyard.rules-file`, with a failed start on an invalid file and the path and hash logged at start (`R-CFG-12`, `D-193` … `D-195`).
  Done when: `WriteRulesTest` covers each validation error, an anchor, a file over 1 MiB, named responses and the matching order.

- [x] **T-177 Built-in rules and SCIM members.**
  `builtin-rules.yaml` from T-170's lists, with the codes, the OAuth style and SSF's `403`; `ScimMembersPatch` (`R-PRX-54`, `R-PRX-55`, `R-TST-3`, `D-197`, `D-198`).
  Done when: `BuiltInRulesTest` classifies each line of the three lists as expected, with none unknown; `ScimMembersPatchTest` covers the plan's forms, a rename, a large, compressed and unparsable body.

## Phase D: gate

- [x] **T-178 WriteGate.**
  Classification in the public interceptor before admission, the refusal while recording with the rule's response or the JSON body in both styles, CORS, forwarding while asleep (`R-PRX-53`, `R-PRX-56` … `R-PRX-60`, `A-68`, `A-69`).
  Done when: `WriteGateTest` covers the cases of the mapping, including no upstream contacted on a refusal and reads never classified.

- [x] **T-179 Counts, logs and the caller.**
  `WriteStats` with the key cap, the counted lines of `RateLimitedLog` and its reset, the warning about an unknown write only after a status other than `404` and `405`, and `BearerCaller` (`R-LOG-4` … `R-LOG-6`, `D-196`, `D-200`).
  Done when: `RateLimitedLogTest`, `WriteGateTest` and `BearerCallerTest` cover the cases of the mapping.

- [x] **T-180 Reload.**
  `POST /q/switchyard/rules/reload` with the diff at `INFO`, the throttling reset, `RULES_INVALID` and `RULES_FILE_NOT_SET` (`R-CFG-13`, `D-202`).
  Done when: `RulesReloadTest` covers `200`, `400`, `409`, `401` and the diff; `ReferencePageTest` covers the new codes.

- [x] **T-181 Timeline and state file.**
  The kinds `RULES`, `START` and `STOP`, the hash on the capture entry to `RECORDING`, the field `running` and the stop's counters before the queue is discarded (`R-STA-21`, `R-STA-22`, `D-199`).
  Done when: `StateFileTest`, `FileStateStoreTest`, `RulesReloadTest` and `LifecycleTest` cover the cases of the mapping.

- [x] **T-182 Status.**
  `writes` in the status JSON and the counts on the status page (`R-STA-18` … `R-STA-20`).
  Done when: `StatusTest` and `StatusPageTest` cover the fields and the page's numbers.

## Phase E: preflight

- [x] **T-183 Facts from the extension.**
  The providers of the two resource SPIs in the node report, the delayed step's position and type, and the SSF poll receivers per realm, by the attributes of T-173 (`R-PRE-10`, `R-PRE-13`, `R-PRE-14`).
  Done when: `PreflightIT` sees the workflow's fields, the shipped resource providers and an SSF poll receiver from real nodes on both versions.

- [x] **T-184 Preflight warnings.**
  `UNKNOWN_WRITES`, `CUSTOM_ENDPOINT` and `SSF_POLL_STREAM`, the workflow's fields and next step, the UMA next step, and the resource SPIs left out of the bypassed wrappers (`R-PRE-10` … `R-PRE-15`).
  Done when: `PreflightTest` covers each warning and next step, and a provider that an operator's rule names raises none.

## Phase F: end-to-end and sandbox

- [x] **T-185 FreezeIT.**
  The shared environment with an empty rules file and SCIM enabled by T-173's flags; `FreezeIT` per `R-TST-2`, restoring the empty file at its end.
  Done when: `FreezeIT` is green on the default path and on 26.7.5 → 26.8.2, with its runtime reported.

- [x] **T-186 Sandbox.**
  `SandboxMain` writes `dev/.generated/rules/switchyard-rules.yaml` from a commented example when missing and mounts its directory; `dev/reload-rules.sh` (`R-SBX-22`, `R-SBX-23`).
  Done when: `SandboxIT` covers the file kept across a restart and the script's answer; ShellCheck passes.

- [x] **T-189 Neutral refusal.**
  The refusal's body with only the message and the reference, in both styles; `switchyard.freeze.message`; `Cache-Control: no-store`; the reference of the rule in the body and the log line, and the line at `DEBUG` per refusal; `FreezeIT` asserts the new body and finds its reference in the proxy's log (`R-PRX-59`, `R-CFG-14`, `R-LOG-8`, `D-205`).
  Done when: `WriteGateTest` shows that no code, rule, method, path or Switchyard's name reaches the body, and `FreezeIT` is green.

## Phase G: documentation and closing

- [x] **T-187 Guides and decisions.**
  The operations guide, the reference, the architecture guide, the threat model, the sandbox guide, `L-35` and `L-36`, `L-26` and `L-27` narrowed, and `D-193` … `D-205` and `CA-23` in `decisions.md` (`R-DOC-39` … `R-DOC-41`).
  Done when: markdownlint, lychee and `CheckIds.java` pass; each requirement of `R-DOC-39` … `R-DOC-41` has its section.

- [ ] **T-188 Living documents and closing.**
  The review of `R-DEV-11` against this feature's commits, and the status `done, awaiting acceptance` on the spec, plan and tasks.
  Done when: markdownlint, lychee and `CheckIds.java` pass; the full verify and `./mvnw -B verify -Pextended` are green, with the runtime reported.
