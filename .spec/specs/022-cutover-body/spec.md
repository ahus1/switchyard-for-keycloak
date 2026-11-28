# 022 Cutover request in the body

Status: accepted; frozen.

The requirements now live in the [routing and cutover](../../capabilities/routing-and-cutover.md) and [sandbox and tests](../../capabilities/sandbox-and-tests.md) capabilities; this spec is history, with the review's decisions.

## Goal

Every management call that changes something takes its values as a JSON body, as a REST API does, so operators and scripts write each call the same way (user input).
Today the capture call (`R-CAP-7`) and the queue purge take a JSON body, while the cutover takes query parameters (`R-PRX-10`); the talk's slide of the calls shows them side by side ([020](../020-slides/spec.md)).
The cutover moves its values into the body; the query parameters keep working, with a warning each time, through the 0.x releases, and 1.0 removes them.

Personas: the administrator new to Switchyard, who writes the upgrade's script, and the on-call SRE, who switches or rolls back by hand from the operations guide or the status page's advice.

## Scope

In scope:

- The body of `POST /q/switchyard/cutover`, with `mode`, `drain` and `force`.
- The query parameters as a deprecated form through the 0.x releases, with a `WARN` line each time a request uses them (user input).
- Every place that writes the call: the status page's advice and the `next` texts of the refusals, `dev/cutover.sh`, the examples, the end-to-end tests' helper, the operations guide, the reference, the decks, such as the talk's slide of the calls, and the release notes; the plan's tasks update them with the code (user input).

Out of scope:

- The HTTP methods: the capture call stays `POST`, although setting a state is a `PUT` in REST, as changing the method breaks more scripts for little gain (user input).
- The status page's query parameter `refresh=off`, which selects how the page shows and changes nothing.
- The extension's endpoints, which only the proxy calls.
- The threat model, as the endpoint, its secret and who may call it don't change (user input).

## Requirements

- **R-PRX-87** WHEN the proxy receives `POST /q/switchyard/cutover` with the content type `application/json` and a body `{"mode": "<mode>", "drain": "<duration>", "force": true}`, of which `drain` and `force` are optional, THE proxy SHALL handle it as it handles the query parameters of the same names, with the same answers and refusals.
  `drain` is a duration as the option `switchyard.drain.time` takes it, such as `0s` or `5m`; `force` is a JSON boolean.
- **R-PRX-88** IF the body of a cutover request is not a JSON object, names a field other than `mode`, `drain` and `force`, or has a field of the wrong type, THEN THE proxy SHALL answer `400` with the reason, as it does for an unknown mode today, and change nothing.
  Why unknown fields too: a typo such as `"drian"` would otherwise switch with the default drain time.
- **R-PRX-89** WHEN a cutover request has no body and has the query parameter `mode`, THE proxy SHALL handle it as before and log a `WARN` line for each such request that the query parameters are deprecated and removed in 1.0, naming the body that replaces them; IF a request has both a body and any of the query parameters `mode`, `drain` or `force`, THEN THE proxy SHALL answer `400` and change nothing.
  Why both refused: the proxy would otherwise have to pick one, and the operator would not know which.
  The query parameters stay through the 0.x releases, and 1.0 removes them; each 0.x release's notes say so under Upgrading, and 1.0's notes say they are gone (user input).
- **R-PRX-90** THE proxy SHALL write the cutover call with a body wherever it prints one, such as in the status page's advice and in the `next` text of a refusal.
- **R-SBX-27** `dev/cutover.sh` SHALL send the body, and print it with the request as it does today.

## Restated and withdrawn from earlier specs

- **R-PRX-10** (restated) WHEN the proxy receives `POST /q/switchyard/cutover` on the management interface with a valid secret, a mode in its body (`R-PRX-87`) or, until 1.0, in the query parameter `mode` (`R-PRX-89`), and an allowed transition, THE PROXY SHALL switch to that mode for requests arriving afterwards and respond `200` with the new mode.

## Assumptions

- **A-78** No script sends both a body and the query parameters today; the proxy ignores the cutover's body today, so a script that sends one does so by accident.

## Traceability

| Source | Requirements |
|---|---|
| User input, from the review of the talk's slide of the calls | `R-PRX-87` … `R-PRX-90`, `R-SBX-27` |
