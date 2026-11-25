# 013 Fitting into existing setups: tasks

Status: approved; in implementation.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the investigations first, since their results shape the headers and the holds, then the proxy, the end-to-end tests and the documentation.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
The investigations and the end-to-end tests run in the main loop, since they depend on Keycloak's internals; the proxy's tasks with fast tests, T-193 … T-197, go to Sonnet sub-agents, in parallel where they do not depend on each other, and the coordinator reviews and commits each.

## Handover

Next: T-194 and T-196; T-190 proposes a change of `R-PRX-63` for review.

## Phase A: investigations

- [x] **T-190 Forwarded headers in Keycloak and Quarkus.**
  `ProxyPropertyMappers` in 26.6.4, 26.7.5 and 26.8.2, and `ForwardedParser` in the Quarkus of each, 3.33.2.1 for 26.6.4 included (`A-71`, investigation 1).
  Done when: the plan's investigation notes name, per version, the headers Keycloak reads for each type, the form of an IPv6 address in `X-Forwarded-For`, the value Quarkus takes of a repeated header, and the precedence of `-Port` and `-Ssl`; a difference from `A-71` is a proposed spec change.

- [x] **T-191 The device authorization's record.**
  The single-use put of `dc.<device_code>` at the device authorization endpoint, and the puts and removals of the approval and the token request, in the batches the extension captures on each version (`A-72`, investigation 2).
  Done when: the plan's investigation notes name the batch and the key hash of each record, checked in a capture of `FlowsIT`'s device flow.

- [x] **T-192 CIBA in the environment.**
  Keycloak's HTTP authentication channel pointed at a stub in the test that approves through the callback endpoint, on 26.6 and 26.8 (investigation 3).
  Done when: the plan's investigation notes name the options and the stub, and whether the shared environment can set them at start without changing other tests; if not, the CIBA hold's end-to-end case is a proposed spec change.

## Phase B: proxy

- [x] **T-193 The option `switchyard.proxy-headers`.**
  `SwitchyardConfig.proxyHeaders()` with `ProxyHeaders`, and `switchyard.trusted-proxy-headers` in `UnknownOptions.REMOVED` (`R-CFG-15`).
  Done when: `ConfigTest` covers the new option and the old one refused as a property and as a variable, naming the new option; `XForwardedRoutingTest` and `ReferencePageTest` use the new name.

- [ ] **T-194 Reading `X-Forwarded-Port`, `-Ssl` and `-Prefix`.**
  `ForwardedParser.xForwarded` with T-190's precedence, and the prefix in the client record (`R-PRX-63`).
  Prerequisites: T-190, T-193.
  Done when: `ForwardedParserTest` and `XForwardedRoutingTest` cover the port, `-Ssl: on` with and without `-Proto`, and over `-Proto: http`, the prefix, and malformed values.

- [ ] **T-195 Sending the configured type.**
  `PublicRoutes.forwardHeaders` writes `Forwarded` or the `X-Forwarded-*` headers with the prefix of a trusted proxy (`R-PRX-61`, `R-PRX-62`).
  Prerequisites: T-194.
  Done when: `ForwardedHeadersTest` covers the plan's cases against a stub upstream.

- [ ] **T-196 Device and CIBA hold keys.**
  `RequestHold.formKeys` and the hold keys of `InMemoryEventStore` (`R-PRX-64`, `R-PRX-65`, `D-210`).
  Prerequisites: T-191.
  Done when: `RequestHoldTest` covers the device and CIBA keys and other grants naming none, and `InMemoryEventStoreTest` shows a CIBA key held by a batch with a single-use key of its realm only, and the delivery order unchanged.

- [x] **T-197 Admin path and bearer hold keys.**
  `RequestHold.adminKeys` and `bearerKeys`, added in `PublicRoutes.prepare` while draining (`R-PRX-66`, `R-PRX-67`, `D-212`).
  Done when: `RequestHoldTest` covers each path form of the admin API, `ui-ext`, attack detection and SCIM, other admin paths naming none, and a JWT, a JWE, an opaque, a malformed and an oversized token.

## Phase C: end to end

- [ ] **T-198 Forwarded headers end to end.**
  The shared environment's check of the client's address, host and protocol through the proxy, and `XForwardedIT` in the extended profile (`R-TST-4`, `D-211`).
  Prerequisites: T-195.
  Done when: both pass, and `XForwardedIT` is green with `-Pextended`.

- [ ] **T-199 Holds end to end.**
  The device poll, the CIBA poll if T-192 allows it, the admin API's and `ui-ext`'s reads of a user and a bearer request, each held during a backlog for `GREEN` and then answered with `BLUE`'s change (`R-TST-4`).
  Prerequisites: T-192, T-196, T-197.
  Done when: the cases pass in `FlowsIT` or `DrainingIT`, and the full verify stays within the runtime budget.

## Phase D: documentation and closing

- [ ] **T-200 Guides and closing.**
  The operations guide, the reference, the architecture guide, the guide for applications, the threat model's `TM-4`, `TM-10` and `TM-15`, the compose example, the recipe for a new Keycloak minor, `L-19` and `L-37` narrowed, and the release notes of 0.3.0 (`R-DOC-43`, `R-DOC-44`); the review of the living documents against the feature's commits.
  Done when: markdownlint, lychee and `CheckIds.java` pass, the extended tests are green, and the spec, plan and tasks are accepted with all tasks done.
