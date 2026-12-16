# 030 Keycloak 27 nightly compatibility: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Its decisions are recorded in [decisions.md](../../decisions.md).

## Spec changes

The maintainer approved the broader scope: all existing applicable tests pass against the nightly, not only the event-type checks.
The approved revision also requires scheduled and manual pull requests for nightly image updates, with automatic merge when practical and a documented manual-merge fallback.

## Versions and evidence

The extension still compiles against Keycloak 26.6.4 and Java 21, and one JAR runs on all supported versions (`C-1`, `C-2`).
Keycloak 26.8.2 is the current supported side of the nightly test; the nightly is a moving `999.0.0-SNAPSHOT`, not a supported release (`A-93`).
Do not add 27 to `.github/supported-versions.json` or change the default production versions.

On December 16, 2026, the image index at `quay.io/keycloak/keycloak:nightly` was `sha256:18a4fa705dc7e2002de30e90032c07138bfae04e02aa99e7c67acb27de7bb809`.
Its `amd64` image reported `999.0.0-SNAPSHOT` and Java 21.
Its platform digests are `sha256:7d72735ca20f291b4ea0650d6a1b10a88ce587b8df451afe9419cd698fa49221` for `amd64` and `sha256:151941216a73bdc59bd7f62d44a44c6f6951167fa6254c193e34042d742a9031` for `arm64`.
The image label's revision names `keycloak-rel`, not the Keycloak source.
The [release run](https://github.com/keycloak-rel/keycloak-rel/actions/runs/49785269674) records the source checkout as `keycloak/keycloak` commit `ae9c6a33bb01a4e0e7249f610c6d97111388458b`, and the container job reports the index digest above.
The same run published `org.keycloak.testframework:keycloak-test-framework-remote-providers:999.0.0-20261216.112505-168`, whose JAR has SHA-256 `1cc85dfcf76071bde01ade6570c7f81cfa48cff63c64d20e504d396dcce46cc4`.
The locally built snapshot used in the preliminary tests has SHA-256 `536094ba6f591fcfbbb65051640614514688b5ef503ea6cb1d2554d783d07d82`; it is not the published artifact, and its matching source has not been established.
Use the published artifact from the image's release run for matched verification, and verify its identity in every acceptance run.
T-367 checked a shared-environment `PreflightIT` case and the independent `XForwardedIT` against that pin and provider; each passed.
The independent check selected the nightly as BLUE and explicitly selected the timestamped provider for BLUE.
These checks verify image selection, not nightly compatibility or feature acceptance.
The recorded platform digest comes from the pin, not a Docker observation; acceptance must also verify it against the index.

Source comparison of 26.6.4, 26.8.2 and `ae9c6a33bb01a4e0e7249f610c6d97111388458b` confirms the event-compatibility design.
The 26 types are enum constants; the nightly interface exports the actual `BuiltinEventType` constants and has public `name()` and static `valueOf(String)` methods.
Nightly `valueOf` rejects unknown names, whereas `resolve` supplies a placeholder.
Its session factory registers custom types after loading factories and before `postInit`; they cannot be resolved during factory `init`.
The registry rejects invalid or duplicate names, and a custom event without an `_ERROR` counterpart remains the same type on failure.

In all three sources, `EventBuilder` invokes the event store before the listeners, and the JPA store persists through its session's entity manager.
Normal success events use the current transaction; errors default to an immediate separate transaction, so rolling back the outer request does not necessarily roll back an error event.
Store exceptions are outside the listener's catch, which explains why a capture linkage error after persistence can fail a request.
The JPA store factory casts the default store in 26, but the nightly casts the store selected by its own provider ID.
Switchyard's JPA subclass remains compatible with both paths; retain it for 26.
The source establishes the intended boundaries, not runtime proof: the real-container rollback and custom-provider checks remain required.

With 26.8.2 on BLUE and that nightly on GREEN, the existing capture, apply and flow tests had 7 failures or errors in 55 cases.
The additional federation, fidelity, guard, outbox, direct-route and SAML tests had 5 failures in 23 cases, with one skipped.
The nightly starts, but its event listener reports `IncompatibleClassChangeError` for the enum switch; stored-event capture also throws that error and can turn a request into HTTP 500.
Apply skips even a known `LOGIN` event as unknown.
Failures in session, direct-route, outbox and SAML tests may follow from the event break; do not assume they all do.
The passing cases do not establish compatibility, because some only exercise BLUE or do not assert the error logs.
The local run logs are `dev/.generated/030-nightly-investigation.log` and `dev/.generated/030-nightly-broader.log`; they are evidence of the investigation, not acceptance.

After T-368, the 12 previously failing cases passed in 15 parameterized invocations (`dev/.generated/030-rerun-previous-failures.log`).
For a controlled comparison, the pre-fix extension at `53748f65` was retested against the same pinned image and published provider: the expired single-use case, the token-revocation login and the captured-password case failed again (`dev/.generated/030-before-fix-reproduction.log`).
The pre-fix container logs show `IncompatibleClassChangeError` in stored-event capture for the HTTP 500s and in the event-listener switch for the missing session capture.
The known `LOGIN` apply failure was the enum-only lookup; the other earlier session, outbox, direct-route, fidelity and SAML failures are consistent with missing session capture, but their individual causes were not reproduced separately.
All passed after the event fix and no independent failure remains in these runs.

The default nightly suite passed 127 cases with two skips in 6:35, and the extended suite passed 23 cases with no skips in 7:23.
The default skips are `ResyncIT.resyncFromTheLogHealsALostProfileUpdate`, which needs BLUE before 26.7 without an outbox, and `FederatedUsersIT.verifiableCredentialsFromGreenAreSkippedOnBlueWithAWarning`, which needs BLUE before 26.8; the default 26.6.4-to-26.8.2 path retains both, as verified in T-371.
The default run excludes the six classes that the extended profile runs; the extended run excludes the default classes by design.
The extended `ProxyHaIT` took 139 seconds, exceeding the per-class budget beyond environment startup; this was raised with the maintainer.
The logs are `dev/.generated/030-nightly-default.log` and `dev/.generated/030-nightly-extended.log`.
The default and extended runs compared their inputs against the same `dev/.generated/030-nightly-baseline.properties`, which names the index and provider hashes above.
The locally built nightly-only custom provider had SHA-256 `5dfc238e47b41d1c440f5366dfbb3453b1ca02d5ddeb870bc962b7eac596b882` in both runs.
The default and extended container logs contained no event linkage or stored-event capture errors.

```shell
./mvnw -B verify -pl switchyard-e2e -am -Pkeycloak-nightly -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dswitchyard.nightly.evidence.previous="$PWD/dev/.generated/030-nightly-baseline.properties"
./mvnw -B verify -pl switchyard-e2e -am -Pkeycloak-nightly,extended -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dswitchyard.nightly.evidence.previous="$PWD/dev/.generated/030-nightly-baseline.properties"
```

T-371 verified both platform digests above against the pinned index using `docker buildx imagetools inspect quay.io/keycloak/keycloak@sha256:18a4fa705dc7e2002de30e90032c07138bfae04e02aa99e7c67acb27de7bb809`.
The evidence records the pinned platform digest, not a platform image observed from Docker.
The supported root `./mvnw -B verify` passed in 9:36; its 127 end-to-end cases include three skips in `NightlyEventsIT`, whose custom event provider is installed only on the nightly.
The supported `./mvnw -B verify -Pextended` passed in 10:08, with 23 end-to-end cases and no skips.
Both full verifies exceeded the 7:30 budget, and the extended `ProxyHaIT` took 125 seconds, exceeding the per-class budget; these were raised with the maintainer.
Their logs are `dev/.generated/030-supported-root-verify.log` and `dev/.generated/030-supported-extended.log`.

`dev/ci.sh upgrade-paths` passed all paths in 19:19 (`dev/.generated/ci/upgrade-paths.log`).
The 26.6.4-to-26.7.5, 26.7.5-to-26.8.2 and 26.8.0-to-26.8.2 paths each ran 127 end-to-end cases, with five, four and five skips respectively.
Each path skips the three nightly-only custom-provider cases.
The first also skips `CaptureIT.endingAnApplicationsSessionsRemovesBothSessionFormsOnTheOtherCluster`, whose endpoint needs GREEN 26.8, and the federated verifiable-credentials warning, which needs GREEN 26.8 and BLUE before 26.8.
The second skips the pre-outbox resync case; the third skips that resync case and the federated warning because BLUE is already 26.8.
The default supported root verify runs each of these version-dependent cases without a skip, while the pinned-nightly run covers the custom-provider cases.

For T-376, the maintainer authorized a separate public test repository, `ahus1/switchyard-030-hosted-test`, and enabled Actions pull-request creation there.
Its default branch used this feature's code with schedules disabled and a synthetic old image digest, so the updater could propose the actual pinned image without touching production `main`.
The [update run](https://github.com/ahus1/switchyard-030-hosted-test/actions/runs/49929336066) resolved the image and matching artifacts using the test repository's `GITHUB_TOKEN`, created [draft pull request ahus1/switchyard-030-hosted-test#1](https://github.com/ahus1/switchyard-030-hosted-test/pull/1), and dispatched verification.
The [no-change run](https://github.com/ahus1/switchyard-030-hosted-test/actions/runs/49929596608) tested the pull-request head and reported the pin unchanged, without another proposal.
GitHub held the [pull-request CI](https://github.com/ahus1/switchyard-030-hosted-test/actions/runs/49929498597) for approval; after maintainer-authorized approval, its `summary`, supported verify and both nightly suites passed.
The [dispatched nightly run](https://github.com/ahus1/switchyard-030-hosted-test/actions/runs/49929495467) passed 127 default cases with two skips and 23 extended cases with none; both runs and the pull request named head `eae5a679286d58f6e178de24631b81bcb80f6ba1`.
An [intentional digest-mismatch dispatch](https://github.com/ahus1/switchyard-030-hosted-test/actions/runs/49934032810) failed at the pin check and reported failure without running either suite.
The test pull request remains open and draft, with no auto-merge request; no test pull request was merged and no image was published.
The hosted test jobs consumed approximately 59 runner-minutes.

```shell
gh api --method POST repos/ahus1/switchyard-030-hosted-test/actions/workflows/keycloak-nightly-update.yml/dispatches -f ref=hosted-test -F return_run_details=true
gh api --method POST repos/ahus1/switchyard-030-hosted-test/actions/workflows/keycloak-nightly-update.yml/dispatches -f ref=automation/keycloak-nightly-pin -F return_run_details=true
gh api --method POST repos/ahus1/switchyard-030-hosted-test/actions/runs/49929498597/approve
gh api --method POST repos/ahus1/switchyard-030-hosted-test/actions/workflows/keycloak-nightly.yml/dispatches -f ref=hosted-test -f 'inputs[digest]=sha256:1111111111111111111111111111111111111111111111111111111111111111' -F return_run_details=true
```

The post-CI local `./mvnw -B verify` passed in 9:33 (`dev/.generated/030-post-ci-root-verify.log`), and the hosted pull-request verify passed in 12:22.
Both exceeded the 7:30 budget and were raised with the maintainer.

## Design

### Event compatibility in the extension

In `switchyard-spi`, replace the enum switch in `capture/CaptureContext` with identity comparisons against Keycloak's built-in `EventType` constants.
Keep the existing error, revoke-grant, session and logout paths and their ordering.
Do not dispatch by a custom event's name: only the actual built-in constant takes a built-in capture path.
The extension continues to compile against 26.6.4; check the resulting bytecode and run it on both API shapes rather than assuming a source-level change is binary compatible.

Add a small shared event-type compatibility helper for `CaptureContext.stored` and `apply/StoredEventWriter`.
Resolve and cache the public `name()` and static `valueOf(String)` methods through `EventType.class`, then invoke them without bytecode that assumes the type is a class or an interface.
The 26 enum's `valueOf` and the 27 interface's registry lookup both reject an unknown name with `IllegalArgumentException`; unwrap that expected cause and preserve the existing skip, warning, metric and continued batch apply.
Do not use the 27 `resolve` method: its placeholder for an unknown name would make an unknown event look known.
An unexpected probe or invocation failure is not an unknown type: surface it through the existing capture error reporting or apply failure path, rather than silently skipping the event.
Keep Keycloak's event-store write and the extension's fail-open capture boundary separate; do not catch all JVM errors as ordinary unknown types.

Recheck the chosen APIs and event-store path in the source corresponding to the image and in the oldest and newest supported 26 sources.
Check the registration and initialization timing of custom types, event-store transactions, rollback and Keycloak's casts to the JPA event-store provider.
If the image's API differs from these assumptions, stop and revise the plan rather than silently changing the contract.
No wire format, common-module dependency, proxy routing or production module boundary changes are planned.

### Real and focused compatibility checks

Keep the existing 26 unit tests in `CaptureContextTest` and add focused checks of built-in dispatch, stored-event names, lookup and unexpected failures.
Exercise the compiled extension against both API shapes in isolated test class loaders or equivalent test-only fixtures, including an actual interface implementation that is not an enum.
The test fixtures must not put replacement Keycloak classes into the provider JAR or the production dependencies.
Check that a custom type does not cause a built-in session capture and that an invocation error is not reported as an unknown type.

Extend the end-to-end event tests in `CompletenessIT` and `ApplyIT`, or a focused test beside them.
Use real 26 and nightly containers with the same extension JAR and event storage enabled on each source in turn.
Cover login, refresh and logout, stored event fields and idempotence in both directions, and a batch that contains an unknown event and an unrelated item.
Use a test-only provider built against the nightly API and installed only on the nightly node to register and emit a custom event; it must not be part of the production extension.
Verify capture of the registered custom type on 27, its expected skip and report on 26, and application of a registered custom type to 27.
Exercise the custom event through Keycloak's actual event store and transactions, not only through a synthetic batch; use a synthetic batch where needed to exercise a known custom type on a 27 target.
Include a rollback check and show that a custom event is not treated as a built-in session event.

### Whole-suite investigation and reproducibility

After the event checks pass, rerun the previously failing cases and then the existing default and extended suites with 26.8.2 and the same nightly build.
Investigate each remaining failure against the matching Keycloak sources and real containers.
Fix incompatibilities in the existing behaviour, not merely their assertions; add focused regression tests for any independently identified defect.
If a needed change would alter an approved behaviour or constitution rule, stop for the relevant spec or amendment instead.
Review version-specific test conditions and inventory each skipped or inapplicable case with its reason and the supported-version run that retains its coverage.
Passing tests that leave unexpected Keycloak or Switchyard linkage errors in logs are not evidence that the affected path works.

Store the nightly's immutable image index digest in one version-controlled test configuration, and have `E2eSettings` and `SwitchyardEnvironment` use it for every nightly test environment, including rebuilt and independent environments, without changing production image selection.
The manually started Keycloak nightly workflow tests that pin (`R-CI-11`, restated); it no longer resolves the moving tag for a test.
Resolve the tag once for the initial acceptance pin and record the index and actual platform digest, Keycloak version, test-provider snapshot identity, commands, results and exclusions.
Fail the acceptance run if the resolved image or test provider changes between its runs; do not treat results from different nightlies as one green run.
Continue to generate secrets in the test environment and clean up only resources the tests create.

Run the supported-version checks under their existing rules too: full verify, the configured upgrade paths and the extended profile.
Report the full verify's runtime and raise a budget overrun as required by the testing guide.
The nightly is not a supported upgrade path and a successful run does not publish an image or change the release workflow.

### Update the pinned nightly

Add a daily and manually started workflow and a small tested helper under `.github/scripts/`.
Resolve `quay.io/keycloak/keycloak:nightly` to an image index digest, validate its syntax and required platforms, and compare it with the stored pin.
An unchanged digest produces a visible no-change result and no new pull request; a failed or invalid registry response fails the run.
For a change, create or update one automation-owned branch and pull request that changes only the pin, with the old and new digest and a link to the checks.
Use non-force branch updates and refuse a branch with human or unrelated commits.
For an existing pull request, refuse a changed title or body and recheck its repository, branch, head, title and body immediately before an update.
GitHub does not support conditional `PATCH` requests for this endpoint, so a human edit between the last check and the update can still be overwritten (`D-337`).
Report that residual race rather than claiming that the checks prevent it.
Keep generated commits compliant with the repository's DCO requirement.

The update workflow uses scoped `GITHUB_TOKEN` permissions for the work it performs, and does not receive release or registry credentials.
The maintainer enabled **Allow GitHub Actions to create and approve pull requests**; do not change that setting without the maintainer's agreement.
If the setting is unavailable or the token cannot create a pull request, fail visibly with the action needed rather than claiming success.
Do not add a personal access token or app private key to the repository.

Run default and extended nightly tests for the proposed pin on each new or updated pull-request head.
Use read-only jobs, the same resolved test-provider snapshot and verified image inputs, and publish the run links, exact head, digest and outcomes.
The two test runs must use the same provider artifact identity as well as the same image; download or otherwise pin it once for the run, verify its hash in both jobs, and fail if either input differs.
Add the compatibility result to CI's summary for pin changes, so a skipped, cancelled or missing required nightly test cannot make that summary green.
Keep normal pull requests' existing CI gates and the release and snapshot workflows unchanged.

GitHub documents that pull requests created or updated with `GITHUB_TOKEN` have their `pull_request` workflows in an approval-required state.
After creating or updating the automation-owned branch, explicitly dispatch the read-only nightly verification workflow on that branch with `workflow_dispatch`, which GitHub permits with `GITHUB_TOKEN`.
Validate the PR's repository, branch, exact head and pin before dispatch and verify that the returned run tests that head; a changed head, missing run, failure or inability to dispatch is reported rather than counted as a pass.
The ordinary pull-request checks still obey GitHub's approval requirement and the repository's rules.
Never run a PR's code with a write-capable token or release credentials.

Use the maintainer-merge fallback for this feature.
The repository's current `main` ruleset requires the general `summary` check, not the nightly tests, and an auto-merge request alone would not ensure both nightly suites passed.
A maintainer approves any pending pull-request workflows, checks the current head's nightly and required check results, and merges only when they pass.
Do not enable auto-merge or change branch protections as part of this feature.
Record this limitation and the steps in the developer guide; a later approved change may enable auto-merge after the checks can be enforced without bypass.
The update job reports failures, missing permissions, pending approvals and blocked merges in its run summary.
Test the real hosted behavior on an isolated branch and pull request only after the maintainer agrees to push and create those resources; do not merge it or publish production images.

## Decisions

- **D-332** Use built-in constant identity for session-event dispatch and cached reflective methods for event names and registered-type lookup.
  Why: the enum and interface have different JVM invocation shapes, while built-in identity does not confuse a custom type with a session event.
  Alternatives rejected: a direct enum switch or direct invocation compiled for one shape; dispatch by an untrusted custom name; and resolving unknown types to placeholders.
  Revisit if Keycloak changes the built-in constants or public lookup API.
- **D-333** Test custom event types with a test-only provider on the nightly, alongside the same production extension JAR on both Keycloak versions.
  Why: the old compile baseline cannot implement the new interface and a simulated API cannot prove registry, storage or transaction behaviour.
  Alternatives rejected: shipping a 27-specific production JAR or treating a fixture alone as proof.
  Revisit when the oldest supported Keycloak version supplies the interface.
- **D-335** Pin the nightly in test configuration and propose updates daily and on request; the manual nightly workflow tests the pin.
  Why: default and extended results need the same image, and a reviewed update keeps that pin current.
  Alternatives rejected: resolving a moving tag separately in each run, or calling the nightly a supported release.
  Revisit if Keycloak publishes immutable nightly coordinates that remove the need for a maintained pin.
  Supersedes `D-334` and the manual-only nightly-testing part of `D-153`; its other choices remain.
- **D-336** Use a scoped `GITHUB_TOKEN`, an explicitly dispatched read-only check and maintainer merge for nightly update pull requests.
  Why: workflow-created PR checks may need approval, the current rules do not require the nightly suites, and the maintainer accepts manual merging rather than a new credential or a protection bypass.
  Alternatives rejected: auto-merging on the general CI summary alone, bypassing protections, or requiring an app or personal token for this feature.
  Revisit if the nightly checks can be enforced on the exact PR head and automatic merging can use the existing safeguards.
- **D-337** Guard automatic updates to the automation-owned pull request and accept the remaining concurrent-edit race.
  Why: the maintainer prefers automatic updates, but [GitHub does not support conditional requests for `PATCH`](https://docs.github.com/en/rest/using-the-rest-api/best-practices-for-using-the-rest-api#use-conditional-requests).
  Alternatives rejected: requiring a maintainer to update every existing pull request, or claiming that a pre-update check is atomic.
  Revisit if GitHub supports conditional pull-request updates.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-SPI-98` | Focused enum/interface dispatch checks and real 26-to-nightly and nightly-to-26 login, refresh and logout. |
| `R-SPI-99` | Focused stored-event name checks and real built-in and custom event-store writes with fields and rollback. |
| `R-SPI-100` | Non-enum custom type in the focused check and a registered custom event on the nightly, with no built-in session capture. |
| `R-APL-34` | `ApplyIT` and real stored-event checks: known built-in events on both versions and registered custom events on the nightly, including idempotence. |
| `R-APL-35` | Mixed-batch checks on both target versions: unknown event is reported and counted, and an unrelated item still applies. |
| `R-TST-22` | Default and extended runs with 26.8.2 and the recorded nightly; both replication directions are exercised. |
| `R-TST-23` | Recorded test inventory, version-specific skip reasons and retained supported-version coverage; review changed assertions and exclusions. |
| `R-TST-24` | Full verify, supported upgrade-path matrix and extended checks under the existing CI rules. |
| `R-TST-25` | Acceptance evidence records commands, results, index and platform digests and the test-provider identity. |
| `R-TST-26` | Focused checks load the compiled extension with the enum and interface API shapes and cover dispatch, name and lookup. |
| `R-TST-27` | Real-container tests use the same extension JAR with storage enabled in both directions, cover the required flows and mixed batch, and check transaction outcomes. |
| `R-CI-11` | Manually dispatched Keycloak nightly workflow tests the stored pin with the snapshot test provider. |
| `R-CI-21` | Workflow fixture and hosted check: schedule and manual trigger resolve and compare the current digest. |
| `R-CI-22` | Fixtures and isolated hosted PR: changed digest updates only the pin; unchanged or invalid digest creates no update. |
| `R-CI-23` | PR and explicit-dispatch checks run default and extended suites for the proposed head, digest and provider identity; missing or skipped suites fail the compatibility result. |
| `R-CI-24` | Review confirms automatic merge is not enabled under the documented fallback and protections are not bypassed. |
| `R-CI-25` | Fixtures and hosted checks report failed resolution, dispatch, tests, permissions and pending approval without merging. |
| `R-CI-26` | Developer guide documents the maintainer merge and check procedure and why auto-merge is not used. |

## Documents to update

At implementation, update the architecture guide's table of Keycloak internals and its guards, the developer testing guide for the pin and maintainer merge, the threat model for the workflow's new write permissions, and the next release notes for the compatibility work without declaring 27 supported.
At the last task, review the PRFAQ, operations and reference guides, threat model, roadmap, limitations, follow-ups and feedback, and fold the requirements and their decisions into the affected capture, apply, sandbox-and-tests and CI-and-release capabilities.
Keep the supported-version page and examples unchanged unless a separate approved feature adds Keycloak 27 support.

## Risks

- The moving snapshot can change its APIs, runtime or test-provider artifact; pin and record the tested inputs, then rerun if they change.
- Event failures can hide independent compatibility problems; the whole-suite rerun and source research follow the event fix.
- Some existing tests use a version-specific feature or own environment; document genuine inapplicability and preserve its original coverage rather than suppressing it.
- The test-only custom provider needs the nightly's API; if its snapshot artifact does not match the image, use the image's matching APIs and record their identity.
- Reflective lookup errors must remain distinct from unknown types, and stored-event capture must not fail the Keycloak request.
- The repository setting can prohibit `GITHUB_TOKEN` from creating PRs; obtaining permission for a setting change is a prerequisite, not something the workflow may bypass.
- A dispatched run and a PR head can race; never attribute a result to a different commit or digest, and leave merging to the maintainer.
- `D-153` described the repository as private; the repository is now public, but its other release choices remain unchanged.
