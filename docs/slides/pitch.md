---
theme: default
title: Switchyard in three minutes
colorSchema: auto
aspectRatio: 16/9
canvasWidth: 1280
fonts:
  provider: none
  sans: Barlow
  serif: Barlow Condensed
  mono: JetBrains Mono
mdc: true
addons:
  - "@/brand"
layout: cover
deck: Switchyard in three minutes
---

<SwitchyardLogo class="sy-logo-cover" />

Upgrade and roll back Keycloak, while your users stay logged in

For teams whose Keycloak must not go down

<!--
Introduce yourself.
Switchyard is a community project for Keycloak.
About 15 seconds.
Target time for this deck: 3 minutes.
-->

---
section: The problem
---

# Today, a minor or major Keycloak upgrade means downtime

- During the maintenance window nobody can log in or refresh tokens
- A rollback means restoring a backup, losing everything since

<div class="sy-note">

The new minor or major version migrates the database schema.

So old and new versions cannot run side by side.

</div>

<!--
About 30 seconds.
Ask the audience who has scheduled a maintenance window for a Keycloak upgrade.
If asked about rolling updates: between patch releases, Keycloak's own rolling update may be enough; minor and major versions migrate the schema, so they need a second cluster.
-->

---
src: ./shared/how-it-works.md
---

---
section: The switch
---

# Switch with one call, and back the same way

- Sessions and refresh tokens survive the switch
- Credentials, consents, memberships stay in sync
- Applications need no changes
- Upgrades between Keycloak 26.6, 26.7 and 26.8, each tested end-to-end

```bash
curl -X POST "$PROXY/q/switchyard/cutover?mode=GREEN"   # switch
curl -X POST "$PROXY/q/switchyard/cutover?mode=BLUE"    # and back
```

<!--
About 30 seconds.
Rollback uses the same mechanism as the forward switch.
The calls are shortened: they go to the proxy's management port, with a token.
Switchyard keeps users and sessions in sync, not the configuration; the next slide says what stays frozen.
Supported: upgrades between Keycloak 26.6, 26.7 and 26.8, and between 26.8 patch releases.
A rollback is not a downgrade: it switches back to BLUE, which still runs the old version on its own database.
-->

---
section: The timeline
---

# Prepare at your pace, switch in a minute, roll back for days

<div class="sy-timeline">

1. **Wake** Switchyard records every change on BLUE _seconds_
2. **Clone** GREEN upgrades a copy to the new Keycloak _minutes to hours_
3. **Verify** Check GREEN, then decide to switch _your call_
4. **Switch** Traffic moves to GREEN _a minute_
5. **Watch** Roll back any time until the final go _hours to days_
6. **Sleep** Switchyard stops recording, BLUE retires _seconds_

</div>

<div class="sy-note">

Users stay logged in and can change passwords and profiles; the proxy freezes clients, roles and realm settings from wake to sleep.\
A no-go at any step means: back to BLUE, start over.

</div>

<!--
About 45 seconds.
Wake Switchyard before the clone, so GREEN catches up from the queue with what the copy misses.
The queue bridges a clone and an upgrade that take minutes to hours: by default about 2 hours at 10 logins and 100 refreshes per second, spilling to encrypted files on the proxy's disk.
A no-go stops GREEN, and users never notice; try again with the next clone.
The switch drains for a minute by default: logins that started on BLUE finish there.
Keep the rollback until the new version has seen a full cycle of your traffic, such as the month-end runs; a rollback is as safe on the last day as on the first.
A no-go rolls back to BLUE, and you can start over with a new clone; the final go is the point of no return, as BLUE then retires.
The freeze also covers identity providers, groups, organizations and flows; Switchyard syncs users and sessions, not the configuration.
-->

---
layout: cover
---

<SwitchyardLogo class="sy-logo-end" />

# Try it in the sandbox

<div />

One script starts both clusters and the proxy: [github.com/ahus1/switchyard](https://github.com/ahus1/switchyard#switchyard)

In preview: try it in your test environment and [tell us what breaks](https://github.com/ahus1/switchyard/blob/main/docs/feedback.md)

<!--
About 15 seconds.
Point to the sandbox guide; if a demo slot follows, switch to the terminal now.
Ask for feedback: what would you need to try Switchyard in your setup?
If asked whether the proxy is a single point of failure: yes, during the upgrade, by design; it runs as one instance, and afterwards you take it out of the traffic path.
-->
