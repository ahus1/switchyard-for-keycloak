# 022 Cutover request in the body: technical plan

Status: draft; not reviewed.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-253` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

None.

## Versions

Unchanged; no new dependency, as the proxy parses the body with the Jackson `ObjectMapper` it uses for the capture call.
The wire format and the extension don't change.

## switchyard-proxy

- `ManagementRoutes`: the cutover route gets a `BodyHandler` with the small limit of the capture and purge routes (`MAX_PURGE_BODY_BYTES`).
  `changeMode` reads its three values from one small record, `CutoverRequest(Mode mode, Duration drain, boolean force)`, which a new method builds from the body or, when the body is empty, from the query parameters; the checks that follow stay as they are.
  A request that enters the entry step and applies later (`changeMode(ctx, true)`) reads the same body again from its `RoutingContext`, so it needs no change.
- Parsing the body (`R-PRX-87`, `R-PRX-88`): `mapper.readTree`, then a check that the node is an object whose field names are a subset of `mode`, `drain` and `force`, that `mode` is a string, `drain` a string and `force` a boolean; each failure answers `400` through `reject` with a reason that names the field, such as `unknown field "drian", give mode, drain and force`.
  `drain` goes through the same `DurationConverter.parseDuration` and the same check for a negative value as the query parameter.
- The query parameters (`R-PRX-89`): with an empty body and the parameter `mode`, the proxy reads them as today and logs one `WARN` line per request through the management log, naming the caller and the body to send instead, such as `the query parameters of /q/switchyard/cutover are deprecated and removed in 1.0; send {"mode":"GREEN","drain":"0s"} instead`.
  A request with a body and any of `mode`, `drain` or `force` in the query answers `400`.
- Texts that write the call (`R-PRX-90`): `Advice.cutover` writes the call through `Advice.post` with the body, as the capture and purge calls do; `Advice`'s line 205 says `with "drain": "0s"`; the `next` texts in `ManagementRoutes` that name `force=true` say `"force": true`.
- Content type (`D-253`): the proxy reads the body as JSON whatever its `Content-Type`, as the capture and purge calls do; the docs and the scripts send `Content-Type: application/json`.

## Sandbox, examples and end-to-end tests

- `dev/cutover.sh` (`R-SBX-27`): builds the body `{"mode":"…"}` or `{"mode":"…","drain":"…"}` and passes it to `request` from `dev/lib.sh`, which prints it with the request as it does for `dev/capture.sh`.
  The slides' media scenario calls `dev/cutover.sh`, so it needs no change.
- `examples/smoke-test.sh`: its `cutover` function sends the body with `Content-Type: application/json`.
- `switchyard-e2e`'s `ProxyNode`: its three cutover methods send the body, with the drain in milliseconds as today (`"drain":"<n>ms"`).

## Documentation

Updated in the task that changes the code they describe, so no commit shows a call that the proxy no longer advises (user input):

- `docs/reference.md`: the cutover row of the management endpoints shows the body and its fields, the `400` answers, and that the query parameters still work with a warning until 1.0; the other rows and texts that name `drain=` or `force=true` follow.
- `docs/operations.md`: the cutover, the forced cutover and every other example of the call send the body.
- `docs/threat-model.md`: its mitigation that names `force=true` says `"force": true`; no threat changes.
- The decks: the talk's slide of the calls ([020](../020-slides/spec.md)), the pitch's slide of the calls and `docs/slides/slide-types.md`'s example show the body; the talk's slide may then show each call's values in the same form, such as `POST /q/switchyard/cutover {"mode":"GREEN"}`.
- `docs/release-notes/0.3.0.md`: under Highlights, that the cutover takes a JSON body; under Upgrading, that the query parameters still work, log a warning each time, and go in 1.0, with the body to send instead.

## Decisions

- **D-253** The proxy reads the cutover's body as JSON whatever its `Content-Type`, as it does for the capture and the purge calls.
  Why: one rule for all management calls; refusing a body without the header would break `curl --data` without `-H`, which sends `application/x-www-form-urlencoded`, for no gain, as the endpoint takes only JSON.
  Alternative: answering `415` without `application/json`; rejected, as the capture and purge calls would then differ again.
  Revisit if a management call takes a second format.
- **D-254** The proxy logs the deprecation warning for each request with query parameters, not once per start.
  Why: an operator who reads the log after an upgrade finds the warning next to the call that caused it, and a cutover is rare, so the lines don't flood the log (user input).
  Alternative: once per start; rejected, as a script that runs weeks after the start would leave no trace.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-PRX-87` | `CutoverTest`: the existing cases send the body instead of the query parameters, so every answer and refusal is checked in the new form |
| `R-PRX-88` | `CutoverTest`: a body that is not an object, an unknown field, and a field of the wrong type each answer `400` and leave the mode unchanged |
| `R-PRX-89` | `CutoverTest`: a request with the query parameters switches and logs the warning once per request; a request with both a body and a query parameter answers `400` and changes nothing |
| `R-PRX-90` | `AdviceTest` and `ManagementLogTest`: the advice and the refusals' `next` texts show the body |
| `R-PRX-10` (restated) | as `R-PRX-87` and `R-PRX-89` |
| `R-SBX-27` | `dev/ci.sh compose`, whose smoke test switches through the scripts, and `dev/ci.sh slides-media`, which switches through `dev/cutover.sh` |

## Risks

- A script outside this repository that sends a body by accident together with the query parameters gets `400` (`A-78`); the release notes name it under Upgrading.
