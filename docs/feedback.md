# Feedback wanted

These are the questions where your experience decides what Switchyard does next.
Each question has its own GitHub discussion or issue: answer there, or add a thumbs-up to an answer or an issue that matches your case.
Each entry also links to the [known limitation](../.spec/known-limitations.md) or the [roadmap](../.spec/roadmap.md) item that your answer informs; they describe it for the project, this page for you.

## Which upgrades have you run?

Switchyard's CI tests the [supported upgrade paths](operations.md#supported-versions) every night, and the paths you use tell us which ones to add or keep.
Tell us which versions you upgraded from and to, on which database and platform, and whether you rolled back: [discussion](https://github.com/ahus1/switchyard-for-keycloak/discussions/69).

## How big are your upgrades?

A switch refuses to start while a cluster has more pending changes than `switchyard.drain.max-backlog`, 100,000 by default (see [size the outbox](operations.md#size-the-outbox)).
Tell us how many changes your realms write, how long you record and how large the outbox grew: [discussion](https://github.com/ahus1/switchyard-for-keycloak/discussions/70).

## Does a cluster catch up fast enough without the spill?

When a cluster is away for a long time, its changes beyond the controller's memory wait in the outbox of the other cluster, which sends them once the cluster is back (see [the controller's queue](operations.md#the-controllers-queue)); the [spill](operations.md#the-spill-of-the-controllers-queue) to the controller's disk is off unless you turn it on.
We plan to remove the spill once catching up from the outboxes alone has proven itself (roadmap: [removing the spill](../.spec/roadmap.md#not-scheduled), [041](../.spec/specs/041-final-endings-follow-ups/spec.md)).
Tell us how long a cluster took to catch up after an outage, how long its queue showed `REFUSING`, and whether you turned the spill on, and why: [discussions](https://github.com/ahus1/switchyard-for-keycloak/discussions).

## Would you try a new version on part of the traffic first?

Canary routing would send chosen traffic, by client IP address, a cookie, a user or a session, to the new cluster before the switch, while the rest stays on the old one (roadmap: [canary routing](../.spec/roadmap.md#not-scheduled), [012](../.spec/specs/012-canary/spec.md)).
Tell us whether you would use it, and how you would choose the traffic: [issue](https://github.com/ahus1/switchyard-for-keycloak/issues/22).

## How long do you keep the rollback?

While Switchyard records, realm settings, clients, roles, groups, authentication flows and keys must not change (see [the freeze](operations.md#the-freeze)), until you [give up the rollback](operations.md#decide-when-to-give-up-the-rollback).
Capturing structural edits would shorten the freeze, one kind at a time, starting with clients (roadmap: [capture of structural edits](../.spec/roadmap.md#not-scheduled)).
Tell us how long you keep the rollback and which edits cannot wait that long: [issue](https://github.com/ahus1/switchyard-for-keycloak/issues/21).

## Does the clock check refuse on clocks you keep in sync?

The controller refuses to wake Switchyard or start a cutover while a Keycloak node's clock differs from its own by more than 2 seconds (see the [preconditions](operations.md#preconditions)). <!-- D-276 -->
Tell us whether the check refused while your clocks were in sync with NTP, and by how much they differed: [discussion](https://github.com/ahus1/switchyard-for-keycloak/discussions/71).

## Do the dashboard and the alerts fit how you run an upgrade?

The [dashboard](operations.md#the-dashboard) and the [example alerts](operations.md#the-alerts) are starting points (roadmap: [metrics](../.spec/roadmap.md#done), [011](../.spec/specs/011-metrics/spec.md)).
Tell us which variables or panels you would add, and which thresholds fired too early or too late: [discussion](https://github.com/ahus1/switchyard-for-keycloak/discussions/72).
