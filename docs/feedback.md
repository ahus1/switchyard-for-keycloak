# Feedback wanted

These are the questions where your experience decides what Switchyard does next.
Answer in [GitHub Discussions](https://github.com/ahus1/switchyard-for-keycloak/discussions), in a new discussion or an existing one on the topic.
Each entry links to the [known limitation](../.spec/known-limitations.md) or the [roadmap](../.spec/roadmap.md) item that your answer informs; they describe it for the project, this page for you.

## Which upgrades have you run?

Tell us which Keycloak versions you upgraded from and to, on which database and platform, and whether you rolled back.
Switchyard's CI tests the [supported upgrade paths](operations.md#supported-versions) every night, and the paths you use tell us which ones to add or keep.

## Is a lost queue on a controller restart acceptable?

Today a restart of the controller loses the changes queued for the other cluster until you resync them, and you [size the queue](operations.md#size-the-queue) for the time the clone and the start of the new cluster take (see the [known limitations](../.spec/known-limitations.md#operators-and-administrators)). <!-- L-4 -->
The queue spills to local files beyond its memory, so a long build of the new cluster costs disk instead of memory, but the files do not survive a restart.
Tell us whether a queue that survives a restart matters for you, how long your clone and the start of the new cluster take, and whether the defaults, `64M` in memory and `2G` in all, fit that time.
A graceful stop logs how many batches each cluster loses and the time the oldest was queued, but not which users they changed. <!-- R-DLV-9, D-286 -->
If you had to resync after a stop while `GREEN` served, tell us whether you found the users who changed since then, and how.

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

## Do requests outlive the closing wait?

The controller warns if the proxies' last reports still show requests on the old cluster after the bounded closing wait; a late write can overwrite a newer change on the new cluster ([known limitation](../.spec/known-limitations.md#users)). <!-- L-37 -->
Tell us whether you see these warnings, whether the requests were still running, and whether you had to reconcile any changes.

## Do the shutdown waits fit your rollout?

A stopping proxy shares its shutdown timeout between finishing requests and reporting its departure; after the controller records the departure, a late request can still reach the proxy before it stops ([known limitation](../.spec/known-limitations.md#operators-and-administrators)). <!-- L-52 -->
That request can use stale routing or freeze rules, so wait until the proxy stops before switching or changing the freeze.
Tell us whether the default waits leave enough time to report departure during your controller replacements, and whether waiting for the old proxy to stop before a switch or freeze change is practical.

## Does the clock check refuse on clocks you keep in sync?

The controller refuses to wake Switchyard or start a cutover while a Keycloak node's clock differs from its own by more than 2 seconds, as a cluster then refuses batches that it would apply too late (see the [preconditions](operations.md#preconditions)). <!-- D-276 -->
Tell us whether the check refused while your clocks were in sync with NTP, for example on virtual machines that pause, and by how much they differed.

## Do the dashboard and the alerts fit how you run an upgrade?

The combined dashboard has the data source and the target as variables, and the example alerts have thresholds that are starting points, such as 60 seconds for the oldest queued batch and 1% of the sends timing out (roadmap: [metrics](../.spec/roadmap.md#done), [011](../.spec/specs/011-metrics/spec.md)).
Tell us:

- which variables or panels you would add, for example a selector for the proxy when you run more than one, or the realm;
- which thresholds fired too early or too late during an upgrade, and which alert you missed.
