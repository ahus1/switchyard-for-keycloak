# Feedback wanted

These are the questions where your experience decides what Switchyard does next.
Answer in [GitHub Discussions](https://github.com/ahus1/switchyard-for-keycloak/discussions), in a new discussion or an existing one on the topic.
Each entry links to the [known limitation](../.spec/known-limitations.md) or the [roadmap](../.spec/roadmap.md) item that your answer informs; they describe it for the project, this page for you.

## Which upgrades have you run?

Tell us which Keycloak versions you upgraded from and to, on which database and platform, and whether you rolled back.
Switchyard's CI tests the [supported upgrade paths](operations.md#supported-versions) every night, and the paths you use tell us which ones to add or keep.

## How big are your upgrades?

While Switchyard records, each cluster keeps every change in its database until the other cluster has it, and a switch refuses to start while a cluster has more pending changes than `switchyard.drain.max-backlog`, 100,000 by default (see [size the outbox](operations.md#size-the-outbox)).
Tell us:

- how many users and sessions your realms have, and how many changes per second Keycloak writes at peak, logins and token refreshes included;
- how long Switchyard records before the switch and after it, while you keep the rollback;
- how large the outbox and the receipts grew, and whether a switch was refused because of the backlog.

## Would you try a new version on part of the traffic first?

Canary routing would send chosen traffic, by client IP address, a cookie, a user or a session, to the new cluster before the switch, while the rest stays on the old one (roadmap: [canary routing](../.spec/roadmap.md#not-scheduled), [012](../.spec/specs/012-canary/spec.md)).
Tell us whether you would use it, and how you would choose the traffic.

## How long do you keep the rollback?

While Switchyard records, realm settings, clients, roles, groups, authentication flows and keys must not change, and the proxy refuses such edits through it (see [the freeze](operations.md#the-freeze) and the [preconditions](operations.md#preconditions)).
The freeze lasts until you [give up the rollback](operations.md#decide-when-to-give-up-the-rollback): as long as you might go back to the previous version without losing data, both clusters must keep the same structure.
So the freeze is as long as it takes you to be sure that you won't need to roll back.
Capturing structural edits would shorten the freeze, one kind at a time (roadmap: [capture of structural edits](../.spec/roadmap.md#not-scheduled)).
Tell us:

- whether you keep the rollback for hours or for days after a switch, and what makes you sure you won't need it;
- which edits you could not postpone for that long, so we know which kind to capture first: clients, for example a new application, a changed redirect URI or a rotated client secret, or roles and groups, for example access granted to a new team, or another kind such as identity providers or authentication flows.

## Does the clock check refuse on clocks you keep in sync?

The controller refuses to wake Switchyard or start a cutover while a Keycloak node's clock differs from its own by more than 2 seconds, as a cluster then refuses batches that it would apply too late (see the [preconditions](operations.md#preconditions)). <!-- D-276 -->
Tell us whether the check refused while your clocks were in sync with NTP, for example on virtual machines that pause, and by how much they differed.

## Do the dashboard and the alerts fit how you run an upgrade?

The combined dashboard has the data source and the target as variables, and the example alerts have thresholds that are starting points, such as 60 seconds for the oldest queued batch and 1% of the sends timing out (roadmap: [metrics](../.spec/roadmap.md#done), [011](../.spec/specs/011-metrics/spec.md)).
Tell us:

- which variables or panels you would add, for example a selector for the proxy when you run more than one, or the realm;
- which thresholds fired too early or too late during an upgrade, and which alert you missed.
